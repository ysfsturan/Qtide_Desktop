package com.qtide.core.sources.tidal

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Opened Tidal session: the CD token, the Hi-Res token (falls back to CD) and country. */
data class TidalSession(
    val accessToken: String,
    val hiresToken: String,
    val country: String,
) {
    /** The token a step needs: the hi-res pair mints the top tier, the CD pair everything else. */
    fun tokenFor(step: String): String =
        if (step.startsWith("HI_RES") || step == "HIGH") hiresToken else accessToken
}

/** Result of `POST /device_authorization`: the code the user types at link.tidal.com. */
data class DeviceLogin(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val verificationUriComplete: String?,
    val expiresIn: Long,
    val interval: Long,
    /** `verificationUriComplete` (https) when Tidal sent one, else the plain verification page. */
    val link: String,
)

/** Result of one `POST /token` device-code poll. */
sealed interface DevicePoll {
    data object Pending : DevicePoll
    data object SlowDown : DevicePoll
    data object Expired : DevicePoll
    data object Denied : DevicePoll
    data class Ok(val refreshToken: String) : DevicePoll
    data class Failed(val reason: String) : DevicePoll
}

/** One candidate answer of `playbackinfopostpaywall` / OpenAPI `trackManifests` (manifest decoded). */
internal data class TidalFound(
    /** Progressive URL, or null for a DASH manifest. */
    val url: String?,
    /** DASH XML bytes (already absolutized), or null for a progressive file. */
    val xml: ByteArray?,
    val format: String,
    val codec: String,
    val container: String,
    val manifest: String,
    val label: String,
    val sampleRate: Int?,
    val bitDepth: Int?,
    val bitrate: Int?,
    val contentType: String,
    val baseUrl: String? = null,
    val audioMode: String? = null,
    val audioModes: List<String> = emptyList(),
    val atmos: Boolean? = null,
    val audioQuality: String? = null,
)

/** Attributes of a successful OpenAPI `trackManifests` answer. */
internal data class OpenApiAttrs(
    val formats: List<String>,
    val uri: String?,
    val preview: Boolean,
)

/** Result of one OpenAPI `trackManifests` call chain. */
internal data class OpenApiOutcome(
    val attrs: OpenApiAttrs? = null,
    val status: Int = 0,
    val reason: String = "",
    val unauthorized: Boolean = false,
    val rateLimited: Boolean = false,
    val permanent: Boolean = false,
    val retryable: Boolean = false,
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

internal fun JsonObject?.bool(key: String): Boolean? {
    val element = this?.get(key) as? JsonPrimitive ?: return null
    if (element is JsonNull) return null
    return when (element.content.trim().lowercase()) {
        "true", "1" -> true
        "false", "0" -> false
        else -> null
    }
}

internal fun JsonObject?.obj(key: String): JsonObject? = this?.get(key) as? JsonObject

internal fun JsonObject?.array(key: String): JsonArray? = this?.get(key) as? JsonArray

/** String items of a JSON array (non-strings skipped). */
internal fun JsonObject?.stringList(key: String): List<String> =
    array(key)?.mapNotNull { element ->
        (element as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.trim()?.takeIf { it.isNotEmpty() }
    } ?: emptyList()
