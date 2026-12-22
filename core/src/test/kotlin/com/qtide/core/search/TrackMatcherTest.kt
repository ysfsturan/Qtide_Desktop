package com.qtide.core.search

import com.qtide.core.model.TrackCandidate
import com.qtide.core.search.ExplicitPolicy.ANY
import com.qtide.core.search.ExplicitPolicy.CLEAN_FIRST
import com.qtide.core.search.ExplicitPolicy.EXPLICIT_FIRST
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Release 1.4.2 matching matrix: normalization, extras, expansion, ranking and explicit policy. */
class TrackMatcherTest {

    private fun track(
        title: String,
        artist: String? = "Artist",
        album: String? = null,
        duration: Double? = 180.0,
        isrc: String? = null,
        id: String = title + "|" + artist,
        explicit: Boolean? = null,
    ) = TrackCandidate(
        id = id,
        title = title,
        artist = artist,
        album = album,
        durationSec = duration,
        isrc = isrc,
        explicit = explicit,
    )

    // ---- normalization ------------------------------------------------------

    @Test
    fun normalizationFoldsCaseDiacriticsPunctuationAndApostrophes() {
        assertEquals("sarki", TrackMatcher.normalize("Şarkı"))
        assertEquals("istanbul", TrackMatcher.normalize("İstanbul"))
        assertEquals("geceleri sarki", TrackMatcher.normalize("Geceleri  ŞARKI!"))
        assertEquals("dont stop", TrackMatcher.normalize("Don't Stop"))
        assertEquals("dont stop", TrackMatcher.normalize("Don’t Stop"))
        assertEquals("cafe", TrackMatcher.normalize("Café"))
        assertEquals("song pt 1", TrackMatcher.normalize("Song, Pt. 1"))
    }

    @Test
    fun ampersandAndAndNormalizeTheSameInTitles() {
        val ampersand = TrackMatcher.parseTitle("Rock & Roll")
        val and = TrackMatcher.parseTitle("Rock and Roll")
        assertEquals("rock and roll", ampersand.fullNormalized)
        assertEquals(and.fullNormalized, ampersand.fullNormalized)
        assertEquals(and.baseNormalized, ampersand.baseNormalized)
    }

    // ---- extras parsing -----------------------------------------------------

    @Test
    fun featExtrasAreKeptAsSecondarySignalInEveryForm() {
        for (title in listOf("Song (feat. X)", "Song [feat. X]", "Song feat. X", "Song ft. X", "Song featuring X")) {
            val parsed = TrackMatcher.parseTitle(title)
            assertEquals(title, "song", parsed.baseNormalized)
            assertEquals(title, listOf("x"), parsed.feat)
        }
        val withAnd = TrackMatcher.parseTitle("Song [feat. X & Y]")
        assertEquals(listOf("x", "y"), withAnd.feat)
        val withComma = TrackMatcher.parseTitle("Song (feat. X, Y)")
        assertEquals(listOf("x", "y"), withComma.feat)
    }

    @Test
    fun dashAndBracketExtrasAreParsed() {
        val radio = TrackMatcher.parseTitle("Song - Radio Edit")
        assertEquals("song", radio.baseNormalized)
        assertTrue(radio.radioEdit)

        val edit = TrackMatcher.parseTitle("Song (Edit)")
        assertEquals("song", edit.baseNormalized)
        assertTrue(edit.radioEdit)

        val remaster = TrackMatcher.parseTitle("Şarkı (Remastered 2020)")
        assertEquals("sarki", remaster.baseNormalized)
        assertTrue(remaster.remaster)
        assertEquals(listOf("2020"), remaster.remasterYears)

        val live = TrackMatcher.parseTitle("Song (Live at Wembley)")
        assertEquals("song", live.baseNormalized)
        assertTrue(live.live)

        val liveDash = TrackMatcher.parseTitle("Song - Live")
        assertTrue(liveDash.live)
        assertEquals("song", liveDash.baseNormalized)

        assertTrue(TrackMatcher.parseTitle("Song (Instrumental)").instrumental)
        assertTrue(TrackMatcher.parseTitle("Song (Demo)").demo)
        assertEquals("song", TrackMatcher.parseTitle("Song (Mono)").baseNormalized)
        assertTrue(TrackMatcher.parseTitle("Song (Stereo Version)").versionTag)
        assertTrue(TrackMatcher.parseTitle("Song (Prod. by Z)").prod)
    }

    @Test
    fun unknownBracketTextStaysInFullTitleForTwoLayerScoring() {
        val parsed = TrackMatcher.parseTitle("Song (Piano Reprise)")
        assertEquals("song", parsed.baseNormalized)
        assertEquals("song piano reprise", parsed.fullNormalized)
        val plain = TrackMatcher.parseTitle("Song")
        // Base layer matches "Song" for the bracketed title; full layer only matches when the query has the suffix.
        assertTrue(TrackMatcher.titleSimilarity(plain, parsed) >= 0.9)
        val full = TrackMatcher.parseTitle("Song (Piano Reprise)")
        assertEquals(1.0, TrackMatcher.titleSimilarity(full, parsed), 1e-9)
    }

    @Test
    fun partOneAndTurkishCharactersSurviveNormalization() {
        val pt = TrackMatcher.parseTitle("Song, Pt. 1")
        assertEquals("song pt 1", pt.baseNormalized)
        val turkish = TrackMatcher.parseTitle("Geceleri Şarkı")
        assertEquals("geceleri sarki", turkish.baseNormalized)
    }

    // ---- query parsing / expansion -----------------------------------------

    @Test
    fun artistDashSongIsSplitIntoArtistAndTitleHints() {
        val parsed = TrackMatcher.parseQuery("Daft Punk - Harder Better")
        assertEquals("daft punk", parsed.artistHint)
        assertEquals("Harder Better", parsed.titleHint)
        assertEquals("harder better", parsed.title.baseNormalized)
        val album = TrackMatcher.parseQuery("Artist - Album - Song")
        assertEquals("artist", album.artistHint)
        assertEquals("album", album.albumHint)
        assertEquals("song", album.title.baseNormalized)
        val radio = TrackMatcher.parseQuery("Song - Radio Edit")
        assertNull(radio.artistHint)
        assertEquals("song", radio.title.baseNormalized)
        assertTrue(radio.title.radioEdit)
    }

    @Test
    fun queryEditionAndDurationHintsAreParsed() {
        val clean = TrackMatcher.parseQuery("Song clean")
        assertEquals("Song", clean.cleaned)
        assertEquals(ExplicitEditions.Edition.CLEAN, clean.explicitHint)
        val explicit = TrackMatcher.parseQuery("Song explicit")
        assertEquals(ExplicitEditions.Edition.EXPLICIT, explicit.explicitHint)
        assertEquals("Song", explicit.cleaned)
        val timed = TrackMatcher.parseQuery("Song 3:45")
        assertEquals(225, timed.durationHintSec)
        assertEquals("song", timed.title.baseNormalized)
    }

    @Test
    fun expandQueriesProducesRawBaseAndFeatOrSwapVariantsOnly() {
        assertEquals(
            listOf("Song (feat. X)", "Song", "Song x"),
            TrackMatcher.expandQueries("Song (feat. X)"),
        )
        assertEquals(
            listOf("Song [feat. X]", "Song", "Song x"),
            TrackMatcher.expandQueries("Song [feat. X]"),
        )
        assertEquals(
            listOf("Song feat. X", "Song", "Song x"),
            TrackMatcher.expandQueries("Song feat. X"),
        )
        assertEquals(
            listOf("Song - Radio Edit", "Song"),
            TrackMatcher.expandQueries("Song - Radio Edit"),
        )
        assertEquals(
            listOf("Şarkı (Remastered 2020)", "Şarkı"),
            TrackMatcher.expandQueries("Şarkı (Remastered 2020)"),
        )
        assertEquals(
            listOf("Daft Punk - Harder Better", "Harder Better Daft Punk"),
            TrackMatcher.expandQueries("Daft Punk - Harder Better"),
        )
        val single = TrackMatcher.expandQueries("Harder Better Faster")
        assertEquals(listOf("Harder Better Faster"), single)
        for (q in listOf("Song (feat. X)", "Daft Punk - Harder Better", "Song [feat. X & Y]")) {
            assertTrue(TrackMatcher.expandQueries(q).size in 1..TrackMatcher.MAX_EXPANDED_QUERIES)
        }
    }

    @Test
    fun mergeDedupesByIdThenIsrc() {
        val a = track("Song", id = "1", isrc = "USRC17607839")
        val sameId = track("Song", id = " 1 ", isrc = "OTHER")
        val sameIsrc = track("Song (Live)", id = "2", isrc = " usrc17607839 ")
        val b = track("Other", id = "3", isrc = "USRC00000001")
        val merged = TrackMatcher.merge(listOf(a, sameId, sameIsrc, b))
        assertEquals(listOf("1", "3"), merged.map { it.id })
    }

    @Test
    fun mergeKeepsExplicitAndCleanTwinsThatShareAnIsrc() {
        val clean = track("Song (Clean)", id = "clean", explicit = false).copy(isrc = "USRC17607839")
        val explicit = track("Song (Explicit)", id = "explicit", explicit = true).copy(isrc = "USRC17607839")
        val explicitRepeat = track("Song", id = "explicit-again", explicit = true).copy(isrc = "USRC17607839")
        val unknown = track("Song", id = "unknown").copy(isrc = "USRC17607839")
        val merged = TrackMatcher.merge(listOf(clean, explicit, explicitRepeat, unknown))
        assertEquals(listOf("clean", "explicit"), merged.map { it.id })
    }

    @Test
    fun mergeKeepsTheHigherQualityCopyWhenAnIsrcRepeatDropsIn() {
        val cd = track("Free Bird", id = "cd", isrc = "USRC17607839").copy(bitDepth = 16, sampleRate = 44100)
        val hi96 = track("Free Bird", id = "hi96", isrc = "USRC17607839").copy(bitDepth = 24, sampleRate = 96000)
        val hi192 = track("Free Bird", id = "hi192", isrc = "USRC17607839").copy(bitDepth = 24, sampleRate = 192000)

        // Better copy replacing the first row, even when it arrives later.
        val upgraded = TrackMatcher.merge(listOf(cd, hi96, hi192))
        assertEquals(listOf("hi192"), upgraded.map { it.id })

        // A worse repeat never replaces the better copy already kept.
        val kept = TrackMatcher.merge(listOf(hi192, cd, hi96))
        assertEquals(listOf("hi192"), kept.map { it.id })

        // Explicit and clean twins stay separate even when the better copy is the other edition.
        val clean192 = track("Free Bird (Clean)", id = "clean192", explicit = false, isrc = "USRC17607839")
            .copy(bitDepth = 24, sampleRate = 192000)
        val explicit96 = track("Free Bird (Explicit)", id = "explicit96", explicit = true, isrc = "USRC17607839")
            .copy(bitDepth = 24, sampleRate = 96000)
        val both = TrackMatcher.merge(listOf(explicit96, clean192))
        assertEquals(listOf("explicit96", "clean192"), both.map { it.id })
    }

    @Test
    fun rankTieBreakPrefersHigherSampleRateThenBitDepth() {
        val cd = track("Free Bird", artist = "Lynyrd Skynyrd", id = "cd").copy(bitDepth = 16, sampleRate = 44100)
        val hi96 = track("Free Bird", artist = "Lynyrd Skynyrd", id = "hi96").copy(bitDepth = 24, sampleRate = 96000)
        val hi192 = track("Free Bird", artist = "Lynyrd Skynyrd", id = "hi192").copy(bitDepth = 24, sampleRate = 192000)
        val hi192LowBits = track("Free Bird", artist = "Lynyrd Skynyrd", id = "hi192-16").copy(bitDepth = 16, sampleRate = 192000)

        val ranked = TrackMatcher.rank(listOf(cd, hi96, hi192LowBits, hi192), "Free Bird Lynyrd Skynyrd", EXPLICIT_FIRST)
        assertEquals(listOf("hi192", "hi192-16", "hi96", "cd"), ranked.map { it.id })

        // Quality never beats relevance: a worse-scoring hi-res row stays behind a matching CD row.
        val other = track("Free Bird (Live)", artist = "Lynyrd Skynyrd", id = "live192").copy(bitDepth = 24, sampleRate = 192000)
        val withOther = TrackMatcher.rank(listOf(other, cd), "Free Bird Lynyrd Skynyrd", EXPLICIT_FIRST)
        assertTrue(withOther.none { it.id == "live192" })
    }

    @Test
    fun editionMarkersAreNotPartOfTheParsedTitle() {
        val parsed = TrackMatcher.parseTitle("Song (Explicit Version)")
        assertEquals("song", parsed.baseNormalized)
        assertEquals("song", parsed.fullNormalized)
        assertTrue(parsed.unknownExtras.isEmpty())
        val dashed = TrackMatcher.parseTitle("Song - Clean Version")
        assertEquals("song", dashed.baseNormalized)
        assertEquals("song", dashed.fullNormalized)
    }

    // ---- matching matrix ----------------------------------------------------

    @Test
    fun featVariantsAllRankTheMatchingTrackFirst() {
        val candidates = listOf(
            track("Song (Live)", artist = "Artist", id = "live"),
            track("Song (Remix)", artist = "Artist", id = "remix"),
            track("Unrelated", artist = "Other", id = "other"),
            track("Song (feat. X)", artist = "Artist feat. X", id = "exact"),
            track("Song feat. X", artist = "Artist", id = "plain-feat"),
        )
        val ranked = TrackMatcher.rank(candidates, "Song (feat. X)", EXPLICIT_FIRST)
        assertEquals("exact", ranked.first().id)
        assertTrue(ranked.none { it.id == "live" || it.id == "remix" })
    }

    @Test
    fun inlineFeatQueryPrefersTrackThatCreditsTheFeatArtist() {
        val candidates = listOf(
            track("Song", artist = "X", id = "x-only"),
            track("Song feat. X", artist = "Artist", id = "feat-credit"),
        )
        val ranked = TrackMatcher.rank(candidates, "Song feat. X", EXPLICIT_FIRST)
        assertEquals("feat-credit", ranked.first().id)
    }

    @Test
    fun artistDashSongRanksByArtistAndDropsWrongLiveVersion() {
        val candidates = listOf(
            track("Harder Better (Live)", artist = "Daft Punk", id = "live"),
            track("Harder Better", artist = "Someone Else", id = "wrong-artist"),
            track("Harder Better", artist = "Daft Punk", id = "right"),
        )
        val ranked = TrackMatcher.rank(candidates, "Daft Punk - Harder Better", EXPLICIT_FIRST)
        assertEquals("right", ranked.first().id)
        assertTrue(ranked.none { it.id == "live" })
    }

    @Test
    fun remasteredTurkishTitleMatchesPlainTurkishTrack() {
        val candidates = listOf(
            track("Unrelated", artist = "Someone", id = "other"),
            track("Şarkı", artist = "Sanatçı", id = "plain"),
        )
        val ranked = TrackMatcher.rank(candidates, "Şarkı (Remastered 2020)", EXPLICIT_FIRST)
        assertEquals("plain", ranked.first().id)
    }

    @Test
    fun ampersandApostropheAndPartOneQueriesMatchTheirPlainTracks() {
        val amp = TrackMatcher.rank(
            listOf(
                track("Rock and Roll", artist = "Band", id = "and"),
                track("Rock & Roll", artist = "Band", id = "amp"),
            ),
            "Rock & Roll",
            EXPLICIT_FIRST,
        )
        assertEquals(setOf("and", "amp"), amp.map { it.id }.toSet())

        val apostrophe = TrackMatcher.rank(
            listOf(
                track("Dont Stop", artist = "Band", id = "plain"),
                track("Unrelated", artist = "Band", id = "other"),
            ),
            "Don't Stop",
            EXPLICIT_FIRST,
        )
        assertEquals("plain", apostrophe.first().id)

        val pt1 = TrackMatcher.rank(
            listOf(
                track("Song (Pt. 1)", artist = "Band", id = "pt1"),
                track("Other Song", artist = "Band", id = "other"),
            ),
            "Song, Pt. 1",
            EXPLICIT_FIRST,
        )
        assertEquals("pt1", pt1.first().id)
    }

    @Test
    fun wrongLiveRemixInstrumentalDemoVersionsAreEliminatedWhenOriginalExists() {
        val query = "My Song"
        val original = track("My Song", id = "original")
        for (variant in listOf("My Song (Live)", "My Song (Remix)", "My Song (Instrumental)", "My Song (Demo)")) {
            val ranked = TrackMatcher.rank(listOf(track(variant, id = "variant"), original), query, EXPLICIT_FIRST)
            assertEquals(variant, listOf("original"), ranked.map { it.id })
        }
        // When the query asks for the variant, it stays and wins over the plain row.
        val liveQuery = TrackMatcher.rank(
            listOf(original, track("My Song - Live", artist = "Artist", id = "live")),
            "My Song Live",
            EXPLICIT_FIRST,
        )
        assertEquals("live", liveQuery.first().id)
        assertEquals(2, liveQuery.size)
        // With no plain row the variant is never lost.
        val onlyLive = listOf(track("My Song (Live)", id = "live"))
        assertEquals(onlyLive, TrackMatcher.rank(onlyLive, query, EXPLICIT_FIRST))
    }

    @Test
    fun durationAlbumAndIsrcSignalsAffectScores() {
        val timed = TrackMatcher.parseQuery("Artist - Song 3:30")
        assertEquals(210, timed.durationHintSec)
        val onTime = TrackMatcher.score(timed, track("Song", artist = "Artist", duration = 210.0))
        val late = TrackMatcher.score(timed, track("Song", artist = "Artist", duration = 260.0))
        assertTrue(onTime.duration > late.duration)
        assertTrue(onTime.total > late.total)

        val albumQuery = TrackMatcher.parseQuery("Artist - Right Album - Song")
        val rightAlbum = TrackMatcher.score(albumQuery, track("Song", artist = "Artist", album = "Right Album"))
        val wrongAlbum = TrackMatcher.score(albumQuery, track("Song", artist = "Artist", album = "Other"))
        assertTrue(rightAlbum.album > wrongAlbum.album)
        assertTrue(rightAlbum.total > wrongAlbum.total)

        val isrcQuery = TrackMatcher.parseQuery("Song USRC17607839")
        val withIsrc = TrackMatcher.score(isrcQuery, track("Song", isrc = "USRC17607839"))
        val withoutIsrc = TrackMatcher.score(isrcQuery, track("Song"))
        assertEquals(1.0, withIsrc.isrc, 1e-9)
        assertEquals(0.0, withoutIsrc.isrc, 1e-9)
        assertTrue(withIsrc.total > withoutIsrc.total)
    }

    @Test
    fun remasterYearMismatchIsPenalized() {
        val query = TrackMatcher.parseQuery("Şarkı (Remastered 2020)")
        val matching = TrackMatcher.score(query, track("Şarkı (Remastered 2020)", artist = "Sanatçı"))
        val otherYear = TrackMatcher.score(query, track("Şarkı (Remastered 2015)", artist = "Sanatçı"))
        val plain = TrackMatcher.score(query, track("Şarkı", artist = "Sanatçı"))
        assertTrue(matching.total > otherYear.total)
        assertTrue(matching.total >= plain.total)
    }

    // ---- explicit policy ----------------------------------------------------

    private val explicitTwin = track("Song", artist = "Artist", duration = 180.0, id = "explicit", explicit = true)
    private val cleanTwin = track("Song", artist = "Artist", duration = 180.0, id = "clean", explicit = false)

    @Test
    fun explicitFirstIsTheDefaultAndPutsExplicitAheadOfItsCleanTwin() {
        assertEquals(EXPLICIT_FIRST, ExplicitPolicy.DEFAULT)
        assertEquals(EXPLICIT_FIRST, ExplicitPolicy.fromKey(null))
        assertEquals(EXPLICIT_FIRST, ExplicitPolicy.fromKey("unknown"))
        val ranked = TrackMatcher.rank(listOf(cleanTwin, explicitTwin), "Artist - Song", EXPLICIT_FIRST)
        assertEquals(listOf("explicit", "clean"), ranked.map { it.id })
    }

    @Test
    fun cleanFirstPutsCleanAheadOfItsExplicitTwin() {
        assertEquals(CLEAN_FIRST, ExplicitPolicy.fromKey("clean_first"))
        val ranked = TrackMatcher.rank(listOf(explicitTwin, cleanTwin), "Artist - Song", CLEAN_FIRST)
        assertEquals(listOf("clean", "explicit"), ranked.map { it.id })
    }

    @Test
    fun anyPolicyKeepsRelevanceOrderWithoutMovingTwins() {
        assertEquals(ANY, ExplicitPolicy.fromKey("any"))
        val cleanFirstInput = TrackMatcher.rank(listOf(cleanTwin, explicitTwin), "Artist - Song", ANY)
        assertEquals(listOf("clean", "explicit"), cleanFirstInput.map { it.id })
        val explicitFirstInput = TrackMatcher.rank(listOf(explicitTwin, cleanTwin), "Artist - Song", ANY)
        assertEquals(listOf("explicit", "clean"), explicitFirstInput.map { it.id })
    }

    @Test
    fun queryEditionHintWinsOverThePolicy() {
        val fromCleanQuery = TrackMatcher.rank(listOf(explicitTwin, cleanTwin), "Artist - Song clean", EXPLICIT_FIRST)
        assertEquals(listOf("clean", "explicit"), fromCleanQuery.map { it.id })
        val fromExplicitQuery = TrackMatcher.rank(
            listOf(cleanTwin, explicitTwin),
            "Artist - Song explicit",
            CLEAN_FIRST,
        )
        assertEquals(listOf("explicit", "clean"), fromExplicitQuery.map { it.id })
    }

    @Test
    fun policyNeverDropsRows() {
        for (policy in ExplicitPolicy.entries) {
            val ranked = TrackMatcher.rank(listOf(cleanTwin, explicitTwin, track("Other", id = "other")), "Song", policy)
            assertTrue(ranked.any { it.id == "explicit" })
            assertTrue(ranked.any { it.id == "clean" })
            assertTrue(ranked.any { it.id == "other" })
        }
    }

    @Test
    fun scorePenalizesMissingVariantFromQueryAndExtraVariantOnTrack() {
        val plain = TrackMatcher.parseQuery("Song")
        val liveQuery = TrackMatcher.parseQuery("Song Live")
        val plainTrack = track("Song", artist = null)
        val liveTrack = track("Song (Live)", artist = null)
        assertTrue(TrackMatcher.score(liveQuery, liveTrack).total > TrackMatcher.score(liveQuery, plainTrack).total)
        assertTrue(TrackMatcher.score(plain, plainTrack).total > TrackMatcher.score(plain, liveTrack).total)
        assertFalse(TrackMatcher.parseTitle("Song").live)
    }
}
