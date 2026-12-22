package com.qtide.core.protocol

import com.qtide.core.model.Quality
import com.qtide.core.model.Service
import com.qtide.core.util.QtideJson
import com.qtide.core.util.QtideVersion
import com.qtide.core.util.toJsonString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ManifestBuilderTest {

    private fun parse(obj: JsonObject): JsonObject = QtideJson.parseToJsonElement(obj.toJsonString()).jsonObject

    private fun optionValues(manifest: JsonObject): List<String> {
        val settings = manifest["settings"]!!.jsonArray
        val quality = settings.map { it.jsonObject }.first { it["key"]!!.jsonPrimitive.content == "quality" }
        return quality["options"]!!.jsonArray.map { it.jsonObject["value"]!!.jsonPrimitive.content }
    }

    @Test
    fun mochyManifestsHaveExpectedIdsNamesAndOptions() {
        val expected = mapOf(
            Service.DEEZER to ("qtide-deezer" to listOf("lossless", "high", "low")),
            Service.QOBUZ to ("qtide-qobuz" to listOf("hires", "lossless")),
            Service.TIDAL to ("qtide-tidal" to listOf("hires", "lossless", "high", "low")),
            Service.APPLE to ("qtide-apple" to listOf("hires", "lossless", "high")),
            Service.AMAZON to ("qtide-amazon" to listOf("lossless", "high", "low")),
        )
        for ((service, exp) in expected) {
            val m = parse(ManifestBuilder.manifest(service, bitChordPath = false))
            assertEquals(exp.first, m["id"]!!.jsonPrimitive.content)
            assertEquals(service.displayName, m["name"]!!.jsonPrimitive.content)
            assertEquals(QtideVersion.MANIFEST, m["version"]!!.jsonPrimitive.content)
            assertTrue(m["name"]!!.jsonPrimitive.content.startsWith("Qtide ") && !m["name"]!!.jsonPrimitive.content.contains("-"))
            assertEquals(listOf("search", "stream"), m["resources"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals(listOf("quality"), m["settings"]!!.jsonArray.map { it.jsonObject["key"]!!.jsonPrimitive.content })
            assertEquals(exp.second, optionValues(m))
            assertEquals(Quality.optionsFor(service).map { it.value }, exp.second)
            assertNull(m["allowDownloads"])
            assertNull(m["checkValidLossless"])
            assertNull(m["bitchordAuth"])
            // Mochy needs public HTTPS pictures and the cover CDNs declared so artwork loads.
            val iconUrl = "${ManifestBuilder.ART_WEB_BASE}/icon-${ManifestBuilder.artName(service)}.png"
            assertEquals(iconUrl, m["icon"]!!.jsonPrimitive.content)
            assertEquals(ManifestBuilder.MODULE_BANNER, m["banner"]!!.jsonPrimitive.content)
            assertEquals("${ManifestBuilder.ART_WEB_BASE}/banner.png", m["banner"]!!.jsonPrimitive.content)
            assertFalse(m["icon"]!!.jsonPrimitive.content.contains(service.slug))
            assertFalse(m["icon"]!!.jsonPrimitive.content.contains("qtide-old"))
            assertTrue(m["icon"]!!.jsonPrimitive.content.startsWith("https://"))
            assertTrue(m["banner"]!!.jsonPrimitive.content.startsWith("https://"))
            assertEquals(
                ManifestBuilder.artworkDomains(service),
                m["domains"]!!.jsonArray.map { it.jsonPrimitive.content },
            )
            val setting = m["settings"]!!.jsonArray[0].jsonObject
            assertEquals("select", setting["type"]!!.jsonPrimitive.content)
            assertEquals(exp.second.first(), setting["default"]!!.jsonPrimitive.content)
        }
        assertEquals(listOf("cdn-images.dzcdn.net", "e-cdns-images.dzcdn.net"), ManifestBuilder.artworkDomains(Service.DEEZER))
        assertEquals(listOf("static.qobuz.com"), ManifestBuilder.artworkDomains(Service.QOBUZ))
        assertEquals(listOf("resources.tidal.com"), ManifestBuilder.artworkDomains(Service.TIDAL))
        assertEquals(
            listOf(
                "is1-ssl.mzstatic.com",
                "is2-ssl.mzstatic.com",
                "is3-ssl.mzstatic.com",
                "is4-ssl.mzstatic.com",
                "is5-ssl.mzstatic.com",
            ),
            ManifestBuilder.artworkDomains(Service.APPLE),
        )
        assertEquals("https://ggottes.github.io/qtide/assets/mochy/icon-appel.png", ManifestBuilder.moduleIcon(Service.APPLE))
        assertEquals(
            listOf("m.media-amazon.com", "images-na.ssl-images-amazon.com"),
            ManifestBuilder.artworkDomains(Service.AMAZON),
        )
        assertEquals("https://ggottes.github.io/qtide/assets/mochy/icon-amazin.png", ManifestBuilder.moduleIcon(Service.AMAZON))
        assertEquals(
            listOf("deeza", "kobuz", "tydal", "appel", "amazin"),
            Service.entries.map { ManifestBuilder.artName(it) },
        )
    }

    @Test
    fun bitChordAndLastWaveManifestsStayFreeOfMochyPictureFields() {
        for (service in Service.entries) {
            val bitChord = parse(ManifestBuilder.manifest(service, bitChordPath = true, bitchordAuth = false))
            assertNull(bitChord["icon"])
            assertNull(bitChord["banner"])
            assertNull(bitChord["domains"])
            val lastWave = parse(ManifestBuilder.lastWaveManifest(service))
            assertNull(lastWave["icon"])
            assertNull(lastWave["banner"])
            assertNull(lastWave["domains"])
            assertNull(lastWave["settings"])
        }
    }

    @Test
    fun bitChordManifestHasFlagsAndSameOptionOrder() {
        for (service in Service.entries) {
            val m = parse(ManifestBuilder.manifest(service, bitChordPath = true, bitchordAuth = false))
            assertEquals(service.manifestId, m["id"]!!.jsonPrimitive.content)
            assertEquals(1, m["allowDownloads"]!!.jsonPrimitive.int)
            assertEquals(0, m["checkValidLossless"]!!.jsonPrimitive.int)
            assertFalse(m["bitchordAuth"]!!.jsonPrimitive.boolean)
            assertEquals(Quality.optionsFor(service).map { it.value }, optionValues(m))
            assertTrue(m["bitchordAuth"] is JsonPrimitive)
            assertTrue(optionValues(m).first() == Quality.defaultFor(service).value)

            val authed = parse(ManifestBuilder.manifest(service, bitChordPath = true, bitchordAuth = true))
            assertTrue(authed["bitchordAuth"]!!.jsonPrimitive.boolean)
        }
    }

    @Test
    fun optionValuesMatchMochyQualityChipRegexes() {
        val hiRes = Regex("hi[-_ ]?res|24[-_ ]?bit|max", RegexOption.IGNORE_CASE)
        val lossless = Regex("lossless|flac|alac|hi[-_ ]?fi|\\bcd\\b|16[-_ ]?bit", RegexOption.IGNORE_CASE)
        val high = Regex("high|320|256|normal|standard", RegexOption.IGNORE_CASE)
        val low = Regex("low|96|128|min", RegexOption.IGNORE_CASE)

        val values = ManifestBuilder.optionValues(Service.DEEZER)
        assertEquals(listOf("lossless", "high", "low"), values)
        assertTrue(lossless.containsMatchIn(values[0]))
        assertTrue(high.containsMatchIn(values[1]))
        assertTrue(low.containsMatchIn(values[2]))
        assertFalse(hiRes.containsMatchIn(values[0]))

        val qobuz = ManifestBuilder.optionValues(Service.QOBUZ)
        assertTrue(hiRes.containsMatchIn(qobuz[0]))
        assertTrue(lossless.containsMatchIn(qobuz[1]))

        val tidal = ManifestBuilder.optionValues(Service.TIDAL)
        assertTrue(hiRes.containsMatchIn(tidal[0]))
        assertTrue(lossless.containsMatchIn(tidal[1]))
        assertTrue(high.containsMatchIn(tidal[2]))
        assertTrue(low.containsMatchIn(tidal[3]))

        val apple = ManifestBuilder.optionValues(Service.APPLE)
        assertEquals(listOf("hires", "lossless", "high"), apple)
        assertTrue(hiRes.containsMatchIn(apple[0]))
        assertTrue(lossless.containsMatchIn(apple[1]))
        assertTrue(high.containsMatchIn(apple[2]))

        val amazon = ManifestBuilder.optionValues(Service.AMAZON)
        assertEquals(listOf("lossless", "high", "low"), amazon)
        assertTrue(lossless.containsMatchIn(amazon[0]))
        assertTrue(high.containsMatchIn(amazon[1]))
        assertTrue(low.containsMatchIn(amazon[2]))
        assertFalse(hiRes.containsMatchIn(amazon[0]))
    }

    @Test
    fun settingsOptionsCarryValueAndLabel() {
        val m = parse(ManifestBuilder.manifest(Service.DEEZER, bitChordPath = false))
        val options = m["settings"]!!.jsonArray[0].jsonObject["options"]!!.jsonArray
        for (o in options) {
            val obj = o.jsonObject
            assertTrue(obj["value"]!!.jsonPrimitive.content.isNotBlank())
            assertTrue(obj["label"]!!.jsonPrimitive.content.isNotBlank())
        }
        val arr: JsonArray = m["resources"]!!.jsonArray
        assertEquals(2, arr.size)
    }
}
