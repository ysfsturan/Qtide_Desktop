package com.qtide.core.sources.tidal

import com.qtide.core.model.SecretSource
import com.qtide.core.util.UrlCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TidalAuthTest {

    @Test
    fun clientPairsAreWellFormedAndDistinct() {
        // A truncated/wrong Hi-Res secret made the Hi-Res exchange fail silently and
        // every Hi-Res rung fell back to the CD token (AAC instead of DASH FLAC).
        assertEquals(16, TidalAuth.CD_ID.length)
        assertEquals(16, TidalAuth.HIRES_ID.length)
        assertEquals(44, TidalAuth.CD_SECRET.length)
        assertEquals(44, TidalAuth.HIRES_SECRET.length)
        assertNotEquals(TidalAuth.CD_ID, TidalAuth.HIRES_ID)
        assertNotEquals(TidalAuth.CD_SECRET, TidalAuth.HIRES_SECRET)
        assertTrue(TidalAuth.HIRES_SECRET.endsWith("="))
        assertTrue(TidalAuth.CD_SECRET.endsWith("="))
        assertEquals("fX2JxdmntZWK0ixT", TidalAuth.HIRES_ID)
    }

    @Test
    fun beginDevicePostsClientAndScopeAndParsesTheCode() {
        val http = FakeTidalHttp()
        http.enqueueJson(
            200,
            """{"deviceCode":"dev-123","userCode":"ABCD-EFGH","verificationUri":"link.tidal.com",
               "verificationUriComplete":"link.tidal.com/ABCD-EFGH?x=1","expiresIn":600,"interval":7}""",
        )

        val login = TidalAuth.beginDevice(http)!!

        assertEquals("dev-123", login.deviceCode)
        assertEquals("ABCD-EFGH", login.userCode)
        assertEquals("link.tidal.com", login.verificationUri)
        assertEquals("https://link.tidal.com/ABCD-EFGH?x=1", login.verificationUriComplete)
        assertEquals("https://link.tidal.com/ABCD-EFGH?x=1", login.link)
        assertEquals(600L, login.expiresIn)
        assertEquals(7L, login.interval)

        val req = http.requests.single()
        assertEquals("POST", req.method)
        assertEquals("https://auth.tidal.com/v1/oauth2/device_authorization", req.url)
        assertEquals("application/x-www-form-urlencoded", req.headers["Content-Type"])
        assertEquals("client_id=${TidalAuth.CD_ID}&scope=r_usr%20w_usr%20w_sub", req.body)
    }

    @Test
    fun beginDeviceDefaultsAndRefusal() {
        val http = FakeTidalHttp()
        http.enqueueJson(200, """{"deviceCode":"d","userCode":"U-1"}""")
        val login = TidalAuth.beginDevice(http)!!
        assertEquals("https://link.tidal.com", login.link)
        assertNull(login.verificationUriComplete)
        assertEquals(300L, login.expiresIn)
        assertEquals(5L, login.interval)

        val refused = FakeTidalHttp().apply { enqueueJson(400, """{"error":"invalid_client"}""") }
        assertNull(TidalAuth.beginDevice(refused))

        val broken = FakeTidalHttp().apply { enqueueJson(200, """{"userCode":"U-1"}""") }
        assertNull(TidalAuth.beginDevice(broken))
    }

    @Test
    fun pollDeviceMapsEveryOAuthState() {
        val http = FakeTidalHttp()
        http.enqueueJson(400, """{"error":"authorization_pending","error_description":"waiting"}""")
        http.enqueueJson(400, """{"error":"slow_down"}""")
        http.enqueueJson(400, """{"error":"expired_token"}""")
        http.enqueueJson(400, """{"error":"access_denied"}""")
        http.enqueueJson(200, """{"access_token":"at","refresh_token":"rt-1","expires_in":7200}""")
        http.enqueueJson(500, """{"error":"server_error"}""")

        assertEquals(DevicePoll.Pending, TidalAuth.pollDevice(http, "dev-123"))
        assertEquals(DevicePoll.SlowDown, TidalAuth.pollDevice(http, "dev-123"))
        assertEquals(DevicePoll.Expired, TidalAuth.pollDevice(http, "dev-123"))
        assertEquals(DevicePoll.Denied, TidalAuth.pollDevice(http, "dev-123"))
        assertEquals(DevicePoll.Ok("rt-1"), TidalAuth.pollDevice(http, "dev-123"))
        val failed = TidalAuth.pollDevice(http, "dev-123") as DevicePoll.Failed
        assertEquals("server_error", failed.reason)

        val poll = http.requests.first()
        assertEquals("POST", poll.method)
        assertEquals("https://auth.tidal.com/v1/oauth2/token", poll.url)
        assertEquals("Basic " + TidalAuth.basic(TidalAuth.CD_ID, TidalAuth.CD_SECRET), poll.headers["Authorization"])
        assertEquals("application/x-www-form-urlencoded", poll.headers["Content-Type"])
        val fields = poll.body.split("&").associate { it.substringBefore('=') to UrlCodec.percentDecode(it.substringAfter('='), false) }
        assertEquals(TidalAuth.CD_ID, fields["client_id"])
        assertEquals("dev-123", fields["device_code"])
        assertEquals(TidalAuth.DEVICE_GRANT, fields["grant_type"])
        assertEquals("r_usr w_usr w_sub", fields["scope"])
        assertFalse(poll.body.contains("rt-1"))
    }

    @Test
    fun exchangeUsesBasicAuthAndRefreshGrant() {
        val http = FakeTidalHttp()
        http.enqueueJson(200, tokenJson("hires-access"))

        val token = TidalAuth.exchange(http, "rt-1", TidalAuth.HIRES_ID, TidalAuth.HIRES_SECRET)

        assertEquals("hires-access", token)
        val req = http.requests.single()
        assertEquals("https://auth.tidal.com/v1/oauth2/token", req.url)
        assertEquals("Basic " + TidalAuth.basic(TidalAuth.HIRES_ID, TidalAuth.HIRES_SECRET), req.headers["Authorization"])
        assertEquals("application/x-www-form-urlencoded", req.headers["Content-Type"])
        val fields = req.body.split("&").associate { it.substringBefore('=') to UrlCodec.percentDecode(it.substringAfter('='), false) }
        assertEquals(TidalAuth.HIRES_ID, fields["client_id"])
        assertEquals("rt-1", fields["refresh_token"])
        assertEquals("refresh_token", fields["grant_type"])
        assertEquals("r_usr+w_usr+w_sub", fields["scope"])

        val refused = FakeTidalHttp().apply { enqueueJson(400, """{"error":"invalid_grant"}""") }
        assertNull(TidalAuth.exchange(refused, "bad", TidalAuth.CD_ID, TidalAuth.CD_SECRET))
    }

    @Test
    fun openExchangesBothClientsAndReadsCountry() {
        val http = FakeTidalHttp()
        enqueueSession(http, country = "DE")

        val session = TidalAuth.open(http, "rt-1")!!

        assertEquals("cd-access", session.accessToken)
        assertEquals("hires-access", session.hiresToken)
        assertEquals("DE", session.country)
        assertEquals("hires-access", session.tokenFor("HI_RES_LOSSLESS"))
        assertEquals("hires-access", session.tokenFor("HIGH"))
        assertEquals("cd-access", session.tokenFor("LOSSLESS"))
        assertEquals("cd-access", session.tokenFor("LOW"))

        val tokenRequests = http.requests.filter { it.url.endsWith("/token") }
        assertEquals(2, tokenRequests.size)
        assertTrue(tokenRequests[0].headers["Authorization"]!!.contains(TidalAuth.basic(TidalAuth.CD_ID, TidalAuth.CD_SECRET)))
        assertTrue(tokenRequests[1].headers["Authorization"]!!.contains(TidalAuth.basic(TidalAuth.HIRES_ID, TidalAuth.HIRES_SECRET)))
        val sessions = http.requests.last()
        assertEquals("https://api.tidal.com/v1/sessions", sessions.url)
        assertEquals("Bearer cd-access", sessions.headers["Authorization"])
    }

    @Test
    fun openFallsBackToCdTokenWhenHiresExchangeFailsAndDefaultsCountry() {
        val http = FakeTidalHttp()
        http.enqueueJson(200, tokenJson("cd-access"))
        http.enqueueJson(400, """{"error":"invalid_client"}""")
        http.enqueueJson(200, """{"userId":1}""")

        val session = TidalAuth.open(http, "rt-1")!!

        assertEquals("cd-access", session.accessToken)
        assertEquals("cd-access", session.hiresToken)
        assertEquals("US", session.country)
    }

    @Test
    fun openReturnsNullWhenRefreshTokenIsRefusedOrEmpty() {
        val untouched = FakeTidalHttp()
        assertNull(TidalAuth.open(untouched, "   "))
        assertTrue(untouched.requests.isEmpty())

        val refused = FakeTidalHttp().apply { enqueueJson(400, """{"error":"invalid_grant"}""") }
        assertNull(TidalAuth.open(refused, "expired"))

        val noSessions = FakeTidalHttp().apply {
            enqueueJson(200, tokenJson("cd"))
            enqueueJson(200, tokenJson("hires"))
            enqueue(401, "unauthorized")
        }
        assertNull(TidalAuth.open(noSessions, "rt"))
    }

    @Test
    fun verifyReadsTokenFromSecretSource() {
        val http = FakeTidalHttp()
        enqueueSession(http, country = "TR")
        val info = TidalAuth.verify(SecretSource.of(mapOf(SecretSource.TIDAL_REFRESH_TOKEN to "rt-1")), http)!!
        assertEquals("TR", info.country)
        assertEquals("Hi-Res · Lossless · Dolby Atmos", info.qualitySummary)
        assertNull(info.plan)
        assertNull(info.displayName)

        val untouched = FakeTidalHttp()
        assertNull(TidalAuth.verify(SecretSource.EMPTY, untouched))
        assertTrue(untouched.requests.isEmpty())
        assertNotNull(http.requests)
    }
}
