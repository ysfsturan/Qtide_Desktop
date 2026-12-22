package com.qtide.core.sources.tidal

import com.qtide.core.model.Quality
import com.qtide.core.model.SecretSource
import com.qtide.core.model.ServiceException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TidalSearchTest {

    private val secrets = SecretSource.of(mapOf(SecretSource.TIDAL_REFRESH_TOKEN to "rt-1"))

    @Test
    fun searchMapsRowsToTrackCandidates() {
        val http = FakeTidalHttp()
        enqueueSession(http, country = "TR")
        http.enqueueJson(
            200,
            """
            {"items":[
              {"id":123,"title":"Harder Better Faster Stronger","duration":224,"isrc":"GBDUW0000059","audioQuality":"LOSSLESS","explicit":true,
               "artists":[{"name":"Daft Punk"},{"name":"Guest"}],
               "album":{"title":"Discovery","cover":"https://resources.tidal.com/images/a.jpg"}},
              {"id":456,"title":"Fallback Artist","duration":180,"audioQuality":"HIGH",
               "artist":{"name":"Solo"},
               "album":{"title":"Album","cover":"abc12345-1234-5678-9abc-def012345678"}},
              {"id":789,"title":"No Cover","duration":100,"artist":{"name":"Solo"},"album":{"title":"Plain"}},
              {"title":"Missing id"}
            ]}
            """.trimIndent(),
        )

        val tracks = TidalClient(secrets, http).search("daft punk", Quality.HIRES)

        assertEquals(3, tracks.size)
        val first = tracks[0]
        assertEquals("123", first.id)
        assertEquals("Harder Better Faster Stronger", first.title)
        assertEquals("Daft Punk, Guest", first.artist)
        assertEquals("Discovery", first.album)
        assertEquals(224.0, first.durationSec!!, 0.0)
        assertEquals("GBDUW0000059", first.isrc)
        assertEquals("https://resources.tidal.com/images/a.jpg", first.artworkUrl)
        assertEquals("LOSSLESS", first.audioQuality)
        assertEquals(true, first.explicit)

        // A bare Tidal image UUID is expanded to the CDN path.
        val second = tracks[1]
        assertEquals("456", second.id)
        assertEquals("Solo", second.artist)
        assertEquals(
            "https://resources.tidal.com/images/abc12345/1234/5678/9abc/def012345678/640x640.jpg",
            second.artworkUrl,
        )
        assertNull(second.explicit)

        val third = tracks[2]
        assertEquals("789", third.id)
        assertNull(third.artworkUrl)

        val search = http.requests.last()
        assertEquals("GET", search.method)
        assertEquals("https://api.tidal.com/v1/search/tracks?query=daft%20punk&limit=20&countryCode=TR", search.url)
        assertEquals("Bearer cd-access", search.headers["Authorization"])
    }

    @Test
    fun searchKeepsStereoAndAtmosTwinsMarkedAndDropsExactCatalogueRepeats() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(
            200,
            """
            {"items":[
              {"id":111,"title":"Blinding Lights","duration":200,"isrc":"USUG11904206","audioQuality":"LOSSLESS","audioModes":["STEREO"],
               "artists":[{"name":"The Weeknd"}],"album":{"title":"After Hours","cover":"https://resources.tidal.com/images/b.jpg"}},
              {"id":112,"title":"Blinding Lights","duration":200,"isrc":"USUG11904206","audioQuality":"LOW","audioModes":["DOLBY_ATMOS"],
               "artists":[{"name":"The Weeknd"}],"album":{"title":"After Hours","cover":"https://resources.tidal.com/images/b.jpg"}},
              {"id":113,"title":"Blinding Lights","duration":200,"isrc":"USUG11904206","audioQuality":"LOW","audioModes":["DOLBY_ATMOS"],
               "artists":[{"name":"The Weeknd"}],"album":{"title":"After Hours","cover":"https://resources.tidal.com/images/b.jpg"}},
              {"id":114,"title":"Juna","duration":214,"audioQuality":"HI_RES_LOSSLESS","audioModes":["HIRES_LOSSLESS","LOSSLESS","STEREO"],
               "artists":[{"name":"Clairo"}],"album":{"title":"Charm"}}
            ]}
            """.trimIndent(),
        )

        val tracks = TidalClient(secrets, http).search("the weeknd", Quality.HIRES)

        assertEquals(listOf("111", "112", "114"), tracks.map { it.id })
        val stereo = tracks[0]
        assertEquals("LOSSLESS", stereo.audioQuality)
        assertEquals("STEREO", stereo.audioMode)
        assertEquals(listOf("STEREO"), stereo.audioModes)
        assertNull(stereo.atmos)
        assertEquals("flac", stereo.format)

        val atmos = tracks[1]
        assertEquals("DOLBY_ATMOS", atmos.audioQuality)
        assertEquals("DOLBY_ATMOS", atmos.audioMode)
        assertEquals(listOf("DOLBY_ATMOS"), atmos.audioModes)
        assertEquals(true, atmos.atmos)
        assertEquals("eac3-joc", atmos.format)

        val hires = tracks[2]
        assertEquals("HI_RES_LOSSLESS", hires.audioQuality)
        assertEquals("STEREO", hires.audioMode)
        assertTrue(hires.audioModes.contains("HIRES_LOSSLESS"))
        assertNull(hires.atmos)
        assertEquals("flac", hires.format)
    }

    @Test
    fun blankQueryMakesNoRequestAndNonOkAnswerIsEmpty() {
        val untouched = FakeTidalHttp()
        assertTrue(TidalClient(secrets, untouched).search("  ", Quality.HIRES).isEmpty())
        assertTrue(untouched.requests.isEmpty())

        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueue(503, "down")
        assertTrue(TidalClient(secrets, http).search("x", Quality.HIRES).isEmpty())
    }

    @Test
    fun searchUnauthorizedRefreshesOnceThenSignsOut() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueue(401, "unauthorized")
        enqueueSession(http)
        http.enqueueJson(200, """{"items":[{"id":1,"title":"T","artists":[{"name":"A"}],"album":{"title":"X"}}]}""")
        val tracks = TidalClient(secrets, http).search("x", Quality.HIRES)
        assertEquals(1, tracks.size)
        assertEquals(2, http.requests.count { it.url == TidalAuth.SESSIONS_URL })

        val denied = FakeTidalHttp()
        enqueueSession(denied)
        denied.enqueue(401, "unauthorized")
        enqueueSession(denied)
        denied.enqueue(401, "unauthorized")
        try {
            TidalClient(secrets, denied).search("x", Quality.HIRES)
            org.junit.Assert.fail("expected signed_out")
        } catch (e: ServiceException) {
            assertEquals("signed_out", e.code)
        }
    }

    @Test
    fun explicitAndCleanTwinsSurviveDedupeAndHintWordsAreStripped() {
        val http = FakeTidalHttp()
        enqueueSession(http)
        http.enqueueJson(
            200,
            """
            {"items":[
              {"id":201,"title":"Song (Clean)","duration":200,"audioQuality":"LOSSLESS","explicit":false,
               "artists":[{"name":"Artist"}],"album":{"title":"Album"}},
              {"id":202,"title":"Song (Explicit)","duration":200,"audioQuality":"LOSSLESS","explicit":true,
               "artists":[{"name":"Artist"}],"album":{"title":"Album"}},
              {"id":203,"title":"Song (Explicit)","duration":200,"audioQuality":"LOSSLESS","explicit":true,
               "artists":[{"name":"Artist"}],"album":{"title":"Album"}},
              {"id":204,"title":"Clean Bandit Song","duration":180,"audioQuality":"HIGH","explicit":false,
               "artists":[{"name":"Clean Bandit"}],"album":{"title":"Album"}}
            ]}
            """.trimIndent(),
        )

        val tracks = TidalClient(secrets, http).search("Song explicit", Quality.HIRES)

        // Explicit and clean editions are distinct dedupe keys; only the exact repeat is dropped.
        assertEquals(listOf("201", "202", "204"), tracks.map { it.id })
        assertEquals(false, tracks[0].explicit)
        assertEquals(true, tracks[1].explicit)
        assertEquals("Clean Bandit Song", tracks[2].title)
        // The hint word never goes upstream.
        assertTrue(http.requests.last().url.contains("query=Song&"))
    }
}
