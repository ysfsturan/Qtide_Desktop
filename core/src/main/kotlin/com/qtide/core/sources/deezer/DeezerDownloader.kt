package com.qtide.core.sources.deezer

import com.qtide.core.audio.Blowfish
import com.qtide.core.model.ServiceException
import com.qtide.core.net.HttpClient
import com.qtide.core.net.StreamCall
import com.qtide.core.util.Hash
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Downloads one Deezer file in 8 MiB Range chunks, decrypts the BF_CBC_STRIPE slices and
 * describes what actually arrived. The 30-second preview is never accepted: a preview URL
 * (or a full-file request that only yields a preview) fails the job with `preview`.
 */
internal object DeezerDownloader {
    const val CHUNK_BYTES: Int = 8 * 1024 * 1024
    const val MAX_FILE_BYTES: Long = 512L * 1024 * 1024
    const val STRIPE_BYTES: Int = 6144
    private const val STRIPE_KEY_TEXT = "g4el58wc0zvf9na1"

    /** Deezer's preview URLs live on `cdns-preview-*`; they are never a full stream. */
    fun isPreviewUrl(url: String): Boolean = url.contains("preview", ignoreCase = true)

    /** `bytes 0-8388607/25275843` → 25275843, null when the answer did not come in ranges. */
    fun totalBytes(contentRange: String?): Long? {
        val text = contentRange?.trim().orEmpty()
        if (!text.startsWith("bytes ", ignoreCase = true)) return null
        return text.substringAfter('/', "").trim().toLongOrNull()?.takeIf { it > 0 }
    }

    /** MD5(trackId) hex half-xored with Deezer's stripe secret (16 ASCII bytes). */
    fun blowfishKey(trackId: String): ByteArray {
        val hex = Hash.md5Hex(trackId)
        return ByteArray(16) { i ->
            (hex[i].code xor hex[i + 16].code xor STRIPE_KEY_TEXT[i].code).toByte()
        }
    }

    /** 20-bit sample rate from a FLAC STREAMINFO header, falling back to 44100. */
    fun flacRate(bytes: ByteArray): Int {
        if (bytes.size < 26 || bytes[0] != 'f'.code.toByte() || bytes[1] != 'L'.code.toByte() ||
            bytes[2] != 'a'.code.toByte() || bytes[3] != 'C'.code.toByte()
        ) return 44100
        val a = bytes[18].toInt() and 0xff
        val b = bytes[19].toInt() and 0xff
        val c = bytes[20].toInt() and 0xff
        val rate = (a shl 12) or (b shl 4) or (c shr 4)
        return rate.takeIf { it in 8000..384000 } ?: 44100
    }

    fun needsDecrypt(url: String): Boolean = url.contains("/media/") || url.contains("/mobile/")

    fun bytesLabel(format: String): String = when (format) {
        "FLAC" -> "FLAC"
        "MP3_128" -> "MP3 128"
        "MP3_MISC" -> "upload"
        else -> "MP3 320"
    }

    /**
     * Fetches the whole file: `Range: bytes=0-(chunkBytes-1)`, total from `Content-Range`,
     * then one Range request per remaining chunk. A server that ignores Range and returns
     * `200` with the complete body is accepted as-is. Returns null on a malformed/short
     * chunk or non-2xx status; IO failures propagate so the job can retry once.
     */
    fun download(http: HttpClient, url: String, chunkBytes: Int = CHUNK_BYTES): ByteArray? {
        require(chunkBytes > 0)
        val headers = mapOf("User-Agent" to DeezerAuth.USER_AGENT)
        val first = fetch(http, url, headers + ("Range" to "bytes=0-${chunkBytes - 1}")) ?: return null
        if (first.status != 200 && first.status != 206) return null
        if (first.body.isEmpty()) return null

        val described = totalBytes(first.headers["content-range"])
        if (first.status == 200 && described == null) return first.body
        val total = described ?: return first.body
        if (first.body.size.toLong() >= total) {
            return if (first.body.size.toLong() == total) first.body else first.body.copyOf(total.toInt())
        }
        if (total > MAX_FILE_BYTES) throw IOException("deezer file too large")
        if (total > Int.MAX_VALUE - 8) return null
        val out = ByteArray(total.toInt())
        first.body.copyInto(out, 0, 0, first.body.size)
        var offset = first.body.size
        while (offset < total) {
            val end = minOf(total - 1, offset + chunkBytes - 1L)
            val part = fetch(http, url, headers + ("Range" to "bytes=$offset-$end")) ?: return null
            if (part.status != 206 || part.body.isEmpty()) return null
            val expected = (end - offset + 1).toInt()
            if (part.body.size < expected) return null
            part.body.copyInto(out, offset, 0, expected)
            offset += expected
        }
        return out
    }

    /**
     * Decrypts (when the URL is a striped `/media/` or `/mobile/` path) and reports what the
     * bytes actually are. A claimed FLAC whose header is MPEG/ID3 is reported as MP3.
     */
    fun decode(trackId: String, format: String, url: String, raw: ByteArray): DeezerAudio {
        if (isPreviewUrl(url)) throw ServiceException("preview", 502)
        val bytes = if (needsDecrypt(url)) Blowfish.decryptStripe(raw, blowfishKey(trackId)) else raw
        if (bytes.isEmpty()) throw ServiceException("upstream_error", 502)
        val actual = describe(format, bytes)
        return DeezerAudio(bytes, actual.mime, actual.codec, actual.sampleRate, actual.bitRate, actual.label)
    }

    /** Format metadata derived from the requested format plus a header sniff. */
    data class ActualAudio(
        val format: String,
        val mime: String,
        val codec: String,
        val sampleRate: Int,
        val bitDepth: Int?,
        val bitRate: Int?,
        val label: String,
    )

    /**
     * Verifies the downloaded header (`fLaC`, MPEG sync or `ID3`) and reports the real
     * format; when the licence claimed FLAC but MP3 bytes arrived, the MP3 facts win.
     */
    fun describe(format: String, header: ByteArray): ActualAudio {
        when (com.qtide.core.audio.NativeAudio.sniff(header)) {
            "flac" -> return ActualAudio(
                format = "FLAC",
                mime = "audio/flac",
                codec = "flac",
                sampleRate = flacRate(header),
                bitDepth = com.qtide.core.audio.NativeAudio.flacBitDepth(header) ?: 16,
                bitRate = null,
                label = "CD · FLAC",
            )
            "mp3" -> {
                val frame = mp3Frame(header)
                val claimed = when (format) {
                    "MP3_128" -> 128000
                    "MP3_320" -> 320000
                    else -> null
                }
                val rate = frame?.bitrate ?: claimed
                val canonical = when (rate) {
                    320000 -> "MP3_320"
                    128000 -> "MP3_128"
                    else -> if (format == "MP3_MISC") "MP3_MISC" else "MP3"
                }
                val label = when (rate) {
                    320000 -> "MP3 320"
                    128000 -> "MP3 128"
                    else -> if (format == "MP3_MISC") "Upload · MP3" else "MP3"
                }
                return ActualAudio(
                    format = canonical,
                    mime = "audio/mpeg",
                    codec = "mp3",
                    sampleRate = frame?.sampleRate ?: 44100,
                    bitDepth = null,
                    bitRate = rate,
                    label = label,
                )
            }
        }
        return when (format) {
            "FLAC" -> ActualAudio("FLAC", "audio/flac", "flac", flacRate(header), 16, null, "CD · FLAC")
            "MP3_128" -> ActualAudio("MP3_128", "audio/mpeg", "mp3", 44100, null, 128000, "MP3 128")
            "MP3_MISC" -> ActualAudio("MP3_MISC", "audio/mpeg", "mp3", 44100, null, null, "Upload · MP3")
            else -> {
                val kbps = Regex("MP3_(\\d+)").find(format)?.groupValues?.get(1)?.toIntOrNull() ?: 320
                val bitrate = kbps * 1000
                ActualAudio(format, "audio/mpeg", "mp3", 44100, null, bitrate, if (kbps == 320) "MP3 320" else "MP3 $kbps")
            }
        }
    }

    private data class Mp3Frame(val bitrate: Int, val sampleRate: Int)

    /** Bitrate/sample rate from the first MPEG audio frame header (skipping an ID3v2 tag). */
    private fun mp3Frame(header: ByteArray): Mp3Frame? {
        var offset = 0
        if (header.size >= 10 && header[0] == 'I'.code.toByte() && header[1] == 'D'.code.toByte() && header[2] == '3'.code.toByte()) {
            val size = ((header[6].toInt() and 0x7f) shl 21) or ((header[7].toInt() and 0x7f) shl 14) or
                ((header[8].toInt() and 0x7f) shl 7) or (header[9].toInt() and 0x7f)
            offset = 10 + size
        }
        if (offset + 4 > header.size) return null
        val b0 = header[offset].toInt() and 0xff
        val b1 = header[offset + 1].toInt() and 0xff
        val b2 = header[offset + 2].toInt() and 0xff
        if (b0 != 0xff || (b1 and 0xe0) != 0xe0) return null
        val version = (b1 shr 3) and 3
        val layer = (b1 shr 1) and 3
        val bitrateIndex = (b2 ushr 4) and 0x0f
        val rateIndex = (b2 ushr 2) and 3
        if (version == 1 || layer == 0 || bitrateIndex == 0 || bitrateIndex == 15 || rateIndex == 3) return null
        val sampleRate = when (version) {
            3 -> intArrayOf(44100, 48000, 32000)[rateIndex]
            2 -> intArrayOf(22050, 24000, 16000)[rateIndex]
            else -> intArrayOf(11025, 12000, 8000)[rateIndex]
        }
        val table = when {
            layer == 1 && version == 3 -> intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
            layer == 1 -> intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)
            version == 3 -> intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384)
            else -> intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)
        }
        return Mp3Frame(table[bitrateIndex] * 1000, sampleRate)
    }

    /** Size of the file written by [downloadToFile] plus its first plaintext bytes (FLAC header). */
    internal class DownloadedFile(val size: Long, val header: ByteArray)

    /**
     * Streaming variant of [download] used by the server cache (plan 08 Faz 9): the Range
     * chunks are decrypted stripe-by-stripe on the fly and written straight to [target], so
     * the Java heap only ever holds one network chunk (~8 MiB) instead of the whole 25–100 MB
     * file (and never two copies of it). [decryptKey] is the Blowfish key from [blowfishKey], or
     * null for plain CDN URLs. Returns null (and deletes [target]) on a malformed/short chunk
     * or non-2xx status; IO failures propagate so the download job can retry once.
     */
    fun downloadToFile(
        http: HttpClient,
        url: String,
        target: File,
        decryptKey: ByteArray?,
        chunkBytes: Int = CHUNK_BYTES,
        onReady: ((Long) -> Unit)? = null,
    ): DownloadedFile? {
        require(chunkBytes > 0)
        target.parentFile?.mkdirs()
        val headers = mapOf("User-Agent" to DeezerAuth.USER_AGENT)
        var complete = false
        try {
            val result = FileOutputStream(target).use { fileOut ->
                val sink = StripeSink(fileOut, decryptKey, onReady)
                val first = streamRange(http, url, headers + ("Range" to "bytes=0-${chunkBytes - 1}"))
                    ?: return null
                if (first.status == 206) {
                    val total = totalBytes(first.contentRange) ?: return null
                    if (total > MAX_FILE_BYTES) throw IOException("deezer file too large")
                    // Publish the total as soon as the first decrypted stripe lands so the
                    // local server can stream the growing file instead of waiting for the
                    // whole download (the client's read timeout is shorter than a full FLAC).
                    sink.readyTotal = total
                    val expectedFirst = minOf(chunkBytes.toLong(), total).toInt()
                    val got = first.consume(sink, expectedFirst)
                    if (got != expectedFirst) return null
                    var offset = got.toLong()
                    while (offset < total) {
                        val end = minOf(total - 1, offset + chunkBytes - 1L)
                        val expected = (end - offset + 1).toInt()
                        val part = streamRange(http, url, headers + ("Range" to "bytes=$offset-$end"))
                            ?: return null
                        if (part.status != 206) {
                            part.close()
                            return null
                        }
                        val n = part.consume(sink, expected)
                        if (n != expected) return null
                        offset += expected
                    }
                } else {
                    // 200: the CDN ignored Range and is sending the complete file in one body.
                    // A declared Content-Length is still a usable total for progressive serving.
                    val declared = first.contentLength
                    if (declared != null && declared > MAX_FILE_BYTES) throw IOException("deezer file too large")
                    if (declared != null && declared > 0) sink.readyTotal = declared
                    first.consume(sink, Int.MAX_VALUE)
                }
                sink.finish()
                fileOut.flush()
                runCatching { fileOut.fd.sync() }
                DownloadedFile(sink.written, sink.headerBytes())
            }
            if (result.size <= 0L) return null
            complete = true
            return result
        } finally {
            if (!complete) runCatching { target.delete() }
        }
    }

    /** Open one Range request and keep the body stream open for [Opening.consume]. */
    private fun streamRange(http: HttpClient, url: String, headers: Map<String, String>): Opening? {
        val call = http.openStream(url, "GET", headers)
        var keepOpen = false
        try {
            val status = call.status
            if (status != 200 && status != 206) return null
            val declared = call.header("content-length")?.toLongOrNull()
            if (declared != null && declared > MAX_FILE_BYTES) throw IOException("deezer file too large")
            keepOpen = true
            return Opening(call, status, call.header("content-range"), declared)
        } finally {
            if (!keepOpen) runCatching { call.close() }
        }
    }

    /** One open upstream chunk; [consume] reads at most [limit] bytes into the sink. */
    private class Opening(
        private val call: StreamCall,
        val status: Int,
        val contentRange: String?,
        val contentLength: Long?,
    ) {
        /** Reads up to [limit] body bytes into [sink]; returns how many were delivered. */
        fun consume(sink: StripeSink, limit: Int): Int {
            var total = 0
            try {
                val buffer = ByteArray(64 * 1024)
                while (total < limit) {
                    val want = minOf(buffer.size, limit - total)
                    val n = call.body.read(buffer, 0, want)
                    if (n < 0) break
                    if (n == 0) continue
                    sink.write(buffer, 0, n)
                    total += n
                }
                return total
            } finally {
                runCatching { call.close() }
            }
        }

        fun close() {
            runCatching { call.close() }
        }
    }

    /** Decrypts complete 6144-byte stripes and writes them to the file; keeps only a 6 KiB carry. */
    private class StripeSink(
        private val out: OutputStream,
        private val key: ByteArray?,
        private val onFirstStripe: ((Long) -> Unit)? = null,
    ) {
        private val carry = ByteArray(STRIPE_BYTES)
        private var carryLen = 0
        private val header = ByteArray(64)
        private var headerLen = 0
        var readyTotal: Long = 0L
        private var announced = false
        var written: Long = 0L
            private set

        fun write(buffer: ByteArray, offset: Int, length: Int) {
            var off = offset
            var remaining = length
            while (remaining > 0) {
                val want = minOf(remaining, STRIPE_BYTES - carryLen)
                System.arraycopy(buffer, off, carry, carryLen, want)
                carryLen += want
                off += want
                remaining -= want
                if (carryLen == STRIPE_BYTES) flushStripe(carryLen)
            }
        }

        fun finish() {
            if (carryLen > 0) flushStripe(carryLen)
        }

        fun headerBytes(): ByteArray = header.copyOf(headerLen)

        private fun flushStripe(len: Int) {
            if (key != null) {
                if (len == STRIPE_BYTES) {
                    Blowfish.decryptStripe(carry, key)
                } else {
                    val tail = carry.copyOf(len)
                    Blowfish.decryptStripe(tail, key)
                    System.arraycopy(tail, 0, carry, 0, len)
                }
            }
            val takeHeader = minOf(header.size - headerLen, len)
            if (takeHeader > 0) {
                System.arraycopy(carry, 0, header, headerLen, takeHeader)
                headerLen += takeHeader
            }
            out.write(carry, 0, len)
            written += len
            carryLen = 0
            val callback = onFirstStripe
            if (!announced && readyTotal > 0L && callback != null) {
                announced = true
                runCatching { callback(readyTotal) }
            }
        }
    }

    internal data class Raw(val status: Int, val headers: Map<String, String>, val body: ByteArray)

    private fun fetch(http: HttpClient, url: String, headers: Map<String, String>): Raw? {
        val call = http.openStream(url, "GET", headers)
        call.use {
            val status = call.status
            if (status != 200 && status != 206) return null
            val declared = call.header("content-length")?.toLongOrNull()
            if (declared != null && declared > MAX_FILE_BYTES) throw IOException("deezer file too large")
            val body = readLimited(call.body)
            return Raw(status, call.headers.mapKeys { it.key.lowercase() }, body)
        }
    }

    private fun readLimited(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        input.use { stream ->
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                total += n
                if (total > MAX_FILE_BYTES) throw IOException("deezer file too large")
                out.write(buffer, 0, n)
            }
        }
        return out.toByteArray()
    }
}
