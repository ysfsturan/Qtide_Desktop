package com.qtide.core.server

import com.qtide.core.model.CachedAudioMeta
import com.qtide.core.model.Quality
import com.qtide.core.model.ResolvedStream
import com.qtide.core.model.Service
import com.qtide.core.model.ServiceBackend
import com.qtide.core.model.StreamMeta
import com.qtide.core.model.TrackCandidate
import com.qtide.core.util.QtideJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Plan 08 Faz 9 / plan 07 §3.4 load scenarios on the JVM loopback server:
 *  - 200 sequential Range requests (seek storms) all return exact bytes;
 *  - 16 parallel Range requests on one cached file;
 *  - 8 parallel Range readers on one track while a Deezer-style streaming download job
 *    fills another track at the same time.
 */
class LoadTest {

    private val pathKey = "0123456789abcdef0123456789abcdef"
    private val now = AtomicLong(1_700_000_000_000L)
    private val tone: ByteArray = ByteArray(256 * 1024) { ((it * 17 + 3) and 0xff).toByte() }
    private val downloadBytes: ByteArray = ByteArray(1024 * 1024) { ((it * 29 + 5) and 0xff).toByte() }

    private class Harness(
        pathKey: String,
        tone: ByteArray,
        downloadBytes: ByteArray,
    ) {
        val dir: File = Files.createTempDirectory("qtide-load-test").toFile()
        val cache = AudioCache(dir, maxBytes = 200L * 1024 * 1024, maxFiles = 50, protectRecentMs = 0)
        val tokens = TokenManager(clock = { 1_700_000_000_000L })
        val jobs = DownloadJobs(threads = 2, queueCapacity = 32)
        private val server: LoopbackHttpServer
        val port: Int

        init {
            lateinit var routerRef: Router
            server = LoopbackHttpServer(port = 0, handler = { req -> routerRef.handle(req) })
            server.start()
            port = server.actualPort
            val backend = object : ServiceBackend {
                override val service: Service = Service.DEEZER
                override fun search(query: String, quality: Quality): List<TrackCandidate> = emptyList()
                override fun resolveStream(trackId: String, quality: Quality): ResolvedStream? =
                    ResolvedStream.Cached(
                        cacheKey = AudioCache.keyFor(Service.DEEZER, trackId, quality),
                        meta = StreamMeta(
                            format = "flac",
                            codec = "flac",
                            container = "flac",
                            quality = "CD · FLAC",
                            sampleRate = 44100,
                            bitDepth = 16,
                            contentType = "audio/flac",
                        ),
                    )
                override fun cachedBytes(trackId: String, quality: Quality): ByteArray? =
                    if (trackId == "tone") tone else null

                override fun cachedAudioFile(
                    trackId: String,
                    quality: Quality,
                    target: File,
                    atmosWanted: Boolean,
                ): CachedAudioMeta? {
                    if (trackId != "dl") return null
                    FileOutputStream(target).use { out ->
                        // Write in 64 KiB slices like the real chunk/decrypt loop does.
                        var offset = 0
                        while (offset < downloadBytes.size) {
                            val n = minOf(64 * 1024, downloadBytes.size - offset)
                            out.write(downloadBytes, offset, n)
                            offset += n
                            Thread.sleep(2)
                        }
                    }
                    return CachedAudioMeta("audio/flac", "flac", 44100, 16, null, "CD · FLAC")
                }
            }
            val backends = Service.entries.associateWith { if (it == Service.DEEZER) backend else null }
            routerRef = Router(
                pathKey = pathKey,
                port = port,
                backends = { backends[it] },
                tokens = tokens,
                cache = cache,
                jobs = jobs,
                version = "0.1.0",
            )
        }

        fun close() {
            server.stop()
            jobs.shutdownNow()
            dir.deleteRecursively()
        }
    }

    private fun json(r: RawResponse): JsonObject = QtideJson.parseToJsonElement(r.text()).jsonObject

    private fun streamToken(h: Harness, trackId: String): String {
        val r = TestHttp.request(h.port, "GET", "/$pathKey/deezer/stream/$trackId?quality=lossless", timeoutMs = 10_000)
        assertEquals(200, r.status)
        val url = json(r)["url"]!!.jsonPrimitive.content
        return url.substringAfter("/audio/")
    }

    @Test
    fun twoHundredSequentialRangeRequestsAllReturnExactBytes() {
        val h = Harness(pathKey, tone, downloadBytes)
        try {
            val token = streamToken(h, "tone")
            // First full request fills the cache from the backend's cachedBytes.
            val first = TestHttp.request(h.port, "GET", "/$pathKey/audio/$token", timeoutMs = 10_000)
            assertEquals(200, first.status)
            assertEquals(tone.size, first.body.size)

            for (i in 0 until 200) {
                val start = (i * 1013) % (tone.size - 4096)
                val end = start + 4095
                val r = TestHttp.request(
                    h.port,
                    "GET",
                    "/$pathKey/audio/$token",
                    headers = mapOf("Range" to "bytes=$start-$end"),
                    timeoutMs = 10_000,
                )
                assertEquals("request #$i", 206, r.status)
                assertEquals("bytes $start-$end/${tone.size}", r.header("content-range"))
                assertEquals(4096, r.body.size)
                assertTrue("request #$i body mismatch", r.body.contentEquals(tone.copyOfRange(start, end + 1)))
            }
        } finally {
            h.close()
        }
    }

    @Test
    fun sixteenParallelRangeRequestsAllReturnExactBytes() {
        val h = Harness(pathKey, tone, downloadBytes)
        try {
            val token = streamToken(h, "tone")
            assertEquals(200, TestHttp.request(h.port, "GET", "/$pathKey/audio/$token", timeoutMs = 10_000).status)
            val pool = Executors.newFixedThreadPool(16)
            val failures = AtomicLong(0)
            val tasks = (0 until 16).map { i ->
                pool.submit {
                    val start = i * 8192
                    val end = start + 8191
                    val r = TestHttp.request(
                        h.port,
                        "GET",
                        "/$pathKey/audio/$token",
                        headers = mapOf("Range" to "bytes=$start-$end"),
                        timeoutMs = 15_000,
                    )
                    if (r.status != 206 || r.body.size != 8192 || !r.body.contentEquals(tone.copyOfRange(start, end + 1))) {
                        failures.incrementAndGet()
                    }
                }
            }
            tasks.forEach { it.get(30, TimeUnit.SECONDS) }
            pool.shutdown()
            assertEquals(0L, failures.get())
        } finally {
            h.close()
        }
    }

    @Test
    fun eightParallelRangeReadersKeepWorkingWhileADownloadJobRuns() {
        val h = Harness(pathKey, tone, downloadBytes)
        try {
            val playbackToken = streamToken(h, "tone")
            assertEquals(200, TestHttp.request(h.port, "GET", "/$pathKey/audio/$playbackToken", timeoutMs = 10_000).status)
            val downloadToken = streamToken(h, "dl")

            val readersStarted = CountDownLatch(8)
            val stopReaders = AtomicBoolean(false)
            val readerFailures = AtomicLong(0)
            val readerRequests = AtomicLong(0)
            val pool = Executors.newFixedThreadPool(9)

            val readers = (0 until 8).map { i ->
                pool.submit {
                    var iteration = 0
                    while (!stopReaders.get() || iteration < 3) {
                        val start = ((i * 4096 + iteration * 512) % (tone.size - 2048))
                        val end = start + 2047
                        val r = TestHttp.request(
                            h.port,
                            "GET",
                            "/$pathKey/audio/$playbackToken",
                            headers = mapOf("Range" to "bytes=$start-$end"),
                            timeoutMs = 15_000,
                        )
                        readerRequests.incrementAndGet()
                        if (r.status != 206 || r.body.size != 2048 || !r.body.contentEquals(tone.copyOfRange(start, end + 1))) {
                            readerFailures.incrementAndGet()
                        }
                        iteration++
                        if (iteration == 1) readersStarted.countDown()
                    }
                }
            }
            assertTrue(readersStarted.await(10, TimeUnit.SECONDS))

            // Trigger the streaming download while the 8 readers are hammering Range requests.
            val download = pool.submit<RawResponse> {
                TestHttp.request(h.port, "GET", "/$pathKey/audio/$downloadToken", timeoutMs = 30_000)
            }
            val downloaded = download.get(40, TimeUnit.SECONDS)
            assertEquals(200, downloaded.status)
            assertEquals(downloadBytes.size, downloaded.body.size)
            assertTrue(downloaded.body.contentEquals(downloadBytes))
            // Cached file adopted from the .part is served by later Range requests too.
            val tailStart = downloadBytes.size - 1024
            val tail = TestHttp.request(
                h.port,
                "GET",
                "/$pathKey/audio/$downloadToken",
                headers = mapOf("Range" to "bytes=$tailStart-"),
                timeoutMs = 10_000,
            )
            assertEquals(206, tail.status)
            assertTrue(tail.body.contentEquals(downloadBytes.copyOfRange(tailStart, downloadBytes.size)))

            stopReaders.set(true)
            readers.forEach { it.get(30, TimeUnit.SECONDS) }
            pool.shutdown()
            assertEquals(0L, readerFailures.get())
            assertTrue("readers made no progress", readerRequests.get() >= 24)
        } finally {
            h.close()
        }
    }
}
