package com.qtide.core.search

import com.qtide.core.model.TrackCandidate
import kotlin.math.abs

/**
 * Explicit / clean edition handling (release 1.4.1, hardened in 1.4.5):
 *  - edition markers in titles: `(Explicit)`, `[Explicit]`, `(Explicit Version)`, `(Explicit Content)`,
 *    `(Clean)`, `(Clean Version)`, `[Clean Edit]`, `(Edited)`, `(Censored)`, `(Radio Edit)`,
 *    `(Parental Advisory)`, `(Dirty Version)` and the `- Explicit` / `- Clean Version` dash suffix;
 *  - query hints (`explicit`, `clean`, `sansürsüz`, `sansürlü`, `uncensored`, bracketed
 *    `(Explicit Version)` etc.) are stripped from the upstream query;
 *  - explicit/clean twins (normalized title + primary artist + ±2 s duration, or same ISRC)
 *    are kept in the result list, with the preferred edition first (default explicit-first).
 *    Clean versions are never dropped, only moved behind their explicit twin.
 */
object ExplicitEditions {
    enum class Edition { EXPLICIT, CLEAN, UNKNOWN }

    private const val EXPLICIT_WORD =
        "(?:explicit(?:\\s+(?:version|content|edit|edition))?|dirty(?:\\s+version)?|parental\\s+advisory(?:\\s+explicit\\s+content)?)"
    private const val CLEAN_WORD =
        "(?:clean(?:\\s+(?:version|edit|edition))?|edited(?:\\s+(?:version|edit|edition))?|censored(?:\\s+version)?|radio\\s+edit)"
    private const val EDITION_TAG_BODY = "(?:$EXPLICIT_WORD|$CLEAN_WORD)"
    private val EDITION_MARKER = Regex(
        """[\(\[\{]\s*$EDITION_TAG_BODY\s*[\)\]\}]""",
        RegexOption.IGNORE_CASE,
    )

    /** Whole bracket/dash text that is *only* an edition marker (e.g. `Explicit Version`). */
    private val EDITION_TAG = Regex("""^$EDITION_TAG_BODY$""", RegexOption.IGNORE_CASE)

    /** Trailing ` - Explicit`, ` - Clean Version`, ` - Edited` style dash suffix. */
    private val EDITION_DASH = Regex(
        """\s+[-–—]\s+$EDITION_TAG_BODY\s*$""",
        RegexOption.IGNORE_CASE,
    )
    private val TURKISH_LOWER = mapOf(
        'İ' to 'i', 'I' to 'i', 'ı' to 'i', 'Ş' to 'ş', 'Ü' to 'ü', 'Ö' to 'ö',
        'Ç' to 'ç', 'Ğ' to 'ğ', 'Â' to 'a', 'Î' to 'i', 'Û' to 'u',
    )
    private val DIACRITICS = mapOf(
        'ü' to 'u', 'ö' to 'o', 'ç' to 'c', 'ş' to 's', 'ğ' to 'g', 'ı' to 'i', 'â' to 'a', 'î' to 'i', 'û' to 'u',
    )
    private val EXPLICIT_HINTS = setOf("explicit", "sansursuz", "uncensored")
    private val CLEAN_HINTS = setOf("clean", "sansurlu", "censored")
    private val EDITION_QUALIFIERS = setOf("version", "edit", "edition", "content")
    private val PRIMARY_ARTIST_SPLIT = Regex(
        "(?i)\\s*(?:,|&|/|;|\\bfeat\\.?\\b|\\bft\\.?\\b|\\bfeaturing\\b|\\bwith\\b|\\bx\\b)",
    )
    private val NON_WORD = Regex("[^\\p{L}\\p{N}]+")
    private val SPACES = Regex("\\s+")
    private const val TWIN_WINDOW_SEC = 2.0

    data class QueryHints(
        val original: String,
        /** Query with the edition hint words removed; falls back to the trimmed original when nothing remains. */
        val cleaned: String,
        /** Preferred edition carried by the query hint, or null when the query had no hint. */
        val prefer: Edition?,
    )

    /** True when [text] is an edition marker without brackets (e.g. `Explicit Version`, `Clean`). */
    fun isEditionTag(text: String): Boolean = EDITION_TAG.matches(text.trim())

    /** Edition named by a title marker, or null when the title has none. */
    fun editionMarker(title: String): Edition? {
        EDITION_MARKER.find(title)?.let { return classify(it.value) }
        EDITION_DASH.find(title)?.let { return classify(it.value) }
        return null
    }

    /** Edition of a catalogue row: a title marker wins, otherwise the explicit flag when known. */
    fun editionOf(track: TrackCandidate): Edition {
        editionMarker(track.title)?.let { return it }
        return when (track.explicit) {
            true -> Edition.EXPLICIT
            false -> Edition.CLEAN
            null -> Edition.UNKNOWN
        }
    }

    /** Parses the edition hint words out of a search query. */
    fun parseQuery(query: String): QueryHints {
        val original = query.trim()
        if (original.isEmpty()) return QueryHints(original, original, null)
        var prefer: Edition? = null
        // Bracketed markers are stripped as whole units so "(Explicit Version)" does not
        // leave a stray "Version)" token behind in the upstream query. Dash suffixes are
        // title markers only: a query like "Song - Radio Edit" is kept verbatim upstream.
        val withoutMarkers = EDITION_MARKER.replace(original) { m ->
            prefer = classify(m.value)
            " "
        }
        val kept = ArrayList<String>()
        val tokens = withoutMarkers.split(SPACES).filter { it.isNotEmpty() }
        var hintJustStripped = false
        for ((index, raw) in tokens.withIndex()) {
            val token = normalizeToken(raw)
            when {
                token in EXPLICIT_HINTS -> {
                    prefer = Edition.EXPLICIT
                    hintJustStripped = true
                }
                token in CLEAN_HINTS -> {
                    // "Clean" is a common artist/band word ("Clean Bandit"), so a leading
                    // "Clean" is kept; hint words anywhere else are stripped.
                    if (token == "clean" && index == 0 && tokens.size > 1) {
                        kept += raw
                        hintJustStripped = false
                    } else {
                        prefer = Edition.CLEAN
                        hintJustStripped = true
                    }
                }
                // "explicit version", "clean edit": the qualifier belongs to the hint.
                hintJustStripped && token in EDITION_QUALIFIERS -> Unit
                else -> {
                    kept += raw
                    hintJustStripped = false
                }
            }
        }
        val cleaned = kept.joinToString(" ").trim().trimEnd('-', '–', '—').trim()
        return QueryHints(original, cleaned.ifEmpty { original }, prefer)
    }

    /** Upstream query with edition hint words removed. */
    fun cleanQuery(query: String): String = parseQuery(query).cleaned

    /** Normalized title used for twin detection (edition markers and punctuation removed). */
    fun normalizeTitle(title: String): String {
        val stripped = EDITION_DASH.replace(EDITION_MARKER.replace(title, " "), " ")
        return foldLower(stripped)
            .let { foldDiacritics(it) }
            .replace(NON_WORD, " ")
            .replace(SPACES, " ")
            .trim()
    }

    /** Primary (first) artist of a credit string, normalized for twin detection. */
    fun primaryArtist(artist: String?): String {
        val raw = artist.orEmpty().trim()
        if (raw.isEmpty()) return ""
        val primary = PRIMARY_ARTIST_SPLIT.split(raw, limit = 2).firstOrNull().orEmpty().trim().ifEmpty { raw }
        return foldDiacritics(foldLower(primary))
            .replace(NON_WORD, " ")
            .replace(SPACES, " ")
            .trim()
    }

    /**
     * Groups explicit/clean twins and puts the preferred edition first inside each twin
     * group. Every row is kept; rows without a twin keep their position.
     *
     * Twins share the normalized title and primary artist and are either within ±2 s of
     * each other or carry the same ISRC (clean edits sometimes shave a few seconds). The
     * swap rewrites the group's own positions in the list, never the head of the list.
     */
    fun rank(tracks: List<TrackCandidate>, prefer: Edition? = Edition.EXPLICIT): List<TrackCandidate> {
        if (tracks.size < 2 || prefer == null) return tracks
        val groups = ArrayList<MutableList<Int>>()
        val byTitleArtist = HashMap<String, MutableList<Int>>()
        for ((index, track) in tracks.withIndex()) {
            val title = normalizeTitle(track.title)
            val artist = primaryArtist(track.artist)
            val duration = track.durationSec
            val isrc = track.isrc?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            if (title.isEmpty() || artist.isEmpty() || (duration == null && isrc == null)) continue
            val bucket = byTitleArtist.getOrPut("$title|$artist") { ArrayList() }
            val existing = bucket.firstOrNull { gi ->
                val anchor = tracks[groups[gi].first()]
                val anchorDuration = anchor.durationSec
                val anchorIsrc = anchor.isrc?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                val sameIsrc = isrc != null && anchorIsrc != null && isrc == anchorIsrc
                sameIsrc || (duration != null && anchorDuration != null &&
                    abs(anchorDuration - duration) <= TWIN_WINDOW_SEC + 1e-9)
            }
            if (existing != null) {
                groups[existing] += index
            } else {
                groups += mutableListOf(index)
                bucket += groups.lastIndex
            }
        }
        val out = tracks.toMutableList()
        for (group in groups) {
            if (group.size < 2) continue
            val ordered = group.sortedWith(
                compareBy<Int> { priority(editionOf(tracks[it]), prefer) }.thenBy { it },
            )
            for (slot in group.indices) out[group[slot]] = tracks[ordered[slot]]
        }
        return out
    }

    private fun priority(edition: Edition, prefer: Edition): Int = when (prefer) {
        Edition.CLEAN -> when (edition) {
            Edition.CLEAN -> 0
            Edition.UNKNOWN -> 1
            Edition.EXPLICIT -> 2
        }
        else -> when (edition) {
            Edition.EXPLICIT -> 0
            Edition.UNKNOWN -> 1
            Edition.CLEAN -> 2
        }
    }

    /** Edition hint carried by [query], or null when none was given. */
    fun preferFor(query: String?): Edition? = query?.let { parseQuery(it).prefer }

    private fun classify(marker: String): Edition {
        val folded = foldLower(marker).replace(SPACES, " ")
        val explicit = folded.contains("explicit") || folded.contains("dirty") || folded.contains("parental advisory")
        return if (explicit) Edition.EXPLICIT else Edition.CLEAN
    }

    private fun normalizeToken(raw: String): String {
        val trimmed = raw.trim().trim { it in ",.!?;:\"'()[]{}" }
        return foldDiacritics(foldLower(trimmed))
    }

    private fun foldLower(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) sb.append(TURKISH_LOWER[ch] ?: ch.lowercaseChar())
        return sb.toString()
    }

    private fun foldDiacritics(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) sb.append(DIACRITICS[ch] ?: ch)
        return sb.toString()
    }
}
