package com.qtide.core.server

import com.qtide.core.model.Quality
import com.qtide.core.model.ResolvedStream
import com.qtide.core.model.Service
import com.qtide.core.model.ServiceBackend
import com.qtide.core.model.ServiceException
import com.qtide.core.model.StreamMeta
import com.qtide.core.model.TrackCandidate
import com.qtide.core.util.QtideJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Plan 08 Faz 3 / plan 04 §12: every router error code is reachable and returns the
 * documented JSON shape, status and headers (404, 405, 400, 416, 410, 502, 503, 504, 429).
 */
class RouterTest {

    private val pathKey = "0123456789abcdef0123456789abcdef"
    private val now = AtomicLong(1_700_000_000_000L)

    private class ScriptedBackend(
        override val service: Service,
        val onSearch: (String, Quality) -> List<TrackCandidate> = { _, _ -> emptyList() },
        val onResolve: (String, Quality) -> ResolvedStream? = { _, _ -> null },
        val onBytes: (String, Quality) -> ByteArray? = { _, _ -> ByteArray(0) },
    ) : ServiceBackend {
        override fun search(query: String, quality: Quality): List<TrackCandidate> = onSearch(query, quality)
        override fun resolveStream(trackId: String, quality: Quality): ResolvedStream? = onResolve(trackId, quality)
        override fun cachedBytes(trackId: String, quality: Quality): ByteArray? = onBytes(trackId, quality)
    }

    private inner class Harness(
        backends: Map<Service, ServiceBackend>,
        jobAwaitMs: Long = 5000,
        jobs: DownloadJobs = DownloadJobs(),
        httpClient: com.qtide.core.net.HttpClient = com.qtide.core.net.OkHttpHttpClient(),
    ) {
        val dir: File = Files.createTempDirectory("qtide-router-test").toFile()
        val cache = AudioCache(dir, maxBytes = 50L * 1024 * 1024, maxFiles = 10, protectRecentMs = 0, clock = { now.get() })
        val tokens = TokenManager(clock = { now.get() })
        val jobs: DownloadJobs = jobs
        private val server: LoopbackHttpServer
        val port: Int

        init {
            lateinit var routerRef: Router
            server = LoopbackHttpServer(port = 0, handler = { req -> routerRef.handle(req) })
            server.start()
            port = server.actualPort
            routerRef = Router(
                pathKey = pathKey,
                port = port,
                backends = { backends[it] },
                tokens = tokens,
                cache = cache,
                jobs = this.jobs,
                httpClient = httpClient,
                jobAwaitMs = jobAwaitMs,
                version = "0.1.0",
            )
        }

        fun get(target: String, headers: Map<String, String> = emptyMap()) = TestHttp.request(port, "GET", target, headers)
        fun post(target: String) = TestHttp.request(port, "POST", target)
        fun head(target: String) = TestHttp.request(port, "HEAD", target)

        fun streamPath(service: Service, track: String, quality: String = "lossless"): String {
            val r = get("/$pathKey/${service.slug}/stream/$track?quality=$quality")
            assertEquals("stream $track", 200, r.status)
            val url = json(r)["url"]!!.jsonPrimitive.content
            return url.removePrefix("http://127.0.0.1:$port")
        }

        fun close() {
            server.stop()
            jobs.shutdownNow()
        }
    }

    private fun json(r: RawResponse): JsonObject = QtideJson.parseToJsonElement(r.text()).jsonObject

    private fun errorCode(r: RawResponse): String = json(r)["error"]!!.jsonPrimitive.content

    private fun cachedBackend(
        service: Service = Service.DEEZER,
        onBytes: (String, Quality) -> ByteArray? = { _, _ -> ByteArray(1000) { it.toByte() } },
        onResolve: ((String, Quality) -> ResolvedStream?) = { _, _ ->
            ResolvedStream.Cached(
                "fixed-cache-key",
                StreamMeta("mp3", "mp3", "mp3", "none", "MP3", 44100, contentType = "audio/mpeg"),
            )
        },
    ) = ScriptedBackend(service, onResolve = onResolve, onBytes = onBytes)

    @Test
    fun routingAndRequestValidationErrors() {
        val h = Harness(mapOf(Service.DEEZER to cachedBackend(onResolve = { _, _ -> null })))
        try {
            // 404: wrong path key, unknown service, unknown route, icon, bad service segment.
            assertEquals(404, h.get("/ffffffffffffffffffffffffffffffff/health").status)
            assertEquals("not_found", errorCode(h.get("/deezer/manifest.json")))
            assertEquals("not_found", errorCode(h.get("/$pathKey/spotify/manifest.json")))
            assertEquals("not_found", errorCode(h.get("/$pathKey/deezer/unknown")))
            assertEquals("not_found", errorCode(h.get("/$pathKey/deezer")))
            assertEquals("not_found", errorCode(h.get("/$pathKey/icon/x.png")))
            assertEquals("not_found", errorCode(h.get("/$pathKey/deezer/stream/unknown-track")))
            val unknownAudio = h.get("/$pathKey/audio/" + "A".repeat(32))
            assertEquals(404, unknownAudio.status)
            assertEquals("unknown_token", errorCode(unknownAudio))
            assertEquals(404, h.get("/$pathKey/audio/short").status)

            // 404: service without a registered backend.
            assertEquals("not_found", errorCode(h.get("/$pathKey/tidal/stream/abc")))

            // 405: method not allowed + Allow header.
            val post = h.post("/$pathKey/deezer/search?q=x")
            assertEquals(405, post.status)
            assertEquals("GET, HEAD", post.header("allow"))
            assertEquals("method_not_allowed", errorCode(post))

            // 400: bad host and method/path validation from the server, bad request from handlers.
            val badHost = TestHttp.request(h.port, "GET", "/$pathKey/health", host = "evil.example")
            assertEquals(400, badHost.status)
            assertEquals("bad_host", errorCode(badHost))
            assertEquals("bad_request", errorCode(h.get("/$pathKey/deezer/search?q=" + "a".repeat(257))))
            assertEquals("bad_request", errorCode(h.get("/$pathKey/deezer/stream/" + "x".repeat(65))))
            assertEquals("bad_request", errorCode(h.get("/$pathKey/deezer/stream/a%2Fb")))
            assertEquals("bad_request", errorCode(TestHttp.request(h.port, "GET", "/$pathKey/../health")))

            // Health, manifest and empty search stay healthy.
            assertEquals(200, h.get("/$pathKey/health").status)
            assertEquals(200, h.get("/$pathKey/deezer/manifest.json").status)
            assertEquals(200, h.get("/$pathKey/deezer/search?q=").status)
        } finally {
            h.close()
        }
    }

    @Test
    fun signedOutIsEmptySearchBut404Stream() {
        val backends = mapOf(
            Service.DEEZER to ScriptedBackend(
                Service.DEEZER,
                onSearch = { _, _ -> throw ServiceException("signed_out", 404) },
                onResolve = { _, _ -> throw ServiceException("signed_out", 401) },
            ),
        )
        val h = Harness(backends)
        try {
            // BitChord treats a non-200 search as a dead source; signed_out must be a clean empty list.
            val search = h.get("/$pathKey/deezer/search?q=daft")
            assertEquals(200, search.status)
            assertEquals(0, json(search)["tracks"]!!.jsonArray.size)

            val stream = h.get("/$pathKey/deezer/stream/t1")
            assertEquals(404, stream.status)
            assertEquals("signed_out", errorCode(stream))

            // Same for the BitChord prefix.
            val bcSearch = h.get("/$pathKey/bc/deezer/search?q=daft")
            assertEquals(200, bcSearch.status)
            assertEquals(0, json(bcSearch)["tracks"]!!.jsonArray.size)
            assertEquals(404, h.get("/$pathKey/bc/deezer/stream/t1").status)
        } finally {
            h.close()
        }
    }

    @Test
    fun serviceExceptionsMapToTheirStatusAndRetryAfter() {
        val backends = mapOf(
            Service.DEEZER to ScriptedBackend(
                Service.DEEZER,
                onSearch = { q, _ ->
                    when (q) {
                        "rate" -> throw ServiceException("rate_limited", 429, retryAfterSeconds = 12)
                        "boom" -> throw IOException("network down")
                        "upstream" -> throw ServiceException("upstream_error", 502)
                        else -> emptyList()
                    }
                },
                onResolve = { id, _ ->
                    when (id) {
                        "rate" -> throw ServiceException("rate_limited", 429, retryAfterSeconds = 5)
                        "timeout" -> throw ServiceException("upstream_timeout", 504)
                        "bad" -> throw IllegalStateException("unexpected")
                        else -> null
                    }
                },
            ),
        )
        val h = Harness(backends)
        try {
            // 429 search with Retry-After.
            val search429 = h.get("/$pathKey/deezer/search?q=rate")
            assertEquals(429, search429.status)
            assertEquals("rate_limited", errorCode(search429))
            assertEquals("12", search429.header("retry-after"))

            // 429 stream with Retry-After.
            val stream429 = h.get("/$pathKey/deezer/stream/rate")
            assertEquals(429, stream429.status)
            assertEquals("rate_limited", errorCode(stream429))
            assertEquals("5", stream429.header("retry-after"))

            // 502 from IOException and ServiceException.
            val io502 = h.get("/$pathKey/deezer/search?q=boom")
            assertEquals(502, io502.status)
            assertEquals("upstream_error", errorCode(io502))
            assertEquals(502, h.get("/$pathKey/deezer/search?q=upstream").status)

            // 504 from backend.
            val timeout = h.get("/$pathKey/deezer/stream/timeout")
            assertEquals(504, timeout.status)
            assertEquals("upstream_timeout", errorCode(timeout))

            // Unexpected runtime exceptions never leak details -> 502.
            val bad = h.get("/$pathKey/deezer/stream/bad")
            assertEquals(502, bad.status)
            assertEquals("upstream_error", errorCode(bad))

            // Unknown id -> 404 not_found.
            val missing = h.get("/$pathKey/deezer/stream/nope")
            assertEquals(404, missing.status)
            assertEquals("not_found", errorCode(missing))
        } finally {
            h.close()
        }
    }

    @Test
    fun cachedAudioServes416AndExpiredTokenReturns410() {
        val h = Harness(mapOf(Service.DEEZER to cachedBackend()))
        try {
            val path = h.streamPath(Service.DEEZER, "t1")
            val full = h.get(path)
            assertEquals(200, full.status)
            assertEquals("1000", full.header("content-length"))
            assertEquals(1000, full.body.size)

            // 416 with Content-Range: bytes */size.
            val unsatisfiable = h.get(path, mapOf("Range" to "bytes=5000-"))
            assertEquals(416, unsatisfiable.status)
            assertEquals("bytes */1000", unsatisfiable.header("content-range"))
            assertEquals("bytes", unsatisfiable.header("accept-ranges"))
            assertEquals("range_not_satisfiable", errorCode(unsatisfiable))

            // 206 slice works.
            val slice = h.get(path, mapOf("Range" to "bytes=0-99"))
            assertEquals(206, slice.status)
            assertEquals("bytes 0-99/1000", slice.header("content-range"))
            assertEquals(100, slice.body.size)

            // 410 token expired after the 2h absolute cap.
            now.addAndGet(3 * 3600_000L)
            val expired = h.get(path)
            assertEquals(410, expired.status)
            assertEquals("token_expired", errorCode(expired))
            assertEquals(410, h.head(path).status)
        } finally {
            h.close()
        }
    }

    @Test
    fun audioJobFailureReturns502AudioUnavailable() {
        val h = Harness(
            mapOf(
                Service.DEEZER to cachedBackend(onBytes = { _, _ -> null }),
            ),
        )
        try {
            val path = h.streamPath(Service.DEEZER, "f1")
            val r = h.get(path)
            assertEquals(502, r.status)
            assertEquals("audio_unavailable", errorCode(r))
        } finally {
            h.close()
        }
    }

    @Test
    fun audioJobExceedingAwaitReturns504UpstreamTimeout() {
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)
        val h = Harness(
            mapOf(
                Service.DEEZER to cachedBackend(onBytes = { _, _ ->
                    started.countDown()
                    gate.await(5, TimeUnit.SECONDS)
                    ByteArray(10)
                }),
            ),
            jobAwaitMs = 100,
        )
        try {
            val path = h.streamPath(Service.DEEZER, "slow")
            val r = h.get(path)
            assertEquals(504, r.status)
            assertEquals("upstream_timeout", errorCode(r))
            assertTrue(started.await(2, TimeUnit.SECONDS))
        } finally {
            gate.countDown()
            h.close()
        }
    }

    @Test
    fun fullDownloadQueueReturns503BusyWithRetryAfter() {
        val jobs = DownloadJobs(threads = 1, queueCapacity = 1)
        val release = CountDownLatch(1)
        val h = Harness(
            mapOf(Service.DEEZER to cachedBackend()),
            jobAwaitMs = 200,
            jobs = jobs,
        )
        try {
            // Occupy the single worker and the single queue slot with blocking jobs.
            val running = jobs.ensure("busy-running") {
                release.await(5, TimeUnit.SECONDS)
            }
            assertTrue(running is DownloadJobs.EnsureOutcome.Started)
            Thread.sleep(100)
            val queued = jobs.ensure("busy-queued") {
                release.await(5, TimeUnit.SECONDS)
            }
            assertTrue(queued is DownloadJobs.EnsureOutcome.Started)

            // A third distinct cache key cannot be scheduled -> 503 busy + Retry-After: 1.
            val path = h.streamPath(Service.DEEZER, "third")
            val r = h.get(path)
            assertEquals(503, r.status)
            assertEquals("busy", errorCode(r))
            assertEquals("1", r.header("retry-after"))
        } finally {
            release.countDown()
            h.close()
            jobs.awaitTermination(2000)
        }
    }

    private class FakeStreamCall(
        override val status: Int,
        headers: Map<String, String>,
        bytes: ByteArray,
    ) : com.qtide.core.net.StreamCall {
        override val headers: Map<String, String> = headers.mapKeys { it.key.lowercase() }
        override val body: java.io.InputStream = java.io.ByteArrayInputStream(bytes)
        override fun cancel() {
            body.close()
        }
        override fun close() {
            body.close()
        }
    }

    private class ScriptedUpstream(private val media: ByteArray) : com.qtide.core.net.HttpClient {
        val urls = java.util.Collections.synchronizedList(ArrayList<String>())

        override fun get(url: String, headers: Map<String, String>, maxBytes: Long): com.qtide.core.net.HttpResult =
            throw IOException("not used")

        override fun openStream(url: String, method: String, headers: Map<String, String>): com.qtide.core.net.StreamCall {
            urls.add(url)
            return when {
                url.endsWith("/dead") -> FakeStreamCall(403, emptyMap(), ByteArray(0))
                url.endsWith("/fresh") -> FakeStreamCall(
                    200,
                    mapOf("Content-Type" to "audio/flac", "Content-Length" to media.size.toString()),
                    media,
                )
                else -> FakeStreamCall(404, emptyMap(), ByteArray(0))
            }
        }
    }

    @Test
    fun proxyReResolveUpdatesTokenSoNextRangeSkipsDeadUrl() {
        val media = ByteArray(500) { (it * 3 % 256).toByte() }
        val upstream = ScriptedUpstream(media)
        val resolves = AtomicInteger(0)
        val meta = StreamMeta("flac", "flac", "flac", "none", "FLAC 16-bit 44.1 kHz", 44100, 16, contentType = "audio/flac")
        val backend = ScriptedBackend(
            Service.TIDAL,
            onResolve = { _, _ ->
                val attempt = resolves.incrementAndGet()
                if (attempt == 1) ResolvedStream.Proxy("https://up.invalid/dead", mapOf("X-Gen" to "1"), meta)
                else ResolvedStream.Proxy("https://up.invalid/fresh", mapOf("X-Gen" to "2"), meta)
            },
        )
        val h = Harness(mapOf(Service.TIDAL to backend), httpClient = upstream)
        try {
            val path = h.streamPath(Service.TIDAL, "p1")
            // 403 from the dead URL -> backend re-resolved once -> fresh URL serves the 200 body.
            val first = h.get(path)
            assertEquals(200, first.status)
            assertEquals(500, first.body.size)
            assertEquals(2, resolves.get())

            // The grant now points at the fresh URL: Range hits it directly, no second re-resolve.
            val ranged = h.get(path, mapOf("Range" to "bytes=100-199"))
            assertEquals(206, ranged.status)
            assertEquals("bytes 100-199/500", ranged.header("content-range"))
            assertEquals(100, ranged.body.size)
            assertEquals(2, resolves.get())
            assertEquals(
                listOf("https://up.invalid/dead", "https://up.invalid/fresh", "https://up.invalid/fresh"),
                upstream.urls.toList(),
            )
        } finally {
            h.close()
        }
    }

    @Test
    fun cachedStreamReissuesSameKeyWithFreshToken() {
        val counter = AtomicInteger(0)
        val h = Harness(
            mapOf(
                Service.DEEZER to cachedBackend(
                    onResolve = { _, _ ->
                        // Same content key every time: cache hit must not spawn a second download job.
                        ResolvedStream.Cached(
                            "shared-key",
                            StreamMeta("flac", "flac", "flac", "none", "FLAC", 44100, 16, contentType = "audio/flac"),
                        )
                    },
                    onBytes = { _, _ ->
                        counter.incrementAndGet()
                        ByteArray(64) { 7 }
                    },
                ),
            ),
        )
        try {
            val p1 = h.streamPath(Service.DEEZER, "a")
            val p2 = h.streamPath(Service.DEEZER, "b")
            assertTrue(p1 != p2)
            assertEquals(200, h.get(p1).status)
            assertEquals(200, h.get(p2).status)
            assertEquals(1, counter.get())
            assertNotNull(h.cache.get("shared-key"))
            assertNull(h.cache.get("other"))
        } finally {
            h.close()
        }
    }
}
