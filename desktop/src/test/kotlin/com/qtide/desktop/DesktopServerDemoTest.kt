package com.qtide.desktop

import com.qtide.desktop.server.DesktopServer
import com.qtide.desktop.server.ServerState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * End-to-end check of the desktop server wiring (DesktopServer + DesktopProtocol + core
 * Router/Handlers) using the dummy backends: no accounts, network or Python required.
 */
class DesktopServerDemoTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun newContainer(port: Int): DesktopAppContainer {
        val paths = DesktopPaths(
            File(tmp.root, "data-${System.nanoTime()}"),
            File(tmp.root, "cache-${System.nanoTime()}"),
        )
        val container = DesktopAppContainer(paths, demo = true)
        container.settings.serverPort = port
        return container
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun get(client: HttpClient, url: String): HttpResponse<String> =
        client.send(
            HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    @Test
    fun demoServerServesCoreRoutesAndUpdatesStats() {
        val port = freePort()
        val container = newContainer(port)
        val server = DesktopServer(container)
        val client = HttpClient.newHttpClient()
        try {
            server.start()
            val state = server.state.value
            assertTrue("expected Running, got $state", state is ServerState.Running)
            assertEquals(port, (state as ServerState.Running).port)
            val key = container.settings.pathKey()
            val base = "http://127.0.0.1:$port"

            val health = get(client, "$base/$key/health")
            assertEquals(200, health.statusCode())
            assertTrue(health.body().contains("\"status\":\"ok\""))

            val manifest = get(client, "$base/$key/deezer/manifest.json")
            assertEquals(200, manifest.statusCode())
            assertTrue(manifest.body().contains("\"id\":\"qtide-deezer\""))

            val search = get(client, "$base/$key/lw/tidal/search?q=dummy")
            assertEquals(200, search.statusCode())
            assertTrue(search.body().contains("Qtide Test Tone"))

            val bitChord = get(client, "$base/$key/bc/qobuz/manifest.json")
            assertEquals(200, bitChord.statusCode())

            val wrongKey = get(client, "$base/00000000000000000000000000000000/health")
            assertEquals(404, wrongKey.statusCode())

            val linksPage = get(client, "$base/")
            assertEquals(200, linksPage.statusCode())

            assertTrue(container.serverStats.state.value.totalRequests >= 6)
            assertTrue(server.isRunning)
        } finally {
            server.shutdown()
            container.close()
        }
        assertEquals(ServerState.Stopped, server.state.value)
        assertFalse(server.isRunning)
    }

    @Test
    fun busyPortFallsBackToNextFreePort() {
        // Find a port p where p is busy and p+1 is free, so the fallback is deterministic.
        var blocker: ServerSocket? = null
        var busyPort = 0
        for (attempt in 0 until 20) {
            val candidate = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
            val nextFree = runCatching {
                ServerSocket(candidate.localPort + 1, 1, InetAddress.getByName("127.0.0.1")).close()
            }.isSuccess
            if (nextFree) {
                blocker = candidate
                busyPort = candidate.localPort
                break
            }
            candidate.close()
        }
        assertNotNull("could not find a busy port with a free successor", blocker)
        val container = newContainer(busyPort)
        val server = DesktopServer(container)
        try {
            server.start()
            val state = server.state.value
            assertTrue("expected Running after fallback, got $state", state is ServerState.Running)
            val actual = (state as ServerState.Running).port
            assertEquals(busyPort + 1, actual)
            assertEquals(busyPort + 1, server.actualPort)
        } finally {
            server.shutdown()
            container.close()
            blocker?.close()
        }
    }
}
