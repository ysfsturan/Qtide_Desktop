package com.qtide.core.server

import com.qtide.core.net.HttpClient
import com.qtide.core.net.HttpResult
import com.qtide.core.net.OkHttpHttpClient
import com.qtide.core.net.StreamCall
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Plan 07 §1.7 PROXY + plan 04 §4.2: progressive upstream pass-through against
 * MockWebServer (206 pass-through, 200 slicing, 416, single 403 re-resolve, 500 -> 502,
 * 429 -> 429, timeout -> 504, client disconnect cancellation).
 */
class UpstreamProxyTest {

    private val servers = ArrayList<MockWebServer>()

    @After
    fun tearDown() {
        for (s in servers) runCatching { s.shutdown() }
        servers.clear()
    }

    private fun mockServer(): MockWebServer {
        val s = MockWebServer()
        s.start()
        servers.add(s)
        return s
    }

    private fun bodyOf(response: HttpResponse): ByteArray {
        val body = response.body
        return when (body) {
            is HttpResponse.Body.Empty -> ByteArray(0)
            is HttpResponse.Body.Bytes -> body.bytes
            is HttpResponse.Body.Stream -> {
                val out = ByteArrayOutputStream()
                val n = body.write(out)
                val bytes = out.toByteArray()
                assertEquals(bytes.size.toLong(), n)
                bytes
            }
            else -> throw AssertionError("unexpected body $body")
        }
    }

    private fun request(range: String? = null, method: String = "GET"): HttpRequest {
        val headers = if (range != null) mapOf("Range" to range) else emptyMap()
        return HttpRequest.of(method, "/k/audio/tok", headers = headers)
    }

    private fun target(server: MockWebServer, path: String = "/media", contentType: String? = "audio/flac") =
        ProxyTarget(server.url(path).toString(), emptyMap(), contentType)

    private fun media(size: Int = 3000) = ByteArray(size) { (it * 7 + 3).toByte() }

    @Test
    fun rangeIsForwardedVerbatimAndUpstream206PassesThrough() {
        val server = mockServer()
        val media = media(3000)
        val slice = media.copyOfRange(100, 200)
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Type", "audio/flac")
                .setHeader("Content-Range", "bytes 100-199/3000")
                .setHeader("Content-Length", "100")
                .setBody(Buffer().write(slice)),
        )
        val proxy = UpstreamProxy(OkHttpHttpClient())

        val response = proxy.respond(request("bytes=100-199"), target(server))

        assertEquals(206, response.status)
        assertEquals("audio/flac", response.headers["Content-Type"])
        assertEquals("bytes", response.headers["Accept-Ranges"])
        assertEquals("bytes 100-199/3000", response.headers["Content-Range"])
        assertEquals("100", response.headers["Content-Length"])
        assertEquals(100L, response.body.length)
        assertArrayEquals(slice, bodyOf(response))

        val recorded = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("GET", recorded.method)
        assertEquals("/media", recorded.path)
        assertEquals("bytes=100-199", recorded.getHeader("Range"))
    }

    @Test
    fun upstream200IgnoringRangeIsSlicedLocallyInto206() {
        val server = mockServer()
        val media = media(3000)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/flac")
                .setBody(Buffer().write(media)),
        )
        val proxy = UpstreamProxy(OkHttpHttpClient())

        val response = proxy.respond(request("bytes=100-199"), target(server))

        assertEquals(206, response.status)
        assertEquals("audio/flac", response.headers["Content-Type"])
        assertEquals("bytes", response.headers["Accept-Ranges"])
        assertEquals("bytes 100-199/3000", response.headers["Content-Range"])
        assertEquals("100", response.headers["Content-Length"])
        assertEquals(100L, response.body.length)
        assertArrayEquals(media.copyOfRange(100, 200), bodyOf(response))
        // The client's Range still reached the upstream (it was simply ignored).
        assertEquals("bytes=100-199", server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("Range"))
    }

    @Test
    fun upstream200SuffixRangeAndOpenEndedRangeAreSliced() {
        val server = mockServer()
        val media = media(3000)

        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "audio/flac").setBody(Buffer().write(media)))
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "audio/flac").setBody(Buffer().write(media)))
        val proxy = UpstreamProxy(OkHttpHttpClient())

        val suffix = proxy.respond(request("bytes=-50"), target(server))
        assertEquals(206, suffix.status)
        assertEquals("bytes 2950-2999/3000", suffix.headers["Content-Range"])
        assertEquals("50", suffix.headers["Content-Length"])
        assertArrayEquals(media.copyOfRange(2950, 3000), bodyOf(suffix))

        val from = proxy.respond(request("bytes=2900-"), target(server))
        assertEquals(206, from.status)
        assertEquals("bytes 2900-2999/3000", from.headers["Content-Range"])
        assertEquals("100", from.headers["Content-Length"])
        assertArrayEquals(media.copyOfRange(2900, 3000), bodyOf(from))
    }

    @Test
    fun upstream200WithoutRangeIsPassedThroughAs200() {
        val server = mockServer()
        val media = media(512)
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "audio/flac").setBody(Buffer().write(media)))
        val proxy = UpstreamProxy(OkHttpHttpClient())

        val response = proxy.respond(request(null), target(server))
        assertEquals(200, response.status)
        assertEquals("bytes", response.headers["Accept-Ranges"])
        assertEquals("512", response.headers["Content-Length"])
        assertArrayEquals(media, bodyOf(response))
        assertNull(server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("Range"))
    }

    @Test
    fun upstream416MapsTo416WithContentRange() {
        val server = mockServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(416)
                .setHeader("Content-Range", "bytes */3000"),
        )
        val proxy = UpstreamProxy(OkHttpHttpClient())

        val response = proxy.respond(request("bytes=5000-"), target(server))
        assertEquals(416, response.status)
        assertEquals("bytes */3000", response.headers["Content-Range"])
        assertEquals("bytes", response.headers["Accept-Ranges"])
        assertTrue(String(bodyOf(response)).contains("range_not_satisfiable"))
    }

    @Test
    fun upstream403TriggersOneReResolveAndRetriesWithFreshTarget() {
        val server = mockServer()
        val media = media(300)
        server.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/flac")
                .setBody(Buffer().write(media)),
        )
        val reResolves = AtomicInteger(0)
        val proxy = UpstreamProxy(OkHttpHttpClient())

        val response = proxy.respond(
            request("bytes=0-99"),
            ProxyTarget(server.url("/old").toString(), mapOf("X-Old" to "1"), "audio/flac"),
            reResolve = {
                reResolves.incrementAndGet()
                ProxyTarget(server.url("/fresh").toString(), mapOf("X-Fresh" to "1"), "audio/flac")
            },
        )

        // The retried request kept Range: bytes=0-99, and the fresh upstream ignored it with a 200,
        // so the proxy slices locally into a 206.
        assertEquals(206, response.status)
        assertEquals("bytes 0-99/300", response.headers["Content-Range"])
        assertEquals("100", response.headers["Content-Length"])
        assertArrayEquals(media.copyOfRange(0, 100), bodyOf(response))
        assertEquals(1, reResolves.get())

        val first = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("/old", first.path)
        assertEquals("1", first.getHeader("X-Old"))
        assertEquals("bytes=0-99", first.getHeader("Range"))
        val second = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("/fresh", second.path)
        assertEquals("1", second.getHeader("X-Fresh"))
        assertNull("old headers must not leak to the new URL", second.getHeader("X-Old"))
        assertEquals("bytes=0-99", second.getHeader("Range"))
    }

    @Test
    fun reResolveIsAttemptedOnlyOnceWhenFreshUrlAlsoFails() {
        val server = mockServer()
        server.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(MockResponse().setResponseCode(410))
        server.enqueue(MockResponse().setResponseCode(200).setBody("should not be reached"))
        val reResolves = AtomicInteger(0)
        val proxy = UpstreamProxy(OkHttpHttpClient())

        val response = proxy.respond(
            request("bytes=0-9"),
            target(server, "/a"),
            reResolve = {
                reResolves.incrementAndGet()
                target(server, "/b")
            },
        )

        assertEquals(502, response.status)
        assertTrue(String(bodyOf(response)).contains("upstream_error"))
        assertEquals(1, reResolves.get())
        assertEquals("/a", server.takeRequest(2, TimeUnit.SECONDS)!!.path)
        assertEquals("/b", server.takeRequest(2, TimeUnit.SECONDS)!!.path)
        assertNull(server.takeRequest(150, TimeUnit.MILLISECONDS))
    }

    @Test
    fun upstream401And410AlsoReResolveOnce() {
        for (status in intArrayOf(401, 410)) {
            val server = mockServer()
            server.enqueue(MockResponse().setResponseCode(status))
            server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
            val reResolves = AtomicInteger(0)
            val proxy = UpstreamProxy(OkHttpHttpClient())
            val response = proxy.respond(request(), target(server, "/dead"), reResolve = {
                reResolves.incrementAndGet()
                target(server, "/live")
            })
            assertEquals("status $status", 200, response.status)
            assertEquals("ok", String(bodyOf(response)))
            assertEquals(1, reResolves.get())
        }
    }

    @Test
    fun persistentUpstream500Returns502UpstreamError() {
        val server = mockServer()
        server.enqueue(MockResponse().setResponseCode(500))
        val proxy = UpstreamProxy(OkHttpHttpClient())

        val response = proxy.respond(request("bytes=0-9"), target(server))
        assertEquals(502, response.status)
        assertEquals("application/json; charset=utf-8", response.headers["Content-Type"])
        val text = String(bodyOf(response))
        assertTrue(text.contains("upstream_error"))
        // Json error shape: {"error":"upstream_error"}.
        assertFalse(text.contains("\"url\""))
    }

    @Test
    fun upstream429MapsTo429WithRetryAfter() {
        val server = mockServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(429)
                .setHeader("Retry-After", "7"),
        )
        val proxy = UpstreamProxy(OkHttpHttpClient())

        val response = proxy.respond(request(), target(server))
        assertEquals(429, response.status)
        assertEquals("7", response.headers["Retry-After"])
        assertTrue(String(bodyOf(response)).contains("rate_limited"))
    }

    @Test
    fun timeoutMapsTo504UpstreamTimeout() {
        val proxy = UpstreamProxy(object : HttpClient {
            override fun get(url: String, headers: Map<String, String>, maxBytes: Long): HttpResult =
                throw SocketTimeoutException("read timed out")
            override fun openStream(url: String, method: String, headers: Map<String, String>): StreamCall =
                throw SocketTimeoutException("read timed out")
        })
        val response = proxy.respond(request(), ProxyTarget("https://example.invalid/media"))
        assertEquals(504, response.status)
        assertTrue(String(bodyOf(response)).contains("upstream_timeout"))
    }

    @Test
    fun connectionRefusedMapsTo502() {
        val proxy = UpstreamProxy(object : HttpClient {
            override fun get(url: String, headers: Map<String, String>, maxBytes: Long): HttpResult =
                throw IOException("refused")
            override fun openStream(url: String, method: String, headers: Map<String, String>): StreamCall =
                throw IOException("refused")
        })
        val response = proxy.respond(request(), ProxyTarget("http://127.0.0.1:1/media"))
        assertEquals(502, response.status)
        assertTrue(String(bodyOf(response)).contains("upstream_error"))
    }

    @Test
    fun headIsForwardedAndHasNoBody() {
        val server = mockServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/flac")
                .setHeader("Content-Length", "3000"),
        )
        val proxy = UpstreamProxy(OkHttpHttpClient())

        val response = proxy.respond(request(range = null, method = "HEAD"), target(server))
        assertEquals(200, response.status)
        assertEquals("3000", response.headers["Content-Length"])
        assertEquals("audio/flac", response.headers["Content-Type"])
        assertTrue(response.body is HttpResponse.Body.Empty)

        val headRange = mockServer()
        headRange.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Type", "audio/flac")
                .setHeader("Content-Range", "bytes 0-1023/3000")
                .setHeader("Content-Length", "1024"),
        )
        val ranged = proxy.respond(request("bytes=0-1023", method = "HEAD"), target(headRange))
        assertEquals(206, ranged.status)
        assertEquals("bytes 0-1023/3000", ranged.headers["Content-Range"])
        assertEquals("1024", ranged.headers["Content-Length"])
        assertTrue(ranged.body is HttpResponse.Body.Empty)
        val recorded = headRange.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("HEAD", recorded.method)
        assertEquals("bytes=0-1023", recorded.getHeader("Range"))
    }

    private class TrackingHttpClient(private val delegate: HttpClient) : HttpClient {
        val cancelLatch = CountDownLatch(1)
        val cancelCalls = AtomicInteger(0)

        override fun get(url: String, headers: Map<String, String>, maxBytes: Long): HttpResult =
            delegate.get(url, headers, maxBytes)

        override fun openStream(url: String, method: String, headers: Map<String, String>): StreamCall {
            val inner = delegate.openStream(url, method, headers)
            return object : StreamCall {
                override val status: Int get() = inner.status
                override val headers: Map<String, String> get() = inner.headers
                override val body: InputStream get() = inner.body
                override fun cancel() {
                    cancelCalls.incrementAndGet()
                    inner.cancel()
                    cancelLatch.countDown()
                }
                override fun close() = inner.close()
            }
        }
    }

    @Test
    fun clientDisconnectCancelsTheUpstreamCall() {
        val server = mockServer()
        val big = ByteArray(8 * 1024 * 1024) { (it % 251).toByte() }
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "audio/flac")
                .setBody(Buffer().write(big))
                .throttleBody(64 * 1024, 20, TimeUnit.MILLISECONDS),
        )
        val tracking = TrackingHttpClient(OkHttpHttpClient())
        val proxy = UpstreamProxy(tracking)
        val key = "0123456789abcdef0123456789abcdef"
        val loopback = LoopbackHttpServer(port = 0, handler = { req ->
            if (req.path == "/$key/audio/tok") {
                proxy.respond(req, target(server))
            } else {
                HttpResponse.error(404, "not_found")
            }
        })
        loopback.start()
        try {
            val port = loopback.actualPort
            Socket("127.0.0.1", port).use { socket ->
                val out = socket.getOutputStream()
                out.write("GET /$key/audio/tok HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                out.flush()
                val input = socket.getInputStream()
                val buf = ByteArray(1024)
                // Read only the first chunk, then abruptly close the client socket.
                var read = 0
                while (read < 4096) {
                    val n = input.read(buf)
                    if (n < 0) break
                    read += n
                }
            }
            assertTrue(
                "upstream call was not cancelled after client disconnect",
                tracking.cancelLatch.await(5, TimeUnit.SECONDS),
            )
            assertTrue(tracking.cancelCalls.get() >= 1)
        } finally {
            loopback.stop()
        }
    }
}
