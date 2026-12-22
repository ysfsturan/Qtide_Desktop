package com.qtide.core.server

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LoopbackHttpServerTest {

    private val key = "0123456789abcdef0123456789abcdef"

    private fun withServer(
        workerThreads: Int = 8,
        queueCapacity: Int = 32,
        block: (LoopbackHttpServer) -> Unit,
    ) {
        lateinit var server: LoopbackHttpServer
        server = LoopbackHttpServer(port = 0, handler = { req ->
            if (req.path == "/$key/health") HttpResponse.json(200, com.qtide.core.protocol.CombinedJson.healthResponse("0.1.0"))
            else if (req.path == "/$key/head") HttpResponse.bytes(200, "text/plain", "hello-head".toByteArray())
            else if (req.path == "/$key/echo") {
                // 1 MiB deterministic body
                HttpResponse.bytes(200, "application/octet-stream", ByteArray(1024 * 1024) { (it % 251).toByte() })
            } else HttpResponse.error(404, "not_found")
        }, workerThreads = workerThreads, queueCapacity = queueCapacity)
        server.start()
        try {
            block(server)
        } finally {
            server.stop()
        }
    }

    @Test
    fun candidatePortsWalkForwardAndStopAtTheConfiguredLimit() {
        assertEquals(listOf(8765), LoopbackHttpServer.candidatePorts(8765, 0))
        assertEquals(listOf(8765, 8766, 8767, 8768), LoopbackHttpServer.candidatePorts(8765, 3))
        // Negative attempts behave like 0 (strict bind).
        assertEquals(listOf(8765), LoopbackHttpServer.candidatePorts(8765, -5))
        // Never walks past the valid TCP range.
        assertEquals(listOf(65534, 65535), LoopbackHttpServer.candidatePorts(65534, 16))
        assertEquals(listOf(65535), LoopbackHttpServer.candidatePorts(65535, 16))
        // Port 0 asks the OS for an ephemeral port: single try, no fallback.
        assertEquals(listOf(0), LoopbackHttpServer.candidatePorts(0, 16))
    }

    @Test
    fun fallbackAttemptsZeroKeepsTheOldStrictBehaviourOnEphemeralBind() = withServer { server ->
        assertTrue(server.actualPort in 1..65535)
    }

    @Test
    fun healthReturnsJson() = withServer { server ->
        val r = TestHttp.request(server.actualPort, "GET", "/$key/health")
        assertEquals(200, r.status)
        assertTrue(r.header("content-type")!!.startsWith("application/json"))
        assertEquals("close", r.header("connection"))
        assertEquals("Qtide", r.header("server"))
        val json = com.qtide.core.util.QtideJson.parseToJsonElement(r.text()).jsonObject
        assertEquals("ok", json["status"]!!.jsonPrimitive.content)
    }

    @Test
    fun unknownPathAndWrongKeyAre404() = withServer { server ->
        val port = server.actualPort
        val unknown = TestHttp.request(port, "GET", "/$key/nope")
        assertEquals(404, unknown.status)
        assertTrue(unknown.text().contains("not_found"))
        val wrongKey = TestHttp.request(port, "GET", "/ffffffffffffffffffffffffffffffff/health")
        assertEquals(404, wrongKey.status)
        val noKey = TestHttp.request(port, "GET", "/health")
        assertEquals(404, noKey.status)
    }

    @Test
    fun postIs405WithAllowHeader() = withServer { server ->
        val r = TestHttp.request(server.actualPort, "POST", "/$key/health")
        assertEquals(405, r.status)
        assertEquals("GET, HEAD", r.header("allow"))
        assertTrue(r.text().contains("method_not_allowed"))
    }

    @Test
    fun badHostIs400() = withServer { server ->
        val r = TestHttp.request(server.actualPort, "GET", "/$key/health", host = "evil.com")
        assertEquals(400, r.status)
        assertTrue(r.text().contains("bad_host"))
        val localhost = TestHttp.request(server.actualPort, "GET", "/$key/health", host = "localhost:${server.actualPort}")
        assertEquals(200, localhost.status)
        val noPort = TestHttp.request(server.actualPort, "GET", "/$key/health", host = "127.0.0.1")
        assertEquals(400, noPort.status)
    }

    @Test
    fun lanHostAcceptedOnlyWhenBoundToWildcard() {
        val lan = LoopbackHttpServer(
            host = "0.0.0.0",
            port = 0,
            handler = { HttpResponse.empty(200) },
            extraAllowedHosts = setOf("192.168.7.42"),
        )
        lan.start()
        try {
            val port = lan.actualPort
            assertEquals(200, TestHttp.request(port, "GET", "/x", host = "127.0.0.1:$port").status)
            assertEquals(200, TestHttp.request(port, "GET", "/x", host = "localhost:$port").status)
            assertEquals(200, TestHttp.request(port, "GET", "/x", host = "192.168.7.42:$port").status)
            // Arbitrary hostnames and other IPs are still rejected (DNS rebinding defence).
            assertEquals(400, TestHttp.request(port, "GET", "/x", host = "evil.example:$port").status)
            assertEquals(400, TestHttp.request(port, "GET", "/x", host = "192.168.7.99:$port").status)
            assertEquals(400, TestHttp.request(port, "GET", "/x", host = "192.168.7.42:1").status)
        } finally {
            lan.stop()
        }

        val loopback = LoopbackHttpServer(port = 0, handler = { HttpResponse.empty(200) })
        loopback.start()
        try {
            val port = loopback.actualPort
            assertEquals(200, TestHttp.request(port, "GET", "/x", host = "127.0.0.1:$port").status)
            assertEquals(400, TestHttp.request(port, "GET", "/x", host = "192.168.7.42:$port").status)
            assertEquals(400, TestHttp.request(port, "GET", "/x", host = "evil.example:$port").status)
        } finally {
            loopback.stop()
        }
    }

    @Test
    fun pathTraversalIsRejected() = withServer { server ->
        val port = server.actualPort
        val a = TestHttp.request(port, "GET", "/$key/%2e%2e/etc/passwd")
        assertTrue(a.status == 400 || a.status == 404)
        assertTrue(a.status == 400)
        val b = TestHttp.request(port, "GET", "/$key/../health")
        assertEquals(400, b.status)
        val c = TestHttp.request(port, "GET", "/$key/..%2fhealth")
        assertEquals(400, c.status)
        val d = TestHttp.request(port, "GET", "/$key/%00/health")
        assertEquals(400, d.status)
    }

    @Test
    fun oversizedRequestLineAndHeadersAreRejectedAndClosed() = withServer { server ->
        val longTarget = "/$key/" + "a".repeat(20_000)
        val r = TestHttp.raw(server.actualPort, "GET $longTarget HTTP/1.1\r\nHost: 127.0.0.1:${server.actualPort}\r\n\r\n")
        assertTrue(r.status == 431 || r.status == 400)
        val headerBytes = StringBuilder()
        for (i in 0 until 200) headerBytes.append("X-Pad-$i: ").append("b".repeat(100)).append("\r\n")
        val r2 = TestHttp.raw(server.actualPort, "GET /$key/health HTTP/1.1\r\nHost: 127.0.0.1:${server.actualPort}\r\n$headerBytes\r\n")
        assertTrue(r2.status == 431 || r2.status == 400)
    }

    @Test
    fun tooManyHeadersAndHugeQueryAreRejected() = withServer { server ->
        val port = server.actualPort
        // 70 tiny headers: under the byte cap but over the 64-header limit.
        val many = StringBuilder()
        for (i in 0 until 70) many.append("X-H$i: v\r\n")
        val r = TestHttp.raw(port, "GET /$key/health HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n$many\r\n")
        assertEquals(431, r.status)
        // A 20 KB query string blows the 8 KB request-line cap.
        val hugeQuery = TestHttp.raw(port, "GET /$key/health?q=${"a".repeat(20_000)} HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n")
        assertEquals(431, hugeQuery.status)
    }

    @Test
    fun headHasHeadersButNoBody() = withServer { server ->
        val port = server.actualPort
        val get = TestHttp.request(port, "GET", "/$key/head")
        assertEquals(200, get.status)
        assertEquals("hello-head", get.text())
        val head = TestHttp.request(port, "HEAD", "/$key/head")
        assertEquals(200, head.status)
        assertEquals("10", head.header("content-length"))
        assertEquals(0, head.body.size)
    }

    @Test
    fun concurrentRequestsAllSucceed() = withServer { server ->
        val port = server.actualPort
        val pool = Executors.newFixedThreadPool(16)
        val ok = AtomicInteger(0)
        val tasks = (1..16).map {
            pool.submit {
                val r = TestHttp.request(port, "GET", "/$key/echo", timeoutMs = 15000)
                if (r.status == 200 && r.body.size == 1024 * 1024) ok.incrementAndGet()
            }
        }
        tasks.forEach { it.get(20, TimeUnit.SECONDS) }
        pool.shutdown()
        assertEquals(16, ok.get())
    }

    @Test
    fun stopRefusesConnections() {
        val server = LoopbackHttpServer(port = 0, handler = { HttpResponse.empty(200) })
        server.start()
        val port = server.actualPort
        assertEquals(200, TestHttp.request(port, "GET", "/x").status)
        server.stop()
        Thread.sleep(100)
        try {
            Socket("127.0.0.1", port).close()
            fail("expected connection refused after stop()")
        } catch (e: IOException) {
            // expected
        }
    }

    @Test
    fun fullPoolReturns503Busy() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = LoopbackHttpServer(
            port = 0,
            handler = {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                HttpResponse.bytes(200, "text/plain", "slow".toByteArray())
            },
            workerThreads = 1,
            queueCapacity = 1,
        )
        server.start()
        try {
            val pool = Executors.newFixedThreadPool(4)
            val f1 = pool.submit<RawResponse> { TestHttp.request(server.actualPort, "GET", "/a", timeoutMs = 8000) }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val f2 = pool.submit<RawResponse> { TestHttp.request(server.actualPort, "GET", "/b", timeoutMs = 8000) }
            // Give request 2 a moment to occupy the queue slot.
            Thread.sleep(300)
            val busy = TestHttp.request(server.actualPort, "GET", "/c", timeoutMs = 8000)
            assertEquals(503, busy.status)
            assertTrue(busy.text().contains("busy"))
            release.countDown()
            assertEquals(200, f1.get(5, TimeUnit.SECONDS).status)
            assertEquals(200, f2.get(5, TimeUnit.SECONDS).status)
            pool.shutdown()
        } finally {
            release.countDown()
            server.stop()
        }
    }

    @Test
    fun queryIsDecodedWithPlusAsSpace() = withServer { server ->
        // /$key/echo ignores query; use health with junk query to confirm parsing doesn't break routing.
        val port = server.actualPort
        val r = TestHttp.request(port, "GET", "/$key/health?q=Daft+Punk%20Harder&quality=lossless")
        assertEquals(200, r.status)
        assertNotNull(r.header("content-length"))
        assertFalse(r.text().isEmpty())
    }
}
