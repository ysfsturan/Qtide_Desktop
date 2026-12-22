package com.qtide.core.protocol

import com.qtide.core.model.StreamMeta
import com.qtide.core.model.TrackCandidate
import com.qtide.core.util.QtideJson
import com.qtide.core.util.toJsonString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Plan 07 §1.3: exact JSON field names, types and null omission for both clients. */
class JsonShapeTest {

    private fun parse(text: String): JsonObject = QtideJson.parseToJsonElement(text).jsonObject

    @Test
    fun searchResponseOmitsNullFieldsAndKeepsRequiredOnes() {
        val full = TrackCandidate(
            id = "3135556",
            title = "Harder Better Faster Stronger",
            artist = "Daft Punk",
            album = "Discovery",
            durationSec = 225.0,
            isrc = "GBDUW0000059",
            artworkUrl = "https://example.invalid/cover.jpg",
            format = "flac",
            audioQuality = "LOSSLESS",
            bitDepth = 24,
            sampleRate = 96000,
            explicit = true,
        )
        val sparse = TrackCandidate(id = "1", title = "Bare")
        val json = parse(CombinedJson.searchResponse(listOf(full, sparse)).toJsonString())
        val tracks = json["tracks"]!!.let { it as kotlinx.serialization.json.JsonArray }
        assertEquals(2, tracks.size)

        val first = tracks[0].jsonObject
        assertEquals("3135556", first["id"]!!.jsonPrimitive.content)
        assertEquals("Harder Better Faster Stronger", first["title"]!!.jsonPrimitive.content)
        assertEquals("Daft Punk", first["artist"]!!.jsonPrimitive.content)
        assertEquals("Discovery", first["album"]!!.jsonPrimitive.content)
        // Duration is a number in seconds and may be fractional.
        assertEquals(225.0, first["duration"]!!.jsonPrimitive.content.toDouble(), 0.0)
        assertEquals("GBDUW0000059", first["isrc"]!!.jsonPrimitive.content)
        assertEquals("https://example.invalid/cover.jpg", first["artworkURL"]!!.jsonPrimitive.content)
        // Mochy and BitChord also read albumArtworkURL; both aliases carry the cover.
        assertEquals("https://example.invalid/cover.jpg", first["albumArtworkURL"]!!.jsonPrimitive.content)
        assertEquals("flac", first["format"]!!.jsonPrimitive.content)
        assertEquals("LOSSLESS", first["audioQuality"]!!.jsonPrimitive.content)
        assertEquals(24, first["bitDepth"]!!.jsonPrimitive.content.toInt())
        assertEquals(96000, first["sampleRate"]!!.jsonPrimitive.content.toInt())
        assertTrue(first["explicit"]!!.jsonPrimitive.boolean)
        assertFalse(first["explicit"]!!.jsonPrimitive.isString)

        val second = tracks[1].jsonObject
        assertEquals(setOf("id", "title"), second.keys)
        assertNull(second["artist"])
        assertNull(second["album"])
        assertNull(second["duration"])
        assertNull(second["isrc"])
        assertNull(second["artworkURL"])
        assertNull(second["albumArtworkURL"])
        assertNull(second["format"])
        assertNull(second["audioQuality"])
        assertNull(second["bitDepth"])
        assertNull(second["sampleRate"])
        assertNull(second["explicit"])
        assertFalse(second.toString().contains("null"))
    }

    @Test
    fun fractionalDurationSurvivesAsNumber() {
        val t = TrackCandidate(id = "42", title = "Half", durationSec = 12.5)
        val text = CombinedJson.searchResponse(listOf(t)).toJsonString()
        // Plain JSON number token (no quotes) so both clients parse it as a number.
        assertTrue(text.contains("\"duration\":12.5"))
        assertEquals(12.5, parse(text)["tracks"]!!.let { (it as kotlinx.serialization.json.JsonArray)[0].jsonObject }["duration"]!!.jsonPrimitive.content.toDouble(), 0.0)
    }

    @Test
    fun streamResponseHasAllRequiredFieldsAndBooleanEncryptedFalse() {
        val meta = StreamMeta(
            format = "flac",
            codec = "flac",
            container = "flac",
            manifest = "none",
            quality = "lossless",
            sampleRate = 44100,
            bitDepth = 16,
            bitrate = 1411,
            contentType = "audio/flac",
        )
        val url = "http://127.0.0.1:8765/0123456789abcdef0123456789abcdef/audio/" + "A".repeat(32)
        val text = CombinedJson.streamResponse(url, meta).toJsonString()
        val json = parse(text)

        assertEquals(url, json["url"]!!.jsonPrimitive.content)
        assertTrue(json["url"]!!.jsonPrimitive.content.startsWith("http://127.0.0.1:8765/"))
        assertTrue(json["url"]!!.jsonPrimitive.content.contains("/audio/"))
        assertEquals("flac", json["format"]!!.jsonPrimitive.content)
        assertEquals("flac", json["codec"]!!.jsonPrimitive.content)
        assertEquals("flac", json["container"]!!.jsonPrimitive.content)
        assertEquals("none", json["manifest"]!!.jsonPrimitive.content)
        assertEquals("lossless", json["quality"]!!.jsonPrimitive.content)
        assertEquals(44100, json["sampleRate"]!!.jsonPrimitive.content.toInt())
        assertEquals(16, json["bitDepth"]!!.jsonPrimitive.content.toInt())
        assertEquals(1411, json["bitrate"]!!.jsonPrimitive.content.toInt())
        assertEquals("audio/flac", json["mimeType"]!!.jsonPrimitive.content)

        // encrypted must be a JSON boolean false, not the string "false".
        assertTrue(text.contains("\"encrypted\":false"))
        assertFalse(text.contains("\"encrypted\":\"false\""))
        val encrypted = json["encrypted"]!!.jsonPrimitive
        assertFalse(encrypted.isString)
        assertFalse(encrypted.boolean)
    }

    @Test
    fun streamResponseOmitsOptionalMetaFields() {
        val meta = StreamMeta(format = "mp3", codec = "mp3", container = "mp3", manifest = "none")
        val json = parse(CombinedJson.streamResponse("http://127.0.0.1:8765/k/audio/x", meta).toJsonString())
        assertEquals(
            setOf("url", "format", "codec", "container", "manifest", "mimeType", "encrypted"),
            json.keys,
        )
        assertEquals("audio/mpeg", json["mimeType"]!!.jsonPrimitive.content)
    }

    @Test
    fun atmosAndAudioModeFieldsAreAdditiveAndBooleanWhenSet() {
        val track = TrackCandidate(
            id = "112",
            title = "Blinding Lights",
            format = "eac3-joc",
            audioQuality = "DOLBY_ATMOS",
            audioMode = "DOLBY_ATMOS",
            audioModes = listOf("DOLBY_ATMOS"),
            atmos = true,
        )
        val tj = CombinedJson.track(track)
        assertEquals("DOLBY_ATMOS", tj["audioMode"]!!.jsonPrimitive.content)
        assertEquals(1, (tj["audioModes"] as kotlinx.serialization.json.JsonArray).size)
        assertEquals("DOLBY_ATMOS", (tj["audioModes"] as kotlinx.serialization.json.JsonArray)[0].jsonPrimitive.content)
        assertTrue(tj["atmos"]!!.jsonPrimitive.boolean)
        assertFalse(tj["atmos"]!!.jsonPrimitive.isString)

        val meta = StreamMeta(
            format = "dash",
            codec = "eac3-joc",
            container = "mp4",
            manifest = "dash",
            quality = "Dolby Atmos · E-AC-3 JOC",
            sampleRate = 48000,
            contentType = "application/dash+xml",
            audioMode = "DOLBY_ATMOS",
            audioModes = listOf("DOLBY_ATMOS"),
            atmos = true,
            audioQuality = "DOLBY_ATMOS",
        )
        val text = CombinedJson.streamResponse("http://127.0.0.1:8765/k/audio/x.mpd", meta).toJsonString()
        val sj = parse(text)
        assertEquals("DOLBY_ATMOS", sj["audioQuality"]!!.jsonPrimitive.content)
        assertEquals("DOLBY_ATMOS", sj["audioMode"]!!.jsonPrimitive.content)
        assertEquals("DOLBY_ATMOS", (sj["audioModes"] as kotlinx.serialization.json.JsonArray)[0].jsonPrimitive.content)
        assertTrue(sj["atmos"]!!.jsonPrimitive.boolean)
        assertTrue(text.contains("\"encrypted\":false"))
        assertEquals("dash", sj["manifest"]!!.jsonPrimitive.content)
        assertEquals("eac3-joc", sj["codec"]!!.jsonPrimitive.content)
    }

    @Test
    fun healthResponseShape() {
        val json = parse(CombinedJson.healthResponse("0.1.0").toJsonString())
        assertEquals("ok", json["status"]!!.jsonPrimitive.content)
        assertEquals("qtide", json["app"]!!.jsonPrimitive.content)
        assertEquals("0.1.0", json["version"]!!.jsonPrimitive.content)
    }
}
