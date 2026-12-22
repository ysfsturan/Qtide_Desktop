package com.qtide.core.sources.deezer

import com.qtide.core.audio.NativeAudio
import com.qtide.core.audio.testFlacStreamInfo
import com.qtide.core.model.Quality
import com.qtide.core.model.ResolvedStream
import com.qtide.core.model.SecretSource
import com.qtide.core.model.Service
import com.qtide.core.server.AudioCache
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Deezer quality honesty: the media API's granted format and the real downloaded header win. */
class DeezerHonestyTest {

    private val secrets = SecretSource.of(mapOf(SecretSource.DEEZER_ARL to TEST_ARL))

    private fun client(http: FakeDeezerHttp) = DeezerClient(secrets, http)

    private fun grantedJson(url: String, format: String): String =
        """{"data":[{"media":[{"format":"$format","sources":[{"url":"$url","format":"$format"}]}]}]}"""

    private fun mp3FrameHeader(kbps: Int): ByteArray {
        val index = when (kbps) {
            320 -> 14
            128 -> 9
            else -> error("unsupported test bitrate")
        }
        return byteArrayOf(0xFF.toByte(), 0xFB.toByte(), ((index shl 4) or 0x00).toByte(), 0x00)
    }

    @Test
    fun flacRequestGrantedAsMp3UsesTheGrantedFormatEverywhere() {
        val http = FakeDeezerHttp()
        http.enqueueJson(200, userDataJson())
        http.enqueueJson(200, songDataJson())
        http.enqueueJson(200, grantedJson("https://f-cdnt-stream.dzcdn.net/media/a/file.mp3", "MP3_320"))

        val resolved = client(http).resolveStream("3135556", Quality.LOSSLESS) as ResolvedStream.Cached

        assertEquals("mp3", resolved.meta.format)
        assertEquals("mp3", resolved.meta.codec)
        assertEquals("mp3", resolved.meta.container)
        assertEquals("MP3 320", resolved.meta.quality)
        assertEquals(320000, resolved.meta.bitrate)
        assertEquals("audio/mpeg", resolved.meta.contentType)
        // FLAC asked, MP3_320 granted: no extra rung is requested.
        assertEquals(1, http.requests.count { it.url == "https://media.deezer.com/v1/get_url" })
        assertTrue(http.requests.last().body.contains("\"format\":\"FLAC\""))

        // Cache filename/meta follow the granted format, not the requested lossless tier.
        val dir = Files.createTempDirectory("qtide-deezer-honest").toFile()
        try {
            val cache = AudioCache(dir, protectRecentMs = 0)
            val key = resolved.cacheKey
            val meta = cache.store(
                key,
                Service.DEEZER,
                "3135556",
                Quality.LOSSLESS,
                ByteArray(32) { 0x11 },
                resolved.meta.contentType!!,
                resolved.meta.codec,
                resolved.meta.sampleRate,
                resolved.meta.bitDepth,
                resolved.meta.bitrate,
                resolved.meta.quality,
            )
            assertTrue("cache file must use the real .mp3 extension: ${meta.filename}", meta.filename.endsWith(".mp3"))
            assertEquals("audio/mpeg", meta.mime)
            assertEquals("mp3", meta.codec)
            assertEquals("MP3 320", meta.label)
            assertEquals(key, meta.key)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun flacGrantedFileThatIsActuallyMp3ReportsTheRealFormat() {
        val mp3 = mp3FrameHeader(320) + ByteArray(2048) { (it * 7 + 1).toByte() }
        val http = FakeDeezerHttp()
        http.enqueueJson(200, userDataJson())
        http.enqueueJson(200, songDataJson())
        // The licence claims FLAC, the bytes are an MPEG audio file (plain URL, no stripe).
        http.enqueueJson(200, grantedJson("https://cdn.example/plain/file.flac", "FLAC"))
        http.enqueueStream(200, mp3)

        val dir = Files.createTempDirectory("qtide-deezer-mismatch").toFile()
        try {
            val target = File(dir, "3135556.part")
            val c = client(http)
            val meta = c.cachedAudioFile("3135556", Quality.LOSSLESS, target, false)!!

            assertEquals("audio/mpeg", meta.mime)
            assertEquals("mp3", meta.codec)
            assertEquals(44100, meta.sampleRate)
            assertNull(meta.bitDepth)
            assertEquals(320000, meta.bitrate)
            assertEquals("MP3 320", meta.label)
            assertArrayEquals(mp3, target.readBytes())
            assertTrue(c.lastTiming.contains("licence granted FLAC"))
            assertTrue(c.lastTiming.contains("MP3 320"))
            // The same note reaches the app's diagnostic log through the backend hook.
            assertTrue(c.fillNote()!!.contains("licence granted FLAC"))
            assertTrue(c.fillNote()!!.contains("MP3 320"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun describeSniffsNativeHeadersAndReportsRealBytes() {
        val flacHeader = NativeAudio.flacHeader(testFlacStreamInfo(rate = 96000, bitDepth = 24)) + ByteArray(8)
        val flac = DeezerDownloader.describe("MP3_320", flacHeader)
        assertEquals("FLAC", flac.format)
        assertEquals("audio/flac", flac.mime)
        assertEquals("flac", flac.codec)
        assertEquals(96000, flac.sampleRate)
        assertEquals(24, flac.bitDepth)
        assertEquals("CD · FLAC", flac.label)

        // A FLAC claim whose bytes are MP3 frame data is reported as the real MP3 tier.
        val mp3AsFlac = DeezerDownloader.describe("FLAC", mp3FrameHeader(320))
        assertEquals("MP3_320", mp3AsFlac.format)
        assertEquals("audio/mpeg", mp3AsFlac.mime)
        assertEquals("mp3", mp3AsFlac.codec)
        assertEquals(44100, mp3AsFlac.sampleRate)
        assertEquals(320000, mp3AsFlac.bitRate)
        assertEquals("MP3 320", mp3AsFlac.label)

        // ID3-tagged MP3 with a 128 kbps frame after the tag.
        val id3 = "ID3".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(3, 0, 0, 0, 0, 0, 0) + mp3FrameHeader(128)
        val tagged = DeezerDownloader.describe("FLAC", id3)
        assertEquals("MP3_128", tagged.format)
        assertEquals(128000, tagged.bitRate)
        assertEquals("MP3 128", tagged.label)

        // Headerless bytes keep the claimed format (existing CDN behavior).
        val fallback = DeezerDownloader.describe("MP3_320", ByteArray(64) { 0x55 })
        assertEquals("mp3", fallback.codec)
        assertEquals("MP3 320", fallback.label)
        assertEquals(320000, fallback.bitRate)
    }

    @Test
    fun searchKeepsFormatNullAndReadsExplicitTriState() {
        val http = FakeDeezerHttp()
        http.enqueueJson(200, userDataJson())
        http.enqueueJson(
            200,
            """
            {"data":[
              {"id":1,"title":"Song (Explicit)","duration":200,"explicit_lyrics":true,
               "artist":{"name":"A"},"album":{"title":"X"}},
              {"id":2,"title":"Song (Clean)","duration":201,"explicit_lyrics":false,
               "artist":{"name":"A"},"album":{"title":"X"}},
              {"id":3,"title":"Other","duration":100,"explicit_content_lyrics":1,
               "artist":{"name":"B"},"album":{"title":"Y"}},
              {"id":4,"title":"Rated Clean","duration":101,"explicit_content_lyrics":0,
               "artist":{"name":"C"},"album":{"title":"Z"}},
              {"id":5,"title":"Unrated","duration":102,
               "artist":{"name":"D"},"album":{"title":"W"}}
            ]}
            """.trimIndent(),
        )

        val tracks = client(http).search("Song explicit", Quality.LOSSLESS)
        assertEquals(5, tracks.size)
        // Query hints are stripped from the upstream search query.
        assertTrue(http.requests.last().url.contains("q=Song&"))
        assertTrue(tracks.all { it.format == null && it.audioQuality == null })

        val byId = tracks.associateBy { it.id }
        assertEquals(true, byId.getValue("1").explicit)
        assertEquals(false, byId.getValue("2").explicit)
        assertEquals(true, byId.getValue("3").explicit)
        assertEquals(false, byId.getValue("4").explicit)
        assertNull(byId.getValue("5").explicit)

        // Explicit twin is ranked before the clean twin; both stay in the list.
        assertEquals(listOf("1", "2"), tracks.take(2).map { it.id })
    }
}
