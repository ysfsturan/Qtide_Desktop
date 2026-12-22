package com.qtide.core.sources.deezer

import com.qtide.core.model.Quality
import com.qtide.core.model.SecretSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeezerSearchTest {

    private fun client(http: FakeDeezerHttp) =
        DeezerClient(SecretSource.of(mapOf(SecretSource.DEEZER_ARL to TEST_ARL)), http)

    @Test
    fun searchMapsPublicApiRowsToTrackCandidates() {
        val http = FakeDeezerHttp()
        http.enqueueJson(200, userDataJson())
        http.enqueueJson(
            200,
            """
            {"data":[
              {"id":3135556,"title":"Harder Better Faster Stronger","duration":224,"isrc":"GBDUW0000059",
               "artist":{"name":"Daft Punk"},
               "album":{"title":"Discovery","cover_xl":"https://e-cdns-images.dzcdn.net/images/cover/a.jpg"}},
              {"id":42,"title":"No Art","duration":180,"explicit_lyrics":true,
               "artist":{"name":"Someone"},
               "album":{"title":"Album","cover_xl":"//img.example/cover.jpg"}},
              {"id":43,"title":"Big Cover","duration":200,
               "artist":{"name":"Someone"},
               "album":{"title":"Album","cover_big":"http://cdn-images.dzcdn.net/images/cover/b.jpg"}},
              {"id":44,"title":"Medium Cover","duration":201,
               "artist":{"name":"Someone"},
               "album":{"title":"Album","cover_medium":"https://cdn-images.dzcdn.net/images/cover/c.jpg"}},
              {"title":"Missing id"}
            ]}
            """.trimIndent(),
        )

        val tracks = client(http).search("daft punk", Quality.LOSSLESS)

        assertEquals(4, tracks.size)
        val first = tracks[0]
        assertEquals("3135556", first.id)
        assertEquals("Harder Better Faster Stronger", first.title)
        assertEquals("Daft Punk", first.artist)
        assertEquals("Discovery", first.album)
        assertEquals(224.0, first.durationSec!!, 0.0)
        assertEquals("GBDUW0000059", first.isrc)
        assertEquals("https://e-cdns-images.dzcdn.net/images/cover/a.jpg", first.artworkUrl)
        assertNull(first.format)
        assertNull(first.audioQuality)
        assertNull(first.explicit)

        assertEquals("https://img.example/cover.jpg", tracks[1].artworkUrl)
        assertNull(tracks[1].isrc)
        assertEquals(true, tracks[1].explicit)

        // Smaller cover fallbacks are used and plain http covers are upgraded for the apps' HTTPS guards.
        assertEquals("https://cdn-images.dzcdn.net/images/cover/b.jpg", tracks[2].artworkUrl)
        assertEquals("https://cdn-images.dzcdn.net/images/cover/c.jpg", tracks[3].artworkUrl)

        val searchReq = http.requests.last()
        assertEquals("GET", searchReq.method)
        assertTrue(searchReq.url.startsWith("https://api.deezer.com/search?q=daft%20punk&limit=20"))
        assertTrue(searchReq.headers["User-Agent"].orEmpty().contains("Chrome/124"))
        assertEquals(2, http.requests.size)
    }

    @Test
    fun blankQueryAndNonOkSearchAreHandledSafely() {
        val untouched = FakeDeezerHttp()
        assertTrue(client(untouched).search("   ", Quality.LOSSLESS).isEmpty())
        assertTrue(untouched.requests.isEmpty())

        val http = FakeDeezerHttp()
        http.enqueueJson(200, userDataJson())
        http.enqueue(500, "boom")
        assertTrue(client(http).search("x", Quality.LOSSLESS).isEmpty())
    }
}
