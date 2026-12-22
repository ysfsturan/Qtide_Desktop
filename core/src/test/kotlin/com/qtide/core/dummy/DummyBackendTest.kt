package com.qtide.core.dummy

import com.qtide.core.model.Quality
import com.qtide.core.model.ResolvedStream
import com.qtide.core.model.Service
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Mirrors Mochy's TrackMatcher.ranked thresholds: a candidate only plays when
 * title similarity >= 0.52, artist similarity >= 0.45 and the weighted total >= 0.68
 * (weight 0.48 title + 0.30 artist + 0.18 duration + 0.04 album).
 */
class DummyBackendTest {

    private fun backend() = DummyBackend(Service.DEEZER)

    private fun search(q: String) = backend().search(q, Quality.LOSSLESS)

    @Test
    fun mochyQuerySplitsIntoMatchingArtistAndTitle() {
        // Mochy builds "<first artist> <core title>" and expects the module to echo a match.
        val tracks = search("Daft Punk Harder Better Faster Stronger")
        val exact = tracks.firstOrNull { it.artist == "Daft Punk" && it.title == "Harder Better Faster Stronger" }
        assertNotNull("exact artist/title split must be offered", exact)
        assertTrue(tracks.any { it.artist == "Daft" && it.title == "Punk Harder Better Faster Stronger" })
        // Fixed demo rows are still there at the end.
        assertEquals(3, tracks.count { it.id in DummyBackend.TRACK_IDS })
    }

    @Test
    fun exactSplitPassesMochyMatcherThresholdsEvenWithDummyDuration() {
        val tracks = search("Sezen Aksu Gulumse")
        val exact = tracks.first { it.artist == "Sezen Aksu" && it.title == "Gulumse" }
        val title = 1.0 // core(title) == core(query title)
        val artist = 1.0 // lead artist matches exactly
        // Dummy duration 12 s vs a typical 200 s song -> duration score 0; album no bonus -> 0.
        val totalWith2Artists = 0.48 * title + 0.30 * (0.72 * artist) + 0.18 * 0.0 + 0.04 * 0.0
        val totalSingleArtist = 0.48 * title + 0.30 * artist + 0.18 * 0.0 + 0.04 * 0.0
        assertTrue("two-artist query total=$totalWith2Artists", totalWith2Artists >= 0.68)
        assertTrue("single-artist total=$totalSingleArtist", totalSingleArtist >= 0.68)
        assertTrue((exact.durationSec ?: 0.0) > 0.0)
    }

    @Test
    fun singleTokenQueryBecomesTitleAndArtistCandidate() {
        val tracks = search("test")
        val echo = tracks.first()
        assertTrue(echo.id.startsWith("echo-"))
        assertEquals("test", echo.title)
        assertEquals("test", echo.artist)
        assertEquals(3, tracks.count { it.id in DummyBackend.TRACK_IDS })
    }

    @Test
    fun blankQueryHasNoResults() {
        assertTrue(search("").isEmpty())
        assertTrue(search("   ").isEmpty())
    }

    @Test
    fun idsAreDeterministicUrlSafeAndResolvable() {
        val a = search("Daft Punk Around The World").first { it.artist == "Daft Punk" && it.title == "Around The World" }
        val b = search("Daft Punk Around The World").first { it.artist == "Daft Punk" && it.title == "Around The World" }
        assertEquals(a.id, b.id)
        assertTrue(a.id.matches(Regex("[a-z0-9-]+")))
        assertTrue(a.id.length <= 64)

        val resolved = backend().resolveStream(a.id, Quality.LOSSLESS)
        assertTrue(resolved is ResolvedStream.Cached)
        val cached = resolved as ResolvedStream.Cached
        assertEquals("audio/mpeg", cached.meta.contentType)
        assertEquals(DummyBackend.META, cached.meta)
        assertNotNull(backend().cachedBytes(a.id, Quality.LOSSLESS))
        assertNull(backend().resolveStream("echo-unknown", Quality.LOSSLESS))
        assertNull(backend().resolveStream("nope", Quality.LOSSLESS))
        assertNull(backend().cachedBytes("nope", Quality.LOSSLESS))
    }

    @Test
    fun allThreeServicesEchoTheSameWay() {
        for (service in Service.entries) {
            val tracks = DummyBackend(service).search("Tarkan Kuzu Kuzu", Quality.LOSSLESS)
            assertNotNull(tracks.firstOrNull { it.artist == "Tarkan" && it.title == "Kuzu Kuzu" })
        }
    }
}
