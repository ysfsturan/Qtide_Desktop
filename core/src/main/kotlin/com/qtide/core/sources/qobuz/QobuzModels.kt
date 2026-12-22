package com.qtide.core.sources.qobuz

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Account/session data needed by the Qobuz client (never logged). */
internal data class QobuzSession(
    val userToken: String,
    val appId: String,
    val secrets: List<String>,
    val country: String = "",
    val who: String? = null,
    val plan: String? = null,
)

/** One resolved signed FLAC URL plus the metadata Qobuz actually granted. */
internal data class QobuzFound(
    val url: String,
    val label: String,
    val sampleRate: Int,
    val bitDepth: Int,
)

/** Outcome of one buffered Qobuz API call. */
internal data class QobuzAnswer(
    val status: Int,
    val body: JsonObject?,
    val refusal: String = "",
    val retryAfterSeconds: Int? = null,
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

internal fun JsonObject?.double(key: String): Double? {
    val element = this?.get(key) as? JsonPrimitive ?: return null
    if (element is JsonNull) return null
    return element.content.toDoubleOrNull()
}

internal fun JsonObject?.bool(key: String): Boolean {
    val element = this?.get(key) as? JsonPrimitive ?: return false
    if (element is JsonNull) return false
    return element.content.equals("true", ignoreCase = true) || element.content == "1"
}

internal fun JsonObject?.obj(key: String): JsonObject? = this?.get(key) as? JsonObject

internal fun JsonObject?.array(key: String): JsonArray? = this?.get(key) as? JsonArray
