package com.qtide.core.sources.qobuz

import com.qtide.core.model.AccountInfo
import com.qtide.core.model.QualitySummary
import com.qtide.core.model.SecretSource
import com.qtide.core.net.HttpClient
import com.qtide.core.net.OkHttpHttpClient
import com.qtide.core.util.AccountLabel
import com.qtide.core.util.UrlCodec
import kotlinx.serialization.json.JsonObject
import java.util.Locale

/** Parsed Qobuz app id + signing secrets; without an override pair the fixed web-player pair is used. */
data class QobuzAppCredentials(
    val appId: String,
    val secrets: List<String>,
)

/**
 * Qobuz API helpers and the small JSON API plumbing shared by [QobuzClient].
 * No token or app secret is ever placed in an error message or log line.
 */
object QobuzAuth {
    const val API = "https://www.qobuz.com/api.json/0.2"
    const val APP_ID = "798273057"
    val SECRETS: List<String> = listOf("abb21364945c0583309667d13ca3d93a")

    private val WHITESPACE = Regex("\\s+")

    /** Validates the candidate/stored token and returns the non-secret account identity. */
    fun verify(secret: SecretSource, http: HttpClient = OkHttpHttpClient()): AccountInfo? {
        val token = secret.get(SecretSource.QOBUZ_USER_TOKEN)?.trim().orEmpty()
        if (token.isEmpty()) return null
        val credentials = parseAppPair(secret.get(SecretSource.QOBUZ_APP_PAIR))
        return accountFor(http, token, credentials.appId)
    }

    internal fun parseAppPair(raw: String?): QobuzAppCredentials {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return QobuzAppCredentials(APP_ID, SECRETS)
        val parts = text.split(":", limit = 2)
        val appId = parts.getOrNull(0)?.trim().orEmpty().ifBlank { APP_ID }
        val secret = parts.getOrNull(1)?.trim().orEmpty()
        val secrets = if (secret.isEmpty()) SECRETS else listOf(secret)
        return QobuzAppCredentials(appId, secrets)
    }

    internal fun accountFor(http: HttpClient, token: String, appId: String): AccountInfo? {
        val answer = call(http, appId, "user/get", mapOf("app_id" to appId), token)
        val me = answer.body ?: return null
        val subscription = me.obj("subscription")
        val credential = me.obj("credential")
        val parameters = credential?.obj("parameters")
        val plan = readablePlan(subscription?.text("offer"))
            ?: subscription?.text("label")?.trim()?.takeIf { it.isNotEmpty() }
            ?: parameters?.text("label")?.trim()?.takeIf { it.isNotEmpty() }
            ?: parameters?.text("short_label")?.trim()?.takeIf { it.isNotEmpty() }
            ?: credential?.text("label")?.trim()?.takeIf { it.isNotEmpty() }
        val displayName = me.text("display_name")?.trim().orEmpty()
            .ifBlank { me.text("login")?.trim().orEmpty() }
            .ifBlank {
                me.text("email")?.trim()?.takeIf { it.isNotEmpty() }
                    ?.let(AccountLabel::maskEmail)
                    .orEmpty()
            }
            .ifBlank { null }
        val country = me.text("country_code")?.trim()?.takeIf { it.isNotEmpty() } ?: "US"
        return AccountInfo(
            displayName = displayName,
            plan = plan,
            country = country,
            qualitySummary = qualitySummaryOf(parameters),
        )
    }

    /**
     * Qobuz's raw `subscription.offer` values (`studio`, `sublime`, `sublime_plus`, `hifi`, …)
     * become readable plan names; unknown values are only capitalised word by word.
     */
    internal fun readablePlan(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        return when (value.lowercase(Locale.US)) {
            "studio" -> "Studio"
            "sublime" -> "Sublime"
            "sublime+" -> "Sublime+"
            "sublime_plus", "sublime plus" -> "Sublime+"
            "sublime_annual" -> "Sublime Annual"
            "prestige" -> "Prestige"
            "hifi", "hi-fi", "hi_fi", "hifi_annual" -> "Hi-Fi"
            else -> value.split(Regex("[_\\s]+"))
                .filter { it.isNotEmpty() }
                .joinToString(" ") { word ->
                    word.replaceFirstChar { ch -> if (ch.isLowerCase()) ch.titlecase(Locale.US) else ch.toString() }
                }
        }
    }

    /**
     * Subscription quality rights from `credential.parameters` (`hires_streaming`,
     * `lossless_streaming`, `lossy_streaming`, `hires_purchases_streaming`), reduced to the
     * canonical words: "Hi-Res · Lossless", "Lossless", "Hi-Res" or "MP3 320". Null when
     * Qobuz sent none.
     */
    internal fun qualitySummaryOf(parameters: JsonObject?): String? {
        if (parameters == null) return null
        val hiresStreaming = parameters.bool("hires_streaming") == true
        val hiresPurchases = parameters.bool("hires_purchases_streaming") == true
        val lossless = parameters.bool("lossless_streaming") == true
        val lossy = parameters.bool("lossy_streaming") == true
        val parts = ArrayList<String>()
        if (hiresStreaming || hiresPurchases) parts += QualitySummary.HI_RES
        if (lossless) parts += QualitySummary.LOSSLESS
        if (lossy && parts.isEmpty()) parts += QualitySummary.MP3_320
        return QualitySummary.join(parts).takeIf { it.isNotEmpty() }
    }

    internal fun call(
        http: HttpClient,
        appId: String,
        endpoint: String,
        params: Map<String, String>,
        token: String,
    ): QobuzAnswer {
        val query = params.entries.joinToString("&") { (key, value) ->
            "$key=${UrlCodec.percentEncode(value)}"
        }
        val headers = LinkedHashMap<String, String>()
        headers["X-User-Auth-Token"] = token
        if (params.containsKey("app_id")) headers["X-App-Id"] = appId
        val response = http.get("$API/$endpoint?$query", headers)
        if (response.status !in 200..299) {
            val compact = response.bodyText().take(160)
                .split(WHITESPACE)
                .filter { it.isNotEmpty() }
                .joinToString(" ")
            return QobuzAnswer(
                status = response.status,
                body = null,
                refusal = compact,
                retryAfterSeconds = response.header("retry-after")?.trim()?.toIntOrNull()?.takeIf { it >= 0 },
            )
        }
        val body = parseJsonObject(response.bodyText())
        return QobuzAnswer(
            status = response.status,
            body = body,
            refusal = if (body == null) "invalid json" else "",
        )
    }
}
