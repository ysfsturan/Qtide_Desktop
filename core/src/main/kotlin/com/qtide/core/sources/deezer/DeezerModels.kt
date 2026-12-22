package com.qtide.core.sources.deezer

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Opened Deezer session (never logged; the ARL stays in SecretStore). */
internal data class DeezerSession(
    val apiToken: String,
    val plan: String,
    val licenseToken: String,
    val canLossless: Boolean,
    val canStream: Boolean,
    val country: String,
    val who: String,
    val sid: String,
)

/** Outcome of opening an ARL against `deezer.getUserData`. */
internal sealed interface DeezerOpen {
    data class Ok(val session: DeezerSession) : DeezerOpen

    /** [signedOut] is true for a guest/expired ARL (HTTP 401/403 or user id 0). */
    data class Failed(
        val reason: String,
        val refusal: String = "",
        val signedOut: Boolean = false,
    ) : DeezerOpen
}

/** Stage of the three-call connect.deezer.com email + password sign-in flow. */
enum class DeezerLoginStage {
    AUTH_PAGE,
    PASSWORD_CHECK,
    ARL_FETCH,
}

/** Structured reason of a failed Deezer sign-in; the app maps it to localized resources. */
enum class DeezerFailure {
    AUTH_PAGE_HTTP,
    NO_SESSION_COOKIE,
    BAD_CREDENTIALS,
    PASSWORD_CHECK_HTTP,
    PASSWORD_RESPONSE_UNREADABLE,
    ARL_HTTP,
    ARL_NOT_RETURNED,
    ARL_MISSING,
    CODE_150,
    CAPTCHA,
    PASSWORD_REFUSED_CODE,
    PASSWORD_REFUSED,
    REDIRECT_UNEXPECTED,
    TOO_MANY_REDIRECTS,
    UNSAFE_REDIRECT,
    DNS_FAILED,
    TIMEOUT,
    TLS_FAILED,
    CONNECT_FAILED,
    NETWORK_FAILED,
    RATE_LIMITED,
    BOT_CHALLENGE,
    UNEXPECTED,
}

/** Outcome of the email + password sign-in flow. Never carries the password or its hash. */
sealed interface DeezerLoginResult {
    data class Ok(val arl: String) : DeezerLoginResult

    /**
     * Safe refusal: [reason] is a structured failure kind, [code] is only a Deezer error code
     * or an HTTP status, and [exception] is only an exception class name. URLs, bodies and
     * account values never appear here. [message] is a fixed English diagnostic text; the app
     * localizes [reason] itself.
     */
    data class Failed(
        val reason: DeezerFailure,
        val stage: DeezerLoginStage = DeezerLoginStage.PASSWORD_CHECK,
        val code: String? = null,
        val retryable: Boolean = false,
        val captcha: Boolean = false,
        val webFallbackSuggested: Boolean = false,
        val exception: String? = null,
    ) : DeezerLoginResult {
        val message: String
            get() {
                val stageText = stageText(stage)
                return when (reason) {
                    DeezerFailure.AUTH_PAGE_HTTP -> "Deeza login page did not respond (HTTP ${code.orEmpty()})."
                    DeezerFailure.NO_SESSION_COOKIE -> "Deeza did not provide a session cookie. Try again."
                    DeezerFailure.BAD_CREDENTIALS -> "Incorrect email or password."
                    DeezerFailure.PASSWORD_CHECK_HTTP -> "Deeza refused the sign-in (HTTP ${code.orEmpty()})."
                    DeezerFailure.PASSWORD_RESPONSE_UNREADABLE -> "Could not read Deeza's sign-in response. Try again."
                    DeezerFailure.ARL_HTTP -> "Deeza token call did not respond (HTTP ${code.orEmpty()})."
                    DeezerFailure.ARL_NOT_RETURNED ->
                        if (code != null) {
                            "Deeza did not return a token (code $code). Try signing in from the Deeza page."
                        } else {
                            "Deeza did not return a token. Try signing in from the Deeza page."
                        }
                    DeezerFailure.ARL_MISSING -> "Deeza did not return an ARL. Try signing in from the Deeza page."
                    DeezerFailure.CODE_150 -> "Deeza refused the sign-in (code 150)."
                    DeezerFailure.CAPTCHA ->
                        "Deeza asked for verification (captcha). Try signing in from the Deeza page or with an ARL."
                    DeezerFailure.PASSWORD_REFUSED_CODE -> "Deeza refused the sign-in (code ${code.orEmpty()})."
                    DeezerFailure.PASSWORD_REFUSED -> "Deeza rejected the email or password."
                    DeezerFailure.REDIRECT_UNEXPECTED -> "Deeza returned an unexpected redirect (HTTP ${code.orEmpty()})."
                    DeezerFailure.TOO_MANY_REDIRECTS -> "Deeza redirected too many times. Try again."
                    DeezerFailure.UNSAFE_REDIRECT -> "Deeza redirected to an unsafe address."
                    DeezerFailure.DNS_FAILED ->
                        "Could not reach the Deeza sign-in server. The network or a private " +
                            "DNS may be blocking it; try signing in from the Deeza page."
                    DeezerFailure.TIMEOUT -> "Deeza sign-in timed out (stage: $stageText). Try again."
                    DeezerFailure.TLS_FAILED -> "Could not establish a secure connection with Deeza sign-in (stage: $stageText). Try again."
                    DeezerFailure.CONNECT_FAILED ->
                        "Could not connect to the Deeza sign-in server (stage: $stageText). Check your internet " +
                            "connection and try again."
                    DeezerFailure.NETWORK_FAILED ->
                        "Could not reach Deeza (stage: $stageText). Check your internet connection and try again."
                    DeezerFailure.RATE_LIMITED -> "Deeza saw too many attempts. Try again in a few minutes."
                    DeezerFailure.BOT_CHALLENGE ->
                        "Deeza's sign-in page asked for verification (bot protection). Try signing in from the Deeza page."
                    DeezerFailure.UNEXPECTED -> "Deeza sign-in could not be completed."
                }
            }

        private fun stageText(stage: DeezerLoginStage): String = when (stage) {
            DeezerLoginStage.AUTH_PAGE -> "login page"
            DeezerLoginStage.PASSWORD_CHECK -> "password check"
            DeezerLoginStage.ARL_FETCH -> "token fetch"
        }
    }
}

/** Raw answer of one `gw-light.php` call. [errors] is the joined non-empty `error` map. */
internal data class GatewayAnswer(
    val status: Int,
    val result: JsonObject?,
    val errors: String = "",
) {
    val httpOk: Boolean get() = status in 200..299
}

/** Outcome of one media licence request (`media.deezer.com/v1/get_url`). */
internal sealed interface DeezerLicence {
    /** Full-file URL plus the format the media API actually granted (null when not reported). */
    data class Ok(val url: String, val format: String? = null) : DeezerLicence

    /** The format was refused (try the next rung). */
    data class Refused(val reason: String) : DeezerLicence

    /** Media API HTTP/transport refusal: abort the ladder instead of waiting on every format. */
    data class Failed(val reason: String) : DeezerLicence
}

/** Decrypted, ready-to-cache audio plus the metadata that was actually found in the bytes. */
data class DeezerAudio(
    val bytes: ByteArray,
    val mime: String,
    val codec: String,
    val sampleRate: Int,
    val bitRate: Int?,
    val label: String,
)

internal fun parseJsonObject(text: String): JsonObject? =
    runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()

internal fun JsonObject?.text(key: String): String? {
    val element = this?.get(key) as? JsonPrimitive ?: return null
    if (element is JsonNull) return null
    return element.content
}

internal fun JsonObject?.long(key: String): Long? {
    val element = this?.get(key) as? JsonPrimitive ?: return null
    if (element is JsonNull) return null
    return element.content.toLongOrNull() ?: element.content.toDoubleOrNull()?.toLong()
}

internal fun JsonObject?.bool(key: String): Boolean {
    val element = this?.get(key) as? JsonPrimitive ?: return false
    if (element is JsonNull) return false
    return element.content.equals("true", ignoreCase = true) || element.content == "1"
}

internal fun JsonObject?.obj(key: String): JsonObject? = this?.get(key) as? JsonObject

internal fun JsonObject?.array(key: String): JsonArray? = this?.get(key) as? JsonArray
