package com.qtide.core.sources.tidal

import com.qtide.core.model.AccountInfo
import com.qtide.core.model.QualitySummary
import com.qtide.core.model.SecretSource
import com.qtide.core.net.HttpClient
import com.qtide.core.net.OkHttpHttpClient
import com.qtide.core.util.UrlCodec
import java.io.IOException
import java.util.Base64

/**
 * Tidal OAuth plumbing: the two public client pairs (Hi-Res and CD), the device-code
 * sign-in (begin/poll) and the refresh-token exchange. The client ids/secrets are the
 * public app pairs every Tidal downloader uses (they name an app, never an account) and
 * are documented as such in plan 06. The user's refresh/access tokens are never logged
 * and never placed in error messages.
 */
object TidalAuth {
    const val HIRES_ID = "fX2JxdmntZWK0ixT"
    const val HIRES_SECRET = "1Nn9AfDAjxrgJFJbKNWLeAyKGVGmINuXPPLHVXAvxAg="
    const val CD_ID = "4N3n6Q1x95LL5K7p"
    const val CD_SECRET = "oKOXfJW371cX6xaZ0PyhgGNBdNLlBZd4AKKYougMjik="
    const val AUTH = "https://auth.tidal.com/v1/oauth2"
    const val DEVICE_GRANT = "urn:ietf:params:oauth:grant-type:device_code"
    const val SESSIONS_URL = "https://api.tidal.com/v1/sessions"
    const val LINK_FALLBACK = "https://link.tidal.com"

    private const val FORM = "application/x-www-form-urlencoded"
    private const val DEVICE_SCOPE = "r_usr w_usr w_sub"
    private const val REFRESH_SCOPE = "r_usr+w_usr+w_sub"

    /**
     * Starts a device login: `POST /device_authorization` with the CD client and the
     * `r_usr w_usr w_sub` scope. Returns the code to show, or null on a refused answer.
     */
    fun beginDevice(http: HttpClient = OkHttpHttpClient()): DeviceLogin? {
        val body = form("client_id" to CD_ID, "scope" to DEVICE_SCOPE)
        val response = http.post(
            "$AUTH/device_authorization",
            mapOf("Content-Type" to FORM, "Accept" to "application/json"),
            body.toByteArray(Charsets.UTF_8),
        )
        if (response.status !in 200..299) return null
        val json = parseJsonObject(response.bodyText()) ?: return null
        val device = json.text("deviceCode")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val code = json.text("userCode")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val verifyUri = json.text("verificationUri")?.trim()?.takeIf { it.isNotEmpty() } ?: "link.tidal.com"
        val complete = json.text("verificationUriComplete")?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { if (it.startsWith("http", ignoreCase = true)) it else "https://$it" }
        val link = complete
            ?: if (verifyUri.startsWith("http", ignoreCase = true)) verifyUri else "https://$verifyUri"
        val expires = (json.long("expiresIn") ?: 300L).coerceAtLeast(30L)
        val interval = (json.long("interval") ?: 5L).coerceAtLeast(1L)
        return DeviceLogin(
            deviceCode = device,
            userCode = code,
            verificationUri = verifyUri,
            verificationUriComplete = complete,
            expiresIn = expires,
            interval = interval,
            link = link,
        )
    }

    /** One poll of a pending device login. Never throws on OAuth errors; they map to [DevicePoll]. */
    fun pollDevice(http: HttpClient, deviceCode: String): DevicePoll {
        val body = form(
            "client_id" to CD_ID,
            "device_code" to deviceCode,
            "grant_type" to DEVICE_GRANT,
            "scope" to DEVICE_SCOPE,
        )
        val response = http.post(
            "$AUTH/token",
            mapOf(
                "Authorization" to "Basic " + basic(CD_ID, CD_SECRET),
                "Content-Type" to FORM,
                "Accept" to "application/json",
            ),
            body.toByteArray(Charsets.UTF_8),
        )
        val json = parseJsonObject(response.bodyText())
        if (response.status in 200..299) {
            val refresh = json.text("refresh_token")?.trim()?.takeIf { it.isNotEmpty() }
            return if (refresh != null) DevicePoll.Ok(refresh) else DevicePoll.Failed("missing refresh_token")
        }
        return when (val error = json.text("error").orEmpty()) {
            "authorization_pending" -> DevicePoll.Pending
            "slow_down" -> DevicePoll.SlowDown
            "expired_token" -> DevicePoll.Expired
            "access_denied" -> DevicePoll.Denied
            else -> DevicePoll.Failed(error.ifBlank { "HTTP ${response.status}" })
        }
    }

    /** `POST /token` with `grant_type=refresh_token`; returns the access token or null. */
    internal fun exchange(http: HttpClient, refreshToken: String, id: String, secret: String): String? {
        val body = form(
            "client_id" to id,
            "refresh_token" to refreshToken,
            "grant_type" to "refresh_token",
            "scope" to REFRESH_SCOPE,
        )
        val response = http.post(
            "$AUTH/token",
            mapOf(
                "Authorization" to "Basic " + basic(id, secret),
                "Content-Type" to FORM,
                "Accept" to "application/json",
            ),
            body.toByteArray(Charsets.UTF_8),
        )
        if (response.status !in 200..299) return null
        return parseJsonObject(response.bodyText()).text("access_token")?.trim()?.takeIf { it.isNotEmpty() }
    }

    /**
     * Exchanges a refresh token for both clients (Hi-Res falls back to CD), then reads the
     * account country from `/sessions`. Null means Tidal refused the token; IO failures
     * propagate so the caller can tell "wrong token" from "no network".
     */
    fun open(http: HttpClient, refreshToken: String): TidalSession? {
        val trimmed = refreshToken.trim()
        if (trimmed.isEmpty()) return null
        val cd = exchange(http, trimmed, CD_ID, CD_SECRET) ?: return null
        val hires = exchange(http, trimmed, HIRES_ID, HIRES_SECRET) ?: cd
        val sessions = http.get(
            SESSIONS_URL,
            mapOf("Authorization" to "Bearer $cd", "Accept" to "application/json"),
        )
        if (sessions.status !in 200..299) return null
        val country = parseJsonObject(sessions.bodyText()).text("countryCode")
            ?.trim()?.takeIf { it.isNotEmpty() } ?: "US"
        return TidalSession(cd, hires, country)
    }

    /** Verifies a candidate refresh token and returns the non-secret account identity. */
    fun verify(secret: SecretSource, http: HttpClient = OkHttpHttpClient()): AccountInfo? {
        val token = secret.get(SecretSource.TIDAL_REFRESH_TOKEN)?.trim().orEmpty()
        if (token.isEmpty()) return null
        val opened = open(http, token) ?: return null
        return AccountInfo(country = opened.country, qualitySummary = QUALITY_SUMMARY)
    }

    /** The tiers Tydal can serve: "Hi-Res · Lossless · Dolby Atmos". */
    const val QUALITY_SUMMARY: String = QualitySummary.HI_RES_LOSSLESS_ATMOS

    internal fun basic(id: String, secret: String): String =
        Base64.getEncoder().encodeToString("$id:$secret".toByteArray(Charsets.UTF_8))

    internal fun form(vararg pairs: Pair<String, String>): String =
        pairs.joinToString("&") { (k, v) -> "${UrlCodec.percentEncode(k)}=${UrlCodec.percentEncode(v)}" }

    @Throws(IOException::class)
    internal fun decodeBase64(text: String): ByteArray = Base64.getDecoder().decode(text)
}
