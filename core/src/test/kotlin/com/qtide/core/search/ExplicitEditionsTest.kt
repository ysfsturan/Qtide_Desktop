package com.qtide.core.search

import com.qtide.core.model.TrackCandidate
import com.qtide.core.protocol.CombinedJson
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExplicitEditionsTest {

    private fun track(
        id: String,
        title: String,
        artist: String = "Artist",
        duration: Double? = 180.0,
        explicit: Boolean? = null,
    ) = TrackCandidate(id = id, title = title, artist = artist, durationSec = duration, explicit = explicit)

    @Test
    fun editionMarkersAreParsedFromTitles() {
        assertEquals(ExplicitEditions.Edition.EXPLICIT, ExplicitEditions.editionMarker("Song (Explicit)"))
        assertEquals(ExplicitEditions.Edition.EXPLICIT, ExplicitEditions.editionMarker("Song [Explicit]"))
        assertEquals(ExplicitEditions.Edition.CLEAN, ExplicitEditions.editionMarker("Song (Clean)"))
        assertEquals(ExplicitEditions.Edition.CLEAN, ExplicitEditions.editionMarker("Song (Edited)"))
        assertEquals(ExplicitEditions.Edition.CLEAN, ExplicitEditions.editionMarker("Song (Censored)"))
        assertEquals(ExplicitEditions.Edition.CLEAN, ExplicitEditions.editionMarker("Song (Radio Edit)"))
        assertNull(ExplicitEditions.editionMarker("Song (Live)"))
        assertNull(ExplicitEditions.editionMarker("Song"))
        // Real catalogue spellings beyond the bare word.
        assertEquals(ExplicitEditions.Edition.EXPLICIT, ExplicitEditions.editionMarker("Song (Explicit Version)"))
        assertEquals(ExplicitEditions.Edition.EXPLICIT, ExplicitEditions.editionMarker("Song [Explicit Content]"))
        assertEquals(ExplicitEditions.Edition.EXPLICIT, ExplicitEditions.editionMarker("Song (Parental Advisory Explicit Content)"))
        assertEquals(ExplicitEditions.Edition.EXPLICIT, ExplicitEditions.editionMarker("Song (Dirty Version)"))
        assertEquals(ExplicitEditions.Edition.EXPLICIT, ExplicitEditions.editionMarker("Song - Explicit"))
        assertEquals(ExplicitEditions.Edition.CLEAN, ExplicitEditions.editionMarker("Song (Clean Version)"))
        assertEquals(ExplicitEditions.Edition.CLEAN, ExplicitEditions.editionMarker("Song [Clean Edit]"))
        assertEquals(ExplicitEditions.Edition.CLEAN, ExplicitEditions.editionMarker("Song (Edited Version)"))
        assertEquals(ExplicitEditions.Edition.CLEAN, ExplicitEditions.editionMarker("Song - Clean"))
        assertEquals(ExplicitEditions.Edition.CLEAN, ExplicitEditions.editionMarker("Song - Clean Version"))
        // Markers are stripped from the normalized twin title.
        assertEquals("song", ExplicitEditions.normalizeTitle("Song (Explicit Version)"))
        assertEquals("song", ExplicitEditions.normalizeTitle("Song - Clean Version"))
        assertEquals("song", ExplicitEditions.normalizeTitle("Song [Parental Advisory]"))
        assertEquals("song part 2", ExplicitEditions.normalizeTitle("Song - Part 2"))

        // A title marker wins over the row flag.
        assertEquals(ExplicitEditions.Edition.EXPLICIT, ExplicitEditions.editionOf(track("1", "Song [EXPLICIT]", explicit = false)))
        assertEquals(ExplicitEditions.Edition.CLEAN, ExplicitEditions.editionOf(track("1", "Song", explicit = false)))
        assertEquals(ExplicitEditions.Edition.EXPLICIT, ExplicitEditions.editionOf(track("1", "Song", explicit = true)))
        assertEquals(ExplicitEditions.Edition.UNKNOWN, ExplicitEditions.editionOf(track("1", "Song", explicit = null)))
    }

    @Test
    fun queryHintsAreStrippedFromTheUpstreamQuery() {
        assertEquals("Tarkan Kiss Kiss", ExplicitEditions.cleanQuery("Tarkan Kiss Kiss explicit"))
        assertEquals("Tarkan Kiss Kiss", ExplicitEditions.cleanQuery("Tarkan explicit clean sansürsüz sansürlü uncensored Kiss Kiss"))
        // Ordinary words that merely contain a hint word stay untouched.
        assertEquals("Clean Bandit Solo", ExplicitEditions.cleanQuery("Clean Bandit Solo"))

        val hints = ExplicitEditions.parseQuery("Şarkı sansürsüz")
        assertEquals("Şarkı", hints.cleaned)
        assertEquals(ExplicitEditions.Edition.EXPLICIT, hints.prefer)
        assertEquals(ExplicitEditions.Edition.CLEAN, ExplicitEditions.parseQuery("Song clean").prefer)
        assertEquals(ExplicitEditions.Edition.EXPLICIT, ExplicitEditions.parseQuery("Song uncensored").prefer)
        assertEquals(ExplicitEditions.Edition.CLEAN, ExplicitEditions.parseQuery("Song sansürlü").prefer)
        assertNull(ExplicitEditions.parseQuery("Song").prefer)
        // Hint-only query falls back to the original instead of becoming blank.
        assertEquals("explicit", ExplicitEditions.cleanQuery("explicit"))
        // Bracketed / dash markers are whole units: no stray "Version)" token leaks upstream.
        val bracketed = ExplicitEditions.parseQuery("Song (Explicit Version)")
        assertEquals("Song", bracketed.cleaned)
        assertEquals(ExplicitEditions.Edition.EXPLICIT, bracketed.prefer)
        val cleanBracketed = ExplicitEditions.parseQuery("Song [Clean Version]")
        assertEquals("Song", cleanBracketed.cleaned)
        assertEquals(ExplicitEditions.Edition.CLEAN, cleanBracketed.prefer)
        val dashedTitle = ExplicitEditions.parseQuery("Song - Clean Version")
        assertEquals("Song", dashedTitle.cleaned)
        assertEquals(ExplicitEditions.Edition.CLEAN, dashedTitle.prefer)
        assertEquals("Song", ExplicitEditions.cleanQuery("Song explicit version"))
        assertEquals("Song", ExplicitEditions.cleanQuery("Song (Parental Advisory Explicit Content)"))
        assertEquals("Clean Bandit Solo", ExplicitEditions.cleanQuery("Clean Bandit Solo (Clean Version)"))
    }

    @Test
    fun explicitTwinIsRankedBeforeCleanTwinAndCleanIsKept() {
        val tracks = listOf(
            track("clean", "Song (Clean)", explicit = false),
            track("explicit", "Song (Explicit)", explicit = true),
            track("other", "Other", duration = 50.0),
        )
        val ranked = ExplicitEditions.rank(tracks)
        assertEquals(listOf("explicit", "clean", "other"), ranked.map { it.id })
        assertEquals(3, ranked.size)

        // Clean-first flips the twins without dropping either.
        val cleanFirst = ExplicitEditions.rank(tracks, ExplicitEditions.Edition.CLEAN)
        assertEquals(listOf("clean", "explicit", "other"), cleanFirst.map { it.id })
        // "Fark etmez" (null preference) changes nothing.
        assertEquals(tracks.map { it.id }, ExplicitEditions.rank(tracks, null).map { it.id })
    }

    @Test
    fun twinGroupingUsesNormalizedTitlePrimaryArtistAndTwoSecondWindow() {
        val tracks = listOf(
            track("clean", "Güzel Şarkı (Clean)", artist = "Ali, Veli", duration = 200.0, explicit = false),
            track("explicit", "Guzel Sarki [Explicit]", artist = "Ali feat. Can", duration = 202.0, explicit = true),
            track("far", "Song", artist = "B", duration = 100.0, explicit = false),
            track("far-explicit", "Song", artist = "B", duration = 103.0, explicit = true),
            track("otherArtist", "Song", artist = "C", duration = 100.0, explicit = true),
        )
        val ranked = ExplicitEditions.rank(tracks)
        // Within ±2 s the twins reorder; 3 s apart and a different main artist are not twins.
        assertEquals(listOf("explicit", "clean", "far", "far-explicit", "otherArtist"), ranked.map { it.id })
        // Rows without a title flag use the catalogue explicit flag (true beats unknown, null stays last).
        val byFlag = ExplicitEditions.rank(
            listOf(
                track("cleanFlag", "Song", explicit = false),
                track("unknown", "Song", explicit = null),
                track("explicitFlag", "Song", explicit = true),
            ),
        )
        assertEquals(listOf("explicitFlag", "unknown", "cleanFlag"), byFlag.map { it.id })
    }

    @Test
    fun twinSwapOnlyTouchesTheTwinsOwnPositions() {
        // Regression: the explicit/clean twin pair sits in the middle of the result list
        // (the normal case when a catalogue returns several matches). The swap must rewrite
        // the pair's own slots and leave the rows before and after them untouched.
        val tracks = listOf(
            track("a", "Alpha", duration = 100.0, explicit = false),
            track("b", "Bravo", duration = 120.0, explicit = true),
            track("clean", "Song (Clean Version)", duration = 180.0, explicit = false),
            track("c", "Charlie", duration = 140.0, explicit = false),
            track("explicit", "Song (Explicit Version)", duration = 181.0, explicit = true),
            track("d", "Delta", duration = 160.0, explicit = false),
        )
        val ranked = ExplicitEditions.rank(tracks)
        assertEquals(listOf("a", "b", "explicit", "c", "clean", "d"), ranked.map { it.id })
        assertEquals(6, ranked.map { it.id }.toSet().size)
        val cleanFirst = ExplicitEditions.rank(tracks, ExplicitEditions.Edition.CLEAN)
        assertEquals(listOf("a", "b", "clean", "c", "explicit", "d"), cleanFirst.map { it.id })
    }

    @Test
    fun twinsSharingAnIsrcGroupEvenWhenDurationsDiffer() {
        val tracks = listOf(
            track("clean", "Song", duration = 206.0, explicit = false).copy(isrc = "USRC17607839"),
            track("explicit", "Song", duration = 201.0, explicit = true).copy(isrc = " usrc17607839 "),
        )
        assertEquals(listOf("explicit", "clean"), ExplicitEditions.rank(tracks).map { it.id })
    }

    @Test
    fun combinedJsonWritesExplicitOnlyWhenKnown() {
        val explicit = CombinedJson.track(track("1", "Song", explicit = true))
        assertEquals(true, explicit["explicit"]!!.jsonPrimitive.boolean)
        val clean = CombinedJson.track(track("2", "Song", explicit = false))
        assertEquals(false, clean["explicit"]!!.jsonPrimitive.boolean)
        val unknown = CombinedJson.track(track("3", "Song", explicit = null))
        assertNull(unknown["explicit"])
        assertEquals("1", explicit["id"]!!.jsonPrimitive.content)
    }
}
