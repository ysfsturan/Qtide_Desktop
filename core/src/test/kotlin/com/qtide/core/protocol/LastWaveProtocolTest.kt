package com.qtide.core.protocol

import com.qtide.core.model.Quality
import com.qtide.core.model.Service
import com.qtide.core.model.StreamMeta
import com.qtide.core.model.TrackCandidate
import com.qtide.core.util.QtideJson
import com.qtide.core.util.QtideVersion
import com.qtide.core.util.toJsonString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 4: LastWave addon manifest, quality vocabulary and shared JSON shapes. */
class LastWaveProtocolTest {

    private fun parse(obj: JsonObject): JsonObject = QtideJson.parseToJsonElement(obj.toJsonString()).jsonObject

    @Test
    fun lastWaveManifestAdvertisesSearchAndStreamWithoutBitChordFlags() {
        for (service in Service.entries) {
            val m = parse(ManifestBuilder.lastWaveManifest(service))
            assertEquals(service.manifestId, m["id"]!!.jsonPrimitive.content)
            assertEquals(service.displayName, m["name"]!!.jsonPrimitive.content)
            assertEquals(QtideVersion.MANIFEST, m["version"]!!.jsonPrimitive.content)
            assertEquals(
                listOf("search", "stream"),
                m["resources"]!!.jsonArray.map { it.jsonPrimitive.content },
            )
            assertNull(m["allowDownloads"])
            assertNull(m["checkValidLossless"])
            assertNull(m["bitchordAuth"])
            assertNull(m["settings"])
        }
    }

    @Test
    fun lastWaveQualityVocabularyMapsToNormalisedTiers() {
        assertEquals(Quality.HIRES, Quality.parse(Service.TIDAL, "atmos"))
        assertEquals(Quality.HIRES, Quality.parse(Service.QOBUZ, "atmos"))
        assertEquals(Quality.LOSSLESS, Quality.parse(Service.DEEZER, "atmos"))

        for (service in Service.entries) {
            // Amazon's best tier is Lossless (UHD/HD FLAC), so hi_res maps to LOSSLESS there too.
            val expectedBest = if (service == Service.DEEZER || service == Service.AMAZON) Quality.LOSSLESS else Quality.HIRES
            assertEquals(expectedBest, Quality.parse(service, "hi_res"))
            assertEquals(Quality.LOSSLESS, Quality.parse(service, "lossless"))
        }
        assertEquals(Quality.HIRES, Quality.parse(Service.TIDAL, "HI_RES"))
        assertEquals(Quality.HIGH, Quality.parse(Service.TIDAL, "High"))
        assertEquals(Quality.LOW, Quality.parse(Service.TIDAL, "LOW"))
        assertEquals(Quality.HIGH, Quality.parse(Service.DEEZER, "high"))
        assertEquals(Quality.LOW, Quality.parse(Service.DEEZER, "low"))
        // Unknown or missing tier falls back to the service default.
        assertEquals(Quality.defaultFor(Service.QOBUZ), Quality.parse(Service.QOBUZ, null))
        assertEquals(Quality.defaultFor(Service.TIDAL), Quality.parse(Service.TIDAL, "bogus"))
    }

    @Test
    fun searchResponseMatchesLastWaveAddonTrackFields() {
        val tracks = listOf(
            TrackCandidate(
                id = "123",
                title = "One More Time",
                artist = "Daft Punk",
                album = "Discovery",
                durationSec = 320.0,
                artworkUrl = "https://example.invalid/cover.jpg",
                format = "flac",
                audioQuality = "LOSSLESS",
                audioMode = "STEREO",
                audioModes = listOf("STEREO"),
            ),
            TrackCandidate(
                id = "456",
                title = "Atmos Mix",
                artist = "Artist",
                format = "eac3-joc",
                audioQuality = "DOLBY_ATMOS",
                audioMode = "DOLBY_ATMOS",
                audioModes = listOf("DOLBY_ATMOS"),
                atmos = true,
            ),
        )
        val root = parse(CombinedJson.searchResponse(tracks))
        val arr = root["tracks"]!!.jsonArray
        assertEquals(2, arr.size)
        val first = arr[0].jsonObject
        assertEquals("123", first["id"]!!.jsonPrimitive.content)
        assertEquals("One More Time", first["title"]!!.jsonPrimitive.content)
        assertEquals("Daft Punk", first["artist"]!!.jsonPrimitive.content)
        assertEquals("Discovery", first["album"]!!.jsonPrimitive.content)
        assertEquals(320.0, first["duration"]!!.jsonPrimitive.double, 0.0)
        assertEquals("https://example.invalid/cover.jpg", first["artworkURL"]!!.jsonPrimitive.content)
        assertEquals("https://example.invalid/cover.jpg", first["albumArtworkURL"]!!.jsonPrimitive.content)
        assertEquals("flac", first["format"]!!.jsonPrimitive.content)
        assertEquals("LOSSLESS", first["audioQuality"]!!.jsonPrimitive.content)
        assertEquals(listOf("STEREO"), first["audioModes"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertNull(first["atmos"])
        assertNull(first["isrc"])

        val second = arr[1].jsonObject
        assertTrue(second["atmos"]!!.jsonPrimitive.boolean)
        assertEquals("DOLBY_ATMOS", second["audioMode"]!!.jsonPrimitive.content)
    }

    @Test
    fun streamResponseMatchesLastWaveAddonStreamFields() {
        val meta = StreamMeta(
            format = "flac",
            codec = "flac",
            container = "flac",
            manifest = "none",
            quality = "FLAC 24-bit 96 kHz",
            sampleRate = 96000,
            bitDepth = 24,
            bitrate = 2304,
            audioQuality = "HI_RES_LOSSLESS",
        )
        val root = parse(CombinedJson.streamResponse("http://127.0.0.1:8765/key/audio/token", meta))
        assertEquals("http://127.0.0.1:8765/key/audio/token", root["url"]!!.jsonPrimitive.content)
        assertEquals("flac", root["format"]!!.jsonPrimitive.content)
        assertEquals("flac", root["codec"]!!.jsonPrimitive.content)
        assertEquals("none", root["manifest"]!!.jsonPrimitive.content)
        assertEquals("HI_RES_LOSSLESS", root["audioQuality"]!!.jsonPrimitive.content)
        assertEquals(96000, root["sampleRate"]!!.jsonPrimitive.content.toInt())
        assertEquals(24, root["bitDepth"]!!.jsonPrimitive.content.toInt())
        assertEquals(2304, root["bitrate"]!!.jsonPrimitive.content.toInt())
        assertEquals(false, root["encrypted"]!!.jsonPrimitive.boolean)
    }
}
