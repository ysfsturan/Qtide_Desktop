package com.qtide.core.auth

import com.qtide.core.net.HttpClient
import com.qtide.core.server.HttpRequest
import com.qtide.core.server.HttpResponse
import com.qtide.core.util.toJsonString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.bouncycastle.math.ec.rfc8032.Ed25519
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64

/**
 * BitChord addon authentication (plan 03 §3, Faz 8). BitChord signs every `/search` and
 * `/stream` call with an EdDSA (Ed25519) JWT (`X-BitChord-Token`) plus a short-lived
 * ECDSA P-256 proof over the request host (`X-BitChord-Proof`). The JWT names the proof
 * key in `cnf.jwk`; the JWT keys come from BitChord's JWKS.
 *
 * Only the verifier lives here: the `/bc` path is gated in [com.qtide.core.server.Router]
 * while `/bc/.../manifest.json`, `/audio/<token>` and every Mochy route stay open.
 * Failure bodies never echo the token, the proof, the header contents or any key material.
 */
class BitChordAddonAuth(
    http: HttpClient,
    private val clock: () -> Long = System::currentTimeMillis,
    jwksUrl: String = JWKS_URL,
) {
    private val jwks = JwksCache(http, clock, jwksUrl)

    /** Returns null when the request is authenticated, otherwise the ready 401/503 response. */
    fun verify(req: HttpRequest): HttpResponse? {
        val token = req.header(HEADER_TOKEN)
        val proof = req.header(HEADER_PROOF)
        if (token.isNullOrBlank() || proof.isNullOrBlank()) return rejection(AuthError.MISSING)
        val now = clock()
        val jwt = parseJwt(token) ?: return rejection(AuthError.INVALID_TOKEN)
        val publicKey = when (val lookup = jwks.keyFor(jwt.kid)) {
            is JwksCache.Lookup.Found -> lookup.publicKey
            JwksCache.Lookup.Unknown -> return rejection(AuthError.INVALID_TOKEN)
            JwksCache.Lookup.Unavailable -> return rejection(AuthError.UNAVAILABLE)
        }
        if (!verifyEd25519(publicKey, jwt.signingInput, jwt.signature)) {
            return rejection(AuthError.INVALID_TOKEN)
        }
        val claims = parseClaims(jwt.payload, now) ?: return rejection(AuthError.INVALID_TOKEN)
        if (claims.expired) return rejection(AuthError.EXPIRED)
        val proofResult = checkProof(proof, token, requestHost(req), claims.proofKey, now)
        return proofResult?.let { rejection(it) }
    }

    // ---- JWT ----------------------------------------------------------------

    private class ParsedJwt(
        val kid: String,
        val signingInput: ByteArray,
        val signature: ByteArray,
        val payload: String,
    )

    private class ClaimSet(
        val proofKey: EcJwk,
        val expired: Boolean,
    )

    private fun parseJwt(token: String): ParsedJwt? {
        val parts = token.split('.')
        if (parts.size != 3) return null
        val headerBytes = decodeB64Url(parts[0]) ?: return null
        val payloadBytes = decodeB64Url(parts[1]) ?: return null
        val signature = decodeB64Url(parts[2]) ?: return null
        if (signature.size != 64) return null
        val header = parseJsonObject(headerBytes) ?: return null
        if (header.string("alg") != "EdDSA") return null
        val kid = header.string("kid")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return ParsedJwt(
            kid = kid,
            signingInput = "${parts[0]}.${parts[1]}".toByteArray(Charsets.US_ASCII),
            signature = signature,
            payload = String(payloadBytes, Charsets.UTF_8),
        )
    }

    private fun parseClaims(payloadJson: String, now: Long): ClaimSet? {
        val payload = runCatching { Json.parseToJsonElement(payloadJson) as? JsonObject }.getOrNull() ?: return null
        if (payload.string("iss") != ISSUER) return null
        if (!audienceContainsAddons(payload["aud"])) return null
        // JWT NumericDate claims are seconds since the epoch; the verifier works in ms.
        val iatMs = secondsToMs(payload.number("iat") ?: return null)
        if (iatMs > now + JWT_SKEW_MS) return null
        val expMs = secondsToMs(payload.number("exp") ?: return null)
        val subject = payload.string("sub")?.trim().orEmpty()
        if (subject.isEmpty()) return null
        val cnf = payload["cnf"] as? JsonObject ?: return null
        val jwk = cnf["jwk"] as? JsonObject ?: return null
        val key = parseProofKey(jwk) ?: return null
        return ClaimSet(proofKey = key, expired = expMs <= now - EXPIRY_SKEW_MS)
    }

    private fun audienceContainsAddons(element: kotlinx.serialization.json.JsonElement?): Boolean =
        when (element) {
            is JsonPrimitive -> element.isString && element.content == AUDIENCE
            is JsonArray -> element.any { it is JsonPrimitive && it.isString && it.content == AUDIENCE }
            else -> false
        }

    private class EcJwk(val x: ByteArray, val y: ByteArray)

    private fun parseProofKey(jwk: JsonObject): EcJwk? {
        if (jwk.string("kty") != "EC") return null
        if (jwk.string("crv") != "P-256") return null
        val x = jwk.string("x")?.let(::decodeB64Url)?.takeIf { it.size == 32 } ?: return null
        val y = jwk.string("y")?.let(::decodeB64Url)?.takeIf { it.size == 32 } ?: return null
        return EcJwk(x, y)
    }

    private fun verifyEd25519(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != 32 || signature.size != 64) return false
        return try {
            Ed25519.verify(signature, 0, publicKey, 0, message, 0, message.size)
        } catch (e: Exception) {
            false
        }
    }

    // ---- proof --------------------------------------------------------------

    private fun checkProof(
        proof: String,
        token: String,
        host: String?,
        key: EcJwk,
        now: Long,
    ): AuthError? {
        val parts = proof.trim().split('.')
        if (parts.size != 3 || parts[0] != "v1") return AuthError.INVALID_PROOF
        val timestamp = parts[1].toLongOrNull() ?: return AuthError.INVALID_PROOF
        val signature = decodeB64Url(parts[2]) ?: return AuthError.INVALID_PROOF
        if (signature.size != 64) return AuthError.INVALID_PROOF
        if (timestamp <= 0L || kotlin.math.abs(now - timestamp) > PROOF_WINDOW_MS) return AuthError.STALE_PROOF
        if (host.isNullOrEmpty()) return AuthError.INVALID_PROOF
        val message = proofMessage(host, timestamp, token)
        return if (verifyP256(key, message, signature)) null else AuthError.INVALID_PROOF
    }

    /** `bitchord-addon-proof/v1\n<host>\n<unix-ms>\n<base64url(SHA-256(token))>` */
    internal fun proofMessage(host: String, timestamp: Long, token: String): ByteArray {
        val hash = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8)))
        return "$PROOF_PREFIX\n$host\n$timestamp\n$hash".toByteArray(Charsets.UTF_8)
    }

    private fun verifyP256(key: EcJwk, message: ByteArray, rawSignature: ByteArray): Boolean {
        return try {
            val point = ECPoint(BigInteger(1, key.x), BigInteger(1, key.y))
            val publicKey = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, p256Spec))
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(publicKey)
            verifier.update(message)
            verifier.verify(rawToDer(rawSignature))
        } catch (e: Exception) {
            false
        }
    }

    /** JCA wants DER-encoded ECDSA signatures; the BitChord proof carries raw r||s (64 bytes). */
    private fun rawToDer(raw: ByteArray): ByteArray {
        val r = unsignedInt(raw, 0, 32)
        val s = unsignedInt(raw, 32, 32)
        val body = ByteArrayOutputStream(72)
        body.write(0x02)
        body.write(r.size)
        body.write(r)
        body.write(0x02)
        body.write(s.size)
        body.write(s)
        val content = body.toByteArray()
        val out = ByteArrayOutputStream(content.size + 2)
        out.write(0x30)
        out.write(content.size)
        out.write(content)
        return out.toByteArray()
    }

    private fun unsignedInt(raw: ByteArray, offset: Int, length: Int): ByteArray {
        var start = offset
        val end = offset + length
        while (start < end - 1 && raw[start] == 0.toByte()) start++
        val trimmed = raw.copyOfRange(start, end)
        return if (trimmed[0].toInt() < 0) byteArrayOf(0) + trimmed else trimmed
    }

    // ---- responses ----------------------------------------------------------

    private fun rejection(error: AuthError): HttpResponse {
        val body = buildJsonObject {
            put("error", "bitchord_auth")
            put("code", error.code)
            put("message", error.message)
        }
        val headers = LinkedHashMap<String, String>()
        headers["Content-Type"] = HttpResponse.JSON_TYPE
        headers["Cache-Control"] = "no-store"
        if (error.status == 401) {
            headers["WWW-Authenticate"] =
                "BitChord realm=\"bitchord-addons\", error=\"${error.code}\", error_description=\"${error.message}\""
        }
        return HttpResponse(error.status, headers, HttpResponse.Body.Bytes(body.toJsonString().toByteArray(Charsets.UTF_8)))
    }

    internal enum class AuthError(val code: String, val status: Int, val message: String) {
        MISSING("missing", 401, "BitChord authentication headers are required."),
        INVALID_TOKEN("invalid_token", 401, "The BitChord token is invalid."),
        EXPIRED("expired", 401, "The BitChord token has expired."),
        STALE_PROOF("stale_proof", 401, "The BitChord proof is stale."),
        INVALID_PROOF("invalid_proof", 401, "The BitChord proof is invalid."),
        UNAVAILABLE("unavailable", 503, "BitChord authentication keys are unavailable."),
    }

    companion object {
        const val JWKS_URL: String = "https://bitchord-auth.kushagrasingh.in/.well-known/jwks.json"
        const val ISSUER: String = "https://bitchord-auth.kushagrasingh.in"
        const val AUDIENCE: String = "bitchord-addons"
        const val HEADER_TOKEN: String = "X-BitChord-Token"
        const val HEADER_PROOF: String = "X-BitChord-Proof"
        const val PROOF_PREFIX: String = "bitchord-addon-proof/v1"
        const val JWT_SKEW_MS: Long = 60_000L
        const val EXPIRY_SKEW_MS: Long = 60_000L
        const val PROOF_WINDOW_MS: Long = 120_000L

        private val p256Spec: ECParameterSpec by lazy {
            AlgorithmParameters.getInstance("EC")
                .apply { init(ECGenParameterSpec("secp256r1")) }
                .getParameterSpec(ECParameterSpec::class.java)
        }

        /** Host part of the request `Host` header, without the port and lower-cased. */
        internal fun requestHost(req: HttpRequest): String? {
            val raw = req.header("host")?.trim()?.lowercase().orEmpty()
            if (raw.isEmpty()) return null
            if (raw.startsWith("[")) {
                val end = raw.indexOf(']')
                return if (end > 1) raw.substring(1, end) else null
            }
            return raw.substringBefore(':').takeIf { it.isNotEmpty() }
        }

        internal fun decodeB64Url(text: String): ByteArray? =
            try {
                Base64.getUrlDecoder().decode(text)
            } catch (e: IllegalArgumentException) {
                null
            }

        private fun parseJsonObject(bytes: ByteArray): JsonObject? =
            runCatching { Json.parseToJsonElement(String(bytes, Charsets.UTF_8)) as? JsonObject }.getOrNull()

        private fun JsonObject.string(key: String): String? {
            val element = this[key] as? JsonPrimitive ?: return null
            return if (element.isString) element.content else null
        }

        /** Converts a JWT NumericDate (seconds) to milliseconds without overflowing. */
        private fun secondsToMs(seconds: Long): Long = when {
            seconds > MAX_NUMERIC_DATE_SECONDS -> Long.MAX_VALUE
            seconds < -MAX_NUMERIC_DATE_SECONDS -> Long.MIN_VALUE
            else -> seconds * 1000L
        }

        private const val MAX_NUMERIC_DATE_SECONDS: Long = 9_000_000_000_000L

        private fun JsonObject.number(key: String): Long? {
            val element = this[key] as? JsonPrimitive ?: return null
            if (element.isString) return null
            return element.content.toLongOrNull() ?: element.content.toDoubleOrNull()?.toLong()
        }
    }
}

/** Short-lived JWKS cache: 1 h TTL, unknown `kid` refetched at most every 5 minutes. */
internal class JwksCache(
    private val http: HttpClient,
    private val clock: () -> Long,
    private val url: String,
) {
    sealed interface Lookup {
        class Found(val publicKey: ByteArray) : Lookup
        data object Unknown : Lookup
        data object Unavailable : Lookup
    }

    private val lock = Any()
    private var keys: Map<String, ByteArray> = emptyMap()
    private var loadedAt: Long? = null
    private var lastAttemptAt: Long = Long.MIN_VALUE

    fun keyFor(kid: String): Lookup = synchronized(lock) {
        val now = clock()
        var fetchedNow = false
        val loaded = loadedAt
        if (loaded == null) {
            if (since(lastAttemptAt, now) >= RETRY_AFTER_FAILURE_MS) {
                fetchedNow = refreshLocked(now)
            }
            if (loadedAt == null) return Lookup.Unavailable
        } else if (now - loaded >= TTL_MS) {
            if (since(lastAttemptAt, now) >= RETRY_AFTER_FAILURE_MS) {
                fetchedNow = refreshLocked(now)
            }
        }
        keys[kid]?.let { return Lookup.Found(it) }
        if (!fetchedNow && since(lastAttemptAt, now) >= UNKNOWN_KID_REFRESH_MS) {
            refreshLocked(now)
            keys[kid]?.let { return Lookup.Found(it) }
        }
        return Lookup.Unknown
    }

    private fun since(previous: Long, now: Long): Long =
        if (previous == Long.MIN_VALUE) Long.MAX_VALUE else now - previous

    /** Fetches the JWKS; true when a usable key set replaced the cache. IO errors keep old keys. */
    private fun refreshLocked(now: Long): Boolean {
        lastAttemptAt = now
        val response = try {
            http.get(url, mapOf("Accept" to "application/json"))
        } catch (e: IOException) {
            return false
        } catch (e: Exception) {
            return false
        }
        if (response.status !in 200..299) return false
        val parsed = parse(response.bodyText())
        if (parsed.isEmpty()) return false
        keys = parsed
        loadedAt = now
        return true
    }

    private fun parse(body: String): Map<String, ByteArray> {
        val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return emptyMap()
        val list = root["keys"] as? JsonArray ?: return emptyMap()
        val out = LinkedHashMap<String, ByteArray>()
        for (element in list) {
            val o = element as? JsonObject ?: continue
            if (o.string("kty") != "OKP" || o.string("crv") != "Ed25519") continue
            val kid = o.string("kid")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val x = o.string("x")?.let(BitChordAddonAuth::decodeB64Url)?.takeIf { it.size == 32 } ?: continue
            out[kid] = x
        }
        return out
    }

    private fun JsonObject.string(key: String): String? {
        val element = this[key] as? JsonPrimitive ?: return null
        return if (element.isString) element.content else null
    }

    companion object {
        const val TTL_MS: Long = 60L * 60L * 1000L
        const val UNKNOWN_KID_REFRESH_MS: Long = 5L * 60L * 1000L
        const val RETRY_AFTER_FAILURE_MS: Long = 60L * 1000L
    }
}
