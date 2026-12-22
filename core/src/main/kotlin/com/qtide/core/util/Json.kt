package com.qtide.core.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Shared JSON configuration: defaults encoded, nulls omitted, unknown keys ignored on read. */
val QtideJson: Json = Json {
    encodeDefaults = true
    explicitNulls = false
    ignoreUnknownKeys = true
    isLenient = false
}

fun JsonElement.toJsonString(): String = QtideJson.encodeToString(JsonElement.serializer(), this)

fun jsonString(value: String): JsonPrimitive = JsonPrimitive(value)

fun jsonError(code: String): JsonObject = JsonObject(mapOf("error" to JsonPrimitive(code)))
