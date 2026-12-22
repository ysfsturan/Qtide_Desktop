package com.qtide.core.auth

import com.qtide.core.net.HttpClient
import com.qtide.core.net.HttpResult
import com.qtide.core.net.StreamCall
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.IOException
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/** Ed25519 / P-256 key + JWT + proof builders for BitChord addon auth tests (JDK crypto only). */
internal object BitChordTestCrypto {
    fun b64url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    fun b64url(text: String): String = b64url(text.toByteArray(Charsets.UTF_8))

    fun ed25519KeyPair(): KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    /** Raw 32-byte Ed25519 public key (last 32 bytes of the X.509 SubjectPublicKeyInfo). */
    fun rawEdPublic(key: PublicKey): ByteArray = key.encoded.takeLast(32).toByteArray()

    fun signEd(privateKey: PrivateKey, message: ByteArray): ByteArray =
        Signature.getInstance("Ed25519").run {
            initSign(privateKey)
            update(message)
            sign()
        }

    fun p256KeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    fun fixed32(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        val out = ByteArray(32)
        val copy = if (raw.size > 32) raw.takeLast(32).toByteArray() else raw
        System.arraycopy(copy, 0, out, 32 - copy.size, copy.size)
        return out
    }

    fun p256Jwk(publicKey: PublicKey, extra: (kotlinx.serialization.json.JsonObjectBuilder.() -> Unit)? = null): JsonObject {
        val w = (publicKey as ECPublicKey).w
        return buildJsonObject {
            put("kty", "EC")
            put("crv", "P-256")
            put("x", b64url(fixed32(w.affineX)))
            put("y", b64url(fixed32(w.affineY)))
            extra?.invoke(this)
        }
    }

    /** ECDSA P-256/SHA-256 signature as raw r||s (64 bytes). */
    fun signP256Raw(privateKey: PrivateKey, message: ByteArray): ByteArray {
        val der = Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(message)
            sign()
        }
        return derToRaw(der)
    }

    internal fun derToRaw(der: ByteArray): ByteArray {
        var pos = 0
        require(der[pos++] == 0x30.toByte())
        val seqLen = der[pos++].toInt() and 0x7f
        require(seqLen == der.size - pos)
        require(der[pos++] == 0x02.toByte())
        val rLen = der[pos++].toInt()
        val r = der.copyOfRange(pos, pos + rLen)
        pos += rLen
        require(der[pos++] == 0x02.toByte())
        val sLen = der[pos++].toInt()
        val s = der.copyOfRange(pos, pos + sLen)
        val out = ByteArray(64)
        val rc = if (r.size > 32) r.takeLast(32).toByteArray() else r
        val sc = if (s.size > 32) s.takeLast(32).toByteArray() else s
        System.arraycopy(rc, 0, out, 32 - rc.size, rc.size)
        System.arraycopy(sc, 0, out, 64 - sc.size, sc.size)
        return out
    }
}

internal fun jwksJson(vararg keys: Pair<String, ByteArray>): String =
    buildJsonObject {
        put("keys", buildJsonArray {
            for ((kid, pub) in keys) {
                add(buildJsonObject {
                    put("kty", "OKP")
                    put("crv", "Ed25519")
                    put("kid", kid)
                    put("x", BitChordTestCrypto.b64url(pub))
                    put("use", "sig")
                })
            }
        })
    }.toString()

internal fun jwtPayload(
    nowMs: Long,
    iss: String = BitChordAddonAuth.ISSUER,
    aud: JsonElement = JsonPrimitive(BitChordAddonAuth.AUDIENCE),
    iatMs: Long = nowMs - 1_000L,
    expMs: Long = nowMs + 600_000L,
    sub: String? = "install-abc",
    cnfJwk: JsonObject?,
    includeCnf: Boolean = true,
): String = buildJsonObject {
    put("iss", iss)
    put("aud", aud)
    put("iat", iatMs / 1000L)
    put("exp", expMs / 1000L)
    if (sub != null) put("sub", sub)
    put("ver", 190)
    put("sl", "tee")
    if (includeCnf) {
        putJsonObject("cnf") { if (cnfJwk != null) put("jwk", cnfJwk) }
    }
}.toString()

internal fun buildJwt(
    signingKey: PrivateKey,
    kid: String,
    payloadJson: String,
    alg: String = "EdDSA",
): String {
    val header = buildJsonObject {
        put("alg", alg)
        put("typ", "JWT")
        put("kid", kid)
    }.toString()
    val h = BitChordTestCrypto.b64url(header)
    val p = BitChordTestCrypto.b64url(payloadJson)
    val signature = BitChordTestCrypto.signEd(signingKey, "$h.$p".toByteArray(Charsets.US_ASCII))
    return "$h.$p.${BitChordTestCrypto.b64url(signature)}"
}

internal fun buildProof(
    signer: PrivateKey,
    token: String,
    timestamp: Long,
    host: String = "127.0.0.1",
    version: String = "v1",
): String {
    val hash = BitChordTestCrypto.b64url(
        MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8)),
    )
    val message = "bitchord-addon-proof/v1\n$host\n$timestamp\n$hash".toByteArray(Charsets.UTF_8)
    val raw = BitChordTestCrypto.signP256Raw(signer, message)
    return "$version.$timestamp.${BitChordTestCrypto.b64url(raw)}"
}

/** Complete signed request fixture: Ed25519 JWT + P-256 proof over [host]. */
internal class BitChordSigner(val now: Long = 1_700_000_000_000L) {
    val ed: KeyPair = BitChordTestCrypto.ed25519KeyPair()
    val p256: KeyPair = BitChordTestCrypto.p256KeyPair()
    val edPublic: ByteArray = BitChordTestCrypto.rawEdPublic(ed.public)
    val kid: String = "kid-1"

    fun jwks(): String = jwksJson(kid to edPublic)

    fun token(
        payload: String = jwtPayload(now, cnfJwk = BitChordTestCrypto.p256Jwk(p256.public)),
        kid: String = this.kid,
        key: PrivateKey = ed.private,
        alg: String = "EdDSA",
    ): String = buildJwt(key, kid, payload, alg)

    fun proof(
        token: String,
        host: String = "127.0.0.1",
        timestamp: Long = now,
        signer: PrivateKey = p256.private,
        version: String = "v1",
    ): String = buildProof(signer, token, timestamp, host, version)
}

internal class FakeJwksHttp : HttpClient {
    val urls = ArrayList<String>()
    private val queue = ArrayDeque<() -> HttpResult>()

    fun enqueueJson(body: String, status: Int = 200) {
        queue.addLast { HttpResult(status, mapOf("content-type" to "application/json"), body.toByteArray(Charsets.UTF_8)) }
    }

    fun enqueueStatus(status: Int) {
        queue.addLast { HttpResult(status, emptyMap(), ByteArray(0)) }
    }

    fun enqueueFailure(error: IOException = IOException("offline")) {
        queue.addLast { throw error }
    }

    override fun get(url: String, headers: Map<String, String>, maxBytes: Long): HttpResult {
        urls += url
        val next = queue.removeFirstOrNull() ?: error("unexpected GET: $url")
        return next()
    }

    override fun openStream(url: String, method: String, headers: Map<String, String>): StreamCall =
        error("unexpected stream: $url")
}
