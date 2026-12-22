package com.qtide.core.sources.amazon

import com.qtide.core.model.Quality
import com.qtide.core.model.ResolvedStream
import com.qtide.core.model.SecretSource
import com.qtide.core.model.Service
import com.qtide.core.model.ServiceException
import com.qtide.core.server.AudioCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AmazonClientTest {

    private class FakeEngine : AmazonEngine {
        var countriesList: List<AmazonCountry> = emptyList()
        var loginStartResult: AmazonLoginStart? = null
        var loginStartError: AmazonException? = null
        var loginFinishResult: AmazonAccount = AmazonAccount()
        var loginFinishError: AmazonException? = null
        val loginCountries = ArrayList<String>()
        var loginCancels = 0
        var account: AmazonAccount = AmazonAccount(name = "Alice", country = "us", region = "United States", tier = "UNLIMITED", plan = "Amazon Music Unlimited", credentials = "{\"ok\":1}")
        var accountError: AmazonException? = null
        var signOutCount = 0

        val searchCalls = ArrayList<Triple<String, String, Int>>()
        var candidates: List<AmazonCandidate> = emptyList()
        var searchError: AmazonException? = null

        data class PrepareCall(val creds: String, val id: String, val tier: String, val atmos: Boolean, val nativeFile: Boolean)

        val prepareCalls = ArrayList<PrepareCall>()
        var prepared: AmazonStream = AmazonStream()
        var prepareError: AmazonException? = null

        data class DownloadCall(val creds: String, val id: String, val tier: String, val atmos: Boolean, val nativeFile: Boolean, val target: File)

        val downloadCalls = ArrayList<DownloadCall>()
        var downloadResult: AmazonDownloadResult? = null
        var downloadError: AmazonException? = null
        var writeBytes: ByteArray = byteArrayOf(1, 2, 3, 4)

        override fun countries(): List<AmazonCountry> = countriesList
        override fun loginStart(country: String): AmazonLoginStart {
            loginCountries += country
            loginStartError?.let { throw it }
            return loginStartResult ?: AmazonLoginStart("https://www.amazon.com/ap/signin", country, "US")
        }

        override fun loginCancel() {
            loginCancels++
        }

        override fun loginFinish(callbackUrl: String): AmazonAccount {
            loginFinishError?.let { throw it }
            return loginFinishResult
        }

        override fun accountInfo(credentials: String): AmazonAccount {
            accountError?.let { throw it }
            return account
        }

        override fun signOut() {
            signOutCount++
        }

        override fun search(credentials: String, query: String, tier: String, limit: Int): List<AmazonCandidate> {
            searchCalls += Triple(query, tier, limit)
            searchError?.let { throw it }
            return candidates
        }

        override fun prepare(credentials: String, trackId: String, tier: String, atmos: Boolean, nativeFile: Boolean): AmazonStream {
            prepareCalls += PrepareCall(credentials, trackId, tier, atmos, nativeFile)
            prepareError?.let { throw it }
            return prepared
        }

        override fun download(credentials: String, trackId: String, tier: String, atmos: Boolean, nativeFile: Boolean, target: File): AmazonDownloadResult {
            downloadCalls += DownloadCall(credentials, trackId, tier, atmos, nativeFile, target)
            downloadError?.let {
                target.delete()
                throw it
            }
            if (writeBytes.isNotEmpty()) target.writeBytes(writeBytes)
            return downloadResult ?: AmazonDownloadResult(
                output = target.absolutePath,
                bytes = writeBytes.size.toLong(),
                timings = "total=10ms manifest=1ms",
                stream = prepared,
            )
        }
    }

    private val credsJson = "{\"refresh\":\"r\"}"
    private fun secretsWith(value: String?): SecretSource = SecretSource { name ->
        if (name == SecretSource.AMAZON_CREDENTIALS) value else null
    }

    private fun tempDir(prefix: String): File = Files.createTempDirectory(prefix).toFile()

    @Test
    fun verifyReadsStoredCredentialsAndMapsAccount() {
        val engine = FakeEngine()
        val client = AmazonClient(engine, secretsWith(credsJson))
        assertNull(client.verify(secretsWith(null)))
        assertNull(client.verify(secretsWith("   ")))

        val info = client.verify(secretsWith(credsJson))
        assertNotNull(info)
        assertEquals("Alice", info!!.displayName)
        assertEquals("Amazon Music Unlimited", info.plan)
        assertEquals("US", info.country)
        assertEquals(AmazonClient.QUALITY_SUMMARY, info.qualitySummary)

        engine.account = AmazonAccount(name = "Unknown", country = "gb", plan = "", credentials = credsJson)
        val fallback = client.verify(secretsWith(credsJson))!!
        assertNull(fallback.displayName)
        assertEquals(AmazonClient.PLAN, fallback.plan)
        assertEquals("GB", fallback.country)

        engine.accountError = AmazonException("signed_out", "expired")
        assertNull(client.verify(secretsWith(credsJson)))
    }

    @Test
    fun searchMapsCatalogueRowsAndForwardsTier() {
        val engine = FakeEngine()
        engine.candidates = listOf(
            AmazonCandidate(
                id = "B08abc1234",
                title = " Harder Better ",
                artist = "Daft Punk",
                album = "Discovery",
                durationSec = 224.0,
                artworkUrl = "https://m.media-amazon.com/images/I/abc._SL1200_.jpg",
                explicit = true,
                format = "flac",
                audioQuality = "LOSSLESS",
            ),
            AmazonCandidate(
                id = " B000000001 ",
                title = "Lossy",
                artist = "",
                album = "",
                durationSec = null,
                artworkUrl = "http://m.media-amazon.com/x.jpg",
                explicit = false,
                format = null,
                audioQuality = "HIGH",
            ),
            AmazonCandidate(id = "not-an-asin", title = "Ignored"),
        )
        val client = AmazonClient(engine, secretsWith(credsJson))
        val tracks = client.search("  daft punk explicit  ", Quality.HIGH)

        assertEquals(1, engine.searchCalls.size)
        assertEquals("daft punk", engine.searchCalls[0].first)
        assertEquals("high", engine.searchCalls[0].second)
        assertEquals(AmazonClient.SEARCH_LIMIT, engine.searchCalls[0].third)

        assertEquals(2, tracks.size)
        val first = tracks[0]
        assertEquals("B08ABC1234", first.id)
        assertEquals("Harder Better", first.title)
        assertEquals("Daft Punk", first.artist)
        assertEquals("Discovery", first.album)
        assertEquals(224.0, first.durationSec!!, 0.0001)
        assertEquals("https://m.media-amazon.com/images/I/abc._SL1200_.jpg", first.artworkUrl)
        assertEquals("flac", first.format)
        assertEquals("LOSSLESS", first.audioQuality)
        assertEquals(true, first.explicit)

        val second = tracks[1]
        assertEquals("B000000001", second.id)
        assertNull(second.artist)
        assertNull(second.album)
        assertNull(second.durationSec)
        assertEquals("https://m.media-amazon.com/x.jpg", second.artworkUrl)
        assertEquals("aac", second.format)
        assertEquals("HIGH", second.audioQuality)
        assertEquals(false, second.explicit)

        // A blank query never reaches the engine; edition hint words are stripped before it.
        val before = engine.searchCalls.size
        assertTrue(client.search("   ", Quality.LOSSLESS).isEmpty())
        assertEquals(before, engine.searchCalls.size)
        client.search("(explicit) song (clean)", Quality.LOSSLESS)
        assertEquals("song", engine.searchCalls.last().first)

        client.search("a", Quality.LOW)
        assertEquals("low", engine.searchCalls.last().second)
        client.search("a", Quality.LOSSLESS)
        assertEquals("lossless", engine.searchCalls.last().second)
        client.search("a", Quality.HIRES)
        assertEquals("lossless", engine.searchCalls.last().second)
    }

    @Test
    fun searchMapsSignedOutAndUpstreamErrors() {
        for ((code, expected, status) in listOf(
            Triple("signed_out", "signed_out", 404),
            Triple("bad_request", "bad_request", 400),
            Triple("unavailable", "stream_unavailable", 404),
            Triple("device_limit", "device_limit", 502),
            Triple("upstream_error", "upstream_error", 502),
            Triple("something_else", "upstream_error", 502),
        )) {
            val engine = FakeEngine()
            engine.searchError = AmazonException(code, "boom")
            val client = AmazonClient(engine, secretsWith(credsJson))
            try {
                client.search("x", Quality.LOSSLESS)
                fail("expected ServiceException for $code")
            } catch (e: ServiceException) {
                assertEquals(expected, e.code)
                assertEquals(status, e.httpStatus)
            }
        }
        val engine = FakeEngine()
        val client = AmazonClient(engine, secretsWith(null))
        try {
            client.search("x", Quality.LOSSLESS)
            fail("expected signed_out")
        } catch (e: ServiceException) {
            assertEquals("signed_out", e.code)
            assertEquals(404, e.httpStatus)
        }
        assertTrue(engine.searchCalls.isEmpty())
    }

    @Test
    fun resolveStreamPreparesRenditionAndBuildsHonestMeta() {
        val engine = FakeEngine()
        engine.prepared = AmazonStream(
            asin = "B08ABC1234",
            codec = "flac",
            container = "flac",
            mime = "audio/flac",
            extension = ".flac",
            kind = "flac",
            audioMode = "STEREO",
            requestedQuality = "UHD",
            label = "UHD FLAC",
            hasSpatial = true,
            sampleRate = 96000,
            bitDepth = 24,
            bitrate = 2304,
            trackType = "AUDIO",
            mpdId = "rid-1",
        )
        val client = AmazonClient(engine, secretsWith(credsJson))
        val resolved = client.resolveStream("b08abc1234", Quality.LOSSLESS, atmosWanted = true, nativeFile = false)
        assertTrue(resolved is ResolvedStream.Cached)
        resolved as ResolvedStream.Cached
        assertEquals(AudioCache.keyFor(Service.AMAZON, "B08ABC1234", Quality.LOSSLESS) + ":atmos-play", resolved.cacheKey)

        val call = engine.prepareCalls.single()
        assertEquals(credsJson, call.creds)
        assertEquals("B08ABC1234", call.id)
        assertEquals("lossless", call.tier)
        assertTrue(call.atmos)
        assertFalse(call.nativeFile)

        val meta = resolved.meta
        assertEquals("flac", meta.format)
        assertEquals("flac", meta.codec)
        assertEquals("flac", meta.container)
        assertEquals("none", meta.manifest)
        assertEquals("UHD FLAC", meta.quality)
        assertEquals(96000, meta.sampleRate)
        assertEquals(24, meta.bitDepth)
        assertEquals(2304, meta.bitrate)
        assertEquals("audio/flac", meta.contentType)
        assertEquals("STEREO", meta.audioMode)
        assertEquals(listOf("STEREO"), meta.audioModes)
        assertEquals(false, meta.atmos)
        assertEquals("AUDIO", meta.audioQuality)
        assertEquals("flac", meta.fileExtension)

        // Invalid ids never reach the engine and return null instead.
        assertNull(client.resolveStream("not-an-asin", Quality.LOSSLESS))
        assertEquals(1, engine.prepareCalls.size)
    }

    @Test
    fun resolveStreamMapsAtmosNativeAndPlaybackRenditions() {
        val engine = FakeEngine()
        engine.prepared = AmazonStream(
            asin = "B0ATMOS001",
            codec = "eac3-joc",
            container = "eac3",
            mime = "audio/eac3",
            extension = ".eac3",
            kind = "eac3",
            audioMode = "DOLBY_ATMOS",
            requestedQuality = "SPATIAL_ATMOS",
            label = "Dolby Atmos · E-AC-3 JOC",
            sampleRate = 48000,
            bitrate = 768,
        )
        val client = AmazonClient(engine, secretsWith(credsJson))

        val nativeRes = client.resolveStream("B0ATMOS001", Quality.LOSSLESS, atmosWanted = true, nativeFile = true) as ResolvedStream.Cached
        assertEquals(AudioCache.keyFor(Service.AMAZON, "B0ATMOS001", Quality.LOSSLESS) + ":atmos", nativeRes.cacheKey)
        val nativeMeta = nativeRes.meta
        assertEquals("eac3-joc", nativeMeta.format)
        assertEquals("eac3", nativeMeta.codec)
        assertEquals("eac3", nativeMeta.container)
        assertEquals("eac3", nativeMeta.fileExtension)
        assertEquals("DOLBY_ATMOS", nativeMeta.audioMode)
        assertEquals(listOf("DOLBY_ATMOS"), nativeMeta.audioModes)
        assertEquals(true, nativeMeta.atmos)
        assertEquals("DOLBY_ATMOS", nativeMeta.audioQuality)
        assertEquals("Dolby Atmos · E-AC-3 JOC", nativeMeta.quality)
        assertEquals("audio/eac3", nativeMeta.contentType)
        assertEquals(48000, nativeMeta.sampleRate)
        assertEquals(768, nativeMeta.bitrate)
        assertNull(nativeMeta.bitDepth)

        // Playback asks the engine for the playable MP4 wrapper of the same Atmos stream.
        engine.prepared = engine.prepared.copy(container = "mp4", mime = "audio/mp4", extension = ".m4a")
        val playRes = client.resolveStream("B0ATMOS001", Quality.LOSSLESS, atmosWanted = true, nativeFile = false) as ResolvedStream.Cached
        assertEquals(AudioCache.keyFor(Service.AMAZON, "B0ATMOS001", Quality.LOSSLESS) + ":atmos-play", playRes.cacheKey)
        assertEquals("m4a", playRes.meta.fileExtension)
        assertEquals("mp4", playRes.meta.container)
        assertEquals("eac3", playRes.meta.codec)
        assertEquals("audio/mp4", playRes.meta.contentType)
        assertFalse(engine.prepareCalls.last().nativeFile)

        val stereoRes = client.resolveStream("B0ATMOS001", Quality.LOSSLESS) as ResolvedStream.Cached
        assertEquals(AudioCache.keyFor(Service.AMAZON, "B0ATMOS001", Quality.LOSSLESS), stereoRes.cacheKey)
        assertEquals(1, engine.prepareCalls.count { it.tier == "lossless" && it.atmos && it.nativeFile })
    }

    @Test
    fun resolveStreamHandlesAc4AndSpatialMeta() {
        val engine = FakeEngine()
        engine.prepared = AmazonStream(
            asin = "B0AC400001",
            codec = "ac-4",
            container = "ac4",
            mime = "audio/ac4",
            extension = ".ac4",
            kind = "ac4",
            audioMode = "SONY_360RA",
            requestedQuality = "SPATIAL_ATMOS",
            label = "360 Reality Audio",
        )
        val client = AmazonClient(engine, secretsWith(credsJson))
        val meta = (client.resolveStream("B0AC400001", Quality.LOSSLESS, true, true) as ResolvedStream.Cached).meta
        assertEquals("ac4", meta.codec)
        assertEquals("ac4", meta.container)
        assertEquals("ac4", meta.fileExtension)
        assertEquals("SONY_360RA", meta.audioMode)
        assertEquals(true, meta.atmos)
        assertEquals("SONY_360RA", meta.audioQuality)
        assertEquals("audio/ac4", meta.contentType)

        // Unknown codec falls back to the decrypted media kind.
        engine.prepared = AmazonStream(codec = "mha1", container = "mp4", mime = "audio/mp4", extension = ".m4a", kind = "mp4", audioMode = "SONY_360RA")
        val mp4 = (client.resolveStream("B0AC400001", Quality.LOSSLESS, true, false) as ResolvedStream.Cached).meta
        assertEquals("aac", mp4.codec)
        assertEquals("m4a", mp4.fileExtension)

        // No playable rendition → stream_unavailable.
        engine.prepared = AmazonStream()
        try {
            client.resolveStream("B0AC400001", Quality.LOSSLESS)
            fail("expected stream_unavailable")
        } catch (e: ServiceException) {
            assertEquals("stream_unavailable", e.code)
            assertEquals(404, e.httpStatus)
        }

        engine.prepareError = AmazonException("unavailable", "no rendition")
        try {
            client.resolveStream("B0AC400001", Quality.LOSSLESS)
            fail("expected stream_unavailable")
        } catch (e: ServiceException) {
            assertEquals("stream_unavailable", e.code)
        }
    }

    @Test
    fun cachedAudioFileWritesDownloadAndReturnsMetaAndNote() {
        val engine = FakeEngine()
        engine.writeBytes = ByteArray(2048) { 7 }
        engine.downloadResult = AmazonDownloadResult(
            output = "x",
            bytes = 2048,
            timings = "total=420ms manifest=40ms license=80ms download=200ms decrypt=80ms write=20ms other=0ms",
            stream = AmazonStream(
                asin = "B08ABC1234",
                codec = "flac",
                container = "flac",
                mime = "audio/flac",
                extension = ".flac",
                kind = "flac",
                audioMode = "STEREO",
                label = "UHD FLAC",
                sampleRate = 96000,
                bitDepth = 24,
                bitrate = 2304,
            ),
        )
        val client = AmazonClient(engine, secretsWith(credsJson))
        val target = File(tempDir("amazon-fill"), "part.flac")
        val meta = client.cachedAudioFile("b08abc1234", Quality.LOSSLESS, target, atmosWanted = true, nativeFile = false)!!
        val call = engine.downloadCalls.single()
        assertEquals("B08ABC1234", call.id)
        assertEquals("lossless", call.tier)
        assertTrue(call.atmos)
        assertFalse(call.nativeFile)
        assertEquals(target, call.target)
        assertEquals(2048L, target.length())
        assertEquals("audio/flac", meta.mime)
        assertEquals("flac", meta.codec)
        assertEquals(96000, meta.sampleRate)
        assertEquals(24, meta.bitDepth)
        assertEquals(2304, meta.bitrate)
        assertEquals("UHD FLAC", meta.label)
        val note = client.fillNote()
        assertNotNull(note)
        assertTrue(note!!.contains("UHD FLAC"))
        assertTrue(note.contains("total=420ms"))
        target.parentFile?.deleteRecursively()
    }

    @Test
    fun cachedAudioFileMapsErrorsAndCleansUp() {
        val engine = FakeEngine()
        engine.downloadError = AmazonException("signed_out", "expired")
        val client = AmazonClient(engine, secretsWith(credsJson))
        val dir = tempDir("amazon-fail")
        val target = File(dir, "part.flac")
        target.writeBytes(byteArrayOf(1, 2, 3))
        try {
            client.cachedAudioFile("B08ABC1234", Quality.LOSSLESS, target, atmosWanted = false)
            fail("expected signed_out")
        } catch (e: ServiceException) {
            assertEquals("signed_out", e.code)
            assertEquals(404, e.httpStatus)
        }
        assertFalse(target.exists())
        assertNull(client.fillNote())
        dir.deleteRecursively()

        // Engine returns success but writes nothing → upstream_error and cleanup.
        engine.downloadError = null
        engine.writeBytes = ByteArray(0)
        val dir2 = tempDir("amazon-empty")
        val target2 = File(dir2, "part.flac")
        try {
            client.cachedAudioFile("B08ABC1234", Quality.LOSSLESS, target2, atmosWanted = false)
            fail("expected upstream_error")
        } catch (e: ServiceException) {
            assertEquals("upstream_error", e.code)
            assertEquals(502, e.httpStatus)
        }
        assertFalse(target2.exists())
        dir2.deleteRecursively()

        // Invalid track id → bad_request without touching the engine.
        val before = engine.downloadCalls.size
        try {
            client.cachedAudioFile("nope", Quality.LOSSLESS, File(dir, "x.flac"), atmosWanted = false)
            fail("expected bad_request")
        } catch (e: ServiceException) {
            assertEquals("bad_request", e.code)
            assertEquals(400, e.httpStatus)
        }
        assertEquals(before, engine.downloadCalls.size)
    }
}
