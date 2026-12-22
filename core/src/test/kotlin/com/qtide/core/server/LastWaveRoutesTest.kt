package com.qtide.core.server

import com.qtide.core.model.Quality
import com.qtide.core.model.ResolvedStream
import com.qtide.core.model.Service
import com.qtide.core.model.ServiceBackend
import com.qtide.core.model.StreamMeta
import com.qtide.core.model.TrackCandidate
import com.qtide.core.util.QtideJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

/** Phase 4: `/lw/{slug}/` routes, LastWave quality/atmos mapping and auth isolation. */
class LastWaveRoutesTest {

    private val pathKey = "0123456789abcdef0123456789abcdef"

    private class RecordingBackend(
        override val service: Service,
        val searches: MutableList<Pair<String, Quality>> = ArrayList(),
        val resolves: MutableList<Triple<String, Quality, Boolean>> = ArrayList(),
    ) : ServiceBackend {
        override fun search(query: String, quality: Quality): List<TrackCandidate> {
            searches += query to quality
            return listOf(
                TrackCandidate(
                    id = "t1",
                    title = "Track One",
                    artist = "Artist",
                    album = "Album",
                    durationSec = 200.0,
                    format = "flac",
                    audioQuality = "LOSSLESS",
                ),
            )
        }

        override fun resolveStream(trackId: String, quality: Quality): ResolvedStream? =
            resolveStream(trackId, quality, false)

        override fun resolveStream(trackId: String, quality: Quality, atmosWanted: Boolean): ResolvedStream? {
            resolves += Triple(trackId, quality, atmosWanted)
            val codec = if (atmosWanted) "ec-3" else "flac"
            return ResolvedStream.Proxy(
                upstreamUrl = "https://up.invalid/audio",
                headers = emptyMap(),
                meta = StreamMeta(
                    format = codec,
                    codec = codec,
                    container = if (atmosWanted) "mp4" else "flac",
                    quality = if (atmosWanted) "DOLBY_ATMOS" else "FLAC",
                    sampleRate = 48000,
                    bitDepth = if (atmosWanted) null else 16,
                    atmos = if (atmosWanted) true else null,
                    audioMode = if (atmosWanted) "DOLBY_ATMOS" else "STEREO",
                    audioQuality = if (atmosWanted) "DOLBY_ATMOS" else "LOSSLESS",
                    contentType = "audio/flac",
                ),
            )
        }
    }

    private class Fixture(
        backends: Map<Service, ServiceBackend>,
        authEnabled: Boolean = false,
        authReject: Boolean = false,
    ) {
        val dir = Files.createTempDirectory("qtide-lw-test").toFile()
        val jobs = DownloadJobs()
        val rejected = AtomicBoolean(false)
        private val router = Router(
            pathKey = "0123456789abcdef0123456789abcdef",
            port = 8765,
            backends = { backends[it] },
            tokens = TokenManager(),
            cache = AudioCache(dir),
            jobs = jobs,
            bitchordAuthEnabled = authEnabled,
            bitChordAuthVerifier = if (authReject) {
                {
                    rejected.set(true)
                    HttpResponse.error(401, "auth_required")
                }
            } else {
                null
            },
        )

        fun get(path: String, query: Map<String, String> = emptyMap()): HttpResponse =
            router.handle(HttpRequest.of("GET", path, query))

        fun close() = jobs.shutdownNow()
    }

    private fun body(r: HttpResponse): JsonObject =
        QtideJson.parseToJsonElement(String((r.body as HttpResponse.Body.Bytes).bytes, Charsets.UTF_8)).jsonObject

    @Test
    fun lastWaveRoutesServeManifestSearchAndStream() {
        val tidal = RecordingBackend(Service.TIDAL)
        val f = Fixture(mapOf(Service.TIDAL to tidal), authEnabled = true)
        try {
            val manifest = f.get("/$pathKey/lw/tidal/manifest.json")
            assertEquals(200, manifest.status)
            val m = body(manifest)
            assertEquals("qtide-tidal", m["id"]!!.jsonPrimitive.content)
            assertEquals(listOf("search", "stream"), m["resources"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertNull(m["allowDownloads"])
            assertNull(m["checkValidLossless"])
            assertNull(m["bitchordAuth"])
            assertNull(m["settings"])
            assertEquals("no-store", manifest.headers["Cache-Control"])

            val search = f.get(
                "/$pathKey/lw/tidal/search",
                mapOf("q" to "daft punk", "quality" to "hi_res", "atmos" to "auto"),
            )
            assertEquals(200, search.status)
            assertEquals(1, body(search)["tracks"]!!.jsonArray.size)
            assertEquals("t1", body(search)["tracks"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content)
            assertEquals("daft punk" to Quality.HIRES, tidal.searches.single())
            // The BitChord auth gate never runs on /lw/ routes.
            assertFalse(f.rejected.get())

            val stream = f.get(
                "/$pathKey/lw/tidal/stream/t1",
                mapOf("quality" to "lossless", "atmos" to "none"),
            )
            assertEquals(200, stream.status)
            val s = body(stream)
            assertTrue(s["url"]!!.jsonPrimitive.content.startsWith("http://127.0.0.1:8765/$pathKey/audio/"))
            assertEquals("flac", s["format"]!!.jsonPrimitive.content)
            assertEquals("flac", s["codec"]!!.jsonPrimitive.content)
            assertEquals("LOSSLESS", s["audioQuality"]!!.jsonPrimitive.content)
            assertEquals(Triple("t1", Quality.LOSSLESS, false), tidal.resolves.single())
        } finally {
            f.close()
        }
    }

    @Test
    fun lastWaveQualityAndAtmosMapping() {
        val backend = RecordingBackend(Service.TIDAL)
        val f = Fixture(mapOf(Service.TIDAL to backend))
        try {
            // quality=atmos&atmos=auto -> Hi-Res + Atmos wanted.
            val atmos = f.get(
                "/$pathKey/lw/tidal/stream/t1",
                mapOf("quality" to "atmos", "atmos" to "auto"),
            )
            assertEquals(200, atmos.status)
            val atmosJson = body(atmos)
            assertTrue(atmosJson["atmos"]!!.jsonPrimitive.boolean)
            assertEquals("DOLBY_ATMOS", atmosJson["audioMode"]!!.jsonPrimitive.content)
            assertEquals(Triple("t1", Quality.HIRES, true), backend.resolves.last())

            // quality=hi_res&atmos=none -> Hi-Res stereo, never Atmos.
            assertEquals(
                200,
                f.get("/$pathKey/lw/tidal/stream/t1", mapOf("quality" to "HI_RES", "atmos" to "none")).status,
            )
            assertEquals(Triple("t1", Quality.HIRES, false), backend.resolves.last())

            // quality=atmos without atmos param still asks for Atmos.
            assertEquals(200, f.get("/$pathKey/lw/tidal/stream/t1", mapOf("quality" to "atmos")).status)
            assertEquals(Triple("t1", Quality.HIRES, true), backend.resolves.last())

            // Explicit atmos=none wins even with quality=atmos: stereo request stays stereo.
            val stereo = f.get(
                "/$pathKey/lw/tidal/stream/t1",
                mapOf("quality" to "atmos", "atmos" to "none"),
            )
            assertEquals(200, stereo.status)
            assertNull(body(stereo)["atmos"])
            assertEquals(Triple("t1", Quality.HIRES, false), backend.resolves.last())

            // high / low tiers pass through and never claim Atmos.
            f.get("/$pathKey/lw/tidal/stream/t1", mapOf("quality" to "high", "atmos" to "none"))
            assertEquals(Triple("t1", Quality.HIGH, false), backend.resolves.last())
            f.get("/$pathKey/lw/tidal/stream/t1", mapOf("quality" to "low", "atmos" to "none"))
            assertEquals(Triple("t1", Quality.LOW, false), backend.resolves.last())

            // Search honours LastWave tiers too.
            f.get("/$pathKey/lw/tidal/search", mapOf("q" to "x", "quality" to "lossless", "atmos" to "auto"))
            assertEquals("x" to Quality.LOSSLESS, backend.searches.last())
            f.get("/$pathKey/lw/tidal/search", mapOf("q" to "x", "quality" to "atmos", "atmos" to "auto"))
            assertEquals("x" to Quality.HIRES, backend.searches.last())
        } finally {
            f.close()
        }
    }

    @Test
    fun bitChordAuthGateStillAppliesOnlyToBitChordRoutes() {
        val backend = RecordingBackend(Service.TIDAL)
        val f = Fixture(mapOf(Service.TIDAL to backend), authEnabled = true, authReject = true)
        try {
            // /bc/ search is rejected by the verifier.
            val bc = f.get("/$pathKey/bc/tidal/search", mapOf("q" to "x"))
            assertEquals(401, bc.status)
            assertTrue(f.rejected.get())

            // /lw/ search and stream stay open, and manifest never advertises BitChord auth.
            f.rejected.set(false)
            val lwSearch = f.get("/$pathKey/lw/tidal/search", mapOf("q" to "x", "quality" to "lossless"))
            assertEquals(200, lwSearch.status)
            assertFalse(f.rejected.get())
            val lwStream = f.get("/$pathKey/lw/tidal/stream/t1", mapOf("quality" to "lossless", "atmos" to "none"))
            assertEquals(200, lwStream.status)
            assertFalse(f.rejected.get())
            val lwManifest = body(f.get("/$pathKey/lw/tidal/manifest.json"))
            assertNull(lwManifest["bitchordAuth"])

            // Mochy routes are unaffected as well.
            val mochy = f.get("/$pathKey/tidal/manifest.json")
            assertEquals(200, mochy.status)
            assertNull(body(mochy)["bitchordAuth"])
        } finally {
            f.close()
        }
    }
}
