package com.qtide.core.sources.apple

import com.qtide.core.model.AudioFormat
import com.qtide.core.model.Quality
import com.qtide.core.model.ResolvedStream
import com.qtide.core.model.SecretSource
import com.qtide.core.model.Service
import com.qtide.core.model.ServiceException
import com.qtide.core.server.AudioCache
import com.qtide.core.server.DownloadJobs
import com.qtide.core.server.LoopbackHttpServer
import com.qtide.core.server.Router
import com.qtide.core.server.TestHttp
import com.qtide.core.server.TokenManager
import com.qtide.core.util.QtideJson
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AppleClientTest {

    private class FakeEngine : AppleEngine {
        var session = AppleSessionInfo(signedIn = true, country = "US", storefront = "143441-1,29")
        var sessionError: AppleException? = null
        var candidates: List<AppleCandidate> = emptyList()
        var searchError: AppleException? = null
        val searchQueries = ArrayList<Pair<String, Int>>()
        var downloadResult: AppleDownloadResult? = null
        var downloadError: AppleException? = null
        var writeBytes: ByteArray = byteArrayOf(1, 2, 3, 4)
        val downloadCalls = ArrayList<Triple<String, Quality, Boolean>>()
        var slots = AppleDeviceSlots()
        var slotsError: AppleException? = null
        var unbindError: AppleException? = null
        val unbindCalls = ArrayList<Int>()
        var signOutCount = 0
        var lastLogin: Triple<String, String, String>? = null
        var loginResult = AppleLoginResult(AppleLoginStatus.OK, country = "US")

        override fun sessionInfo(): AppleSessionInfo {
            sessionError?.let { throw it }
            return session
        }

        override fun login(email: String, password: String, code: String): AppleLoginResult {
            lastLogin = Triple(email, password, code)
            return loginResult
        }

        override fun signOut() {
            signOutCount++
        }

        override fun search(query: String, limit: Int): List<AppleCandidate> {
            searchQueries += query to limit
            searchError?.let { throw it }
            return candidates
        }

        override fun deviceSlots(): AppleDeviceSlots {
            slotsError?.let { throw it }
            return slots
        }

        override fun unbindDeviceSlot(index: Int) {
            unbindCalls += index
            unbindError?.let { throw it }
            slots = slots.copy(slots = slots.slots.filterNot { it.index == index })
        }

        override fun download(trackId: String, quality: Quality, atmos: Boolean, target: File): AppleDownloadResult {
            downloadCalls += Triple(trackId, quality, atmos)
            downloadError?.let {
                runCatching { target.delete() }
                throw it
            }
            target.writeBytes(writeBytes)
            return downloadResult ?: AppleDownloadResult(
                output = target.absolutePath,
                codec = "alac",
                sampleRate = 44100,
                bitDepth = 16,
                durationMs = 200000,
                bytes = writeBytes.size.toLong(),
            )
        }
    }

    private fun tempDir(prefix: String): File = Files.createTempDirectory(prefix).toFile()

    @Test
    fun searchMapsCatalogueRowsAndForwardsQuery() {
        val engine = FakeEngine()
        engine.candidates = listOf(
            AppleCandidate(
                id = "1440857781",
                title = " Harder Better Faster Stronger ",
                artist = "Daft Punk",
                album = "Discovery",
                durationMs = 224693,
                isrc = "GBDUW0000059",
                artworkUrl = "https://is1-ssl.mzstatic.com/image/thumb/x/300x300bb.jpg",
                explicit = true,
                atmos = true,
                audioQuality = "DOLBY_ATMOS",
            ),
            AppleCandidate(
                id = "999",
                title = "Lossless Song",
                artist = "Artist",
                album = "",
                durationMs = 200000,
                artworkUrl = "http://is2-ssl.mzstatic.com/image/thumb/y/300x300bb.jpg",
                audioQuality = "HI_RES_LOSSLESS",
            ),
            AppleCandidate(
                id = "1000",
                title = "Lossy Song",
                artist = "",
                album = "",
                durationMs = 100000,
                artworkUrl = "//is3-ssl.mzstatic.com/z.jpg",
                audioQuality = null,
            ),
            AppleCandidate(id = "not-a-number", title = "Ignored"),
        )
        val client = AppleClient(engine)
        val tracks = client.search("  daft punk  ", Quality.HIRES)
        assertEquals(listOf("daft punk" to AppleClient.SEARCH_LIMIT), engine.searchQueries)
        assertEquals(3, tracks.size)

        val first = tracks[0]
        assertEquals("1440857781", first.id)
        assertEquals("Harder Better Faster Stronger", first.title)
        assertEquals("Daft Punk", first.artist)
        assertEquals("Discovery", first.album)
        assertEquals(224.693, first.durationSec!!, 0.0001)
        assertEquals("GBDUW0000059", first.isrc)
        assertEquals("https://is1-ssl.mzstatic.com/image/thumb/x/300x300bb.jpg", first.artworkUrl)
        assertEquals("eac3-joc", first.format)
        assertEquals("DOLBY_ATMOS", first.audioQuality)
        assertEquals("DOLBY_ATMOS", first.audioMode)
        assertEquals(listOf("DOLBY_ATMOS"), first.audioModes)
        assertEquals(true, first.explicit)
        assertEquals(true, first.atmos)

        val second = tracks[1]
        assertEquals("alac", second.format)
        assertEquals("HI_RES_LOSSLESS", second.audioQuality)
        assertEquals("STEREO", second.audioMode)
        assertEquals(listOf("STEREO"), second.audioModes)
        assertEquals("https://is2-ssl.mzstatic.com/image/thumb/y/300x300bb.jpg", second.artworkUrl)
        assertNull(second.album)
        assertNull(second.explicit)
        assertNull(second.atmos)

        val third = tracks[2]
        assertEquals("aac", third.format)
        assertNull(third.audioQuality)
        assertNull(third.artist)
        assertEquals("https://is3-ssl.mzstatic.com/z.jpg", third.artworkUrl)

        // Blank queries never reach the engine.
        assertTrue(client.search("   ", Quality.HIRES).isEmpty())
        assertEquals(1, engine.searchQueries.size)

        engine.searchError = AppleException("signed_out", "gone")
        assertServiceError("signed_out", 404) { client.search("x", Quality.HIRES) }
        engine.searchError = AppleException("upstream_error", "boom")
        assertServiceError("upstream_error", 502) { client.search("x", Quality.HIRES) }
    }

    @Test
    fun resolveStreamRequiresSessionAndKeysAtmosSeparately() {
        val engine = FakeEngine()
        val client = AppleClient(engine)

        engine.session = AppleSessionInfo(signedIn = false)
        assertServiceError("signed_out", 404) { client.resolveStream("1440857781", Quality.HIRES) }
        engine.sessionError = AppleException("upstream_error", "bridge down")
        assertServiceError("upstream_error", 502) { client.resolveStream("1440857781", Quality.HIRES) }
        engine.sessionError = null

        engine.session = AppleSessionInfo(signedIn = true, country = "TR")
        assertNull("non-numeric ids are unknown", client.resolveStream("not-a-track", Quality.HIRES))

        val stereo = client.resolveStream("1440857781", Quality.HIRES, atmosWanted = false) as ResolvedStream.Cached
        assertEquals(AudioCache.keyFor(Service.APPLE, "1440857781", Quality.HIRES), stereo.cacheKey)
        assertEquals("alac", stereo.meta.codec)
        assertEquals("alac", stereo.meta.format)
        assertEquals("mp4", stereo.meta.container)
        assertEquals("none", stereo.meta.manifest)
        assertEquals("audio/mp4", stereo.meta.contentType)
        assertEquals("STEREO", stereo.meta.audioMode)
        assertEquals(listOf("STEREO"), stereo.meta.audioModes)
        assertEquals(false, stereo.meta.atmos)
        assertEquals("HI_RES_LOSSLESS", stereo.meta.audioQuality)
        assertEquals("Hi-Res ALAC", stereo.meta.quality)

        val atmos = client.resolveStream("1440857781", Quality.HIRES, atmosWanted = true) as ResolvedStream.Cached
        assertEquals(stereo.cacheKey + ":atmos", atmos.cacheKey)
        assertNotEquals(stereo.cacheKey, atmos.cacheKey)
        assertEquals("eac3", atmos.meta.codec)
        assertEquals("eac3-joc", atmos.meta.format)
        assertEquals("DOLBY_ATMOS", atmos.meta.audioMode)
        assertEquals(listOf("DOLBY_ATMOS"), atmos.meta.audioModes)
        assertEquals(true, atmos.meta.atmos)
        assertEquals("DOLBY_ATMOS", atmos.meta.audioQuality)
        assertEquals("Dolby Atmos · E-AC-3 JOC", atmos.meta.quality)

        // Atmos is a Hi-Res tier feature: Lossless/High ignore the hint and share the plain key.
        val losslessAtmos = client.resolveStream("1440857781", Quality.LOSSLESS, atmosWanted = true) as ResolvedStream.Cached
        assertEquals(AudioCache.keyFor(Service.APPLE, "1440857781", Quality.LOSSLESS), losslessAtmos.cacheKey)
        assertEquals("alac", losslessAtmos.meta.codec)
        assertEquals("LOSSLESS", losslessAtmos.meta.audioQuality)
        assertEquals("Lossless ALAC", losslessAtmos.meta.quality)
        assertEquals(false, losslessAtmos.meta.atmos)

        val high = client.resolveStream("1440857781", Quality.HIGH, atmosWanted = true) as ResolvedStream.Cached
        assertEquals(AudioCache.keyFor(Service.APPLE, "1440857781", Quality.HIGH), high.cacheKey)
        assertEquals("aac", high.meta.codec)
        assertEquals("aac", high.meta.format)
        assertNull(high.meta.audioQuality)
        assertEquals("AAC", high.meta.quality)
    }

    @Test
    fun resolveStreamStaysHonestAboutALossyOnlySearchRow() {
        val engine = FakeEngine()
        engine.session = AppleSessionInfo(signedIn = true, country = "TR")
        engine.candidates = listOf(
            AppleCandidate(id = "555", title = "Lossy Only", audioQuality = null),
            AppleCandidate(id = "556", title = "Hi-Res", audioQuality = "HI_RES_LOSSLESS"),
            AppleCandidate(id = "557", title = "Atmos Mix", atmos = true, audioQuality = "DOLBY_ATMOS"),
        )
        val client = AppleClient(engine)
        client.search("x", Quality.HIRES)

        // Lossy-only catalogue row: a Hi-Res/Lossless answer must not claim ALAC.
        val lossy = client.resolveStream("555", Quality.HIRES, atmosWanted = true) as ResolvedStream.Cached
        assertEquals("aac", lossy.meta.codec)
        assertEquals("aac", lossy.meta.format)
        assertEquals("AAC", lossy.meta.quality)
        assertEquals(false, lossy.meta.atmos)
        assertNull(lossy.meta.audioQuality)

        // Hi-Res row with Atmos requested but no Atmos trait: stereo ALAC, never E-AC-3.
        val hires = client.resolveStream("556", Quality.HIRES, atmosWanted = true) as ResolvedStream.Cached
        assertEquals("alac", hires.meta.codec)
        assertEquals(false, hires.meta.atmos)
        assertEquals(AudioCache.keyFor(Service.APPLE, "556", Quality.HIRES), hires.cacheKey)

        // Atmos row: the Atmos rendition is promised and the cache key is the Atmos one.
        val atmos = client.resolveStream("557", Quality.HIRES, atmosWanted = true) as ResolvedStream.Cached
        assertEquals("eac3", atmos.meta.codec)
        assertEquals(true, atmos.meta.atmos)
        assertTrue(atmos.cacheKey.endsWith(":atmos"))
    }

    @Test
    fun cachedAudioFileMapsActualFormatAndPassesEffectiveAtmos() {
        val dir = tempDir("qtide-apple-cache")
        try {
            val engine = FakeEngine()
            val client = AppleClient(engine)

            // Hi-Res Atmos download: Hiro produced E-AC-3 JOC.
            engine.writeBytes = byteArrayOf(7, 7, 7, 7, 7)
            engine.downloadResult = AppleDownloadResult("out", codec = "eac3", sampleRate = 48000, bitDepth = null, durationMs = 224693, bytes = 5)
            val atmosTarget = File(dir, "atmos.part")
            val atmosMeta = client.cachedAudioFile("1440857781", Quality.HIRES, atmosTarget, atmosWanted = true)!!
            assertEquals(Triple("1440857781", Quality.HIRES, true), engine.downloadCalls.last())
            assertTrue(atmosTarget.isFile)
            assertEquals("audio/mp4", atmosMeta.mime)
            assertEquals("eac3", atmosMeta.codec)
            assertEquals(48000, atmosMeta.sampleRate)
            assertNull(atmosMeta.bitDepth)
            assertNull(atmosMeta.bitrate)
            assertEquals("Dolby Atmos · E-AC-3 JOC", atmosMeta.label)

            // Hi-Res stereo falls back to the best ALAC (here 24-bit / 96 kHz).
            engine.downloadResult = AppleDownloadResult("out", codec = "alac", sampleRate = 96000, bitDepth = 24, durationMs = 224693, bytes = 5)
            val alacTarget = File(dir, "alac.part")
            val alacMeta = client.cachedAudioFile("1440857781", Quality.HIRES, alacTarget, atmosWanted = false)!!
            assertEquals(Triple("1440857781", Quality.HIRES, false), engine.downloadCalls.last())
            assertEquals("alac", alacMeta.codec)
            assertEquals(96000, alacMeta.sampleRate)
            assertEquals(24, alacMeta.bitDepth)
            assertEquals("24-bit · 96 kHz · ALAC", alacMeta.label)

            // Lossless ignores the Atmos hint even when the caller sent one.
            engine.downloadResult = AppleDownloadResult("out", codec = "alac", sampleRate = 44100, bitDepth = 16, durationMs = 200000, bytes = 5)
            val losslessMeta = client.cachedAudioFile("1440857781", Quality.LOSSLESS, File(dir, "ll.part"), atmosWanted = true)!!
            assertEquals(Triple("1440857781", Quality.LOSSLESS, false), engine.downloadCalls.last())
            assertEquals("16-bit · 44.1 kHz · ALAC", losslessMeta.label)

            // High tier: AAC from Hiro.
            engine.downloadResult = AppleDownloadResult("out", codec = "aac", sampleRate = 44100, bitDepth = null, durationMs = 200000, bytes = 5)
            val aacMeta = client.cachedAudioFile("1440857781", Quality.HIGH, File(dir, "aac.part"), atmosWanted = false)!!
            assertEquals(Triple("1440857781", Quality.HIGH, false), engine.downloadCalls.last())
            assertEquals("aac", aacMeta.codec)
            assertEquals("AAC", aacMeta.label)
            assertEquals("audio/mp4", aacMeta.mime)

            assertEquals("Appel Music", AppleClient.labelFor(null, null, null))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun fillNoteReportsDownloadPhaseTimingAndClearsOnFailure() {
        val dir = tempDir("qtide-apple-timing")
        try {
            val engine = FakeEngine()
            val client = AppleClient(engine)
            assertNull(client.fillNote())

            engine.downloadResult = AppleDownloadResult(
                output = "out",
                codec = "alac",
                sampleRate = 44100,
                bitDepth = 16,
                durationMs = 200000,
                bytes = 4,
                timings = "total=4200ms setup=100ms control=950ms segments=3000ms(download=2400ms finalize=400ms) verify=30ms describe=20ms other=100ms",
            )
            client.cachedAudioFile("1440857781", Quality.HIRES, File(dir, "a.part"), atmosWanted = false)
            assertEquals(
                "timing total=4200ms setup=100ms control=950ms segments=3000ms(download=2400ms finalize=400ms) verify=30ms describe=20ms other=100ms",
                client.fillNote(),
            )

            // A failed fill must not repeat the previous fill's timing.
            engine.downloadError = AppleException("upstream_error", "boom")
            assertServiceError("upstream_error", 502) {
                client.cachedAudioFile("1440857781", Quality.HIRES, File(dir, "b.part"), atmosWanted = false)
            }
            assertNull(client.fillNote())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun cachedAudioFileValidatesAlacConfigAndKeepsAacAsM4a() {
        val dir = tempDir("qtide-apple-verify")
        try {
            val engine = FakeEngine()
            val client = AppleClient(engine)

            // The MP4 actually carries a 16-bit / 44.1 kHz ALAC config even though Hiro claimed Hi-Res.
            val alacBytes = mp4Bytes("alac", ByteArray(8) { 0x21 }, alacDepth = 16, alacRate = 44100)
            engine.writeBytes = alacBytes
            engine.downloadResult = AppleDownloadResult("out", codec = "alac", sampleRate = 96000, bitDepth = 24, durationMs = 200000, bytes = alacBytes.size.toLong())
            val alacTarget = File(dir, "alac.part")
            val meta = client.cachedAudioFile("1440857781", Quality.HIRES, alacTarget, atmosWanted = false)!!
            // `.alac` is MP4-based and left byte-for-byte intact.
            assertArrayEquals(alacBytes, alacTarget.readBytes())
            assertEquals("alac", meta.codec)
            assertEquals("audio/mp4", meta.mime)
            assertEquals(16, meta.bitDepth)
            assertEquals(44100, meta.sampleRate)
            assertEquals("16-bit · 44.1 kHz · ALAC", meta.label)
            assertEquals("alac", AudioFormat.extensionFor(meta.codec, meta.mime))

            // AAC stays in MP4 and is served/downloaded as `.m4a`.
            val aacBytes = mp4Bytes("mp4a", ByteArray(16) { 0x33 })
            engine.writeBytes = aacBytes
            engine.downloadResult = AppleDownloadResult("out", codec = "aac", sampleRate = 44100, bitDepth = null, durationMs = 200000, bytes = aacBytes.size.toLong())
            val aacTarget = File(dir, "aac.part")
            val aacMeta = client.cachedAudioFile("1440857781", Quality.HIGH, aacTarget, atmosWanted = false)!!
            assertArrayEquals(aacBytes, aacTarget.readBytes())
            assertEquals("aac", aacMeta.codec)
            assertEquals("audio/mp4", aacMeta.mime)
            assertEquals("AAC", aacMeta.label)
            assertEquals("m4a", AudioFormat.extensionFor(aacMeta.codec, aacMeta.mime))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun cachedAudioFileMapsErrorsAndCleansTarget() {
        val dir = tempDir("qtide-apple-errors")
        try {
            val engine = FakeEngine()
            val client = AppleClient(engine)

            engine.downloadError = AppleException("signed_out", "session expired")
            val signedOutTarget = File(dir, "a.part").apply { writeText("stale") }
            assertServiceError("signed_out", 404) {
                client.cachedAudioFile("1440857781", Quality.HIRES, signedOutTarget)
            }
            assertTrue("failed fill must not leave the target behind", !signedOutTarget.exists())

            engine.downloadError = AppleException("upstream_error", "HTTP 500")
            val failedTarget = File(dir, "b.part")
            assertServiceError("upstream_error", 502) {
                client.cachedAudioFile("1440857781", Quality.HIRES, failedTarget)
            }
            assertTrue(!failedTarget.exists())

            // Apple's device slot limit (3058) keeps an actionable code instead of a generic 502.
            engine.downloadError = AppleException("device_limit", "subPlaybackDispatch rejected (failureType=3058)")
            val limitedTarget = File(dir, "limit.part")
            assertServiceError("device_limit", 502) {
                client.cachedAudioFile("1440857781", Quality.HIRES, limitedTarget)
            }
            assertTrue(!limitedTarget.exists())

            engine.downloadError = AppleException("bad_request", "invalid track id")
            assertServiceError("bad_request", 400) {
                client.cachedAudioFile("bad", Quality.HIRES, File(dir, "c.part"))
            }

            // Empty output from the engine is an upstream failure too.
            engine.downloadError = null
            engine.writeBytes = ByteArray(0)
            val emptyTarget = File(dir, "d.part")
            assertServiceError("upstream_error", 502) {
                client.cachedAudioFile("1440857781", Quality.HIRES, emptyTarget)
            }
            assertTrue(!emptyTarget.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun audioCacheStoresAppleCodecsWithRealNativeExtensions() {
        val dir = tempDir("qtide-apple-audiocache")
        try {
            val cache = AudioCache(dir, protectRecentMs = 0)
            val bytes = byteArrayOf(1, 2, 3, 4)
            for ((codec, quality, ext, mime) in listOf(
                listOf("alac", Quality.HIRES, ".alac", "audio/mp4"),
                listOf("eac3", Quality.HIRES, ".eac3", "audio/eac3"),
                listOf("aac", Quality.HIGH, ".m4a", "audio/mp4"),
            )) {
                val key = AudioCache.keyFor(Service.APPLE, "1440857781", quality as Quality) + "-$codec"
                val meta = cache.store(key, Service.APPLE, "1440857781", quality, bytes, mime as String, codec as String, 44100, null, null, null)
                assertTrue("$codec must map to $ext, got ${meta.filename}", meta.filename.endsWith(ext as String))
                assertEquals(mime, meta.mime)
                assertNotNull(cache.get(key))
            }
            assertEquals("audio/mp4", AudioCache.mimeFor("alac"))
            assertEquals("audio/eac3", AudioCache.mimeFor("eac3"))
            assertEquals("audio/eac3", AudioCache.mimeFor("eac3-joc"))
            assertEquals("audio/mp4", AudioCache.mimeFor("aac"))
            assertEquals("audio/mpeg", AudioCache.mimeFor("mp3"))
            assertEquals("application/octet-stream", AudioCache.mimeFor("bogus"))
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun box(type: String, payload: ByteArray): ByteArray {
        val size = 8 + payload.size
        val out = ByteArray(size)
        out[0] = (size ushr 24).toByte()
        out[1] = (size ushr 16).toByte()
        out[2] = (size ushr 8).toByte()
        out[3] = size.toByte()
        type.toByteArray(Charsets.ISO_8859_1).copyInto(out, 4)
        payload.copyInto(out, 8)
        return out
    }

    /** Minimal faststart MP4: ftyp + moov/stbl/stsd(sample entry) + mdat. */
    private fun mp4Bytes(
        fourcc: String,
        mdat: ByteArray,
        alacDepth: Int? = null,
        alacRate: Int? = null,
    ): ByteArray {
        val config = if (alacDepth != null && alacRate != null) {
            val cfg = ByteArray(36)
            cfg[3] = 36
            "alac".toByteArray(Charsets.ISO_8859_1).copyInto(cfg, 4)
            cfg[17] = alacDepth.toByte()
            cfg[32] = (alacRate ushr 24).toByte()
            cfg[33] = (alacRate ushr 16).toByte()
            cfg[34] = (alacRate ushr 8).toByte()
            cfg[35] = alacRate.toByte()
            cfg
        } else {
            ByteArray(0)
        }
        val entry = box(fourcc, ByteArray(28) + config)
        val stsdPayload = ByteArray(8) + entry
        stsdPayload[7] = 1
        val moov = box("moov", box("stbl", box("stsd", stsdPayload)))
        val ftyp = box("ftyp", "M4A ".toByteArray(Charsets.ISO_8859_1) + ByteArray(4))
        return ftyp + moov + box("mdat", mdat)
    }

    @Test
    fun resolveStreamSeparatesPlaybackMp4FromNativeDownloads() {
        val client = AppleClient(FakeEngine())
        val nativeAtmos = client.resolveStream("1440857781", Quality.HIRES, atmosWanted = true, nativeFile = true) as ResolvedStream.Cached
        assertEquals("eac3", nativeAtmos.meta.container)
        assertEquals("audio/eac3", nativeAtmos.meta.contentType)
        assertEquals("eac3", nativeAtmos.meta.fileExtension)
        assertTrue(nativeAtmos.cacheKey.endsWith(":atmos"))

        val playAtmos = client.resolveStream("1440857781", Quality.HIRES, atmosWanted = true, nativeFile = false) as ResolvedStream.Cached
        assertNotEquals(nativeAtmos.cacheKey, playAtmos.cacheKey)
        assertTrue(playAtmos.cacheKey.endsWith(":atmos-play"))
        assertEquals("eac3", playAtmos.meta.codec)
        assertEquals("eac3-joc", playAtmos.meta.format)
        assertEquals("mp4", playAtmos.meta.container)
        assertEquals("audio/mp4", playAtmos.meta.contentType)
        assertEquals("m4a", playAtmos.meta.fileExtension)
        assertEquals(true, playAtmos.meta.atmos)

        val nativeAlac = client.resolveStream("1440857781", Quality.HIRES, atmosWanted = false, nativeFile = true) as ResolvedStream.Cached
        assertEquals("alac", nativeAlac.meta.fileExtension)
        assertEquals("mp4", nativeAlac.meta.container)
        val playAlac = client.resolveStream("1440857781", Quality.HIRES, atmosWanted = false, nativeFile = false) as ResolvedStream.Cached
        assertEquals("alac", playAlac.meta.codec)
        assertEquals("mp4", playAlac.meta.container)
        assertEquals("audio/mp4", playAlac.meta.contentType)
        assertEquals("m4a", playAlac.meta.fileExtension)
        assertEquals(nativeAlac.cacheKey + ":play", playAlac.cacheKey)
    }

    @Test
    fun cachedAudioFileKeepsMp4ForPlaybackAndExtractsOnlyNativeDownloads() {
        val dir = tempDir("qtide-apple-playback")
        try {
            val engine = FakeEngine()
            val client = AppleClient(engine)
            val payload = byteArrayOf(0x0B, 0x77, 0x11, 0x22, 0x33, 0x44)
            val mp4 = mp4Bytes("ec-3", payload)
            engine.writeBytes = mp4
            engine.downloadResult = AppleDownloadResult("out", codec = "eac3", sampleRate = 48000, bitDepth = null, durationMs = 200000, bytes = mp4.size.toLong())

            val playTarget = File(dir, "play.part")
            val playMeta = client.cachedAudioFile("1440857781", Quality.HIRES, playTarget, atmosWanted = true, nativeFile = false)!!
            assertArrayEquals(mp4, playTarget.readBytes())
            assertEquals("audio/mp4", playMeta.mime)
            assertEquals("eac3", playMeta.codec)
            assertEquals("Dolby Atmos · E-AC-3 JOC", playMeta.label)

            val nativeTarget = File(dir, "native.part")
            val nativeMeta = client.cachedAudioFile("1440857781", Quality.HIRES, nativeTarget, atmosWanted = true, nativeFile = true)!!
            assertArrayEquals(payload, nativeTarget.readBytes())
            assertEquals("audio/eac3", nativeMeta.mime)
            assertEquals("eac3", nativeMeta.codec)
            assertEquals("Dolby Atmos · E-AC-3 JOC", nativeMeta.label)
            assertNull(nativeMeta.sampleRate)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun serverRoundTripServesPlaybackMp4AndNativeDownloadsByIntent() {
        val dir = tempDir("qtide-apple-server")
        val cache = AudioCache(File(dir, "cache"), maxBytes = 64L * 1024 * 1024, maxFiles = 10, protectRecentMs = 0)
        val tokens = TokenManager()
        val jobs = DownloadJobs()
        val engine = FakeEngine()
        val eac3Payload = byteArrayOf(0x0B, 0x77, 0x11, 0x22, 0x33, 0x44)
        val eac3Mp4 = mp4Bytes("ec-3", eac3Payload)
        engine.writeBytes = eac3Mp4
        engine.downloadResult = AppleDownloadResult("out", codec = "eac3", sampleRate = 48000, bitDepth = null, durationMs = 224693, bytes = eac3Mp4.size.toLong())
        val apple = AppleClient(engine)
        val backends = Service.entries.associateWith { if (it == Service.APPLE) apple else null }
        lateinit var routerRef: Router
        val server = LoopbackHttpServer(port = 0, handler = { req -> routerRef.handle(req) })
        server.start()
        val port = server.actualPort
        val key = "0123456789abcdef0123456789abcdef"
        routerRef = Router(
            pathKey = key,
            port = port,
            backends = { backends[it] },
            tokens = tokens,
            cache = cache,
            jobs = jobs,
            version = "0.1.0",
        )
        val downloadHeaders = mapOf("X-LW-Intent" to "download", "User-Agent" to "LastWave-Downloader/1.0")
        val streamHeaders = mapOf("X-LW-Intent" to "stream", "User-Agent" to "LastWave-Player/1.0")
        try {
            // ---- playback: no download intent -> MP4/fMP4 `.m4a` the players can seek ----
            val stream = TestHttp.request(port, "GET", "/$key/apple/stream/1440857781?quality=hires&atmos=auto")
            assertEquals(200, stream.status)
            val sj = QtideJson.parseToJsonElement(stream.text()).jsonObject
            val audioPath = sj["url"]!!.jsonPrimitive.content.substringAfter("127.0.0.1:$port")
            assertTrue(audioPath.startsWith("/$key/audio/"))
            assertEquals("DOLBY_ATMOS", sj["audioMode"]!!.jsonPrimitive.content)
            assertEquals("true", sj["atmos"]!!.jsonPrimitive.content)
            assertEquals("eac3", sj["codec"]!!.jsonPrimitive.content)
            assertEquals("mp4", sj["container"]!!.jsonPrimitive.content)
            assertEquals("audio/mp4", sj["mimeType"]!!.jsonPrimitive.content)
            assertEquals("eac3-joc", sj["format"]!!.jsonPrimitive.content)
            assertEquals("DOLBY_ATMOS", sj["audioQuality"]!!.jsonPrimitive.content)
            assertTrue("Playback Atmos URL must stay the playable .m4a suffix: $audioPath", audioPath.endsWith(".m4a"))

            val audio = TestHttp.request(port, "GET", audioPath)
            assertEquals(200, audio.status)
            assertEquals("audio/mp4", audio.header("content-type"))
            assertEquals("attachment; filename=\"qtide-1440857781.m4a\"", audio.header("content-disposition"))
            // The MP4/fMP4 envelope is kept for playback: Media3 can index and seek it.
            assertArrayEquals(eac3Mp4, audio.body)
            assertEquals(listOf(Triple("1440857781", Quality.HIRES, true)), engine.downloadCalls)
            val playKey = AudioCache.keyFor(Service.APPLE, "1440857781", Quality.HIRES) + ":atmos-play"
            val cached = cache.get(playKey)
            assertNotNull("playback fill must be stored under the :atmos-play cache key", cached)
            assertEquals("eac3", cached!!.codec)
            assertEquals("audio/mp4", cached.mime)
            assertEquals("Dolby Atmos · E-AC-3 JOC", cached.label)
            assertEquals(eac3Mp4.size.toLong(), cached.sizeBytes)

            // Second playback request (explicit stream intent) is served from the same cache.
            val again = TestHttp.request(port, "GET", audioPath, streamHeaders)
            assertEquals(200, again.status)
            assertArrayEquals(eac3Mp4, again.body)
            assertEquals(1, engine.downloadCalls.size)

            // ---- explicit download intent -> native raw `.eac3` ----
            val nativeStream = TestHttp.request(port, "GET", "/$key/apple/stream/1440857781?quality=hires&atmos=auto", downloadHeaders)
            assertEquals(200, nativeStream.status)
            val nj = QtideJson.parseToJsonElement(nativeStream.text()).jsonObject
            val nativePath = nj["url"]!!.jsonPrimitive.content.substringAfter("127.0.0.1:$port")
            assertEquals("eac3", nj["container"]!!.jsonPrimitive.content)
            assertEquals("audio/eac3", nj["mimeType"]!!.jsonPrimitive.content)
            assertTrue("Native download URL should carry the .eac3 suffix: $nativePath", nativePath.endsWith(".eac3"))

            val nativeAudio = TestHttp.request(port, "GET", nativePath)
            assertEquals(200, nativeAudio.status)
            // The MP4/fMP4 envelope is stripped: raw E-AC-3 syncframes (JOC preserved) are served.
            assertEquals("audio/eac3", nativeAudio.header("content-type"))
            assertEquals("attachment; filename=\"qtide-1440857781.eac3\"", nativeAudio.header("content-disposition"))
            assertArrayEquals(eac3Payload, nativeAudio.body)
            assertEquals(2, engine.downloadCalls.size)
            val nativeCached = cache.get(AudioClientKey.atmos("1440857781"))
            assertNotNull("native fill must be stored under the :atmos cache key", nativeCached)
            assertEquals("eac3", nativeCached!!.codec)
            assertEquals("audio/eac3", nativeCached.mime)
            assertEquals("Dolby Atmos · E-AC-3 JOC", nativeCached.label)
            assertEquals(eac3Payload.size.toLong(), nativeCached.sizeBytes)

            val nativeAgain = TestHttp.request(port, "GET", nativePath)
            assertEquals(200, nativeAgain.status)
            assertArrayEquals(eac3Payload, nativeAgain.body)
            assertEquals(2, engine.downloadCalls.size)

            // ---- stereo ALAC: playback `.m4a`, download `.alac` (same MP4 bytes) ----
            val alacBytes = mp4Bytes("alac", ByteArray(8) { 0x5A }, alacDepth = 24, alacRate = 96000)
            engine.writeBytes = alacBytes
            engine.downloadResult = AppleDownloadResult("out", codec = "alac", sampleRate = 96000, bitDepth = 24, durationMs = 224693, bytes = alacBytes.size.toLong())
            val stereo = TestHttp.request(port, "GET", "/$key/apple/stream/1440857781?quality=hires")
            assertEquals(200, stereo.status)
            val stereoJson = QtideJson.parseToJsonElement(stereo.text()).jsonObject
            assertEquals("alac", stereoJson["codec"]!!.jsonPrimitive.content)
            assertEquals("mp4", stereoJson["container"]!!.jsonPrimitive.content)
            assertEquals("false", stereoJson["atmos"]!!.jsonPrimitive.content)
            val stereoPath = stereoJson["url"]!!.jsonPrimitive.content.substringAfter("127.0.0.1:$port")
            assertTrue("Playback ALAC URLs should stay .m4a: $stereoPath", stereoPath.endsWith(".m4a"))
            val stereoAudio = TestHttp.request(port, "GET", stereoPath)
            assertEquals(200, stereoAudio.status)
            assertEquals("audio/mp4", stereoAudio.header("content-type"))
            assertEquals("attachment; filename=\"qtide-1440857781.m4a\"", stereoAudio.header("content-disposition"))
            assertArrayEquals(alacBytes, stereoAudio.body)
            val stereoPlayCached = cache.get(AudioCache.keyFor(Service.APPLE, "1440857781", Quality.HIRES) + ":play")
            assertEquals("alac", stereoPlayCached!!.codec)
            assertEquals("audio/mp4", stereoPlayCached.mime)
            assertEquals(24, stereoPlayCached.bitDepth)
            assertEquals(96000, stereoPlayCached.sampleRate)

            val alacStream = TestHttp.request(port, "GET", "/$key/apple/stream/1440857781?quality=hires", downloadHeaders)
            val alacJson = QtideJson.parseToJsonElement(alacStream.text()).jsonObject
            val alacPath = alacJson["url"]!!.jsonPrimitive.content.substringAfter("127.0.0.1:$port")
            assertTrue("Native ALAC URLs should carry the .alac suffix: $alacPath", alacPath.endsWith(".alac"))
            val alacAudio = TestHttp.request(port, "GET", alacPath)
            assertEquals(200, alacAudio.status)
            assertEquals("audio/mp4", alacAudio.header("content-type"))
            assertEquals("attachment; filename=\"qtide-1440857781.alac\"", alacAudio.header("content-disposition"))
            assertArrayEquals(alacBytes, alacAudio.body)
            val stereoCached = cache.get(AudioClientKey.stereo("1440857781"))
            assertEquals("alac", stereoCached!!.codec)
            assertEquals("alac", stereoCached.filename.substringAfterLast('.'))
            assertEquals(24, stereoCached.bitDepth)
            assertEquals(96000, stereoCached.sampleRate)
            assertEquals("24-bit · 96 kHz · ALAC", stereoCached.label)

            assertEquals(404, TestHttp.request(port, "GET", "/$key/apple/stream/not-a-track?quality=hires").status)

            engine.session = AppleSessionInfo(signedIn = false)
            val signedOut = TestHttp.request(port, "GET", "/$key/apple/stream/1440857781?quality=hires")
            assertEquals(404, signedOut.status)
            assertTrue(signedOut.text().contains("signed_out"))
        } finally {
            server.stop()
            jobs.shutdownNow()
            dir.deleteRecursively()
        }
    }

    @Test
    fun verifyReportsSessionAndMapsFailuresToSignedOut() {
        val engine = FakeEngine()
        val client = AppleClient(engine)

        val info = client.verify(NoSecrets)
        assertNotNull(info)
        assertEquals("Appel Music", info!!.plan)
        assertEquals("US", info.country)
        assertEquals("Hi-Res · Lossless · Dolby Atmos", info.qualitySummary)
        assertNull(info.displayName)

        engine.session = AppleSessionInfo(signedIn = false)
        assertNull(client.verify(NoSecrets))

        engine.session = AppleSessionInfo(signedIn = true, country = " tr ")
        assertEquals("TR", client.verify(NoSecrets)!!.country)

        engine.sessionError = AppleException("upstream_error", "bridge down")
        assertNull(client.verify(NoSecrets))
    }

    private val NoSecrets: SecretSource = SecretSource.EMPTY

    private object AudioClientKey {
        fun atmos(trackId: String) = AppleClient.cacheKey(trackId, Quality.HIRES, atmosWanted = true)
        fun stereo(trackId: String) = AppleClient.cacheKey(trackId, Quality.HIRES, atmosWanted = false)
    }

    private fun assertServiceError(code: String, status: Int, block: () -> Unit) {
        try {
            block()
            fail("expected ServiceException($code, $status)")
        } catch (e: ServiceException) {
            assertEquals(code, e.code)
            assertEquals(status, e.httpStatus)
        }
    }
}
