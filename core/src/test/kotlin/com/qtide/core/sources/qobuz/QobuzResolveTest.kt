package com.qtide.core.sources.qobuz

import com.qtide.core.model.Quality
import com.qtide.core.model.ResolvedStream
import com.qtide.core.model.SecretSource
import com.qtide.core.model.ServiceException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.URI

class QobuzResolveTest {

    private val token = "test-user-token"
    private val fixedClock = { 1_700_000_000_000L }
    private val secrets = SecretSource.of(mapOf(SecretSource.QOBUZ_USER_TOKEN to token))

    private fun queryOf(url: String): Map<String, String> {
        val raw = URI(url).rawQuery.orEmpty()
        if (raw.isEmpty()) return emptyMap()
        return raw.split("&").associate { part ->
            val eq = part.indexOf('=')
            val key = if (eq < 0) part else part.substring(0, eq)
            val value = if (eq < 0) "" else part.substring(eq + 1)
            java.net.URLDecoder.decode(key, Charsets.UTF_8) to java.net.URLDecoder.decode(value, Charsets.UTF_8)
        }
    }

    @Test
    fun hiresWalksFormats27Then7Then6AndFallsBackToCd() {
        val http = FakeHttpClient()
        http.enqueue(403, """{"message":"Invalid signature"}""")
        http.enqueue(403, """{"message":"Invalid signature"}""")
        http.enqueueJson(
            200,
            """{"url":"https://cdn.example/track.flac?x=1","bit_depth":16,"sampling_rate":44.1}""",
        )
        val client = QobuzClient(secrets, http, fixedClock)

        val resolved = client.resolveStream("123456", Quality.HIRES) as ResolvedStream.Proxy

        assertEquals("https://cdn.example/track.flac?x=1", resolved.upstreamUrl)
        assertTrue(resolved.headers.isEmpty())
        assertEquals("flac", resolved.meta.format)
        assertEquals("flac", resolved.meta.codec)
        assertEquals("flac", resolved.meta.container)
        assertEquals("none", resolved.meta.manifest)
        assertEquals("16-bit · 44.1 kHz · FLAC", resolved.meta.quality)
        assertEquals(44100, resolved.meta.sampleRate)
        assertEquals(16, resolved.meta.bitDepth)
        assertEquals("audio/flac", resolved.meta.contentType)

        val defaultSecret = QobuzAuth.SECRETS.single()
        assertEquals(3, http.requests.size)
        assertEquals(listOf(27, 7, 6), http.requests.map { queryOf(it.url)["format_id"]!!.toInt() })
        for (request in http.requests) {
            val query = queryOf(request.url)
            assertTrue(request.url.startsWith("https://www.qobuz.com/api.json/0.2/track/getFileUrl?"))
            assertEquals("798273057", query["app_id"])
            assertEquals("123456", query["track_id"])
            assertEquals("stream", query["intent"])
            assertEquals("1700000000", query["request_ts"])
            val format = query["format_id"]!!.toInt()
            assertEquals(
                QobuzSign.signature(defaultSecret, format, "123456", 1_700_000_000L),
                query["request_sig"],
            )
            assertEquals(token, request.headers["X-User-Auth-Token"])
            assertEquals("798273057", request.headers["X-App-Id"])
        }
    }

    @Test
    fun losslessStartsAtTheHighestFormatAndReadsHzValues() {
        val http = FakeHttpClient()
        http.enqueueJson(
            200,
            """{"url":"https://cdn.example/hires.flac","bit_depth":24,"sampling_rate":192000}""",
        )
        val client = QobuzClient(secrets, http, fixedClock)

        val resolved = client.resolveStream("42", Quality.LOSSLESS) as ResolvedStream.Proxy

        // "lossless" is a floor, not a ceiling: the ladder still starts at 192 kHz (27).
        assertEquals(1, http.requests.size)
        assertEquals("27", queryOf(http.requests.single().url)["format_id"])
        assertEquals("24-bit · 192 kHz · FLAC", resolved.meta.quality)
        assertEquals(192000, resolved.meta.sampleRate)
        assertEquals(24, resolved.meta.bitDepth)
    }

    @Test
    fun losslessFallsBackThrough24Bit96ThenCd() {
        val http = FakeHttpClient()
        http.enqueue(400, """{"message":"format not available"}""")
        http.enqueueJson(200, """{"url":"https://cdn.example/hi.flac","bit_depth":24,"sampling_rate":96}""")
        val client = QobuzClient(secrets, http, fixedClock)

        val resolved = client.resolveStream("42", Quality.LOSSLESS) as ResolvedStream.Proxy

        assertEquals(listOf(27, 7), http.requests.map { queryOf(it.url)["format_id"]!!.toInt() })
        assertEquals("24-bit · 96 kHz · FLAC", resolved.meta.quality)
    }

    @Test
    fun khzRatesAreConvertedToHzAndMissingFieldsUseTierDefaults() {
        val http = FakeHttpClient()
        http.enqueueJson(200, """{"url":"https://cdn.example/a.flac","sampling_rate":96}""")
        http.enqueueJson(200, """{"url":"https://cdn.example/b.flac"}""")
        val client = QobuzClient(secrets, http, fixedClock)

        val first = client.resolveStream("1", Quality.HIRES) as ResolvedStream.Proxy
        assertEquals(96000, first.meta.sampleRate)
        assertEquals(24, first.meta.bitDepth)
        assertEquals("24-bit · 96 kHz · FLAC", first.meta.quality)

        val second = client.resolveStream("2", Quality.LOSSLESS) as ResolvedStream.Proxy
        // Both tiers start at format 27, so a response without fields uses the hi-res defaults.
        assertTrue(http.requests.drop(1).all { queryOf(it.url)["format_id"] == "27" })
        assertEquals(96000, second.meta.sampleRate)
        assertEquals(24, second.meta.bitDepth)
        assertEquals("24-bit · 96 kHz · FLAC", second.meta.quality)
    }

    @Test
    fun unknownOrLossyQualityUsesTheSameBestFirstLadder() {
        assertEquals(listOf(27, 7, 6), QobuzClient.formatLadder(Quality.HIGH))
        assertEquals(listOf(27, 7, 6), QobuzClient.formatLadder(Quality.LOW))
        assertEquals(listOf(27, 7, 6), QobuzClient.formatLadder(Quality.LOSSLESS))
        assertEquals(listOf(27, 7, 6), QobuzClient.formatLadder(Quality.HIRES))

        val http = FakeHttpClient()
        http.enqueueJson(200, """{"url":"https://cdn.example/a.flac","bit_depth":16,"sampling_rate":44.1}""")
        val resolved = QobuzClient(secrets, http, fixedClock).resolveStream("42", Quality.LOW) as ResolvedStream.Proxy
        assertEquals("https://cdn.example/a.flac", resolved.upstreamUrl)
        assertEquals(listOf(27), http.requests.map { queryOf(it.url)["format_id"]!!.toInt() })
    }

    @Test
    fun customAppPairSignsWithCustomSecret() {
        val http = FakeHttpClient()
        http.enqueueJson(200, """{"url":"https://cdn.example/a.flac","bit_depth":16,"sampling_rate":44.1}""")
        val source = SecretSource.of(
            mapOf(
                SecretSource.QOBUZ_USER_TOKEN to token,
                SecretSource.QOBUZ_APP_PAIR to "custom-id:custom-secret",
            ),
        )

        QobuzClient(source, http, fixedClock).resolveStream("9", Quality.LOSSLESS)

        val request = http.requests.single()
        val query = queryOf(request.url)
        assertEquals("custom-id", query["app_id"])
        assertEquals("custom-id", request.headers["X-App-Id"])
        assertEquals(QobuzSign.signature("custom-secret", 27, "9", 1_700_000_000L), query["request_sig"])
        assertTrue(!request.url.contains("custom-secret"))
    }

    @Test
    fun appIdRefusalStopsLadderImmediately() {
        val http = FakeHttpClient()
        http.enqueue(400, """{"message":"Invalid or missing app_id parameter"}""")
        val client = QobuzClient(secrets, http, fixedClock)

        assertServiceException("upstream_error") { client.resolveStream("123", Quality.HIRES) }
        assertEquals(1, http.requests.size)
    }

    @Test
    fun fatalHttpStatusesMapAndStop() {
        val http401 = FakeHttpClient().apply { enqueue(401, "unauthorized") }
        assertServiceException("signed_out") {
            QobuzClient(secrets, http401, fixedClock).resolveStream("1", Quality.HIRES)
        }
        assertEquals(1, http401.requests.size)

        val http429 = FakeHttpClient().apply { enqueue(429, "slow down", mapOf("Retry-After" to "12")) }
        try {
            QobuzClient(secrets, http429, fixedClock).resolveStream("1", Quality.HIRES)
            fail("expected rate_limited")
        } catch (e: ServiceException) {
            assertEquals("rate_limited", e.code)
            assertEquals(429, e.httpStatus)
            assertEquals(12, e.retryAfterSeconds)
        }
        assertEquals(1, http429.requests.size)

        val http404 = FakeHttpClient().apply { enqueue(404, "not found"); enqueue(404, "not found"); enqueue(404, "not found") }
        assertNull(QobuzClient(secrets, http404, fixedClock).resolveStream("missing", Quality.LOSSLESS))
        assertEquals(listOf(27, 7, 6), http404.requests.map { queryOf(it.url)["format_id"]!!.toInt() })
    }

    @Test
    fun notFoundOnOneRungDoesNotSkipTheRestOfTheLadder() {
        val http = FakeHttpClient()
        http.enqueue(404, "no hi-res copy")
        http.enqueueJson(200, """{"url":"https://cdn.example/cd.flac","bit_depth":16,"sampling_rate":44.1}""")
        val client = QobuzClient(secrets, http, fixedClock)

        val resolved = client.resolveStream("42", Quality.HIRES) as ResolvedStream.Proxy

        assertEquals("https://cdn.example/cd.flac", resolved.upstreamUrl)
        assertEquals(listOf(27, 7), http.requests.map { queryOf(it.url)["format_id"]!!.toInt() })
    }

    @Test
    fun missingTokenIsSignedOutAndAllRefusalsFailWithoutLeakingSecrets() {
        val signedOutHttp = FakeHttpClient()
        assertServiceException("signed_out") {
            QobuzClient(SecretSource.EMPTY, signedOutHttp, fixedClock).resolveStream("1", Quality.HIRES)
        }
        assertTrue(signedOutHttp.requests.isEmpty())

        val refusedHttp = FakeHttpClient()
        repeat(3) { refusedHttp.enqueue(403, "refused for $token and ${QobuzAuth.SECRETS.single()}") }
        try {
            QobuzClient(secrets, refusedHttp, fixedClock).resolveStream("1", Quality.LOSSLESS)
            fail("expected upstream_error")
        } catch (e: ServiceException) {
            assertEquals("upstream_error", e.code)
            assertEquals(502, e.httpStatus)
            assertTrue(!e.message.orEmpty().contains(token))
            assertTrue(!e.message.orEmpty().contains(QobuzAuth.SECRETS.single()))
        }
        assertEquals(3, refusedHttp.requests.size)
    }

    @Test
    fun ioFailureBecomesUpstreamError() {
        val http = FakeHttpClient()
        http.enqueueFailure(java.io.IOException("boom"))
        assertServiceException("upstream_error") {
            QobuzClient(secrets, http, fixedClock).resolveStream("1", Quality.LOSSLESS)
        }
    }

    private fun assertServiceException(code: String, block: () -> Unit) {
        try {
            block()
            fail("expected ServiceException($code)")
        } catch (e: ServiceException) {
            assertEquals(code, e.code)
        }
    }
}
