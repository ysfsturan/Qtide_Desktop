package com.qtide.core.sources.deezer

import com.qtide.core.model.SecretSource
import com.qtide.core.util.Hash
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class DeezerAuthTest {

    private val email = "ada@example.com"
    private val password = "Sup3rSecret!pw"

    @Test
    fun loginWalksAuthSidUserAuthAndArlCalls() {
        val http = FakeDeezerHttp()
        http.enqueue(200, "", mapOf("Set-Cookie" to "sid=abc123; Path=/; HttpOnly"))
        http.enqueueJson(200, """{"access_token":"access-tok"}""")
        http.enqueueJson(200, """{"results":"$TEST_ARL"}""")

        val result = DeezerAuth.login(email, password, http)

        assertEquals(DeezerLoginResult.Ok(TEST_ARL), result)
        assertEquals(3, http.requests.size)

        val auth = http.requests[0]
        assertEquals("GET", auth.method)
        assertEquals("https://connect.deezer.com/oauth/auth.php", auth.url)
        assertTrue(auth.headers["User-Agent"].orEmpty().contains("Chrome/124"))

        val userAuth = http.requests[1]
        assertEquals("GET", userAuth.method)
        assertTrue(userAuth.url.startsWith("https://connect.deezer.com/oauth/user_auth.php?"))
        val passwordMd5 = Hash.md5Hex(password)
        val expectedHash = Hash.md5Hex(DeezerAuth.APP_ID + email + passwordMd5 + DeezerAuth.APP_SALT)
        assertTrue(userAuth.url.contains("app_id=447462"))
        assertTrue(userAuth.url.contains("login=ada%40example.com"))
        assertTrue(userAuth.url.contains("password=$passwordMd5"))
        assertTrue(userAuth.url.contains("hash=$expectedHash"))
        assertEquals("sid=abc123", userAuth.headers["Cookie"])

        val arl = http.requests[2]
        assertTrue(arl.url.startsWith("https://www.deezer.com/ajax/gw-light.php?"))
        assertTrue(arl.url.contains("api_token=null"))
        assertTrue(arl.url.contains("method=user.getArl"))
        assertTrue(arl.url.contains("cid="))
        assertEquals("Bearer access-tok", arl.headers["Authorization"])
        assertEquals("sid=abc123", arl.headers["Cookie"])
        assertEquals("https://connect.deezer.com", arl.headers["Origin"])
        assertEquals("https://connect.deezer.com/", arl.headers["Referer"])

        // Never the plaintext password anywhere in requests or recorded data.
        for (r in http.requests) {
            assertFalse(r.url.contains(password))
            assertFalse(r.body.contains(password))
            assertFalse(r.headers.values.any { it.contains(password) })
        }
    }

    @Test
    fun wrongPasswordFailsWithoutLeakingPasswordOrHash() {
        val http = FakeDeezerHttp()
        http.enqueue(200, "", mapOf("Set-Cookie" to "sid=abc123; Path=/"))
        http.enqueueJson(
            200,
            """{"error":{"type":"Exception","message":"authenticate user failed","code":160}}""",
        )

        val result = DeezerAuth.login(email, password, http)

        assertTrue(result is DeezerLoginResult.Failed)
        val failed = result as DeezerLoginResult.Failed
        assertEquals(DeezerFailure.BAD_CREDENTIALS, failed.reason)
        assertEquals("Incorrect email or password.", failed.message)
        assertEquals(DeezerLoginStage.PASSWORD_CHECK, failed.stage)
        assertEquals("160", failed.code)
        assertFalse(failed.message.contains("authenticate user failed"))
        assertFalse(failed.message.contains(password))
        assertFalse(failed.message.contains(Hash.md5Hex(password)))
    }

    @Test
    fun missingSidCaptchaHttpFailuresAndBadArlBecomeUserSafeMessages() {
        val noSid = FakeDeezerHttp().apply { enqueue(200, "") }
        val noSidResult = DeezerAuth.login(email, password, noSid) as DeezerLoginResult.Failed
        assertEquals(DeezerLoginStage.AUTH_PAGE, noSidResult.stage)
        assertTrue(noSidResult.webFallbackSuggested)
        assertEquals(1, noSid.requests.size)

        val captcha = FakeDeezerHttp().apply {
            enqueue(200, "", mapOf("Set-Cookie" to "sid=s1"))
            enqueueJson(200, """{"error":{"message":"Please complete the captcha"}}""")
        }
        val captchaResult = DeezerAuth.login(email, password, captcha) as DeezerLoginResult.Failed
        assertEquals(DeezerFailure.CAPTCHA, captchaResult.reason)
        assertTrue(captchaResult.message.contains("captcha"))
        assertTrue(captchaResult.message.contains("ARL"))
        assertEquals(DeezerLoginStage.PASSWORD_CHECK, captchaResult.stage)
        assertTrue(captchaResult.captcha)
        assertTrue(captchaResult.webFallbackSuggested)

        val refused = FakeDeezerHttp().apply {
            enqueue(200, "", mapOf("Set-Cookie" to "sid=s1"))
            enqueue(403, "forbidden")
        }
        val refusedResult = DeezerAuth.login(email, password, refused) as DeezerLoginResult.Failed
        assertEquals(DeezerFailure.BAD_CREDENTIALS, refusedResult.reason)
        assertEquals("Incorrect email or password.", refusedResult.message)
        assertEquals("403", refusedResult.code)
        assertFalse(refusedResult.message.contains(password))

        val noArl = FakeDeezerHttp().apply {
            enqueue(200, "", mapOf("Set-Cookie" to "sid=s1"))
            enqueueJson(200, """{"access_token":"t"}""")
            enqueueJson(200, """{"results":"too-short"}""")
        }
        val noArlResult = DeezerAuth.login(email, password, noArl) as DeezerLoginResult.Failed
        assertEquals(DeezerLoginStage.ARL_FETCH, noArlResult.stage)
        assertTrue(noArlResult.webFallbackSuggested)
    }

    @Test
    fun loginReportsEachStageAndHardenedHeaders() {
        val stages = ArrayList<DeezerLoginStage>()
        val http = FakeDeezerHttp()
        http.enqueue(200, "", mapOf("Set-Cookie" to "sid=abc123; Path=/"))
        http.enqueueJson(200, """{"access_token":"access-tok"}""")
        http.enqueueJson(200, """{"results":"$TEST_ARL"}""")

        val result = DeezerAuth.login(email, password, http) { stages += it }

        assertTrue(result is DeezerLoginResult.Ok)
        assertEquals(
            listOf(DeezerLoginStage.AUTH_PAGE, DeezerLoginStage.PASSWORD_CHECK, DeezerLoginStage.ARL_FETCH),
            stages,
        )
        val auth = http.requests[0]
        assertTrue(auth.headers["Accept"].orEmpty().contains("text/html"))
        assertEquals("tr-TR,tr;q=0.9,en;q=0.8", auth.headers["Accept-Language"])
        assertEquals("tr-TR,tr;q=0.9,en;q=0.8", http.requests[1].headers["Accept-Language"])
        assertEquals("tr-TR,tr;q=0.9,en;q=0.8", http.requests[2].headers["Accept-Language"])
    }

    @Test
    fun multipleCookiesAndUppercaseSidAreForwardedToLaterStages() {
        val http = FakeDeezerHttp()
        http.enqueue(
            200, "", mapOf(
                "Set-Cookie" to "SID=s-secret; Path=/; HttpOnly, dzr_uniq_id=uniq-1; Expires=Wed, 21 Oct 2026 07:28:00 GMT; Path=/, _abck=akamai-1; Domain=.deezer.com; Path=/, bm_sz=bm-1; Domain=.deezer.com; Path=/",
            ),
        )
        http.enqueueJson(
            200, """{"access_token":"access-tok"}""",
            mapOf("Set-Cookie" to "sid2=extra-2; Path=/, dzr_uniq_id=uniq-updated; Path=/"),
        )
        http.enqueueJson(200, """{"results":"$TEST_ARL"}""")

        val result = DeezerAuth.login(email, password, http)

        assertTrue(result is DeezerLoginResult.Ok)
        val secondCookie = http.requests[1].headers["Cookie"].orEmpty()
        assertTrue(secondCookie.contains("sid=s-secret"))
        assertTrue(secondCookie.contains("dzr_uniq_id=uniq-1"))
        assertTrue(secondCookie.contains("_abck=akamai-1"))
        assertTrue(secondCookie.contains("bm_sz=bm-1"))
        assertFalse(secondCookie.contains("Path"))
        assertFalse(secondCookie.contains("Expires"))
        val thirdCookie = http.requests[2].headers["Cookie"].orEmpty()
        assertTrue(thirdCookie.contains("sid=s-secret"))
        assertTrue(thirdCookie.contains("dzr_uniq_id=uniq-updated"))
        assertTrue(thirdCookie.contains("_abck=akamai-1"))
        assertTrue(thirdCookie.contains("bm_sz=bm-1"))
        assertTrue(thirdCookie.contains("sid2=extra-2"))
        assertEquals("Bearer access-tok", http.requests[2].headers["Authorization"])
    }

    @Test
    fun authPageChallengeAndRateLimitAreMapped() {
        val challenge = FakeDeezerHttp().apply { enqueue(200, "<html><body>Verify you are human</body></html>") }
        val challengeResult = DeezerAuth.login(email, password, challenge) as DeezerLoginResult.Failed
        assertEquals(DeezerLoginStage.AUTH_PAGE, challengeResult.stage)
        assertTrue(challengeResult.captcha)
        assertTrue(challengeResult.webFallbackSuggested)
        assertEquals(DeezerFailure.BOT_CHALLENGE, challengeResult.reason)
        assertTrue(challengeResult.message.contains("verification"))
        assertEquals(1, challenge.requests.size)

        val limited = FakeDeezerHttp().apply { enqueue(429, "slow down") }
        val limitedResult = DeezerAuth.login(email, password, limited) as DeezerLoginResult.Failed
        assertEquals(DeezerLoginStage.AUTH_PAGE, limitedResult.stage)
        assertEquals("429", limitedResult.code)
        assertTrue(limitedResult.retryable)
        assertEquals(DeezerFailure.RATE_LIMITED, limitedResult.reason)
        assertTrue(limitedResult.message.contains("too many attempts"))
    }

    @Test
    fun passwordErrorCodesAreMappedWithoutRawEnglish() {
        val hashError = FakeDeezerHttp().apply {
            enqueue(200, "", mapOf("Set-Cookie" to "sid=s1"))
            enqueueJson(200, """{"error":{"type":"Exception","message":"wrong hash !","code":150}}""")
        }
        val hashResult = DeezerAuth.login(email, password, hashError) as DeezerLoginResult.Failed
        assertEquals(DeezerLoginStage.PASSWORD_CHECK, hashResult.stage)
        assertEquals("150", hashResult.code)
        assertTrue(hashResult.webFallbackSuggested)
        assertFalse(hashResult.message.contains("wrong hash"))

        val unknownCode = FakeDeezerHttp().apply {
            enqueue(200, "", mapOf("Set-Cookie" to "sid=s1"))
            enqueueJson(200, """{"error":{"message":"some internal failure text","code":199}}""")
        }
        val unknownResult = DeezerAuth.login(email, password, unknownCode) as DeezerLoginResult.Failed
        assertEquals("199", unknownResult.code)
        assertFalse(unknownResult.message.contains("some internal failure text"))

        val captcha = FakeDeezerHttp().apply {
            enqueue(200, "", mapOf("Set-Cookie" to "sid=s1"))
            enqueueJson(200, """{"error":{"message":"captcha required","code":4}}""")
        }
        val captchaResult = DeezerAuth.login(email, password, captcha) as DeezerLoginResult.Failed
        assertTrue(captchaResult.captcha)
        assertTrue(captchaResult.webFallbackSuggested)
        assertEquals(DeezerLoginStage.PASSWORD_CHECK, captchaResult.stage)
    }

    @Test
    fun stepThreeErrorOrBadShapeFailsAtArlFetch() {
        val errorWithNullResults = FakeDeezerHttp().apply {
            enqueue(200, "", mapOf("Set-Cookie" to "sid=s1"))
            enqueueJson(200, """{"access_token":"t"}""")
            enqueueJson(200, """{"error":{"code":700,"message":"something"},"results":null}""")
        }
        val errorResult = DeezerAuth.login(email, password, errorWithNullResults) as DeezerLoginResult.Failed
        assertEquals(DeezerLoginStage.ARL_FETCH, errorResult.stage)
        assertEquals("700", errorResult.code)
        assertTrue(errorResult.webFallbackSuggested)
        assertFalse(errorResult.message.contains("something"))

        val errorWithResults = FakeDeezerHttp().apply {
            enqueue(200, "", mapOf("Set-Cookie" to "sid=s1"))
            enqueueJson(200, """{"access_token":"t"}""")
            enqueueJson(200, """{"error":{"code":700},"results":"$TEST_ARL"}""")
        }
        assertTrue(DeezerAuth.login(email, password, errorWithResults) is DeezerLoginResult.Failed)

        val badShape = FakeDeezerHttp().apply {
            enqueue(200, "", mapOf("Set-Cookie" to "sid=s1"))
            enqueueJson(200, """{"access_token":"t"}""")
            enqueueJson(200, """{"results":"zzzz$TEST_ARL"}""")
        }
        val bad = DeezerAuth.login(email, password, badShape) as DeezerLoginResult.Failed
        assertEquals(DeezerLoginStage.ARL_FETCH, bad.stage)
    }

    @Test
    fun redirectChainCollectsCookiesAndNeverForwardsAuthorizationCrossHost() {
        val http = FakeDeezerHttp()
        // Stage 1: relative hop to same host, then final 200 with all cookies.
        http.enqueue(302, "", mapOf("Location" to "/oauth/auth-hop.php", "Set-Cookie" to "hop=1; Path=/"))
        http.enqueue(302, "", mapOf("Location" to "https://connect.deezer.com/oauth/auth.php?x=1", "Set-Cookie" to "SID=s1; Path=/"))
        http.enqueue(200, "", mapOf("Set-Cookie" to "_abck=abc; Domain=.deezer.com; Path=/"))
        // Stage 2: success.
        http.enqueueJson(200, """{"access_token":"access-tok"}""", mapOf("Set-Cookie" to "dzr_uniq_id=u1; Path=/"))
        // Stage 3: redirect to another deezer host — Authorization must be dropped there.
        http.enqueue(302, "", mapOf("Location" to "https://other.deezer.com/oauth/arl", "Set-Cookie" to "bm_sz=b1; Path=/"))
        http.enqueueJson(200, """{"results":"$TEST_ARL"}""")

        val result = DeezerAuth.login(email, password, http)

        assertTrue(result is DeezerLoginResult.Ok)
        assertEquals(6, http.requests.size)
        val hop = http.requests[0]
        assertEquals("https://connect.deezer.com/oauth/auth.php", hop.url)
        assertEquals("https://connect.deezer.com/oauth/auth-hop.php", http.requests[1].url)
        assertTrue(http.requests[2].url.startsWith("https://connect.deezer.com/oauth/auth.php?x=1"))
        assertTrue(http.requests[3].headers["Cookie"].orEmpty().contains("hop=1"))
        assertTrue(http.requests[3].headers["Cookie"].orEmpty().contains("sid=s1"))
        assertTrue(http.requests[3].headers["Cookie"].orEmpty().contains("_abck=abc"))
        val crossHost = http.requests[5]
        assertEquals("https://other.deezer.com/oauth/arl", crossHost.url)
        assertNull(crossHost.headers["Authorization"])
        val crossCookie = crossHost.headers["Cookie"].orEmpty()
        assertTrue(crossCookie.contains("sid=s1"))
        assertTrue(crossCookie.contains("dzr_uniq_id=u1"))
        assertTrue(crossCookie.contains("bm_sz=b1"))
    }

    @Test
    fun redirectsAreLimitedToThreeHttpsDeezerHops() {
        val tooMany = FakeDeezerHttp().apply {
            repeat(4) { i ->
                enqueue(302, "", mapOf("Location" to "/oauth/hop$i.php"))
            }
        }
        val tooManyResult = DeezerAuth.login(email, password, tooMany) as DeezerLoginResult.Failed
        assertEquals(DeezerLoginStage.AUTH_PAGE, tooManyResult.stage)
        assertEquals(4, tooMany.requests.size)

        val foreign = FakeDeezerHttp().apply {
            enqueue(302, "", mapOf("Location" to "https://evil.example/steal"))
        }
        val foreignResult = DeezerAuth.login(email, password, foreign) as DeezerLoginResult.Failed
        assertEquals(DeezerLoginStage.AUTH_PAGE, foreignResult.stage)
        assertEquals(1, foreign.requests.size)

        val plain = FakeDeezerHttp().apply {
            enqueue(302, "", mapOf("Location" to "http://connect.deezer.com/oauth/auth.php"))
        }
        val plainResult = DeezerAuth.login(email, password, plain) as DeezerLoginResult.Failed
        assertEquals(DeezerLoginStage.AUTH_PAGE, plainResult.stage)
        assertEquals(1, plain.requests.size)
    }

    @Test
    fun ioFailuresMapToStagedSafeFailures() {
        val dns = FakeDeezerHttp().apply { enqueueFailure(UnknownHostException("connect.deezer.com")) }
        val dnsResult = DeezerAuth.login(email, password, dns) as DeezerLoginResult.Failed
        assertEquals(DeezerLoginStage.AUTH_PAGE, dnsResult.stage)
        assertTrue(dnsResult.retryable)
        assertTrue(dnsResult.webFallbackSuggested)
        assertEquals("UnknownHostException", dnsResult.exception)
        assertTrue(dnsResult.message.contains("Deeza sign-in server"))
        assertFalse(dnsResult.message.contains("deezer.com"))
        assertFalse(dnsResult.message.contains(password))

        val timeout = FakeDeezerHttp().apply {
            enqueue(200, "", mapOf("Set-Cookie" to "sid=s1"))
            enqueueFailure(SocketTimeoutException("slow"))
        }
        val timeoutResult = DeezerAuth.login(email, password, timeout) as DeezerLoginResult.Failed
        assertEquals(DeezerLoginStage.PASSWORD_CHECK, timeoutResult.stage)
        assertTrue(timeoutResult.retryable)
        assertEquals("SocketTimeoutException", timeoutResult.exception)
        assertEquals(DeezerFailure.TIMEOUT, timeoutResult.reason)
        assertTrue(timeoutResult.message.contains("timed out"))

        val connect = FakeDeezerHttp().apply { enqueueFailure(ConnectException("refused")) }
        val connectResult = DeezerAuth.login(email, password, connect) as DeezerLoginResult.Failed
        assertTrue(connectResult.retryable)
        assertEquals("ConnectException", connectResult.exception)

        val other = FakeDeezerHttp().apply { enqueueFailure(IOException("secret-detail")) }
        val otherResult = DeezerAuth.login(email, password, other) as DeezerLoginResult.Failed
        assertFalse(otherResult.message.contains("secret-detail"))
        assertEquals("IOException", otherResult.exception)
    }

    @Test
    fun failedMessagesNeverContainSecrets() {
        val cases = listOf(
            FakeDeezerHttp().apply { enqueue(200, "", mapOf("Set-Cookie" to "sid=s-secret")) ; enqueueJson(200, """{"error":{"message":"bad","code":160}}""") },
            FakeDeezerHttp().apply { enqueue(200, "", mapOf("Set-Cookie" to "sid=s-secret")) ; enqueueJson(200, """{"access_token":"access-tok"}""") ; enqueueJson(200, """{"error":{"code":700},"results":"$TEST_ARL"}""") },
            FakeDeezerHttp().apply { enqueue(200, "<html>challenge</html>") },
        )
        for (case in cases) {
            val failed = DeezerAuth.login(email, password, case) as DeezerLoginResult.Failed
            val message = failed.message
            assertFalse(message.contains(password))
            assertFalse(message.contains(Hash.md5Hex(password)))
            assertFalse(message.contains(Hash.md5Hex(DeezerAuth.APP_ID + email + Hash.md5Hex(password) + DeezerAuth.APP_SALT)))
            assertFalse(message.contains("access-tok"))
            assertFalse(message.contains("s-secret"))
            assertFalse(message.contains(TEST_ARL))
            assertFalse(message.contains("sid="))
        }
        val http = FakeDeezerHttp()
        http.enqueue(200, "", mapOf("Set-Cookie" to "sid=s-secret"))
        http.enqueueJson(200, """{"access_token":"access-tok"}""")
        http.enqueueJson(200, """{"results":"$TEST_ARL"}""")
        DeezerAuth.login(email, password, http)
        for (request in http.requests) {
            assertFalse(request.url.contains(password))
        }
    }

    @Test
    fun cookieJarParsesAttributesAndCaseInsensitiveSid() {
        val jar = DeezerCookieJar()
        jar.absorbJoined(
            "SID=abc123; Path=/; HttpOnly, dzr_uniq_id=u1; Expires=Wed, 21 Oct 2026 07:28:00 GMT; Path=/, _abck=a1; Domain=.deezer.com; SameSite=None; Secure, bm_sz=b1; Max-Age=3600",
        )
        assertEquals("abc123", jar.sid())
        assertEquals(
            "sid=abc123; dzr_uniq_id=u1; _abck=a1; bm_sz=b1",
            jar.header(),
        )
        assertTrue(jar.names().none { it in setOf("path", "expires", "domain", "samesite", "secure", "max-age", "httponly") })
        assertFalse(jar.header().contains("Expires"))

        val empty = DeezerCookieJar()
        assertNull(empty.sid())
        assertEquals("", empty.header())

        val noSid = DeezerCookieJar()
        noSid.absorbJoined("dzr_uniq_id=u1; Path=/, _abck=a1")
        assertNull(noSid.sid())
        assertTrue(noSid.has("_abck"))
        noSid.absorbJoined("sid=late; Path=/")
        assertEquals("late", noSid.sid())
    }

    @Test
    fun openParsesSessionAndOptions() {
        val http = FakeDeezerHttp()
        http.enqueueJson(200, userDataJson(offer = "Deezer HiFi", country = "TR", who = "Ada"))

        val opened = DeezerAuth.open(TEST_ARL, http) as DeezerOpen.Ok
        val session = opened.session
        assertEquals("csrf-1", session.apiToken)
        assertEquals("sid-1", session.sid)
        assertEquals("HiFi", session.plan)
        assertEquals("TR", session.country)
        assertEquals("Ada", session.who)
        assertEquals("license-token", session.licenseToken)
        assertTrue(session.canLossless)
        assertTrue(session.canStream)

        val req = http.requests.single()
        assertEquals("POST", req.method)
        assertTrue(req.url.startsWith("https://www.deezer.com/ajax/gw-light.php?"))
        assertTrue(req.url.contains("method=deezer.getUserData"))
        assertTrue(req.url.contains("api_token=null"))
        assertEquals("arl=$TEST_ARL", req.headers["Cookie"])
        assertEquals("application/json", req.headers["Content-Type"])
        assertEquals("https://www.deezer.com", req.headers["Origin"])
        assertEquals("{}", req.body)
    }

    @Test
    fun guestAndUnauthorizedArlAreSignedOut() {
        val guestHttp = FakeDeezerHttp()
        guestHttp.enqueueJson(200, userDataJson(userId = 0, offer = "Deezer Free", streaming = false))
        val guest = DeezerAuth.open(TEST_ARL, guestHttp) as DeezerOpen.Failed
        assertTrue(guest.signedOut)
        assertFalse(guest.reason.contains(TEST_ARL))

        val http401 = FakeDeezerHttp().apply { enqueue(401, "unauthorized") }
        val unauthorized = DeezerAuth.open(TEST_ARL, http401) as DeezerOpen.Failed
        assertTrue(unauthorized.signedOut)

        val http500 = FakeDeezerHttp().apply { enqueue(500, "boom") }
        val failed = DeezerAuth.open(TEST_ARL, http500) as DeezerOpen.Failed
        assertFalse(failed.signedOut)

        val errors = FakeDeezerHttp().apply {
            enqueueJson(200, """{"error":{"DATA_ERROR":"bad token"},"results":null}""")
        }
        val refused = DeezerAuth.open(TEST_ARL, errors) as DeezerOpen.Failed
        assertFalse(refused.signedOut)
        assertEquals("bad token", refused.refusal)
    }

    @Test
    fun verifyMapsSessionToAccountInfo() {
        val http = FakeDeezerHttp()
        http.enqueueJson(200, userDataJson(who = "Ada", offer = "Deezer HiFi", country = "TR"))
        val source = SecretSource.of(mapOf(SecretSource.DEEZER_ARL to TEST_ARL))

        val info = DeezerAuth.verify(source, http)!!

        assertEquals("Ada", info.displayName)
        assertEquals("HiFi", info.plan)
        assertEquals("TR", info.country)
        assertEquals("Lossless", info.qualitySummary)
    }

    @Test
    fun verifyReturnsNullWithoutArlOrForGuest() {
        val untouched = FakeDeezerHttp()
        assertNull(DeezerAuth.verify(SecretSource.EMPTY, untouched))
        assertNull(DeezerAuth.verify(SecretSource.of(mapOf(SecretSource.DEEZER_ARL to " ")), untouched))
        assertTrue(untouched.requests.isEmpty())

        val guest = FakeDeezerHttp().apply { enqueueJson(200, userDataJson(userId = 0)) }
        assertNull(DeezerAuth.verify(SecretSource.of(mapOf(SecretSource.DEEZER_ARL to TEST_ARL)), guest))
    }

    @Test
    fun licenceSendsFullStripeRequestAndParsesUrlOrErrors() {
        val http = FakeDeezerHttp()
        http.enqueueJson(200, licenceUrlJson("https://f-cdnt-stream.dzcdn.net/media/x/f.flac"))
        val ok = DeezerAuth.licence(http, "license-token", "track-token", "FLAC")
        assertEquals(DeezerLicence.Ok("https://f-cdnt-stream.dzcdn.net/media/x/f.flac"), ok)
        val req = http.requests.single()
        assertEquals("POST", req.method)
        assertEquals("https://media.deezer.com/v1/get_url", req.url)
        assertEquals("application/json", req.headers["Content-Type"])
        assertEquals("https://www.deezer.com", req.headers["Origin"])
        assertTrue(req.body.contains("\"license_token\":\"license-token\""))
        assertTrue(req.body.contains("\"type\":\"FULL\""))
        assertTrue(req.body.contains("\"cipher\":\"BF_CBC_STRIPE\""))
        assertTrue(req.body.contains("\"format\":\"FLAC\""))
        assertTrue(req.body.contains("\"track_tokens\":[\"track-token\"]"))

        val refused = FakeDeezerHttp().apply { enqueueJson(200, licenceErrorJson("License token has no sufficient rights")) }
        val error = DeezerAuth.licence(refused, "l", "t", "FLAC") as DeezerLicence.Refused
        assertEquals("License token has no sufficient rights 4", error.reason)

        val down = FakeDeezerHttp().apply { enqueue(503, "down") }
        assertTrue(DeezerAuth.licence(down, "l", "t", "FLAC") is DeezerLicence.Failed)
    }
}
