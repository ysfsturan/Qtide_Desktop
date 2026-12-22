package com.qtide.core.sources.tidal

import com.qtide.core.model.Quality
import com.qtide.core.model.ResolvedStream
import com.qtide.core.model.SecretSource
import com.qtide.core.model.ServiceException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TidalResolveTest {

    private val secrets = SecretSource.of(mapOf(SecretSource.TIDAL_REFRESH_TOKEN to "rt-secret"))

    private fun client(http: FakeTidalHttp) = TidalClient(secrets, http)

    private val dashXml = """<MPD><Period><AdaptationSet><Representation id="a" audioSamplingRate="96000">
        <BaseURL>https://cdn.tidal.example/hires/</BaseURL>
        <SegmentTemplate initialization="init.mp4" media="seg-${'$'}Number$.m4s" />
    </Representation></AdaptationSet></Period></MPD>"""

    @Test
    fun hiresDashManifestBecomesDashStreamWithoutDataUri() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(200, trackPlanJson("HIRES_LOSSLESS", "LOSSLESS", "STEREO"))
        http.enqueueJson(200, playbackDashJson(dashXml))

        val resolved = client(http).resolveStream("123", Quality.HIRES) as ResolvedStream.Cached

        assertEquals("flac", resolved.meta.format)
        assertEquals("none", resolved.meta.manifest)
        assertEquals("flac", resolved.meta.container)
        assertEquals("flac", resolved.meta.codec)
        assertEquals(96000, resolved.meta.sampleRate)
        assertEquals(24, resolved.meta.bitDepth)
        assertEquals("96 kHz · FLAC", resolved.meta.quality)
        assertEquals("audio/flac", resolved.meta.contentType)
        assertTrue(resolved.cacheKey.endsWith("-dash-flac"))
        assertFalse(resolved.meta.toString().contains("data:"))

        val tracksReq = http.requests.first { it.url.contains("/v1/tracks/123?") }
        assertEquals("https://api.tidal.com/v1/tracks/123?countryCode=TR", tracksReq.url)
        assertEquals("Bearer cd-access", tracksReq.headers["Authorization"])
        val play = http.requests.last()
        assertTrue(play.url.startsWith("https://api.tidal.com/v1/tracks/123/playbackinfopostpaywall?"))
        assertTrue(play.url.contains("audioquality=HI_RES_LOSSLESS"))
        assertTrue(play.url.contains("playbackmode=STREAM"))
        assertTrue(play.url.contains("assetpresentation=FULL"))
        assertTrue(play.url.contains("countryCode=TR"))
        assertEquals("Bearer hires-access", play.headers["Authorization"])
        assertEquals(5, http.requests.size)
    }

    @Test
    fun jsonBtsFlacIsProxiedAsCdFlac() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(200, trackPlanJson("LOSSLESS", "STEREO"))
        http.enqueueJson(
            200,
            playbackBtsJson("https://cdn.tidal.example/cd/track.flac", codecs = "flac", audioQuality = "LOSSLESS"),
        )

        val resolved = client(http).resolveStream("123", Quality.HIRES) as ResolvedStream.Proxy

        assertEquals("https://cdn.tidal.example/cd/track.flac", resolved.upstreamUrl)
        assertTrue(resolved.headers.isEmpty())
        assertEquals("flac", resolved.meta.format)
        assertEquals("flac", resolved.meta.codec)
        assertEquals("flac", resolved.meta.container)
        assertEquals("none", resolved.meta.manifest)
        assertEquals("CD · FLAC", resolved.meta.quality)
        assertEquals(44100, resolved.meta.sampleRate)
        assertEquals(16, resolved.meta.bitDepth)
        assertEquals("audio/flac", resolved.meta.contentType)
        val play = http.requests.last()
        assertTrue(play.url.contains("audioquality=LOSSLESS"))
        assertEquals("Bearer cd-access", play.headers["Authorization"])
    }

    @Test
    fun aacHighAndLowAreLabelledByTheGrantedTierWithMp4Container() {
        val high = FakeTidalHttp()
        enqueueSession(high)
        high.enqueueJson(200, trackPlanJson("STEREO"))
        high.enqueueJson(200, playbackBtsJson("https://cdn.tidal.example/aac/track.mp4", codecs = "mp4a.40.2", audioQuality = "HIGH"))
        high.enqueue(404, """{"error":"notFound"}""")

        val highResolved = client(high).resolveStream("123", Quality.HIGH) as ResolvedStream.Proxy
        assertEquals("aac", highResolved.meta.format)
        assertEquals("aac", highResolved.meta.codec)
        assertEquals("mp4", highResolved.meta.container)
        assertEquals("AAC 320", highResolved.meta.quality)
        assertEquals(320000, highResolved.meta.bitrate)
        assertEquals(44100, highResolved.meta.sampleRate)
        assertEquals("audio/mp4", highResolved.meta.contentType)
        val highPlay = high.requests.first { it.url.contains("playbackinfopostpaywall") }
        assertTrue(highPlay.url.contains("audioquality=HIGH"))
        assertEquals("Bearer hires-access", highPlay.headers["Authorization"])

        val low = FakeTidalHttp()
        enqueueSession(low)
        low.enqueueJson(200, trackPlanJson("STEREO"))
        low.enqueueJson(200, playbackBtsJson("https://cdn.tidal.example/aac/track-low.mp4", codecs = "mp4a.40.2", audioQuality = "LOW"))

        val lowResolved = client(low).resolveStream("123", Quality.LOW) as ResolvedStream.Proxy
        assertEquals("AAC 96", lowResolved.meta.quality)
        assertEquals(96000, lowResolved.meta.bitrate)
        val lowPlay = low.requests.last()
        assertTrue(lowPlay.url.contains("audioquality=LOW"))
        assertEquals("Bearer cd-access", lowPlay.headers["Authorization"])
    }

    @Test
    fun unknownAudioQualityGetsThePlainAacLabel() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(200, trackPlanJson("DOLBY_ATMOS"))
        http.enqueueJson(200, playbackBtsJson("https://cdn.tidal.example/aac/x.mp4", codecs = "mp4a.40.2", audioQuality = "HIGH"))
        http.enqueue(404, """{"error":"notFound"}""")

        val resolved = client(http).resolveStream("123", Quality.HIGH) as ResolvedStream.Proxy
        // The label follows the response's audioQuality field, not the requested step.
        assertEquals("AAC 320", resolved.meta.quality)
        assertNull(resolved.meta.bitDepth)
    }

    @Test
    fun firstRealFlacWinsEvenWhenABetterRungOnlyYieldsAac() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(200, trackPlanJson("HIRES_LOSSLESS", "LOSSLESS", "STEREO"))
        // Hi-Res rung answers with AAC; CD rung is the first real FLAC.
        http.enqueueJson(200, playbackBtsJson("https://cdn.tidal.example/aac/hi.mp4", codecs = "mp4a.40.2", audioQuality = "HIGH"))
        http.enqueueJson(200, playbackBtsJson("https://cdn.tidal.example/cd/track.flac", codecs = "flac", audioQuality = "LOSSLESS"))

        val resolved = client(http).resolveStream("123", Quality.HIRES) as ResolvedStream.Proxy
        assertEquals("https://cdn.tidal.example/cd/track.flac", resolved.upstreamUrl)
        assertEquals("CD · FLAC", resolved.meta.quality)

        val fallback = FakeTidalHttp()
        enqueueSession(fallback)
        fallback.enqueueJson(200, trackPlanJson("HIRES_LOSSLESS", "LOSSLESS", "STEREO"))
        fallback.enqueueJson(200, playbackBtsJson("https://cdn.tidal.example/aac/hi.mp4", codecs = "mp4a.40.2", audioQuality = "HIGH"))
        fallback.enqueueJson(404, """{"error":"notFound"}""")
        // Hi-Res fallback via OpenAPI trackManifests also comes back empty (non-retryable refusal).
        fallback.enqueueJson(400, """{"errors":[{"code":"CLIENT_NOT_ENTITLED"}]}""")

        val aac = client(fallback).resolveStream("123", Quality.HIRES) as ResolvedStream.Proxy
        assertEquals("https://cdn.tidal.example/aac/hi.mp4", aac.upstreamUrl)
        assertEquals("AAC 320", aac.meta.quality)
    }

    @Test
    fun planAudioModesSkipHiResWhenTrackHasNoHiresMaster() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(200, trackPlanJson("LOSSLESS", "STEREO"))
        http.enqueueJson(200, playbackBtsJson("https://cdn.tidal.example/cd/track.flac", codecs = "flac", audioQuality = "LOSSLESS"))

        client(http).resolveStream("123", Quality.HIRES)
        val play = http.requests.last()
        assertTrue(play.url.contains("audioquality=LOSSLESS"))
        assertEquals(1, http.requests.count { it.url.contains("playbackinfopostpaywall") })
    }

    @Test
    fun trackWithoutLosslessModesFallsToAacSteps() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(200, trackPlanJson("STEREO"))
        http.enqueueJson(200, playbackBtsJson("https://cdn.tidal.example/aac/hi.mp4", codecs = "mp4a.40.2", audioQuality = "HIGH"))
        http.enqueueJson(404, """{"error":"notFound"}""")

        val resolved = client(http).resolveStream("123", Quality.HIRES) as ResolvedStream.Proxy
        assertEquals("AAC 320", resolved.meta.quality)
        val plays = http.requests.filter { it.url.contains("playbackinfopostpaywall") }
        assertEquals(2, plays.size)
        assertTrue(plays[0].url.contains("audioquality=HIGH"))
        assertTrue(plays[1].url.contains("audioquality=LOW"))
    }

    @Test
    fun unknownTrackReturnsNullAndMissingTokenIsSignedOut() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(200, """{"data":[]}""")
        http.enqueue(404, """{"error":"notFound"}""")
        http.enqueue(404, """{"error":"notFound"}""")
        assertNull(client(http).resolveStream("999", Quality.HIRES))

        val untouched = FakeTidalHttp()
        assertServiceException("signed_out") { TidalClient(SecretSource.EMPTY, untouched).resolveStream("1", Quality.HIRES) }
        assertTrue(untouched.requests.isEmpty())

        // Refresh token refused: 400 on the exchange counts as signed out.
        val refused = FakeTidalHttp().apply { enqueueJson(400, """{"error":"invalid_grant"}""") }
        assertServiceException("signed_out") { client(refused).resolveStream("1", Quality.HIRES) }
    }

    @Test
    fun unauthorizedPlaybackRefreshesTheSessionOnceAndRetries() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(200, trackPlanJson("LOSSLESS", "STEREO"))
        http.enqueue(401, "unauthorized")
        // Re-open: token, token, sessions.
        enqueueSession(http)
        http.enqueueJson(200, playbackBtsJson("https://cdn.tidal.example/cd/track.flac", codecs = "flac", audioQuality = "LOSSLESS"))

        val resolved = client(http).resolveStream("123", Quality.LOSSLESS) as ResolvedStream.Proxy
        assertEquals("CD · FLAC", resolved.meta.quality)
        assertEquals(4, http.requests.count { it.url.endsWith("/token") })
        assertEquals(2, http.requests.count { it.url.contains("playbackinfopostpaywall") })
    }

    @Test
    fun persistentUnauthorizedAfterRefreshIsSignedOut() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(200, trackPlanJson("LOSSLESS", "STEREO"))
        http.enqueue(401, "unauthorized")
        enqueueSession(http)
        http.enqueue(401, "unauthorized")
        assertServiceException("signed_out") { client(http).resolveStream("123", Quality.LOSSLESS) }
    }

    @Test
    fun ioFailureBecomesUpstreamErrorAndMissingUrlIsUnavailable() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueue(404, "down")
        http.enqueueFailure(java.io.IOException("boom"))
        assertServiceException("upstream_error") { client(http).resolveStream("123", Quality.LOSSLESS) }

        val noUrl = FakeTidalHttp()
        enqueueSession(noUrl)
        noUrl.enqueueJson(200, trackPlanJson("LOSSLESS", "STEREO"))
        noUrl.enqueueJson(200, playbackBtsJson("", codecs = "flac", audioQuality = "LOSSLESS"))
        // Lossless also tries the OpenAPI FLAC fallback when the standard endpoint has no URL.
        noUrl.enqueue(400, "nothing more")
        assertServiceException("stream_unavailable") { client(noUrl).resolveStream("123", Quality.LOSSLESS) }
    }

    @Test
    fun sessionIsCachedBetweenCallsForTheSameRefreshToken() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(200, trackPlanJson("LOSSLESS", "STEREO"))
        http.enqueueJson(200, playbackBtsJson("https://cdn.tidal.example/a.flac", codecs = "flac", audioQuality = "LOSSLESS"))
        http.enqueueJson(200, trackPlanJson("LOSSLESS", "STEREO"))
        http.enqueueJson(200, playbackBtsJson("https://cdn.tidal.example/b.flac", codecs = "flac", audioQuality = "LOSSLESS"))

        val c = client(http)
        assertNotNull(c.resolveStream("1", Quality.LOSSLESS))
        assertNotNull(c.resolveStream("2", Quality.LOSSLESS))
        assertEquals(1, http.requests.count { it.url == TidalAuth.SESSIONS_URL })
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
