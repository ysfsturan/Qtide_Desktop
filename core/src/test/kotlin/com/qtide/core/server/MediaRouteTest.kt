package com.qtide.core.server

import com.qtide.core.dummy.DummyAssets
import com.qtide.core.dummy.DummyBackend
import com.qtide.core.model.CachedAudioMeta
import com.qtide.core.model.Quality
import com.qtide.core.model.ResolvedStream
import com.qtide.core.model.Service
import com.qtide.core.model.ServiceBackend
import com.qtide.core.model.StreamMeta
import com.qtide.core.model.TrackCandidate
import com.qtide.core.util.QtideJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong

class MediaRouteTest {

    private val pathKey = "0123456789abcdef0123456789abcdef"
    private val tone: ByteArray = DummyAssets.TONE_BYTES
    private val now = AtomicLong(1_700_000_000_000L)

    private inner class Harness(
        backends: Map<Service, ServiceBackend>,
        jobAwaitMs: Long = 5000,
        fillLogger: ((String) -> Unit)? = null,
    ) {
        val dir: File = Files.createTempDirectory("qtide-media-test").toFile()
        val cache = AudioCache(dir, maxBytes = 50L * 1024 * 1024, maxFiles = 10, protectRecentMs = 0, clock = { now.get() })
        val tokens = TokenManager(clock = { now.get() })
        val jobs = DownloadJobs()
        private val server: LoopbackHttpServer
        val port: Int
        lateinit var router: Router
            private set

        init {
            server = LoopbackHttpServer(port = 0, handler = { req -> router.handle(req) })
            server.start()
            port = server.actualPort
            router = Router(
                pathKey = pathKey,
                port = port,
                backends = { backends[it] },
                tokens = tokens,
                cache = cache,
                jobs = jobs,
                jobAwaitMs = jobAwaitMs,
                version = "0.1.0",
                fillLogger = fillLogger,
            )
        }

        fun get(target: String, headers: Map<String, String> = emptyMap()) = TestHttp.request(port, "GET", target, headers)
        fun head(target: String, headers: Map<String, String> = emptyMap()) = TestHttp.request(port, "HEAD", target, headers)

        fun close() {
            server.stop()
            jobs.shutdownNow()
        }
    }

    private fun dummyHarness() = Harness(Service.entries.associateWith { DummyBackend(it) })

    private fun json(r: RawResponse): JsonObject = QtideJson.parseToJsonElement(r.text()).jsonObject

    private fun tokenFromUrl(url: String): String = Regex("/audio/([A-Za-z0-9_-]{22,43})").find(url)!!.groupValues[1]

    @Test
    fun manifestsAndSearch() {
        val h = dummyHarness()
        try {
            val mochy = h.get("/$pathKey/deezer/manifest.json")
            assertEquals(200, mochy.status)
            assertTrue(mochy.header("content-type")!!.startsWith("application/json"))
            assertEquals("no-store", mochy.header("cache-control"))
            val mj = json(mochy)
            assertEquals("qtide-deezer", mj["id"]!!.jsonPrimitive.content)
            assertEquals("Qtide Deeza", mj["name"]!!.jsonPrimitive.content)
            assertNull(mj["allowDownloads"])
            assertNull(mj["bitchordAuth"])

            val bc = json(h.get("/$pathKey/bc/deezer/manifest.json"))
            assertEquals(1, bc["allowDownloads"]!!.jsonPrimitive.int)
            assertEquals(0, bc["checkValidLossless"]!!.jsonPrimitive.int)
            assertFalse(bc["bitchordAuth"]!!.jsonPrimitive.boolean)
            assertEquals("Qtide Deeza", bc["name"]!!.jsonPrimitive.content)

            val search = h.get("/$pathKey/deezer/search?q=Daft+Punk%20Harder&quality=lossless&atmos=auto")
            assertEquals(200, search.status)
            val tracks = json(search)["tracks"]!!.jsonArray
            // Mochy sends "<artist> <title>": every split is echoed, then the 3 fixed demo rows.
            assertEquals(5, tracks.size)
            val echo1 = tracks[0].jsonObject
            assertEquals("Daft", echo1["artist"]!!.jsonPrimitive.content)
            assertEquals("Punk Harder", echo1["title"]!!.jsonPrimitive.content)
            val echo2 = tracks[1].jsonObject
            assertEquals("Daft Punk", echo2["artist"]!!.jsonPrimitive.content)
            assertEquals("Harder", echo2["title"]!!.jsonPrimitive.content)
            assertTrue(echo2["id"]!!.jsonPrimitive.content.startsWith("echo-"))
            assertTrue(echo2["id"]!!.jsonPrimitive.content.length <= 64)
            assertEquals(12.0, echo2["duration"]!!.jsonPrimitive.content.toDouble(), 0.001)
            assertEquals("mp3", echo2["format"]!!.jsonPrimitive.content)
            assertEquals("HIGH", echo2["audioQuality"]!!.jsonPrimitive.content)
            val first = tracks[2].jsonObject
            assertEquals("dummy-1", first["id"]!!.jsonPrimitive.content)
            assertEquals("Qtide Test Tone", first["title"]!!.jsonPrimitive.content)
            assertEquals("Qtide", first["artist"]!!.jsonPrimitive.content)
            assertEquals(12.0, first["duration"]!!.jsonPrimitive.content.toDouble(), 0.001)
            assertEquals("mp3", first["format"]!!.jsonPrimitive.content)
            assertEquals("HIGH", first["audioQuality"]!!.jsonPrimitive.content)

            val bcSearch = h.get("/$pathKey/bc/deezer/search?q=test&quality=HIGH&atmos=auto")
            assertEquals(200, bcSearch.status)
            // Single token: one echo candidate plus the 3 fixed rows.
            assertEquals(4, json(bcSearch)["tracks"]!!.jsonArray.size)

            val empty = h.get("/$pathKey/deezer/search?q=")
            assertEquals(200, empty.status)
            assertEquals(0, json(empty)["tracks"]!!.jsonArray.size)

            val tooLong = h.get("/$pathKey/deezer/search?q=" + "a".repeat(257))
            assertEquals(400, tooLong.status)
            assertTrue(tooLong.text().contains("bad_request"))

            assertEquals(404, h.get("/$pathKey/spotify/search?q=x").status)
            assertEquals(404, h.get("/$pathKey/deezer/unknown").status)
            assertEquals(404, h.get("/deezer/manifest.json").status)
        } finally {
            h.close()
        }
    }

    @Test
    fun cachedMediaFullFlow() {
        val h = dummyHarness()
        try {
            val stream = h.get("/$pathKey/deezer/stream/dummy-1?quality=lossless")
            assertEquals(200, stream.status)
            val sj = json(stream)
            val url = sj["url"]!!.jsonPrimitive.content
            assertTrue(url.matches(Regex("http://127\\.0\\.0\\.1:${h.port}/$pathKey/audio/[A-Za-z0-9_-]{22,43}\\.mp3")))
            assertEquals("mp3", sj["format"]!!.jsonPrimitive.content)
            assertEquals("mp3", sj["codec"]!!.jsonPrimitive.content)
            assertEquals("mp3", sj["container"]!!.jsonPrimitive.content)
            assertEquals("none", sj["manifest"]!!.jsonPrimitive.content)
            assertFalse(sj["encrypted"]!!.jsonPrimitive.boolean)
            val token = tokenFromUrl(url)
            assertEquals(32, token.length)

            // Unknown / malformed ids.
            assertEquals(404, h.get("/$pathKey/deezer/stream/does-not-exist?quality=lossless").status)
            assertEquals(400, h.get("/$pathKey/deezer/stream/a%2Fb").status)
            assertEquals(400, h.get("/$pathKey/deezer/stream/" + "x".repeat(65)).status)

            // First audio request triggers the background job and waits for it.
            val full = h.get("/$pathKey/audio/$token")
            assertEquals(200, full.status)
            assertEquals("audio/mpeg", full.header("content-type"))
            assertEquals("attachment; filename=\"qtide-dummy-1.mp3\"", full.header("content-disposition"))
            assertEquals(tone.size.toString(), full.header("content-length"))
            assertEquals("bytes", full.header("accept-ranges"))
            assertEquals("close", full.header("connection"))
            assertArrayEquals(tone, full.body)

            val key = com.qtide.core.server.AudioCache.keyFor(Service.DEEZER, "dummy-1", Quality.LOSSLESS)
            val meta = h.cache.get(key)
            assertNotNull(meta)
            assertEquals("mp3", meta!!.codec)
            assertTrue(meta.mime == "audio/mpeg")
            assertFalse(File(h.dir, "${key}.part").exists())

            // Range 0-99
            val range = h.get("/$pathKey/audio/$token", mapOf("Range" to "bytes=0-99"))
            assertEquals(206, range.status)
            assertEquals("bytes 0-99/${tone.size}", range.header("content-range"))
            assertEquals("100", range.header("content-length"))
            assertEquals("bytes", range.header("accept-ranges"))
            assertArrayEquals(tone.copyOfRange(0, 100), range.body)

            // Suffix range
            val suffix = h.get("/$pathKey/audio/$token", mapOf("Range" to "bytes=-100"))
            assertEquals(206, suffix.status)
            assertEquals("bytes ${tone.size - 100}-${tone.size - 1}/${tone.size}", suffix.header("content-range"))
            assertArrayEquals(tone.copyOfRange(tone.size - 100, tone.size), suffix.body)

            // Unsatisfiable
            val bad = h.get("/$pathKey/audio/$token", mapOf("Range" to "bytes=999999999-"))
            assertEquals(416, bad.status)
            assertEquals("bytes */${tone.size}", bad.header("content-range"))
            assertTrue(bad.text().contains("range_not_satisfiable"))

            // HEAD
            val head = h.head("/$pathKey/audio/$token")
            assertEquals(200, head.status)
            assertEquals(tone.size.toString(), head.header("content-length"))
            assertEquals("bytes", head.header("accept-ranges"))
            assertEquals("audio/mpeg", head.header("content-type"))
            assertEquals(0, head.body.size)

            val headRange = h.head("/$pathKey/audio/$token", mapOf("Range" to "bytes=0-1023"))
            assertEquals(206, headRange.status)
            assertEquals("1024", headRange.header("content-length"))
            assertEquals(0, headRange.body.size)

            // Unknown / bad tokens
            val unknown = h.get("/$pathKey/audio/" + "A".repeat(32))
            assertEquals(404, unknown.status)
            assertTrue(unknown.text().contains("unknown_token"))
            assertEquals(404, h.get("/$pathKey/audio/short").status)

            // Missing cache file -> next /stream token re-runs the job.
            val metaFile = File(h.dir, "$key.json")
            val dataFile = File(h.dir, "${key}.mp3")
            assertTrue(metaFile.delete())
            assertTrue(dataFile.delete())
            val stream2 = h.get("/$pathKey/deezer/stream/dummy-1?quality=low")
            val url2 = json(stream2)["url"]!!.jsonPrimitive.content
            val refetch = h.get("/$pathKey/audio/${tokenFromUrl(url2)}")
            assertEquals(200, refetch.status)
            assertArrayEquals(tone, refetch.body)
            assertNotNull(h.cache.get(com.qtide.core.server.AudioCache.keyFor(Service.DEEZER, "dummy-1", Quality.LOW)))
        } finally {
            h.close()
        }
    }

    @Test
    fun expiredTokenReturns410() {
        val h = dummyHarness()
        try {
            val url = json(h.get("/$pathKey/deezer/stream/dummy-1?quality=lossless"))["url"]!!.jsonPrimitive.content
            val token = tokenFromUrl(url)
            assertEquals(200, h.get("/$pathKey/audio/$token").status)
            now.addAndGet(3 * 3600_000L)
            val expired = h.get("/$pathKey/audio/$token")
            assertEquals(410, expired.status)
            assertTrue(expired.text().contains("token_expired"))
        } finally {
            h.close()
        }
    }

    private class DashBackend(private val xml: String) : ServiceBackend {
        override val service = Service.QOBUZ
        override fun search(query: String, quality: Quality): List<TrackCandidate> = emptyList()
        override fun resolveStream(trackId: String, quality: Quality): ResolvedStream? =
            if (trackId == "d1") {
                ResolvedStream.Dash(
                    xml.toByteArray(Charsets.UTF_8),
                    StreamMeta("dash", "flac", "dash", "dash", "24-bit · 96 kHz · FLAC", 96000, 24, contentType = "application/dash+xml"),
                )
            } else null
    }

    @Test
    fun dashManifestIsServedLocally() {
        val xml = "<?xml version=\"1.0\"?><MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" type=\"static\"></MPD>"
        val h = Harness(mapOf(Service.QOBUZ to DashBackend(xml)), jobAwaitMs = 100)
        try {
            val stream = h.get("/$pathKey/qobuz/stream/d1?quality=hires")
            assertEquals(200, stream.status)
            val sj = json(stream)
            val url = sj["url"]!!.jsonPrimitive.content
            assertTrue(url.endsWith(".mpd"))
            assertTrue(url.startsWith("http://127.0.0.1:${h.port}/$pathKey/audio/"))
            assertEquals("dash", sj["format"]!!.jsonPrimitive.content)
            assertEquals("dash", sj["manifest"]!!.jsonPrimitive.content)
            assertEquals("dash", sj["container"]!!.jsonPrimitive.content)
            assertEquals("flac", sj["codec"]!!.jsonPrimitive.content)
            assertEquals(96000, sj["sampleRate"]!!.jsonPrimitive.int)
            assertEquals(24, sj["bitDepth"]!!.jsonPrimitive.int)
            assertFalse(sj["encrypted"]!!.jsonPrimitive.boolean)

            val mpd = h.get(url.removePrefix("http://127.0.0.1:${h.port}"))
            assertEquals(200, mpd.status)
            assertEquals("application/dash+xml", mpd.header("content-type"))
            assertEquals("no-store", mpd.header("cache-control"))
            assertEquals(xml, mpd.text())

            val head = h.head(url.removePrefix("http://127.0.0.1:${h.port}"))
            assertEquals(200, head.status)
            assertEquals(xml.toByteArray().size.toString(), head.header("content-length"))
            assertEquals(0, head.body.size)

            val token = Regex("/audio/([A-Za-z0-9_-]{22,43})\\.mpd").find(url)!!.groupValues[1]
            // Same token without .mpd does not expose the manifest.
            assertEquals(404, h.get("/$pathKey/audio/$token").status)
            // Unknown / non-dash tokens on .mpd
            assertEquals(404, h.get("/$pathKey/audio/" + "A".repeat(32) + ".mpd").status)
            assertEquals(404, h.get("/$pathKey/qobuz/stream/unknown").status)
        } finally {
            h.close()
        }
    }

    private class AtmosBackend : ServiceBackend {
        override val service = Service.TIDAL
        val hints = ArrayList<Boolean>()
        override fun search(query: String, quality: Quality): List<TrackCandidate> = emptyList()
        override fun resolveStream(trackId: String, quality: Quality): ResolvedStream? =
            resolveStream(trackId, quality, false)
        override fun resolveStream(trackId: String, quality: Quality, atmosWanted: Boolean): ResolvedStream? {
            hints += atmosWanted
            if (trackId != "at1") return null
            return ResolvedStream.Dash(
                "<MPD/>".toByteArray(Charsets.UTF_8),
                StreamMeta(
                    "dash", "eac3-joc", "mp4", "dash", "Dolby Atmos · E-AC-3 JOC", 48000, null,
                    contentType = "application/dash+xml", audioMode = "DOLBY_ATMOS",
                    audioModes = listOf("DOLBY_ATMOS"), atmos = true, audioQuality = "DOLBY_ATMOS",
                ),
            )
        }
    }

    @Test
    fun atmosHintReachesTheBackendAndAddsAtmosFieldsToJson() {
        val backend = AtmosBackend()
        val h = Harness(mapOf(Service.TIDAL to backend), jobAwaitMs = 100)
        try {
            val stream = h.get("/$pathKey/bc/tidal/stream/at1?quality=hires&atmos=auto")
            assertEquals(200, stream.status)
            val sj = json(stream)
            assertEquals("dash", sj["format"]!!.jsonPrimitive.content)
            assertEquals("eac3-joc", sj["codec"]!!.jsonPrimitive.content)
            assertEquals("mp4", sj["container"]!!.jsonPrimitive.content)
            assertEquals("dash", sj["manifest"]!!.jsonPrimitive.content)
            assertEquals("DOLBY_ATMOS", sj["audioMode"]!!.jsonPrimitive.content)
            assertEquals("DOLBY_ATMOS", (sj["audioModes"] as kotlinx.serialization.json.JsonArray)[0].jsonPrimitive.content)
            assertTrue(sj["atmos"]!!.jsonPrimitive.boolean)
            assertEquals("DOLBY_ATMOS", sj["audioQuality"]!!.jsonPrimitive.content)
            val url = sj["url"]!!.jsonPrimitive.content
            assertTrue(url.endsWith(".mpd"))
            val mpd = h.get(url.removePrefix("http://127.0.0.1:${h.port}"))
            assertEquals(200, mpd.status)
            assertEquals("application/dash+xml", mpd.header("content-type"))

            assertEquals(200, h.get("/$pathKey/bc/tidal/stream/at1?quality=hires&atmos=off").status)
            assertEquals(200, h.get("/$pathKey/bc/tidal/stream/at1?quality=hires").status)
            assertEquals(listOf(true, false, false), backend.hints)
        } finally {
            h.close()
        }
    }

    @Test
    fun atmosQueryValuesAreParsed() {
        assertTrue(Handlers.wantsAtmos("auto"))
        assertTrue(Handlers.wantsAtmos("AUTO"))
        assertTrue(Handlers.wantsAtmos("on"))
        assertTrue(Handlers.wantsAtmos("1"))
        assertTrue(Handlers.wantsAtmos("true"))
        assertFalse(Handlers.wantsAtmos(null))
        assertFalse(Handlers.wantsAtmos(""))
        assertFalse(Handlers.wantsAtmos("off"))
        assertFalse(Handlers.wantsAtmos("false"))
        assertFalse(Handlers.wantsAtmos("0"))
        assertFalse(Handlers.wantsAtmos("never"))
    }

    private class ProxyBackend(private val baseUrl: String) : ServiceBackend {
        override val service = Service.TIDAL
        override fun search(query: String, quality: Quality): List<TrackCandidate> = emptyList()
        override fun resolveStream(trackId: String, quality: Quality): ResolvedStream? = when (trackId) {
            "p1" -> ResolvedStream.Proxy(
                "$baseUrl/media",
                emptyMap(),
                StreamMeta("flac", "flac", "flac", "none", "FLAC 16-bit 44.1 kHz", 44100, 16, contentType = "audio/flac"),
            )
            "err" -> ResolvedStream.Proxy(
                "$baseUrl/err",
                emptyMap(),
                StreamMeta("flac", "flac", "flac", "none", "FLAC", 44100, 16, contentType = "audio/flac"),
            )
            else -> null
        }
    }

    private class FailingBackend : ServiceBackend {
        override val service = Service.TIDAL
        override fun search(query: String, quality: Quality): List<TrackCandidate> = emptyList()
        override fun resolveStream(trackId: String, quality: Quality): ResolvedStream? =
            if (trackId == "f1") ResolvedStream.Cached("missing-key", StreamMeta("mp3", "mp3", "mp3", "none", "MP3", 44100, contentType = "audio/mpeg"))
            else null
        override fun cachedBytes(trackId: String, quality: Quality): ByteArray? = null
    }

    @Test
    fun proxyPassthroughBasicAndFailure() {
        val media = ByteArray(3000) { (it * 7 % 256).toByte() }
        val upDir = Files.createTempDirectory("qtide-upstream-test").toFile()
        val upFile = File(upDir, "media.bin").apply { writeBytes(media) }
        val upstream = LoopbackHttpServer(port = 0, handler = { req ->
            when (req.path) {
                "/media" -> {
                    val size = upFile.length()
                    if (req.isHead) {
                        HttpResponse(200, linkedMapOf("Content-Type" to "audio/flac", "Content-Length" to size.toString(), "Accept-Ranges" to "bytes"), HttpResponse.Body.Empty)
                    } else RangeResponder.respond(req, upFile, size, "audio/flac")
                }
                else -> HttpResponse.error(500, "upstream_error")
            }
        })
        upstream.start()
        val h = Harness(mapOf(Service.TIDAL to ProxyBackend("http://127.0.0.1:${upstream.actualPort}")))
        try {
            val sj = json(h.get("/$pathKey/tidal/stream/p1?quality=high"))
            val url = sj["url"]!!.jsonPrimitive.content
            val path = url.removePrefix("http://127.0.0.1:${h.port}")
            assertTrue(path.startsWith("/$pathKey/audio/"))
            assertTrue("FLAC stream URL must carry .flac: $path", path.endsWith(".flac"))
            val full = h.get(path)
            assertEquals(200, full.status)
            assertEquals("audio/flac", full.header("content-type"))
            assertEquals("attachment; filename=\"qtide-p1.flac\"", full.header("content-disposition"))
            assertEquals("3000", full.header("content-length"))
            assertArrayEquals(media, full.body)
            val slice = h.get(path, mapOf("Range" to "bytes=100-199"))
            assertEquals(206, slice.status)
            assertEquals("bytes 100-199/3000", slice.header("content-range"))
            assertEquals("100", slice.header("content-length"))
            assertEquals("audio/flac", slice.header("content-type"))
            assertEquals("attachment; filename=\"qtide-p1.flac\"", slice.header("content-disposition"))
            assertArrayEquals(media.copyOfRange(100, 200), slice.body)
            val head = h.head(path)
            assertEquals(200, head.status)
            assertEquals("3000", head.header("content-length"))
            assertEquals(0, head.body.size)

            val errUrl = json(h.get("/$pathKey/tidal/stream/err"))["url"]!!.jsonPrimitive.content
            val err = h.get(errUrl.removePrefix("http://127.0.0.1:${h.port}"))
            assertEquals(502, err.status)
            assertTrue(err.text().contains("upstream_error"))
        } finally {
            h.close()
            upstream.stop()
        }
    }

    @Test
    fun failedDownloadJobReturns502() {
        val h = Harness(mapOf(Service.TIDAL to FailingBackend()))
        try {
            val url = json(h.get("/$pathKey/tidal/stream/f1"))["url"]!!.jsonPrimitive.content
            val r = h.get(url.removePrefix("http://127.0.0.1:${h.port}"))
            assertEquals(502, r.status)
            assertTrue(r.text().contains("audio_unavailable"))
        } finally {
            h.close()
        }
    }

    // ---- DASH manifest segment proxy -----------------------------------------

    private fun dashTemplate(upstreamPort: Int, prefix: String): String =
        """<?xml version="1.0" encoding="UTF-8"?><MPD mediaPresentationDuration="PT2S"><Period>""" +
            """<AdaptationSet contentType="audio" mimeType="audio/mp4">""" +
            """<Representation id="FLAC,96000,24" codecs="flac" bandwidth="4000000" audioSamplingRate="96000">""" +
            """<SegmentTemplate timescale="96000" duration="96000" startNumber="1" """ +
            """initialization="http://127.0.0.1:$upstreamPort$prefix/init.mp4" """ +
            """media="http://127.0.0.1:$upstreamPort$prefix/seg-${'$'}Number${'$'}.m4s?Signature=S&amp;Policy=P"/>""" +
            """</Representation></AdaptationSet></Period></MPD>"""

    private class DashProxyBackend(private val xmlFor: (Int) -> String) : ServiceBackend {
        override val service = Service.TIDAL
        var calls = 0
        override fun search(query: String, quality: Quality): List<TrackCandidate> = emptyList()
        override fun resolveStream(trackId: String, quality: Quality): ResolvedStream? =
            resolveStream(trackId, quality, false)
        override fun resolveStream(trackId: String, quality: Quality, atmosWanted: Boolean): ResolvedStream? {
            if (trackId != "dash1") return null
            val xml = xmlFor(calls++)
            return ResolvedStream.Dash(
                xml.toByteArray(Charsets.UTF_8),
                StreamMeta("dash", "flac", "dash", "dash", "24-bit · 96 kHz · FLAC", 96000, 24, contentType = "application/dash+xml"),
            )
        }
    }

    @Test
    fun dashSegmentsAreProxiedThroughTheLoopbackServer() {
        val init = ByteArray(256) { (it % 251).toByte() }
        val seg1 = ByteArray(900) { ((it * 3) % 256).toByte() }
        val seg2 = ByteArray(700) { ((it * 5) % 256).toByte() }
        val upDir = Files.createTempDirectory("qtide-dash-upstream").toFile()
        val files = mapOf(
            "/init.mp4" to File(upDir, "init.mp4").apply { writeBytes(init) },
            "/seg-1.m4s" to File(upDir, "seg-1.m4s").apply { writeBytes(seg1) },
            "/seg-2.m4s" to File(upDir, "seg-2.m4s").apply { writeBytes(seg2) },
        )
        val hits = java.util.Collections.synchronizedList(ArrayList<String>())
        val upstream = LoopbackHttpServer(port = 0, handler = { req ->
            hits += req.path
            val file = files[req.path]
            if (file == null) {
                HttpResponse.error(404, "not_found")
            } else {
                RangeResponder.respond(req, file, file.length(), "audio/mp4")
            }
        })
        upstream.start()
        val backend = DashProxyBackend { dashTemplate(upstream.actualPort, "") }
        val h = Harness(mapOf(Service.TIDAL to backend))
        try {
            val sj = json(h.get("/$pathKey/tidal/stream/dash1?quality=hires"))
            val url = sj["url"]!!.jsonPrimitive.content
            assertTrue(url.startsWith("http://127.0.0.1:${h.port}/$pathKey/audio/"))
            assertTrue(url.endsWith(".mpd"))
            val token = Regex("/audio/([A-Za-z0-9_-]{22,43})\\.mpd").find(url)!!.groupValues[1]

            val mpd = h.get(url.removePrefix("http://127.0.0.1:${h.port}"))
            assertEquals(200, mpd.status)
            assertEquals("application/dash+xml", mpd.header("content-type"))
            val xml = mpd.text()
            val local = "http://127.0.0.1:${h.port}/$pathKey/audio/$token"
            assertTrue(xml.contains("$local/d/0"))
            assertTrue(xml.contains("$local/d/1"))
            assertTrue(xml.contains("$local/d/2"))
            assertFalse(xml.contains("127.0.0.1:${upstream.actualPort}"))
            assertFalse(xml.contains("Signature"))

            // No upstream request happened while merely fetching the manifest.
            assertEquals(emptyList<String>(), hits.toList())

            val initRes = h.get("/$pathKey/audio/$token/d/0")
            assertEquals(200, initRes.status)
            assertEquals("audio/mp4", initRes.header("content-type"))
            assertArrayEquals(init, initRes.body)

            val seg = h.get("/$pathKey/audio/$token/d/1")
            assertEquals(200, seg.status)
            assertArrayEquals(seg1, seg.body)

            val slice = h.get("/$pathKey/audio/$token/d/1", mapOf("Range" to "bytes=10-29"))
            assertEquals(206, slice.status)
            assertEquals("bytes 10-29/${seg1.size}", slice.header("content-range"))
            assertArrayEquals(seg1.copyOfRange(10, 30), slice.body)

            val head = h.head("/$pathKey/audio/$token/d/2")
            assertEquals(200, head.status)
            assertEquals(seg2.size.toString(), head.header("content-length"))
            assertEquals(0, head.body.size)

            // Bad indexes, malformed tails, unknown tokens and non-DASH grants.
            assertEquals(404, h.get("/$pathKey/audio/$token/d/3").status)
            assertEquals(404, h.get("/$pathKey/audio/$token/d/x").status)
            assertEquals(404, h.get("/$pathKey/audio/$token/d/").status)
            assertEquals(404, h.get("/$pathKey/audio/$token/x/0").status)
            val unknown = h.get("/$pathKey/audio/" + "A".repeat(32) + "/d/0")
            assertEquals(404, unknown.status)
            assertTrue(unknown.text().contains("unknown_token"))
            assertEquals(404, h.get("/$pathKey/audio/$token").status)

            // Expired token.
            now.addAndGet(3 * 3600_000L)
            val expired = h.get("/$pathKey/audio/$token/d/1")
            assertEquals(410, expired.status)
            assertTrue(expired.text().contains("token_expired"))
        } finally {
            h.close()
            upstream.stop()
        }
    }

    @Test
    fun dashSegmentProxyReResolvesExpiredSignedUrls() {
        val init = ByteArray(300) { (it % 200).toByte() }
        val seg1 = ByteArray(640) { ((it * 7) % 256).toByte() }
        val seg2 = ByteArray(512) { ((it * 11) % 256).toByte() }
        val upDir = Files.createTempDirectory("qtide-dash-refresh").toFile()
        val files = mapOf(
            "/new/init.mp4" to File(upDir, "init.mp4").apply { writeBytes(init) },
            "/new/seg-1.m4s" to File(upDir, "seg-1.m4s").apply { writeBytes(seg1) },
            "/new/seg-2.m4s" to File(upDir, "seg-2.m4s").apply { writeBytes(seg2) },
        )
        val hits = java.util.Collections.synchronizedList(ArrayList<String>())
        val upstream = LoopbackHttpServer(port = 0, handler = { req ->
            hits += req.path
            val file = files[req.path]
            if (file == null) {
                HttpResponse.error(403, "forbidden")
            } else {
                RangeResponder.respond(req, file, file.length(), "audio/mp4")
            }
        })
        upstream.start()
        val backend = DashProxyBackend { call -> dashTemplate(upstream.actualPort, if (call == 0) "/old" else "/new") }
        val h = Harness(mapOf(Service.TIDAL to backend))
        try {
            val url = json(h.get("/$pathKey/tidal/stream/dash1?quality=hires"))["url"]!!.jsonPrimitive.content
            val token = Regex("/audio/([A-Za-z0-9_-]{22,43})\\.mpd").find(url)!!.groupValues[1]

            val first = h.get("/$pathKey/audio/$token/d/0")
            assertEquals(200, first.status)
            assertArrayEquals(init, first.body)
            assertEquals(2, backend.calls)
            assertEquals(listOf("/old/init.mp4", "/new/init.mp4"), hits.toList())

            // The fresh manifest stayed on the same token, so later segments go straight to the new URLs.
            val next = h.get("/$pathKey/audio/$token/d/1")
            assertEquals(200, next.status)
            assertArrayEquals(seg1, next.body)
            assertEquals(listOf("/old/init.mp4", "/new/init.mp4", "/new/seg-1.m4s"), hits.toList())
            assertEquals(2, backend.calls)

            // The manifest served on the same token reflects the rewritten layout as well.
            val mpd = h.get("/$pathKey/audio/${token}.mpd")
            assertEquals(200, mpd.status)
            assertTrue(mpd.text().contains("http://127.0.0.1:${h.port}/$pathKey/audio/$token/d/2"))
        } finally {
            h.close()
            upstream.stop()
        }
    }

    @Test
    fun dashSegmentPathOnNonDashGrantIs404() {
        val upstream = LoopbackHttpServer(port = 0, handler = { HttpResponse.error(500, "upstream_error") })
        upstream.start()
        val h = Harness(mapOf(Service.TIDAL to ProxyBackend("http://127.0.0.1:${upstream.actualPort}")))
        try {
            val url = json(h.get("/$pathKey/tidal/stream/p1?quality=high"))["url"]!!.jsonPrimitive.content
            val token = tokenFromUrl(url)
            val res = h.get("/$pathKey/audio/$token/d/0")
            assertEquals(404, res.status)
            assertTrue(res.text().contains("not_found"))
        } finally {
            h.close()
            upstream.stop()
        }
    }

    // ---- LAN sharing: absolute URLs follow the validated request Host -------

    @Test
    fun rootLinksPageUsesTheValidatedHostAndListsEveryLink() {
        val h = dummyHarness()
        try {
            val local = h.get("/")
            assertEquals(200, local.status)
            assertTrue(local.header("content-type")!!.startsWith("text/html"))
            assertEquals("no-store", local.header("cache-control"))
            val localBase = "http://127.0.0.1:${h.port}"
            assertTrue(local.text().contains("$localBase/$pathKey/deezer"))
            assertTrue(local.text().contains("$localBase/$pathKey/bc/tidal"))
            assertTrue(local.text().contains("$localBase/$pathKey/lw/apple"))
            assertEquals(200, h.get("/index.html").status)

            // A LAN client (accepted Host) gets LAN links, never loopback ones.
            val lanBase = "http://192.168.1.20:${h.port}"
            val lanReq = HttpRequest.of("GET", "/", headers = mapOf("Host" to "192.168.1.20:${h.port}"))
            val lanResp = h.router.handle(lanReq)
            assertEquals(200, lanResp.status)
            val html = String((lanResp.body as HttpResponse.Body.Bytes).bytes, Charsets.UTF_8)
            assertTrue(html.contains("$lanBase/$pathKey/deezer"))
            assertTrue(html.contains("$lanBase/$pathKey/bc/deezer"))
            assertTrue(html.contains("$lanBase/$pathKey/lw/deezer"))
            assertFalse(html.contains("127.0.0.1:${h.port}/$pathKey"))

            // HEAD returns headers without a body.
            val headDirect = h.router.handle(HttpRequest.of("HEAD", "/", headers = mapOf("Host" to "127.0.0.1:${h.port}")))
            assertEquals(200, headDirect.status)
            assertEquals(LinksPage.CONTENT_TYPE, headDirect.headers["Content-Type"])
        } finally {
            h.close()
        }
    }

    @Test
    fun streamUrlsFollowTheRequestsValidatedHostHeader() {
        val h = dummyHarness()
        try {
            val lanAuthority = "192.168.1.50:${h.port}"
            val lanRes = h.router.handle(
                HttpRequest.of(
                    "GET",
                    "/$pathKey/deezer/stream/dummy-1",
                    mapOf("quality" to "lossless"),
                    mapOf("Host" to lanAuthority),
                ),
            )
            assertEquals(200, lanRes.status)
            val lanBody = (lanRes.body as HttpResponse.Body.Bytes).bytes.decodeToString()
            val lanUrl = QtideJson.parseToJsonElement(lanBody).jsonObject["url"]!!.jsonPrimitive.content
            assertTrue("stream URL must use the LAN Host: $lanUrl", lanUrl.startsWith("http://$lanAuthority/$pathKey/audio/"))

            // No Host header (direct handler calls/tests) and malformed Host fall back to loopback.
            val fallbackRes = h.router.handle(
                HttpRequest.of("GET", "/$pathKey/deezer/stream/dummy-1", mapOf("quality" to "lossless")),
            )
            val fallbackUrl = QtideJson.parseToJsonElement(
                (fallbackRes.body as HttpResponse.Body.Bytes).bytes.decodeToString(),
            ).jsonObject["url"]!!.jsonPrimitive.content
            assertTrue(fallbackUrl.startsWith("http://127.0.0.1:${h.port}/$pathKey/audio/"))

            val malformed = h.router.handle(
                HttpRequest.of(
                    "GET",
                    "/$pathKey/deezer/stream/dummy-1",
                    mapOf("quality" to "lossless"),
                    mapOf("Host" to "evil.example/path"),
                ),
            )
            val malformedUrl = QtideJson.parseToJsonElement(
                (malformed.body as HttpResponse.Body.Bytes).bytes.decodeToString(),
            ).jsonObject["url"]!!.jsonPrimitive.content
            assertTrue(malformedUrl.startsWith("http://127.0.0.1:${h.port}/$pathKey/audio/"))

            // After a fallback bind the handlers advertise the port that was really opened.
            h.router.handlers.updatePort(8799)
            val movedRes = h.router.handle(
                HttpRequest.of("GET", "/$pathKey/deezer/stream/dummy-1", mapOf("quality" to "lossless")),
            )
            val movedUrl = QtideJson.parseToJsonElement(
                (movedRes.body as HttpResponse.Body.Bytes).bytes.decodeToString(),
            ).jsonObject["url"]!!.jsonPrimitive.content
            assertTrue(movedUrl.startsWith("http://127.0.0.1:8799/$pathKey/audio/"))
        } finally {
            h.close()
        }
    }

    @Test
    fun dashManifestUrlsUseTheRequestsValidatedHostHeader() {
        val backend = DashProxyBackend { dashTemplate(1, "") }
        val h = Harness(mapOf(Service.TIDAL to backend))
        try {
            val lanAuthority = "10.0.0.23:${h.port}"
            val res = h.router.handle(
                HttpRequest.of(
                    "GET",
                    "/$pathKey/tidal/stream/dash1",
                    mapOf("quality" to "hires"),
                    mapOf("Host" to lanAuthority),
                ),
            )
            assertEquals(200, res.status)
            val body = (res.body as HttpResponse.Body.Bytes).bytes.decodeToString()
            val mpdUrl = QtideJson.parseToJsonElement(body).jsonObject["url"]!!.jsonPrimitive.content
            assertTrue("mpd URL must use the LAN Host: $mpdUrl", mpdUrl.startsWith("http://$lanAuthority/$pathKey/audio/"))
            val token = Regex("/audio/([A-Za-z0-9_-]{22,43})\\.mpd").find(mpdUrl)!!.groupValues[1]
            val mpd = h.router.handle(
                HttpRequest.of(
                    "GET",
                    "/$pathKey/audio/$token.mpd",
                    headers = mapOf("Host" to lanAuthority),
                ),
            )
            assertEquals(200, mpd.status)
            val xml = (mpd.body as HttpResponse.Body.Bytes).bytes.decodeToString()
            val local = "http://$lanAuthority/$pathKey/audio/$token"
            assertTrue(xml.contains("$local/d/0"))
            assertTrue(xml.contains("$local/d/1"))
            assertTrue(xml.contains("$local/d/2"))
            assertFalse(xml.contains("127.0.0.1"))
        } finally {
            h.close()
        }
    }

    @Test
    fun lanHostIsRejectedWhileLanSharingIsOff() {
        val h = dummyHarness()
        try {
            val r = TestHttp.request(h.port, "GET", "/$pathKey/health", host = "192.168.1.50:${h.port}")
            assertEquals(400, r.status)
            assertTrue(r.text().contains("bad_host"))
        } finally {
            h.close()
        }
    }

    @Test
    fun cacheFillsAreLoggedWithServedFormatAndBackendNote() {
        val lines = java.util.Collections.synchronizedList(ArrayList<String>())
        val base = DummyBackend(Service.DEEZER)
        val backend = object : ServiceBackend by base {
            override fun cachedAudioFile(
                trackId: String,
                quality: Quality,
                target: File,
                atmosWanted: Boolean,
                nativeFile: Boolean,
            ): CachedAudioMeta? {
                target.writeBytes(tone)
                return CachedAudioMeta(
                    mime = "audio/flac",
                    codec = "flac",
                    sampleRate = 44100,
                    bitDepth = 16,
                    label = "CD · FLAC",
                )
            }

            override fun fillNote(): String = "the licence granted FLAC (test note)"
        }
        val h = Harness(mapOf(Service.DEEZER to backend), fillLogger = { lines += it })
        try {
            val url = json(h.get("/$pathKey/deezer/stream/dummy-1?quality=lossless"))["url"]!!.jsonPrimitive.content
            val first = h.get(url.removePrefix("http://127.0.0.1:${h.port}"))
            assertEquals(200, first.status)
            val line = lines.single { it.startsWith("cache deezer track=dummy-1") }
            assertTrue(line, line.contains("quality=lossless file codec=flac mime=audio/flac label=CD · FLAC bytes=${tone.size}"))
            assertTrue(line, line.contains("— the licence granted FLAC (test note)"))

            // Served from the finished cache the second time: no second fill line.
            val second = h.get(url.removePrefix("http://127.0.0.1:${h.port}"))
            assertEquals(200, second.status)
            assertEquals(1, lines.count { it.startsWith("cache deezer track=dummy-1") })
        } finally {
            h.close()
        }
    }
}
