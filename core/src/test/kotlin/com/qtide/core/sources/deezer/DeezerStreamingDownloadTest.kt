package com.qtide.core.sources.deezer

import com.qtide.core.audio.Blowfish
import com.qtide.core.model.Quality
import com.qtide.core.model.SecretSource
import com.qtide.core.net.OkHttpHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Plan 08 Faz 9: the streaming Deezer cache fill (`cachedAudioFile` → `cachedAudio`'s
 * low-memory sibling). Chunks arrive on boundaries unrelated to the 6144-byte Blowfish
 * stripes, are decrypted stripe-by-stripe and land in a `.part` file, never one big array.
 */
class DeezerStreamingDownloadTest {

    private fun tempDir(): File = Files.createTempDirectory("qtide-stream-test").toFile()

    private fun word(data: ByteArray, at: Int): Int =
        ((data[at].toInt() and 0xff) shl 24) or ((data[at + 1].toInt() and 0xff) shl 16) or
            ((data[at + 2].toInt() and 0xff) shl 8) or (data[at + 3].toInt() and 0xff)

    private fun put(data: ByteArray, at: Int, value: Int) {
        data[at] = (value ushr 24).toByte()
        data[at + 1] = (value ushr 16).toByte()
        data[at + 2] = (value ushr 8).toByte()
        data[at + 3] = value.toByte()
    }

    private fun encryptStripe(plain: ByteArray, key: ByteArray): ByteArray {
        val out = plain.copyOf()
        val schedule = Blowfish.Schedule(key)
        var off = 0
        while (off + 2048 <= out.size) {
            var l = 0x00010203
            var r = 0x04050607
            var block = off
            while (block < off + 2048) {
                val enc = schedule.encrypt(word(out, block) xor l, word(out, block + 4) xor r)
                put(out, block, enc[0])
                put(out, block + 4, enc[1])
                l = enc[0]
                r = enc[1]
                block += 8
            }
            off += 6144
        }
        return out
    }

    private fun rangeServer(full: ByteArray, ranges: MutableList<String>): MockWebServer {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range") ?: ""
                ranges += range
                val spec = range.removePrefix("bytes=")
                val start = spec.substringBefore('-').toInt()
                val end = minOf(spec.substringAfter('-').toInt(), full.size - 1)
                val slice = full.copyOfRange(start, end + 1)
                val resp = MockResponse().setResponseCode(206).setBody(okio.Buffer().write(slice))
                resp.setHeader("Content-Range", "bytes $start-$end/${full.size}")
                return resp
            }
        }
        server.start()
        return server
    }

    @Test
    fun streamingDownloadDecryptsStripesAcrossUnrelatedChunkBoundaries() {
        val plain = ByteArray(6144 * 5 + 2000) { ((it * 31 + 7) and 0xff).toByte() }
        val key = DeezerDownloader.blowfishKey("3135556")
        val raw = encryptStripe(plain, key)
        assertFalse(plain.contentEquals(raw))
        val ranges = ArrayList<String>()
        val server = rangeServer(raw, ranges)
        val target = File(tempDir(), "song.flac")
        try {
            val result = DeezerDownloader.downloadToFile(
                OkHttpHttpClient(),
                server.url("/media/abc/file.flac").toString(),
                target,
                decryptKey = key,
                chunkBytes = 5000,
            )
            assertNotNull(result)
            assertEquals(plain.size.toLong(), result!!.size)
            assertArrayEquals(plain.copyOf(64), result.header)
            assertArrayEquals(plain, target.readBytes())
            assertEquals("bytes=0-4999", ranges.first())
            assertEquals("bytes=5000-9999", ranges[1])
            // 5 full stripes + the 2000-byte tail, fetched as 7 unrelated 5000-byte chunks.
            assertEquals(7, ranges.size)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun streamingDownloadAnnouncesTotalAsSoonAsFirstStripeLands() {
        val plain = ByteArray(6144 * 3) { ((it * 17 + 11) and 0xff).toByte() }
        val key = DeezerDownloader.blowfishKey("777")
        val raw = encryptStripe(plain, key)
        val server = rangeServer(raw, ArrayList())
        val target = File(tempDir(), "ready.flac")
        var readyAt = -1L
        var readyCalls = 0
        var bytesAtCallback = -1L
        try {
            val result = DeezerDownloader.downloadToFile(
                OkHttpHttpClient(),
                server.url("/media/abc/file.flac").toString(),
                target,
                decryptKey = key,
                chunkBytes = plain.size,
                onReady = { total ->
                    readyCalls++
                    readyAt = total
                    bytesAtCallback = if (target.isFile) target.length() else -1L
                },
            )
            assertNotNull(result)
            assertEquals(1, readyCalls)
            assertEquals(plain.size.toLong(), readyAt)
            // Only the first decrypted stripe was on disk when the total was published.
            assertEquals(6144L, bytesAtCallback)
            assertArrayEquals(plain, target.readBytes())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun streamingDownloadWithoutKeyCopiesTheFileVerbatim() {
        val full = ByteArray(3000) { (it * 13 + 1).toByte() }
        val ranges = ArrayList<String>()
        val server = rangeServer(full, ranges)
        val target = File(tempDir(), "song.mp3")
        try {
            val result = DeezerDownloader.downloadToFile(
                OkHttpHttpClient(),
                server.url("/plain/file.mp3").toString(),
                target,
                decryptKey = null,
                chunkBytes = 1000,
            )
            assertNotNull(result)
            assertEquals(3000L, result!!.size)
            assertArrayEquals(full, target.readBytes())
            assertEquals(3, ranges.size)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun streamingDownloadAcceptsAServerThatIgnoresRange() {
        val plain = ByteArray(5000) { (it % 251).toByte() }
        val key = DeezerDownloader.blowfishKey("42")
        val raw = encryptStripe(plain, key)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody(okio.Buffer().write(raw))
        }
        server.start()
        val target = File(tempDir(), "song.flac")
        try {
            val result = DeezerDownloader.downloadToFile(
                OkHttpHttpClient(),
                server.url("/media/file.flac").toString(),
                target,
                decryptKey = key,
                chunkBytes = 16,
            )
            assertNotNull(result)
            assertEquals(5000L, result!!.size)
            assertArrayEquals(plain, target.readBytes())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun shortChunkFailsAndLeavesNoPartFileBehind() {
        val full = ByteArray(64) { it.toByte() }
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range").orEmpty()
                val spec = range.removePrefix("bytes=")
                val start = spec.substringBefore('-').toInt()
                val end = minOf(spec.substringAfter('-').toInt(), full.size - 1)
                if (start > 0) {
                    val resp = MockResponse().setResponseCode(206).setBody(okio.Buffer().write(full.copyOfRange(start, start + 4)))
                    resp.setHeader("Content-Range", "bytes $start-$end/${full.size}")
                    return resp
                }
                val resp = MockResponse().setResponseCode(206).setBody(okio.Buffer().write(full.copyOfRange(start, end + 1)))
                resp.setHeader("Content-Range", "bytes $start-$end/${full.size}")
                return resp
            }
        }
        server.start()
        val target = File(tempDir(), "broken.mp3")
        try {
            val result = DeezerDownloader.downloadToFile(
                OkHttpHttpClient(),
                server.url("/plain/file.mp3").toString(),
                target,
                decryptKey = null,
                chunkBytes = 16,
            )
            assertNull(result)
            assertFalse("failed download must delete its .part file", target.exists())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun deezerClientStreamsFlacIntoTheTargetFileWithMetadata() {
        val plain = ByteArray(6144 + 512) { ((it * 5 + 3) and 0xff).toByte() }
        "fLaC".toByteArray(Charsets.US_ASCII).copyInto(plain, 0)
        val rate = 96000
        plain[18] = (rate shr 12).toByte()
        plain[19] = ((rate shr 4) and 0xff).toByte()
        // STREAMINFO sample rate low nibble + channels-1(1) + 16-bit depth (15 = 0b01111).
        plain[20] = (((rate and 0x0f) shl 4) or 0x02).toByte()
        plain[21] = 0xF0.toByte()
        val raw = encryptStripe(plain, DeezerDownloader.blowfishKey("3135556"))
        val http = FakeDeezerHttp()
        http.enqueueJson(200, userDataJson())
        http.enqueueJson(200, songDataJson())
        http.enqueueJson(200, licenceUrlJson("https://f-cdnt-stream.dzcdn.net/media/abc/file.flac"))
        http.enqueueStream(
            206,
            raw,
            mapOf("Content-Range" to "bytes 0-${raw.size - 1}/${raw.size}", "Content-Type" to "audio/flac"),
        )
        val secrets = SecretSource.of(mapOf(SecretSource.DEEZER_ARL to TEST_ARL))
        val client = DeezerClient(secrets, http)
        val target = File(tempDir(), "x.part")
        val meta = client.cachedAudioFile("3135556", Quality.LOSSLESS, target)
        assertNotNull(meta)
        assertEquals("audio/flac", meta!!.mime)
        assertEquals("flac", meta.codec)
        assertEquals(96000, meta.sampleRate)
        assertEquals(16, meta.bitDepth)
        assertNull(meta.bitrate)
        assertEquals("CD · FLAC", meta.label)
        assertTrue(target.isFile)
        assertArrayEquals(plain, target.readBytes())
        assertTrue(client.lastTiming.contains("FLAC"))
    }
}
