package com.qtide.core.sources.tidal

import com.qtide.core.audio.NativeAudio
import com.qtide.core.audio.testFlacInit
import com.qtide.core.audio.testFlacStreamInfo
import com.qtide.core.audio.testMp4Box
import com.qtide.core.model.Quality
import com.qtide.core.model.SecretSource
import com.qtide.core.net.HttpClient
import com.qtide.core.net.HttpResult
import com.qtide.core.net.StreamCall
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/** Tidal DASH → native single-file conversion (FLAC / E-AC-3) through [TidalClient.cachedAudioFile]. */
class TidalNativeFileTest {

    private val secrets = SecretSource.of(mapOf(SecretSource.TIDAL_REFRESH_TOKEN to "rt-secret"))

    /** API queue (JSON) plus a URL → bytes table for segment probes/streams. */
    private class MediaTidalHttp : HttpClient {
        private val api = FakeTidalHttp()
        private val media = ConcurrentHashMap<String, ByteArray>()
        val probes: MutableList<Pair<String, String>> = Collections.synchronizedList(ArrayList())
        val streams: MutableList<String> = Collections.synchronizedList(ArrayList())
        val requests get() = api.requests

        fun enqueueJson(status: Int, body: String) = api.enqueueJson(status, body)

        fun media(url: String, bytes: ByteArray) {
            media[url] = bytes
        }

        override fun get(url: String, headers: Map<String, String>, maxBytes: Long): HttpResult {
            val bytes = media[url] ?: return api.get(url, headers, maxBytes)
            val range = headers.entries.firstOrNull { it.key.equals("Range", true) }?.value
                ?: return HttpResult(200, mapOf("content-length" to bytes.size.toString()), bytes)
            probes += url to range
            val match = Regex("bytes=(\\d+)-(\\d*)").find(range)
                ?: return HttpResult(416, emptyMap(), ByteArray(0))
            val start = match.groupValues[1].toInt()
            val requestedEnd = match.groupValues[2].toIntOrNull() ?: (bytes.size - 1)
            val end = minOf(requestedEnd, bytes.size - 1)
            if (start > end) return HttpResult(416, emptyMap(), ByteArray(0))
            val chunk = bytes.copyOfRange(start, end + 1)
            return HttpResult(
                206,
                mapOf(
                    "content-range" to "bytes $start-$end/${bytes.size}",
                    "content-length" to chunk.size.toString(),
                    "content-type" to "audio/mp4",
                ),
                chunk,
            )
        }

        override fun post(url: String, headers: Map<String, String>, body: ByteArray, maxBytes: Long): HttpResult =
            api.post(url, headers, body, maxBytes)

        override fun openStream(url: String, method: String, headers: Map<String, String>): StreamCall {
            val bytes = media[url] ?: error("unexpected stream: $url")
            streams += url
            return object : StreamCall {
                override val status: Int = 200
                override val headers: Map<String, String> = mapOf("content-length" to bytes.size.toString())
                override val body: InputStream = ByteArrayInputStream(bytes)
                override fun cancel() {}
                override fun close() {
                    body.close()
                }
            }
        }
    }

    private fun session(http: MediaTidalHttp) {
        http.enqueueJson(200, tokenJson("cd-access"))
        http.enqueueJson(200, tokenJson("hires-access"))
        http.enqueueJson(200, sessionsJson())
    }

    private val flacXml = """<MPD><Period><AdaptationSet contentType="audio"><Representation id="FLAC_HIRES,96000,24" codecs="flac" audioSamplingRate="96000" bandwidth="4608000">""" +
        """<BaseURL>https://cdn.example/hires/</BaseURL><SegmentTemplate timescale="96000" initialization="init.mp4" media="seg-${'$'}Number$.m4s">""" +
        """<SegmentTimeline><S d="96000" r="1"/></SegmentTimeline></SegmentTemplate></Representation></AdaptationSet></Period></MPD>"""

    private val atmosXml = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011"><Period><AdaptationSet contentType="audio" mimeType="audio/mp4">""" +
        """<Representation id="atmos" codecs="ec-3" audioSamplingRate="48000" bandwidth="768000">""" +
        """<SegmentTemplate timescale="48000" initialization="https://audio.example/atmos/init.mp4" media="https://audio.example/atmos/${'$'}Number$.mp4" startNumber="1">""" +
        """<SegmentTimeline><S d="48000" r="1"/></SegmentTimeline></SegmentTemplate></Representation></AdaptationSet></Period></MPD>"""

    @Test
    fun dashFlacInitAndSegmentsBecomeNativeFlacFile() {
        val http = MediaTidalHttp()
        session(http)
        http.enqueueJson(200, trackPlanJson("HIRES_LOSSLESS", "LOSSLESS", "STEREO"))
        http.enqueueJson(200, playbackDashJson(flacXml))

        val streamInfo = testFlacStreamInfo(rate = 96000, bitDepth = 24)
        val payload1 = ByteArray(40) { (0x10 + it).toByte() }
        val payload2 = ByteArray(24) { (0x30 + it).toByte() }
        http.media("https://cdn.example/hires/init.mp4", testFlacInit(streamInfo))
        http.media("https://cdn.example/hires/seg-1.m4s", testMp4Box("moof", ByteArray(8)) + testMp4Box("mdat", payload1))
        http.media("https://cdn.example/hires/seg-2.m4s", testMp4Box("moof", ByteArray(8)) + testMp4Box("mdat", payload2))

        val dir = Files.createTempDirectory("qtide-tidal-flac").toFile()
        try {
            val target = File(dir, "track.part")
            val meta = TidalClient(secrets, http).cachedAudioFile("123", Quality.HIRES, target, false)!!

            assertEquals("audio/flac", meta.mime)
            assertEquals("flac", meta.codec)
            assertEquals(96000, meta.sampleRate)
            assertEquals(24, meta.bitDepth)
            assertEquals("96 kHz · FLAC", meta.label)

            val out = target.readBytes()
            val expectedInfo = NativeAudio.withFlacTotalSamples(streamInfo, 96_000L * 2)
            assertArrayEquals(NativeAudio.flacHeader(expectedInfo) + payload1 + payload2, out)
            assertEquals("flac", NativeAudio.sniff(out))
            assertEquals(96000, NativeAudio.flacSampleRate(out))
            assertEquals(24, NativeAudio.flacBitDepth(out))
            assertEquals(192_000L, NativeAudio.flacTotalSamples(out.copyOfRange(8, 42)))
            assertEquals(42 + payload1.size + payload2.size, out.size)

            // The growing-file marker is removed once the fill completes.
            assertFalse(File(target.path + ".ready").exists())
            // Streaming-friendly probes: each media segment was Range-probed for its layout.
            assertEquals(2, http.probes.size)
            assertTrue(http.probes.all { it.second == "bytes=0-65535" })
            assertEquals(
                setOf(
                    "https://cdn.example/hires/init.mp4",
                    "https://cdn.example/hires/seg-1.m4s",
                    "https://cdn.example/hires/seg-2.m4s",
                ),
                http.streams.toSet(),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun dashEac3SegmentsBecomeNativeAtmosFileWithoutContainerBoxes() {
        val http = MediaTidalHttp()
        session(http)
        http.enqueueJson(200, """{"id":123,"audioModes":["DOLBY_ATMOS"],"audioQuality":"LOW"}""")
        http.enqueueJson(200, openApiManifestJson(atmosXml))

        // E-AC-3 syncword + JOC payload bytes; kept verbatim when the fMP4 wrapper is stripped.
        val joc1 = byteArrayOf(0x0B, 0x77, 0x11, 0x22, 0x33, 0x44, 0x55)
        val joc2 = byteArrayOf(0x0B, 0x77, 0x66, 0x77, 0x88.toByte(), 0x99.toByte())
        http.media("https://audio.example/atmos/init.mp4", testMp4Box("ftyp", "iso6".toByteArray()) + testMp4Box("moov", ByteArray(16)))
        http.media("https://audio.example/atmos/1.mp4", testMp4Box("moof", ByteArray(8)) + testMp4Box("mdat", joc1))
        http.media("https://audio.example/atmos/2.mp4", testMp4Box("moof", ByteArray(8)) + testMp4Box("mdat", joc2))

        val dir = Files.createTempDirectory("qtide-tidal-eac3").toFile()
        try {
            val target = File(dir, "atmos.part")
            val meta = TidalClient(secrets, http).cachedAudioFile("123", Quality.HIRES, target, true)!!

            assertEquals("audio/eac3", meta.mime)
            assertEquals("eac3", meta.codec)
            assertTrue(meta.label.orEmpty().contains("Dolby Atmos"))
            assertTrue(meta.label.orEmpty().contains("E-AC-3 JOC"))

            val out = target.readBytes()
            assertArrayEquals(joc1 + joc2, out)
            assertEquals("eac3", NativeAudio.sniff(out))
            assertEquals(0x0B, out[0].toInt() and 0xff)
            assertEquals(0x77, out[1].toInt() and 0xff)
            val text = String(out, Charsets.ISO_8859_1)
            assertFalse("moof boxes must be stripped", text.contains("moof"))
            assertFalse("mdat boxes must be stripped", text.contains("mdat"))

            // Raw E-AC-3 needs no init segment; only the two media segments are streamed.
            assertFalse(http.streams.contains("https://audio.example/atmos/init.mp4"))
            assertEquals(2, http.streams.size)
            assertFalse(File(target.path + ".ready").exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
