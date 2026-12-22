package com.qtide.core.server

import com.qtide.core.model.Service
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerStatsTest {
    private var now = 1_000L
    private val key = "abc123"
    private val stats = ServerStats(pathKey = key) { now }

    private fun req(path: String) = HttpRequest.of("GET", "/$key/$path")

    @Test
    fun startsAndStopsUptime() {
        stats.onServerStarted()
        now = 61_000L
        assertEquals(60_000L, stats.state.value.uptimeMs(now))
        stats.onServerStopped()
        assertNull(stats.state.value.startedAt)
        assertEquals(0L, stats.state.value.uptimeMs(now))
    }

    @Test
    fun countsTotalsFailuresAndBytes() {
        stats.onServerStarted()
        stats.requestStarted()
        assertEquals(1, stats.state.value.activeRequests)
        stats.record(req("deezer/search?q=x"), 200, 120L)
        stats.requestFinished()
        assertEquals(0, stats.state.value.activeRequests)

        stats.record(req("qobuz/stream/track"), 502, 0L)
        stats.record(req("health"), 200, 30L)

        val s = stats.state.value
        assertEquals(3L, s.totalRequests)
        assertEquals(1L, s.failedRequests)
        assertEquals(150L, s.bytesSent)
        assertEquals(setOf(Service.DEEZER, Service.QOBUZ), s.perService.keys)
        val deezer = s.perService.getValue(Service.DEEZER)
        assertEquals(1L, deezer.requests)
        assertEquals(120L, deezer.bytesSent)
        val qobuz = s.perService.getValue(Service.QOBUZ)
        assertEquals(1L, qobuz.requests)
        assertEquals(1L, qobuz.failed)
        assertEquals(LastRequest(1_000L, null, "health", 200), s.lastRequest)
    }

    @Test
    fun attributesBitChordAndAudioRoutes() {
        stats.onServerStarted()
        stats.record(HttpRequest.of("GET", "/$key/bc/tidal/manifest.json"), 200, 10L)
        stats.record(HttpRequest.of("GET", "/$key/audio/token123"), 206, 500L, audioService = Service.TIDAL)

        val tidal = stats.state.value.perService.getValue(Service.TIDAL)
        assertEquals(2L, tidal.requests)
        assertEquals(510L, tidal.bytesSent)
        val last = stats.state.value.lastRequest
        assertEquals(LastRequest(1_000L, "tidal", "audio", 206), last)
    }

    @Test
    fun updatePathKeyClassifiesRoutesUnderTheNewPrefix() {
        val next = "0123456789abcdef0123456789abcdef"
        stats.onServerStarted()
        stats.updatePathKey(next)
        stats.record(HttpRequest.of("GET", "/$next/lw/tidal/search"), 200, 5L)
        val last = stats.state.value.lastRequest
        assertEquals("tidal", last?.serviceSlug)
        assertEquals("search", last?.endpoint)
        assertEquals(5L, stats.state.value.perService.getValue(Service.TIDAL).bytesSent)
    }

    @Test
    fun recordDeliveredKeepsTheRealStreamPerServiceAndResetsWithTheSession() {
        stats.onServerStarted()
        now = 2_000L
        stats.recordDelivered(
            Service.QOBUZ,
            com.qtide.core.model.StreamMeta(
                format = "flac",
                codec = "flac",
                container = "flac",
                manifest = "none",
                quality = "24-bit · 192 kHz · FLAC",
                sampleRate = 192000,
                bitDepth = 24,
            ),
        )
        now = 9_000L
        val delivered = stats.state.value.lastDelivered.getValue(Service.QOBUZ)
        assertEquals(24, delivered.bitDepth)
        assertEquals(192000, delivered.sampleRate)
        assertEquals("flac", delivered.format)
        assertEquals(2_000L, delivered.at)
        assertEquals("24-bit · 192 kHz · FLAC", delivered.label())
        assertNull(stats.state.value.lastDelivered[Service.TIDAL])

        // A later lower delivery replaces the row (the honest "last played").
        stats.recordDelivered(
            Service.QOBUZ,
            com.qtide.core.model.StreamMeta(
                format = "flac",
                codec = "flac",
                container = "flac",
                manifest = "none",
                quality = "CD · FLAC",
                sampleRate = 44100,
                bitDepth = 16,
            ),
        )
        assertEquals("16-bit · 44.1 kHz · FLAC", stats.state.value.lastDelivered.getValue(Service.QOBUZ).label())

        stats.reset()
        assertTrue(stats.state.value.lastDelivered.isEmpty())
        stats.recordDelivered(
            Service.DEEZER,
            com.qtide.core.model.StreamMeta(
                format = "mp3",
                codec = "mp3",
                container = "mp3",
                manifest = "none",
                quality = "MP3 320",
                sampleRate = 44100,
                bitrate = 320000,
            ),
        )
        assertEquals("44.1 kHz · MP3", stats.state.value.lastDelivered.getValue(Service.DEEZER).label())
        stats.recordDelivered(
            Service.DEEZER,
            com.qtide.core.model.StreamMeta(
                format = "",
                codec = "",
                container = "",
                manifest = "none",
                quality = "MP3 320",
            ),
        )
        assertEquals("MP3 320", stats.state.value.lastDelivered.getValue(Service.DEEZER).label())
    }

    @Test
    fun resetClearsCountersButKeepsUptime() {
        stats.onServerStarted()
        now = 5_000L
        stats.record(req("deezer/manifest.json"), 200, 10L)
        stats.reset()
        val s = stats.state.value
        assertEquals(0L, s.totalRequests)
        assertEquals(0L, s.bytesSent)
        assertEquals(emptyMap<Service, ServiceRequestStats>(), s.perService)
        assertNull(s.lastRequest)
        assertEquals(1_000L, s.startedAt)
        assertEquals(4_000L, s.uptimeMs(now))
    }
}
