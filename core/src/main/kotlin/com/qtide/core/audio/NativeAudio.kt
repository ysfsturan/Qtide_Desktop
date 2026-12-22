package com.qtide.core.audio

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * Helpers for native single-file audio containers:
 *  - extracting FLAC STREAMINFO from a Tidal DASH fMP4 init segment (`dfLa` box) and
 *    building the `fLaC` + STREAMINFO header of a native FLAC file;
 *  - stripping the MP4/fMP4 boxes of an E-AC-3 track (Tidal DASH segments or Apple's
 *    faststart M4A) and keeping the raw `mdat` payloads (syncframes, JOC data preserved);
 *  - reading the `alac` sample entry config (bit depth / sample rate) and the sample
 *    entry fourcc of an MP4 file;
 *  - sniffing the first bytes of a downloaded file (`fLaC`, ID3/MPEG sync, `ftyp`, E-AC-3).
 */
object NativeAudio {
    /** MP4 sample-entry fourcc + ALAC config (when present) read from a file. */
    data class Mp4Info(
        val codec: String?,
        val bitDepth: Int? = null,
        val sampleRate: Int? = null,
    )

    /** Result of sniffing the first bytes of a file. */
    fun sniff(header: ByteArray): String? {
        if (header.size >= 4) {
            if (header[0] == 'f'.code.toByte() && header[1] == 'L'.code.toByte() &&
                header[2] == 'a'.code.toByte() && header[3] == 'C'.code.toByte()
            ) return "flac"
            if (header[0] == 'f'.code.toByte() && header[1] == 't'.code.toByte() &&
                header[2] == 'y'.code.toByte() && header[3] == 'p'.code.toByte()
            ) return "mp4"
        }
        if (header.size >= 3 && header[0] == 'I'.code.toByte() && header[1] == 'D'.code.toByte() &&
            header[2] == '3'.code.toByte()
        ) return "mp3"
        if (header.size >= 2) {
            if (header[0] == 0x0B.toByte() && header[1] == 0x77.toByte()) return "eac3"
            val a = header[0].toInt() and 0xff
            val b = header[1].toInt() and 0xff
            // MPEG audio frame sync (11 bits) with a non-reserved version/layer.
            if (a == 0xff && (b and 0xe0) == 0xe0 && (b and 0x18) != 0x08 && (b and 0x06) != 0x00) {
                return "mp3"
            }
        }
        return null
    }

    // ---- FLAC ----------------------------------------------------------------

    /**
     * Builds the 42-byte native FLAC header: `fLaC` magic, the last-metadata-block
     * STREAMINFO header (`0x80 0x00 0x00 0x22`) and the 34-byte STREAMINFO payload.
     */
    fun flacHeader(streamInfo: ByteArray): ByteArray {
        require(streamInfo.size >= 34) { "STREAMINFO must be 34 bytes" }
        val out = ByteArray(8 + 34)
        out[0] = 'f'.code.toByte()
        out[1] = 'L'.code.toByte()
        out[2] = 'a'.code.toByte()
        out[3] = 'C'.code.toByte()
        out[4] = 0x80.toByte()
        out[5] = 0x00
        out[6] = 0x00
        out[7] = 34
        System.arraycopy(streamInfo, 0, out, 8, 34)
        return out
    }

    /**
     * Finds the 34-byte STREAMINFO in an fMP4 init segment: the `dfLa` box inside `moov`
     * carries the FLAC metadata blocks (first block type 0, length 34). Falls back to a
     * `fLaC`+STREAMINFO sequence if the muxer embedded the native header directly.
     */
    fun streamInfoFromInit(init: ByteArray): ByteArray? {
        findBox(init, 0, init.size, "dfLa")?.let { (start, end) ->
            // FullBox header (4 bytes version/flags) followed by FLAC metadata blocks.
            var pos = start + 4
            while (pos + 4 <= end) {
                val b = init[pos].toInt() and 0xff
                val type = b and 0x7f
                val len = ((init[pos + 1].toInt() and 0xff) shl 16) or
                    ((init[pos + 2].toInt() and 0xff) shl 8) or
                    (init[pos + 3].toInt() and 0xff)
                if (type == 0 && len >= 34 && pos + 4 + 34 <= end) {
                    return init.copyOfRange(pos + 4, pos + 4 + 34)
                }
                pos += 4 + len
                if (b and 0x80 != 0) break
            }
        }
        val magic = indexOf(init, byteArrayOf('f'.code.toByte(), 'L'.code.toByte(), 'a'.code.toByte(), 'C'.code.toByte()))
        if (magic >= 0 && magic + 8 + 34 <= init.size) {
            val b = init[magic + 4].toInt() and 0xff
            if ((b and 0x7f) == 0 && magic + 8 + 34 <= init.size) {
                return init.copyOfRange(magic + 8, magic + 8 + 34)
            }
        }
        return null
    }

    /** 20-bit sample rate from a native FLAC header (starting at `fLaC`), null when invalid. */
    fun flacSampleRate(header: ByteArray): Int? {
        if (header.size < 26 || sniff(header) != "flac") return null
        val a = header[18].toInt() and 0xff
        val b = header[19].toInt() and 0xff
        val c = header[20].toInt() and 0xff
        val rate = (a shl 12) or (b shl 4) or (c shr 4)
        return rate.takeIf { it in 8000..655350 }
    }

    /** 36-bit total sample count from a 34-byte STREAMINFO payload (0 = unknown). */
    fun flacTotalSamples(streamInfo: ByteArray): Long {
        if (streamInfo.size < 18) return 0L
        val b13 = streamInfo[13].toInt() and 0xff
        var v = (b13 and 0x0f).toLong() shl 32
        for (i in 14..17) v = v or ((streamInfo[i].toLong() and 0xff) shl (8 * (17 - i)))
        return v
    }

    /**
     * Copy of [streamInfo] with the 36-bit total sample count replaced. DASH packagers
     * often leave it 0 in the init segment's `dfLa` box (duration lives in the MPD), and
     * a native FLAC with totalSamples = 0 reports no duration to the client's extractor.
     */
    fun withFlacTotalSamples(streamInfo: ByteArray, totalSamples: Long): ByteArray {
        require(streamInfo.size >= 34) { "STREAMINFO must be 34 bytes" }
        val out = streamInfo.copyOf()
        val n = totalSamples.coerceIn(0L, 0xFFFFFFFFFL)
        out[13] = ((out[13].toInt() and 0xf0) or ((n ushr 32) and 0x0f).toInt()).toByte()
        out[14] = ((n ushr 24) and 0xff).toByte()
        out[15] = ((n ushr 16) and 0xff).toByte()
        out[16] = ((n ushr 8) and 0xff).toByte()
        out[17] = (n and 0xff).toByte()
        return out
    }

    /** Bits per sample from a native FLAC header, or null when the header is not FLAC. */
    fun flacBitDepth(header: ByteArray): Int? {
        if (header.size < 26 || sniff(header) != "flac") return null
        val b12 = header[20].toInt() and 0xff
        val b13 = header[21].toInt() and 0xff
        val depth = (((b12 and 0x01) shl 4) or (b13 shr 4)) + 1
        return depth.takeIf { it in 4..32 }
    }

    // ---- MP4 / fMP4 box walking ---------------------------------------------

    /** A top-level box: payload starts at [payloadStart], ends at [end]. */
    data class Box(val type: String, val payloadStart: Int, val end: Int)

    /** Parses the complete top-level boxes of a buffer; a box extending past [size] ends the list. */
    fun topLevelBoxes(data: ByteArray, size: Int = data.size, from: Int = 0): List<Box> {
        val out = ArrayList<Box>()
        var pos = from
        while (pos + 8 <= size) {
            var boxSize = readU32(data, pos)
            val type = String(data, pos + 4, 4, Charsets.ISO_8859_1)
            var header = 8
            if (boxSize == 1L) {
                if (pos + 16 > size) break
                boxSize = readU64(data, pos + 8)
                header = 16
            } else if (boxSize == 0L) {
                boxSize = (size - pos).toLong()
            }
            if (boxSize < header || pos + boxSize > size) break
            out += Box(type, pos + header, (pos + boxSize).toInt())
            pos += boxSize.toInt()
        }
        return out
    }

    /** Total bytes of `mdat` payloads in a full segment/chunk. */
    fun mdatPayloadSize(segment: ByteArray): Long =
        topLevelBoxes(segment).filter { it.type == "mdat" }.sumOf { (it.end - it.payloadStart).toLong() }

    /** Copies every `mdat` payload of a complete fMP4 segment to [out]; returns bytes written. */
    fun writeMdatPayloads(segment: ByteArray, out: java.io.OutputStream): Long {
        var written = 0L
        for (box in topLevelBoxes(segment)) {
            if (box.type != "mdat") continue
            val len = box.end - box.payloadStart
            out.write(segment, box.payloadStart, len)
            written += len
        }
        return written
    }

    /**
     * Layout of a media segment from its prefix: the total segment size, the ranges of
     * `mdat` payloads inside the segment, and the output bytes those payloads contribute.
     * Null when the prefix does not cover every box header or there is no `mdat`.
     */
    data class SegmentLayout(val totalBytes: Long, val payloads: List<IntRange>, val outputBytes: Long)

    fun layoutFromPrefix(prefix: ByteArray, totalBytes: Long): SegmentLayout? {
        if (totalBytes <= 0) return null
        val payloads = ArrayList<IntRange>()
        var pos = 0
        var headerFoundAny = false
        while (pos + 8 <= prefix.size || (pos + 8 <= totalBytes && pos < prefix.size)) {
            if (pos + 8 > prefix.size) return null
            var boxSize = readU32(prefix, pos)
            val type = String(prefix, pos + 4, 4, Charsets.ISO_8859_1)
            var header = 8
            if (boxSize == 1L) {
                if (pos + 16 > prefix.size) return null
                boxSize = readU64(prefix, pos + 8)
                header = 16
            } else if (boxSize == 0L) {
                boxSize = totalBytes - pos
            }
            if (boxSize < header || pos + boxSize > totalBytes) return null
            if (type == "mdat") {
                headerFoundAny = true
                val start = pos + header
                val end = (pos + boxSize - 1).toInt()
                if (start <= end) payloads += start..end
            }
            val next = pos + boxSize.toInt()
            if (next <= pos) return null
            pos = next
            if (pos >= totalBytes) break
            // The next box header must be inside the prefix; otherwise the probe was too short.
            if (pos + 8 > prefix.size) return null
        }
        if (!headerFoundAny || payloads.isEmpty()) return null
        val outBytes = payloads.sumOf { (it.last - it.first + 1).toLong() }
        return SegmentLayout(totalBytes, payloads, outBytes)
    }

    /** Copies the payload ranges out of a full segment buffer. */
    fun writePayloads(segment: ByteArray, layout: SegmentLayout, out: java.io.OutputStream): Long {
        var written = 0L
        for (range in layout.payloads) {
            if (range.first < 0 || range.last >= segment.size) continue
            val len = range.last - range.first + 1
            out.write(segment, range.first, len)
            written += len
        }
        return written
    }

    /** `mdat` payload ranges inside a complete segment buffer. */
    fun payloadRanges(segment: ByteArray): List<IntRange> =
        topLevelBoxes(segment).filter { it.type == "mdat" && it.end > it.payloadStart }
            .map { it.payloadStart..(it.end - 1) }

    // ---- MP4 inspection / conversion ----------------------------------------

    /**
     * Reads the first audio sample entry from `moov/trak/mdia/minf/stbl/stsd` and, for
     * `alac`, the ALACSpecificConfig (bit depth + sample rate). Null when [file] has no
     * recognizable MP4 sample entry (e.g. a non-MP4 fixture).
     */
    fun inspectMp4(file: File): Mp4Info? {
        val bytes = try {
            val len = file.length()
            if (len <= 0) return null
            // moov sits near the start for faststart files; otherwise it is at the end.
            if (len <= 8L * 1024 * 1024) file.readBytes() else readHead(file, 4 * 1024 * 1024)
        } catch (_: Exception) {
            return null
        }
        val info = inspectMp4(bytes) ?: return null
        return info
    }

    fun inspectMp4(bytes: ByteArray): Mp4Info? {
        val stsd = findBox(bytes, 0, bytes.size, "stsd") ?: return null
        val (start, end) = stsd
        // FullBox: version/flags (4) + entry count (4), then the first sample entry.
        var pos = start + 8
        if (pos + 8 > end) return null
        val entrySize = readU32(bytes, pos).toInt()
        val fourcc = String(bytes, pos + 4, 4, Charsets.ISO_8859_1).lowercase()
        if (fourcc == "alac") {
            // AudioSampleEntry: 8 header + 8 reserved + 2 dataRef + 8 version/revision/vendor
            // + 2 channels + 2 sampleSize + 2 compressionId + 2 packetSize + 4 sampleRate
            // = 36 bytes, then the ALACSpecificConfig box (`alac`, 36 bytes total).
            var child = pos + 36
            val entryEnd = minOf(end, pos + maxOf(entrySize, 36))
            while (child + 8 <= entryEnd) {
                val size = readU32(bytes, child).toInt()
                val type = String(bytes, child + 4, 4, Charsets.ISO_8859_1)
                if (type == "alac" && size >= 36 && child + 36 <= bytes.size) {
                    // size(4) 'alac'(4) version/flags(4) | frameLength(4) compatibleVersion(1)
                    // bitDepth(1) pb(1) mb(1) kb(1) numChannels(1) maxRun(2) maxFrameBytes(4)
                    // avgBitRate(4) sampleRate(4)
                    val depth = bytes[child + 17].toInt() and 0xff
                    val rate = readU32(bytes, child + 32)
                    return Mp4Info(
                        codec = "alac",
                        bitDepth = depth.takeIf { it in 16..32 },
                        sampleRate = rate.takeIf { it >= 8000L && it <= 384000L }?.toInt(),
                    )
                }
                if (size < 8) break
                child += size
            }
            return Mp4Info(codec = "alac")
        }
        return when (fourcc) {
            "ec-3" -> Mp4Info("eac3")
            "ac-3" -> Mp4Info("ac3")
            "mp4a" -> Mp4Info("aac")
            "flac" -> Mp4Info("flac")
            else -> if (fourcc.isEmpty()) null else Mp4Info(fourcc)
        }
    }

    /**
     * Rewrites [file] in place as a raw E-AC-3 elementary stream: every `mdat` payload of
     * the MP4/fMP4 is copied verbatim (syncframes, JOC data preserved) and all container
     * boxes are dropped. Returns the number of payload bytes written; 0 leaves the file
     * untouched (not an MP4 / no `mdat`).
     */
    fun extractMdatToFile(file: File): Long {
        val temp = File(file.path + ".native")
        var total = try {
            FileOutputStream(temp).use { out ->
                var written = 0L
                // Stream top-level boxes: read the 8/16-byte headers and copy mdat payloads in
                // 256 KiB chunks so large Atmos files never sit in the heap.
                RandomAccessFile(file, "r").use { raf ->
                    val len = raf.length()
                    val buf = ByteArray(256 * 1024)
                    var pos = 0L
                    while (pos + 8 <= len) {
                        raf.seek(pos)
                        val head = ByteArray(16)
                        raf.readFully(head, 0, 8)
                        val size32 = ((head[0].toLong() and 0xff) shl 24) or ((head[1].toLong() and 0xff) shl 16) or
                            ((head[2].toLong() and 0xff) shl 8) or (head[3].toLong() and 0xff)
                        val type = String(head, 4, 4, Charsets.ISO_8859_1)
                        var header = 8L
                        var boxSize = size32
                        if (size32 == 1L) {
                            if (pos + 16 > len) break
                            raf.readFully(head, 8, 8)
                            boxSize = 0L
                            for (i in 0 until 8) boxSize = (boxSize shl 8) or (head[8 + i].toLong() and 0xff)
                            header = 16L
                        } else if (size32 == 0L) {
                            boxSize = len - pos
                        }
                        if (boxSize < header || pos + boxSize > len) break
                        if (type == "mdat") {
                            var remaining = boxSize - header
                            raf.seek(pos + header)
                            while (remaining > 0) {
                                val n = raf.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                written += n
                                remaining -= n
                            }
                        }
                        pos += boxSize
                    }
                }
                out.flush()
                written
            }
        } catch (e: Exception) {
            runCatching { temp.delete() }
            throw e
        }
        if (total <= 0L) {
            runCatching { temp.delete() }
            return 0L
        }
        if (file.exists()) file.delete()
        if (!temp.renameTo(file)) {
            temp.copyTo(file, overwrite = true)
            temp.delete()
        }
        return total
    }

    // ---- helpers -------------------------------------------------------------

    private fun readHead(file: File, max: Int): ByteArray {
        val len = minOf(file.length(), max.toLong()).toInt()
        val out = ByteArray(len)
        RandomAccessFile(file, "r").use { it.readFully(out) }
        return out
    }

    private fun readU32(data: ByteArray, at: Int): Long =
        ((data[at].toLong() and 0xff) shl 24) or ((data[at + 1].toLong() and 0xff) shl 16) or
            ((data[at + 2].toLong() and 0xff) shl 8) or (data[at + 3].toLong() and 0xff)

    private fun readU64(data: ByteArray, at: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (data[at + i].toLong() and 0xff)
        return v
    }

    private val AUDIO_ENTRIES = setOf("alac", "mp4a", "ec-3", "ac-3", "enca", "mp4s")

    private fun indexOf(data: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || data.size < needle.size) return -1
        outer@ for (i in 0..data.size - needle.size) {
            for (j in needle.indices) if (data[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    /** Finds a box with [type] anywhere between [from] and [to]; returns payload start/end. */
    fun findBox(data: ByteArray, from: Int, to: Int, type: String): Pair<Int, Int>? {
        var pos = from
        val limit = minOf(to, data.size)
        while (pos + 8 <= limit) {
            var size = readU32(data, pos)
            val boxType = String(data, pos + 4, 4, Charsets.ISO_8859_1)
            var header = 8
            if (size == 1L) {
                if (pos + 16 > limit) return null
                size = readU64(data, pos + 8)
                header = 16
            } else if (size == 0L) {
                size = (limit - pos).toLong()
            }
            if (size < header || pos + size > limit) return null
            val start = pos + header
            val end = (pos + size).toInt()
            if (boxType == type) return start to end
            if (boxType == "stsd") {
                // FullBox (4) + entry count (4), then the sample entry boxes.
                findBox(data, start + 8, end, type)?.let { return it }
            } else if (boxType == "moov" || boxType == "trak" || boxType == "mdia" || boxType == "minf" ||
                boxType == "stbl" || boxType == "udta" || boxType == "edts"
            ) {
                findBox(data, start, end, type)?.let { return it }
            } else if (boxType.equals("fLaC", true) || boxType in AUDIO_ENTRIES) {
                // AudioSampleEntry: 28 bytes (reserved/dataRef/version/channels/sampleSize/rate)
                // precede the child boxes (e.g. `dfLa` inside the `fLaC` entry).
                findBox(data, start + 28, end, type)?.let { return it }
            }
            pos = end
        }
        return null
    }
}
