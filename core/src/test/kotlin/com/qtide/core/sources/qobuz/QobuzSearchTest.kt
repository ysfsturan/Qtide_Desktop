package com.qtide.core.sources.qobuz

import com.qtide.core.model.Quality
import com.qtide.core.model.SecretSource
import com.qtide.core.model.ServiceException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class QobuzSearchTest {

    private val token = "test-user-token"
    private val secretSource = SecretSource.of(mapOf(SecretSource.QOBUZ_USER_TOKEN to token))

    @Test
    fun mapsQobuzTracksToCandidatesAndSendsSignedHeaders() {
        val http = FakeHttpClient()
        http.enqueueJson(
            200,
            """
            {"tracks":{"items":[
              {"id":123,"title":"One More Time","performer":{"name":"Daft Punk"},
               "album":{"title":"Discovery","artist":{"name":"Daft Punk"}},
               "duration":320,"isrc":"GB123","image":{"large":"https://img.example/a.jpg"},
               "maximum_bit_depth":24,"maximum_sampling_rate":96},
              {"id":"456","title":"Fallback Artist","album":{"title":"Album B","artist":{"name":"Album Artist"}},
               "duration":"215"},
              {"id":457,"title":"Album Art","performer":{"name":"Artist C"},
               "album":{"title":"Album C","image":{"small":"http://static.qobuz.com/images/covers/s.jpg"}},
               "duration":200,"parental_warning":true,"maximum_bit_depth":16,"maximum_sampling_rate":44100},
              {"title":"missing id"}
            ]}}
            """.trimIndent(),
        )
        val client = QobuzClient(secretSource, http)

        val tracks = client.search("Daft Punk", Quality.HIRES)

        assertEquals(3, tracks.size)
        assertEquals("123", tracks[0].id)
        assertEquals("One More Time", tracks[0].title)
        assertEquals("Daft Punk", tracks[0].artist)
        assertEquals("Discovery", tracks[0].album)
        assertEquals(320.0, tracks[0].durationSec!!, 0.0)
        assertEquals("GB123", tracks[0].isrc)
        assertEquals("https://img.example/a.jpg", tracks[0].artworkUrl)
        assertEquals("HIRES", tracks[0].audioQuality)
        assertEquals("flac", tracks[0].format)
        assertEquals(24, tracks[0].bitDepth)
        assertEquals(96000, tracks[0].sampleRate)
        assertNull(tracks[0].explicit)
        assertEquals("456", tracks[1].id)
        assertEquals("Album Artist", tracks[1].artist)
        assertEquals("Album B", tracks[1].album)
        assertEquals(215.0, tracks[1].durationSec!!, 0.0)
        assertNull(tracks[1].artworkUrl)
        assertNull(tracks[1].audioQuality)
        assertEquals("flac", tracks[1].format)
        assertNull(tracks[1].bitDepth)

        // Album image fallback, smaller size, https upgrade and CD-quality metadata.
        val third = tracks[2]
        assertEquals("https://static.qobuz.com/images/covers/s.jpg", third.artworkUrl)
        assertEquals("LOSSLESS", third.audioQuality)
        assertEquals(16, third.bitDepth)
        assertEquals(44100, third.sampleRate)
        assertEquals(true, third.explicit)

        val request = http.requests.single()
        assertTrue(request.url.startsWith("https://www.qobuz.com/api.json/0.2/track/search?"))
        assertTrue(request.url.contains("query=Daft%20Punk"))
        assertTrue(request.url.contains("limit=20"))
        assertTrue(request.url.contains("app_id=798273057"))
        assertEquals(token, request.headers["X-User-Auth-Token"])
        assertEquals("798273057", request.headers["X-App-Id"])
    }

    @Test
    fun customAppPairOverridesAppIdAndHeader() {
        val http = FakeHttpClient()
        http.enqueueJson(200, """{"tracks":{"items":[]}}""")
        val client = QobuzClient(
            SecretSource.of(
                mapOf(
                    SecretSource.QOBUZ_USER_TOKEN to token,
                    SecretSource.QOBUZ_APP_PAIR to "custom-id:custom-secret",
                ),
            ),
            http,
        )

        assertTrue(client.search("x", Quality.LOSSLESS).isEmpty())
        val request = http.requests.single()
        assertTrue(request.url.contains("app_id=custom-id"))
        assertTrue(!request.url.contains("custom-secret"))
        assertEquals("custom-id", request.headers["X-App-Id"])
    }

    @Test
    fun missingTokenIsSignedOutWithoutNetworkCall() {
        val http = FakeHttpClient()
        val client = QobuzClient(SecretSource.EMPTY, http)
        try {
            client.search("x", Quality.HIRES)
            fail("expected signed_out")
        } catch (e: ServiceException) {
            assertEquals("signed_out", e.code)
        }
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun httpErrorsMapToServiceExceptionCodesWithoutLeakingToken() {
        val http401 = FakeHttpClient().apply { enqueue(401, "unauthorized") }
        assertServiceException("signed_out") {
            QobuzClient(secretSource, http401).search("x", Quality.HIRES)
        }

        val http429 = FakeHttpClient().apply { enqueue(429, "slow down", mapOf("Retry-After" to "7")) }
        try {
            QobuzClient(secretSource, http429).search("x", Quality.HIRES)
            fail("expected rate_limited")
        } catch (e: ServiceException) {
            assertEquals("rate_limited", e.code)
            assertEquals(429, e.httpStatus)
            assertEquals(7, e.retryAfterSeconds)
        }

        val http500 = FakeHttpClient().apply { enqueue(500, "server error echoing $token") }
        try {
            QobuzClient(secretSource, http500).search("x", Quality.HIRES)
            fail("expected upstream_error")
        } catch (e: ServiceException) {
            assertEquals("upstream_error", e.code)
            assertEquals(502, e.httpStatus)
            assertTrue(!e.message.orEmpty().contains(token))
            assertTrue(!e.toString().contains(token))
        }

        val badJson = FakeHttpClient().apply { enqueue(200, "not json $token") }
        assertServiceException("upstream_error") {
            QobuzClient(secretSource, badJson).search("x", Quality.HIRES)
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
