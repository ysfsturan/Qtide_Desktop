package com.qtide.core.auth

import com.qtide.core.server.HttpRequest
import com.qtide.core.server.HttpResponse
import com.qtide.core.util.QtideJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BitChordAddonAuthTest {

    private class Fixture {
        var now = 1_700_000_000_000L
        val signer = BitChordSigner(now)
        val http = FakeJwksHttp()
        val auth = BitChordAddonAuth(http, clock = { now })
        val p256Jwk = BitChordTestCrypto.p256Jwk(signer.p256.public)

        fun request(
            token: String?,
            proof: String?,
            host: String = "127.0.0.1:8765",
        ): HttpRequest {
            val headers = LinkedHashMap<String, String>()
            headers["Host"] = host
            if (token != null) headers["X-BitChord-Token"] = token
            if (proof != null) headers["X-BitChord-Proof"] = proof
            return HttpRequest.of("GET", "/0123456789abcdef0123456789abcdef/bc/deezer/search", mapOf("q" to "x"), headers)
        }

        fun signed(
            payload: String = jwtPayload(now, cnfJwk = p256Jwk),
            host: String = "127.0.0.1",
            hostHeader: String = "127.0.0.1:8765",
            timestamp: Long = now,
        ): HttpRequest {
            val token = signer.token(payload = payload)
            val proof = signer.proof(token, host = host, timestamp = timestamp)
            return request(token, proof, hostHeader)
        }
    }

    private fun body(resp: HttpResponse): Map<String, String> {
        val bytes = (resp.body as HttpResponse.Body.Bytes).bytes
        val obj = QtideJson.parseToJsonElement(String(bytes, Charsets.UTF_8)).jsonObject
        return obj.mapValues { it.value.jsonPrimitive.content }
    }

    private fun assertAuthError(resp: HttpResponse?, status: Int, code: String) {
        assertNotNull(resp)
        assertEquals(status, resp!!.status)
        val json = body(resp)
        assertEquals("bitchord_auth", json["error"])
        assertEquals(code, json["code"])
        assertTrue(json["message"]!!.isNotBlank())
        assertEquals("no-store", resp.headers["Cache-Control"])
        if (status == 401) {
            val header = resp.headers["WWW-Authenticate"]!!
            assertTrue(
                "unexpected WWW-Authenticate: $header",
                header.startsWith("BitChord realm=\"bitchord-addons\", error=\"$code\", error_description=\""),
            )
            assertTrue(header.endsWith("\""))
        } else {
            assertNull(resp.headers["WWW-Authenticate"])
        }
    }

    @Test
    fun validTokenAndProofAreAccepted() {
        val f = Fixture()
        f.http.enqueueJson(f.signer.jwks())
        val req = f.signed()
        assertNull(f.auth.verify(req))
        assertEquals(listOf(BitChordAddonAuth.JWKS_URL), f.http.urls)
    }

    @Test
    fun proofSignedForLocalhostIsAcceptedWhenTheRequestComesViaLocalhost() {
        val f = Fixture()
        f.http.enqueueJson(f.signer.jwks())
        assertNull(f.auth.verify(f.signed(host = "localhost", hostHeader = "localhost:8765")))
    }

    @Test
    fun missingHeadersAreRejectedAsMissingWithoutTouchingJwks() {
        val f = Fixture()
        assertAuthError(f.auth.verify(f.request(null, null)), 401, "missing")
        assertAuthError(f.auth.verify(f.request("a.b.c", null)), 401, "missing")
        assertAuthError(f.auth.verify(f.request(null, "v1.1.2")), 401, "missing")
        assertTrue(f.http.urls.isEmpty())
    }

    @Test
    fun malformedJwtAndWrongAlgAreInvalidTokenWithoutJwks() {
        val f = Fixture()
        assertAuthError(f.auth.verify(f.request("x.y.z", "v1.1.2")), 401, "invalid_token")
        assertAuthError(f.auth.verify(f.request("not-a-jwt", "v1.1.2")), 401, "invalid_token")

        val payload = jwtPayload(f.now, cnfJwk = f.p256Jwk)
        val noneToken = buildJwt(f.signer.ed.private, f.signer.kid, payload, alg = "none")
        assertAuthError(f.auth.verify(f.request(noneToken, f.signer.proof(noneToken))), 401, "invalid_token")
        val hsToken = buildJwt(f.signer.ed.private, f.signer.kid, payload, alg = "HS256")
        assertAuthError(f.auth.verify(f.request(hsToken, f.signer.proof(hsToken))), 401, "invalid_token")
        assertTrue(f.http.urls.isEmpty())
    }

    @Test
    fun tamperedJwtSignatureIsInvalidToken() {
        val f = Fixture()
        f.http.enqueueJson(f.signer.jwks())
        val token = f.signer.token()
        val parts = token.split('.')
        val sig = BitChordAddonAuth.decodeB64Url(parts[2])!!
        sig[0] = (sig[0].toInt() xor 0xff).toByte()
        val tampered = "${parts[0]}.${parts[1]}.${BitChordTestCrypto.b64url(sig)}"
        assertAuthError(f.auth.verify(f.request(tampered, f.signer.proof(tampered))), 401, "invalid_token")
    }

    @Test
    fun tamperedPayloadIsInvalidToken() {
        val f = Fixture()
        f.http.enqueueJson(f.signer.jwks())
        val token = f.signer.token()
        val parts = token.split('.')
        val other = BitChordTestCrypto.b64url(jwtPayload(f.now, sub = "someone-else", cnfJwk = f.p256Jwk))
        val tampered = "${parts[0]}.$other.${parts[2]}"
        assertAuthError(f.auth.verify(f.request(tampered, f.signer.proof(tampered))), 401, "invalid_token")
    }

    @Test
    fun unknownKidRefetchesAtMostEveryFiveMinutes() {
        val f = Fixture()
        val otherEd = BitChordTestCrypto.ed25519KeyPair()
        val otherPub = BitChordTestCrypto.rawEdPublic(otherEd.public)
        f.http.enqueueJson(f.signer.jwks())
        f.http.enqueueJson(jwksJson(f.signer.kid to f.signer.edPublic, "kid-2" to otherPub))

        // Prime the cache with kid-1.
        assertNull(f.auth.verify(f.signed()))
        assertEquals(1, f.http.urls.size)

        val token2 = buildJwt(otherEd.private, "kid-2", jwtPayload(f.now, cnfJwk = f.p256Jwk))
        val req2 = f.request(token2, f.signer.proof(token2))
        // Within 5 minutes an unknown kid is not looked up again: invalid_token, no network call.
        assertAuthError(f.auth.verify(req2), 401, "invalid_token")
        assertEquals(1, f.http.urls.size)

        f.now += 5 * 60 * 1000L + 1
        // Proof timestamp must be current for the refreshed-clock request.
        val fresh2 = f.request(token2, f.signer.proof(token2, timestamp = f.now))
        assertNull(f.auth.verify(fresh2))
        assertEquals(2, f.http.urls.size)
    }

    @Test
    fun expiredTokenIsRejectedWithExpiredAndSixtySecondSkewApplies() {
        val f = Fixture()
        val expired = jwtPayload(f.now, expMs = f.now - 61_000L, cnfJwk = f.p256Jwk)
        f.http.enqueueJson(f.signer.jwks())
        assertAuthError(f.auth.verify(f.signed(payload = expired)), 401, "expired")

        // 30 seconds past exp is still tolerated by the 60 s skew.
        val grace = jwtPayload(f.now, expMs = f.now - 30_000L, cnfJwk = f.p256Jwk)
        assertNull(f.auth.verify(f.signed(payload = grace)))
    }

    @Test
    fun badClaimsAreInvalidToken() {
        val f = Fixture()
        f.http.enqueueJson(f.signer.jwks(), status = 200)
        f.http.enqueueJson(f.signer.jwks())
        f.http.enqueueJson(f.signer.jwks())
        f.http.enqueueJson(f.signer.jwks())
        f.http.enqueueJson(f.signer.jwks())
        f.http.enqueueJson(f.signer.jwks())

        assertAuthError(f.auth.verify(f.signed(jwtPayload(f.now, iss = "https://evil.example", cnfJwk = f.p256Jwk))), 401, "invalid_token")
        assertAuthError(f.auth.verify(f.signed(jwtPayload(f.now, aud = JsonPrimitive("other"), cnfJwk = f.p256Jwk))), 401, "invalid_token")
        assertAuthError(f.auth.verify(f.signed(jwtPayload(f.now, aud = JsonArray(listOf(JsonPrimitive("x"))), cnfJwk = f.p256Jwk))), 401, "invalid_token")
        assertAuthError(f.auth.verify(f.signed(jwtPayload(f.now, sub = null, cnfJwk = f.p256Jwk))), 401, "invalid_token")
        assertAuthError(f.auth.verify(f.signed(jwtPayload(f.now, iatMs = f.now + 61_000L, cnfJwk = f.p256Jwk))), 401, "invalid_token")
        assertAuthError(f.auth.verify(f.signed(jwtPayload(f.now, cnfJwk = null))), 401, "invalid_token")

        // Audience array containing bitchord-addons is accepted; iat within skew is accepted.
        val ok = jwtPayload(
            f.now,
            aud = JsonArray(listOf(JsonPrimitive("other"), JsonPrimitive(BitChordAddonAuth.AUDIENCE))),
            iatMs = f.now + 30_000L,
            cnfJwk = f.p256Jwk,
        )
        assertNull(f.auth.verify(f.signed(payload = ok)))
    }

    @Test
    fun staleProofIsRejectedAndWindowIsTwoMinutes() {
        val f = Fixture()
        f.http.enqueueJson(f.signer.jwks())
        assertAuthError(f.auth.verify(f.signed(timestamp = f.now - 120_001L)), 401, "stale_proof")
        assertAuthError(f.auth.verify(f.signed(timestamp = f.now + 120_001L)), 401, "stale_proof")
        assertNull(f.auth.verify(f.signed(timestamp = f.now - 120_000L)))
    }

    @Test
    fun proofForAnotherHostOrAnotherSignatureIsInvalidProof() {
        val f = Fixture()
        f.http.enqueueJson(f.signer.jwks())
        // Proof signed over "127.0.0.1:8765" (port included) while the request host is "127.0.0.1".
        assertAuthError(f.auth.verify(f.signed(host = "127.0.0.1:8765")), 401, "invalid_proof")
        // Proof signed for localhost but the request came to 127.0.0.1.
        assertAuthError(f.auth.verify(f.signed(host = "localhost")), 401, "invalid_proof")

        val token = f.signer.token()
        val wrongSigner = BitChordTestCrypto.p256KeyPair()
        val wrong = f.signer.proof(token, signer = wrongSigner.private)
        assertAuthError(f.auth.verify(f.request(token, wrong)), 401, "invalid_proof")
    }

    @Test
    fun malformedProofIsInvalidProof() {
        val f = Fixture()
        f.http.enqueueJson(f.signer.jwks())
        val token = f.signer.token()
        assertAuthError(f.auth.verify(f.request(token, "v2.${f.now}.abc")), 401, "invalid_proof")
        assertAuthError(f.auth.verify(f.request(token, "v1.notanumber.abc")), 401, "invalid_proof")
        assertAuthError(f.auth.verify(f.request(token, "v1.${f.now}.short")), 401, "invalid_proof")
        assertAuthError(f.auth.verify(f.request(token, "garbage")), 401, "invalid_proof")
    }

    @Test
    fun jwksUnavailableReturns503AndHonoursRetryCooldown() {
        val f = Fixture()
        f.http.enqueueFailure()
        val req = f.signed()
        val first = f.auth.verify(req)
        assertAuthError(first, 503, "unavailable")
        assertEquals(1, f.http.urls.size)

        // Within the failure cooldown no second network attempt is made.
        assertAuthError(f.auth.verify(req), 503, "unavailable")
        assertEquals(1, f.http.urls.size)

        f.now += 61_000L
        f.http.enqueueStatus(500)
        assertAuthError(f.auth.verify(f.signed(timestamp = f.now)), 503, "unavailable")
        assertEquals(2, f.http.urls.size)
    }

    @Test
    fun jwksCacheLastsAnHourAndKeepsOldKeysWhenRefreshFails() {
        val f = Fixture()
        f.http.enqueueJson(f.signer.jwks())
        assertNull(f.auth.verify(f.signed()))
        assertEquals(1, f.http.urls.size)

        // Still fresh at 59 minutes: no refetch.
        f.now += 59 * 60 * 1000L
        assertNull(f.auth.verify(f.signed(timestamp = f.now)))
        assertEquals(1, f.http.urls.size)

        // Stale after an hour; the refetch fails but the old key set keeps working.
        f.now += 2 * 60 * 1000L
        f.http.enqueueFailure()
        assertNull(f.auth.verify(f.signed(timestamp = f.now)))
        assertEquals(2, f.http.urls.size)

        // Later refresh succeeds again.
        f.now += 61_000L
        f.http.enqueueJson(f.signer.jwks())
        assertNull(f.auth.verify(f.signed(timestamp = f.now)))
        assertEquals(3, f.http.urls.size)
    }

    @Test
    fun jwksWithOnlyUnrelatedKeysIsUnavailable() {
        val f = Fixture()
        f.http.enqueueJson("""{"keys":[{"kty":"RSA","kid":"x","n":"abc","e":"AQAB"}]}""")
        assertAuthError(f.auth.verify(f.signed()), 503, "unavailable")
    }

    @Test
    fun errorResponsesNeverEchoTokenOrProof() {
        val f = Fixture()
        f.http.enqueueJson(f.signer.jwks())
        val token = f.signer.token()
        val badProof = "v1.${f.now - 500_000L}.${"A".repeat(86)}"
        val resp = f.auth.verify(f.request(token, badProof))!!
        val text = String((resp.body as HttpResponse.Body.Bytes).bytes, Charsets.UTF_8)
        assertFalse(text.contains(token))
        assertFalse(text.contains(badProof))
        val header = resp.headers["WWW-Authenticate"]!!
        assertFalse(header.contains(token))
        assertFalse(header.contains(badProof))
    }

    @Test
    fun requestHostStripsThePort() {
        fun host(value: String) = BitChordAddonAuth.requestHost(
            HttpRequest.of("GET", "/", emptyMap(), mapOf("Host" to value)),
        )
        assertEquals("127.0.0.1", host("127.0.0.1:8765"))
        assertEquals("localhost", host("LocalHost:8765"))
        assertNull(host(""))
    }
}
