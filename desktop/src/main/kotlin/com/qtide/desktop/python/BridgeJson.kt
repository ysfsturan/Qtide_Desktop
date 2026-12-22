package com.qtide.desktop.python

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** Lenient readers for the JSON objects the Python bridges return (kotlinx.serialization twin of org.json). */
internal fun parseBridgeObject(raw: String): JsonObject? =
    runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()

internal fun JsonObject.str(key: String): String? =
    this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

internal fun JsonObject.longOrNull(key: String): Long? =
    this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.longOrNull?.takeIf { it > 0L }

internal fun JsonObject.intOrNull(key: String): Int? =
    this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.intOrNull?.takeIf { it > 0 }

internal fun JsonObject.doubleOrNull(key: String): Double? =
    this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.doubleOrNull?.takeIf { it.isFinite() && it > 0.0 }

internal fun JsonObject.boolOrNull(key: String): Boolean? =
    this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.booleanOrNull

internal fun JsonObject.bool(key: String, default: Boolean = false): Boolean =
    boolOrNull(key) ?: default
