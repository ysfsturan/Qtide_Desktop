package com.qtide.core.protocol

import com.qtide.core.model.StreamMeta
import com.qtide.core.model.TrackCandidate
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Builders for the shared Mochy + BitChord + LastWave JSON documents. Built as
 * [JsonObject]s so field order is stable and null/unknown fields are simply omitted.
 * LastWave's AddonTrack/AddonStream models read the same `tracks` / stream fields
 * (`id`, `title`, `artist`, `album`, `duration`, `artworkURL`, `format`, `audioQuality`,
 * `audioMode`, `audioModes`, `atmos`, `bitDepth`, `sampleRate`; stream `url`, `format`,
 * `codec`, `manifest`, `quality`, `sampleRate`, `bitDepth`, `bitrate`, `encrypted`).
 * `albumArtworkURL` mirrors `artworkURL` so clients that prefer that alias (BitChord,
 * Mochy) still find the cover.
 */
object CombinedJson {

    fun searchResponse(tracks: List<TrackCandidate>): JsonObject = buildJsonObject {
        put("tracks", buildJsonArray {
            for (t in tracks) add(track(t))
        })
    }

    fun track(t: TrackCandidate): JsonObject = buildJsonObject {
        put("id", t.id)
        put("title", t.title)
        t.artist?.let { put("artist", it) }
        t.album?.let { put("album", it) }
        t.durationSec?.let { put("duration", JsonPrimitive(it)) }
        t.isrc?.let { put("isrc", it) }
        t.artworkUrl?.let {
            // BitChord and Mochy accept either key; LastWave reads artworkURL.
            put("artworkURL", it)
            put("albumArtworkURL", it)
        }
        t.format?.let { put("format", it) }
        t.audioQuality?.let { put("audioQuality", it) }
        t.bitDepth?.let { put("bitDepth", JsonPrimitive(it)) }
        t.sampleRate?.let { put("sampleRate", JsonPrimitive(it)) }
        if (t.explicit != null) put("explicit", JsonPrimitive(t.explicit))
        t.audioMode?.let { put("audioMode", it) }
        if (t.audioModes.isNotEmpty()) put("audioModes", buildJsonArray {
            for (mode in t.audioModes) add(JsonPrimitive(mode))
        })
        t.atmos?.let { put("atmos", JsonPrimitive(it)) }
    }

    fun streamResponse(url: String, meta: StreamMeta): JsonObject = buildJsonObject {
        put("url", url)
        put("format", meta.format)
        put("codec", meta.codec)
        put("container", meta.container)
        put("manifest", meta.manifest)
        meta.quality?.let { put("quality", it) }
        meta.audioQuality?.let { put("audioQuality", it) }
        meta.audioMode?.let { put("audioMode", it) }
        if (meta.audioModes.isNotEmpty()) put("audioModes", buildJsonArray {
            for (mode in meta.audioModes) add(JsonPrimitive(mode))
        })
        meta.atmos?.let { put("atmos", JsonPrimitive(it)) }
        meta.sampleRate?.let { put("sampleRate", JsonPrimitive(it)) }
        meta.bitDepth?.let { put("bitDepth", JsonPrimitive(it)) }
        meta.bitrate?.let { put("bitrate", JsonPrimitive(it)) }
        val mime = meta.contentType?.takeIf { it.startsWith("audio/") }
            ?: com.qtide.core.model.AudioFormat.mimeFor(meta.codec ?: meta.format)
        if (mime.isNotBlank()) put("mimeType", JsonPrimitive(mime))
        put("encrypted", JsonPrimitive(false))
    }

    fun healthResponse(version: String): JsonObject = buildJsonObject {
        put("status", "ok")
        put("app", "qtide")
        put("version", version)
    }

    @Suppress("unused")
    private fun emptyArray(): JsonArray = JsonArray(emptyList())
}
