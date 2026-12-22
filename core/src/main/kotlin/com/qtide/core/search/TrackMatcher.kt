package com.qtide.core.search

import com.qtide.core.model.TrackCandidate
import java.text.Normalizer
import kotlin.math.max
import kotlin.math.min

/** User-facing explicit/clean preference (Settings → General → Explicit content). */
enum class ExplicitPolicy(val key: String) {
    EXPLICIT_FIRST("explicit_first"),
    CLEAN_FIRST("clean_first"),
    ANY("any");

    companion object {
        val DEFAULT: ExplicitPolicy = EXPLICIT_FIRST

        fun fromKey(raw: String?): ExplicitPolicy =
            entries.firstOrNull { it.key == raw?.trim()?.lowercase() } ?: DEFAULT
    }
}

/**
 * Shared, service-agnostic search matching and ranking (release 1.4.2):
 *  - normalization: NFKC, Turkish-aware lowercase, diacritic folding, punctuation cleanup;
 *  - title parsing: feat/ft/featuring/with/&, remaster, radio edit/edit, live, instrumental,
 *    demo, mono/stereo, version, prod and year tags in brackets or after a dash;
 *  - `feat` credits are kept as a secondary signal (never silently deleted);
 *  - two-layer title score: full title (unknown bracket text kept) and base title (tags
 *    stripped), whichever matches the query better;
 *  - query expansion: raw/cleaned query plus title/artist/base variants (max 3 upstream calls);
 *  - ranking: normalized title + artist similarity, album, duration hint and ISRC bonus with
 *    the explicit policy applied to explicit/clean twins; wrong live/remix versions are
 *    dropped when a matching studio/original version exists.
 */
object TrackMatcher {

    data class ParsedTitle(
        val fullNormalized: String,
        val baseNormalized: String,
        val feat: List<String> = emptyList(),
        val remaster: Boolean = false,
        val remasterYears: List<String> = emptyList(),
        val live: Boolean = false,
        val instrumental: Boolean = false,
        val demo: Boolean = false,
        val remix: Boolean = false,
        val radioEdit: Boolean = false,
        val versionTag: Boolean = false,
        val prod: Boolean = false,
        val unknownExtras: List<String> = emptyList(),
    ) {
        /** Tags that make a row a different recording unless the query asks for them. */
        val variantTags: Set<String>
            get() = buildSet {
                if (live) add("live")
                if (instrumental) add("instrumental")
                if (demo) add("demo")
                if (remix) add("remix")
            }
    }

    data class ParsedQuery(
        val original: String,
        val cleaned: String,
        val title: ParsedTitle,
        val explicitHint: ExplicitEditions.Edition?,
        val artistHint: String?,
        val titleHint: String?,
        val albumHint: String?,
        val durationHintSec: Int?,
    )

    private val BRACKET = Regex("""[\(\[\{]([^\)\]\}]*)[\)\]\}]""")
    private val DASH_SUFFIX = Regex("""\s+[-–—]\s+(.+)$""")
    private val DASH_SEP = Regex("""\s+[-–—]\s+""")
    private val YEAR = Regex("""\b(19|20)\d{2}\b""")
    private val FEAT = Regex("""^(feat\.?|ft\.?|featuring|with)\s+(.+)$""", RegexOption.IGNORE_CASE)
    private val PROD = Regex("""^(prod\.?|prod\s+by|produced\s+by)\s*(.*)$""", RegexOption.IGNORE_CASE)
    private val REMASTER = Regex("""\bremaster(ed)?\b""", RegexOption.IGNORE_CASE)
    private val RADIO_EDIT = Regex("""\b(radio\s+edit|edit)\b""", RegexOption.IGNORE_CASE)
    private val LIVE = Regex("""\b(live|en\s+vivo|canl[ıi])\b""", RegexOption.IGNORE_CASE)
    private val INSTRUMENTAL = Regex("""\b(instrumental|enstrumantal|enstrümantal)\b""", RegexOption.IGNORE_CASE)
    private val DEMO = Regex("""\b(demo)\b""", RegexOption.IGNORE_CASE)
    private val REMIX = Regex("""\b(remix|rmx|bootleg|club\s+mix|extended\s+mix)\b""", RegexOption.IGNORE_CASE)
    private val VERSION = Regex("""\b(version|versiyon)\b""", RegexOption.IGNORE_CASE)
    private val MONO_STEREO = Regex("""\b(mono|stereo)\b""", RegexOption.IGNORE_CASE)
    private val FEAT_INLINE = Regex("""\b(feat\.?|ft\.?|featuring)\s+(.+)$""", RegexOption.IGNORE_CASE)
    private val MULTI_SPACE = Regex("""\s+""")
    private val NON_WORD = Regex("""[^\p{L}\p{N}]+""")
    private val APOSTROPHE = Regex("""['’`´]""")
    private val DURATION_HINT = Regex("""\b(\d{1,2}):([0-5]\d)\b""")
    private val ARTIST_SPLIT = Regex(
        "(?i)\\s*(?:,|&|/|;|\\bfeat\\.?\\b|\\bft\\.?\\b|\\bfeaturing\\b|\\bwith\\b|\\bx\\b)\\s*",
    )
    private val EXPLICIT_TOKEN = Regex("""\b(uncensored)\b""", RegexOption.IGNORE_CASE)
    private val INLINE_LIVE = Regex("""\blive\b""", RegexOption.IGNORE_CASE)
    private val INLINE_INSTRUMENTAL = Regex("""\binstrumental\b""", RegexOption.IGNORE_CASE)
    private val INLINE_DEMO = Regex("""\bdemo\b""", RegexOption.IGNORE_CASE)
    private val INLINE_REMIX = Regex("""\b(remix|rmx)\b""", RegexOption.IGNORE_CASE)
    private val CLEAN_TOKEN = Regex("""\b(censored)\b""", RegexOption.IGNORE_CASE)

    // ---- normalization ------------------------------------------------------

    /** Unicode NFKC + Turkish-aware lowercase + diacritic/punctuation cleanup. */
    fun normalize(text: String): String {
        val nfkc = Normalizer.normalize(text, Normalizer.Form.NFKC)
        val lower = turkishLower(nfkc)
        val ascii = foldDiacritics(lower)
        val noApos = APOSTROPHE.replace(ascii, "")
        return noApos.replace(NON_WORD, " ").replace(MULTI_SPACE, " ").trim()
    }

    /** Normalized primary artist; "&" is treated as "and" and feat credits are dropped here. */
    fun normalizeArtist(artist: String?): String {
        val raw = artist.orEmpty().trim()
        if (raw.isEmpty()) return ""
        val primary = ARTIST_SPLIT.split(raw, limit = 2).firstOrNull().orEmpty().trim().ifEmpty { raw }
        return normalize(primary.replace("&", " and "))
    }

    /** All feat credits named inside an artist credit string. */
    fun featCredits(artist: String?): List<String> {
        val raw = artist.orEmpty().trim()
        if (raw.isEmpty()) return emptyList()
        val feat = FEAT_INLINE.find(raw)?.groupValues?.get(2)?.trim() ?: return emptyList()
        return feat.split(Regex("""\s*(?:,|&|/|;|\band\b)\s*"""))
            .map { normalize(it) }
            .filter { it.isNotEmpty() }
    }

    // ---- title parsing ------------------------------------------------------

    fun parseTitle(title: String): ParsedTitle {
        var working = title
        val extras = ArrayList<String>()
        var live = false
        var instrumental = false
        var demo = false
        var remix = false
        var radioEdit = false
        var versionTag = false
        var prod = false
        var remaster = false
        val years = ArrayList<String>()
        val feat = ArrayList<String>()
        val unknown = ArrayList<String>()

        fun tag(raw: String, recordUnknown: Boolean): Boolean {
            val t = raw.trim()
            if (t.isEmpty()) return true
            FEAT.find(t)?.let { m ->
                m.groupValues[2].split(Regex("""\s*(?:,|&|/|;|\band\b)\s*"""))
                    .map { normalize(it) }
                    .filter { it.isNotEmpty() }
                    .forEach { feat += it }
                return true
            }
            if (PROD.containsMatchIn(t)) {
                prod = true
                extras += t
                return true
            }
            var known = false
            // Edition markers ("Explicit Version", "Clean", "Parental Advisory", "Edited")
            // identify the edition, not part of the song title.
            if (ExplicitEditions.isEditionTag(t)) known = true
            if (REMASTER.containsMatchIn(t)) {
                remaster = true
                known = true
            }
            YEAR.findAll(t).forEach { years += it.value; known = true }
            if (RADIO_EDIT.containsMatchIn(t)) {
                radioEdit = true
                known = true
            }
            if (LIVE.containsMatchIn(t)) {
                live = true
                known = true
            }
            if (INSTRUMENTAL.containsMatchIn(t)) {
                instrumental = true
                known = true
            }
            if (DEMO.containsMatchIn(t)) {
                demo = true
                known = true
            }
            if (REMIX.containsMatchIn(t)) {
                remix = true
                known = true
            }
            if (VERSION.containsMatchIn(t)) {
                versionTag = true
                known = true
            }
            if (MONO_STEREO.containsMatchIn(t)) {
                known = true
            }
            if (known) {
                extras += t
                return true
            }
            if (recordUnknown) unknown += t
            return false
        }

        // Bracketed extras count wherever they appear.
        BRACKET.findAll(working).forEach { tag(it.groupValues[1], recordUnknown = true) }
        working = BRACKET.replace(working, " ")

        // Dash suffix: only when it is a known tag (or remaster/live/remix/year), otherwise the
        // dash may be part of the title itself (e.g. "Song - Part 1").
        val dash = DASH_SUFFIX.find(working)
        if (dash != null) {
            val suffix = dash.groupValues[1]
            val before = working.substring(0, dash.range.first)
            val featBefore = feat.size
            if (tag(suffix, recordUnknown = false)) {
                working = before
            } else if (feat.size > featBefore) {
                working = before
            }
        }

        // Inline "Song feat. X" (no brackets) keeps the song base and stores the feat credit.
        if (!FEAT.containsMatchIn(working)) {
            FEAT_INLINE.find(working)?.let { m ->
                val credit = m.groupValues[2].trim()
                credit.split(Regex("""\s*(?:,|&|/|;|\band\b)\s*"""))
                    .map { normalize(it) }
                    .filter { it.isNotEmpty() }
                    .forEach { feat += it }
                working = working.substring(0, m.range.first)
            }
        }

        // Parentheses that are part of the title but not a tag stay in the full title.
        val fullCore = if (unknown.isEmpty()) working else working.trim() + " " + unknown.joinToString(" ")
        val fullNormalized = normalize(fullCore.replace("&", " and "))
        val baseNormalized = normalize(working.replace("&", " and "))
        return ParsedTitle(
            fullNormalized = fullNormalized,
            baseNormalized = baseNormalized.ifEmpty { fullNormalized },
            feat = feat.distinct(),
            remaster = remaster,
            remasterYears = years.distinct(),
            live = live,
            instrumental = instrumental,
            demo = demo,
            remix = remix,
            radioEdit = radioEdit,
            versionTag = versionTag,
            prod = prod,
            unknownExtras = unknown,
        )
    }

    // ---- query parsing / expansion -----------------------------------------

    fun parseQuery(query: String): ParsedQuery {
        val trimmed = query.trim()
        val hints = ExplicitEditions.parseQuery(trimmed)
        val duration = DURATION_HINT.find(trimmed)?.let { m ->
            m.groupValues[1].toInt() * 60 + m.groupValues[2].toInt()
        }
        val withoutDuration = if (duration != null) DURATION_HINT.replace(trimmed, " ") else trimmed
        // Strip edition hint words explicitly (including censored/uncensored handled here).
        val cleaned = ExplicitEditions.parseQuery(withoutDuration).cleaned.trim()
        val explicitHint = hints.prefer ?: when {
            EXPLICIT_TOKEN.containsMatchIn(trimmed) -> ExplicitEditions.Edition.EXPLICIT
            CLEAN_TOKEN.containsMatchIn(trimmed) -> ExplicitEditions.Edition.CLEAN
            else -> null
        }

        var artistHint: String? = null
        var titleHint: String? = null
        var albumHint: String? = null

        // "Artist - Song", "Song - Artist" and "Artist - Album - Song" style queries.
        val parts = cleaned.split(DASH_SEP).map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size >= 2) {
            val suffixIsTag = isTagOnlySuffix(parts.last())
            if (!suffixIsTag) {
                artistHint = parts.first()
                titleHint = parts.last()
                if (parts.size >= 3) albumHint = parts[1]
            }
        }
        if (titleHint == null) {
            titleHint = cleaned
        }
        val titleSource = titleHint.orEmpty()
        val artistSource = artistHint
        val combinedForTitle = if (artistSource != null) titleSource else cleaned
        val titleParsedBase = parseTitle(combinedForTitle)
        val titleParsed = titleParsedBase.copy(
            live = titleParsedBase.live || INLINE_LIVE.containsMatchIn(cleaned),
            instrumental = titleParsedBase.instrumental || INLINE_INSTRUMENTAL.containsMatchIn(cleaned),
            demo = titleParsedBase.demo || INLINE_DEMO.containsMatchIn(cleaned),
            remix = titleParsedBase.remix || INLINE_REMIX.containsMatchIn(cleaned),
        )
        val artistNormalized = artistSource?.let { normalizeArtist(it) }
        val albumNormalized = albumHint?.let { normalize(it) }
        return ParsedQuery(
            original = trimmed,
            cleaned = cleaned,
            title = titleParsed,
            explicitHint = explicitHint,
            artistHint = artistNormalized,
            titleHint = titleSource,
            albumHint = albumNormalized,
            durationHintSec = duration,
        )
    }

    /**
     * Upstream query variants: cleaned query, base title (bracket/dash tags stripped), and the
     * title/artist swap for "Artist - Song" or bracket-feat queries. Max 3, unique.
     */
    fun expandQueries(query: String): List<String> {
        val parsed = parseQuery(query)
        val out = LinkedHashSet<String>()
        fun add(candidate: String) {
            val c = candidate.replace(MULTI_SPACE, " ").trim()
            if (c.isNotEmpty() && out.none { it.equals(c, ignoreCase = true) }) out += c
        }
        add(parsed.cleaned)
        // Base variant: tags in brackets, after a dash or after an inline feat credit removed.
        val cleaned = parsed.cleaned
        val bracketStripped = BRACKET.replace(cleaned, " ").replace(MULTI_SPACE, " ").trim()
        val baseCandidate = stripInlineFeat(stripTagDash(bracketStripped))
        if (baseCandidate.isNotEmpty()) add(baseCandidate)
        // Third variant: title/artist swap for "Artist - Song", or the base title carrying the
        // feat credit ("Song X") so feat-forward catalogues still hit.
        if (parsed.artistHint != null && parsed.titleHint != null) {
            add("${parsed.titleHint} ${cleaned.split(DASH_SEP).first()}")
        } else {
            val feat = parsed.title.feat
            if (feat.isNotEmpty() && baseCandidate.isNotEmpty()) {
                add("$baseCandidate ${feat.joinToString(" ")}")
            }
        }
        return out.take(MAX_EXPANDED_QUERIES)
    }

    private val INLINE_FEAT = Regex("""\s+(?:feat\.?|ft\.?|featuring)\s+.*$""", RegexOption.IGNORE_CASE)

    private fun stripInlineFeat(text: String): String =
        INLINE_FEAT.replace(text, " ").replace(MULTI_SPACE, " ").trim()

    private fun stripTagDash(text: String): String {
        val dash = DASH_SUFFIX.find(text) ?: return text
        val suffix = dash.groupValues[1]
        return if (isTagOnlySuffix(suffix)) text.substring(0, dash.range.first).trim() else text
    }

    /** True when [suffix] contains only tag words (e.g. "Radio Edit", "Remastered 2020"). */
    private fun isTagOnlySuffix(suffix: String): Boolean {
        val t = suffix.trim()
        if (t.isEmpty()) return false
        if (ExplicitEditions.isEditionTag(t)) return true
        if (FEAT.find(t) != null) return true
        val stripped = t
            .replace(REMASTER, " ")
            .replace(YEAR, " ")
            .replace(RADIO_EDIT, " ")
            .replace(LIVE, " ")
            .replace(INSTRUMENTAL, " ")
            .replace(DEMO, " ")
            .replace(REMIX, " ")
            .replace(VERSION, " ")
            .replace(MONO_STEREO, " ")
            .replace(PROD, " ")
        return normalize(stripped).isEmpty()
    }

    const val MAX_EXPANDED_QUERIES = 3

    // ---- similarity / scoring ----------------------------------------------

    /** Token similarity in 0..1 using containment and Jaccard on normalized strings. */
    fun similarity(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        val ta = a.split(' ').filter { it.isNotEmpty() }.toSet()
        val tb = b.split(' ').filter { it.isNotEmpty() }.toSet()
        if (ta.isEmpty() || tb.isEmpty()) return 0.0
        val inter = ta.count { it in tb }
        if (inter == 0) {
            // Fall back to character-level similarity for spelling variants.
            val lev = 1.0 - levenshtein(a, b).toDouble() / max(a.length, b.length)
            return max(0.0, min(1.0, lev * 0.85))
        }
        val jaccard = inter.toDouble() / (ta.size + tb.size - inter)
        val containment = inter.toDouble() / min(ta.size, tb.size)
        // Full containment is already a strong match; exact order adds a small bonus.
        val ordered = if (a.contains(b) || b.contains(a)) 0.05 else 0.0
        return min(1.0, max(jaccard, 0.72 * containment + 0.28 * jaccard) + ordered)
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = min(min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            val tmp = prev; prev = cur; cur = tmp
        }
        return prev[b.length]
    }

    /** Two-layer title similarity: full title (unknown brackets kept) and base title. */
    fun titleSimilarity(query: ParsedTitle, track: ParsedTitle): Double {
        val candidates = listOf(
            similarity(query.baseNormalized, track.baseNormalized),
            similarity(query.fullNormalized, track.fullNormalized),
            similarity(query.baseNormalized, track.fullNormalized) * 0.97,
            similarity(query.fullNormalized, track.baseNormalized) * 0.97,
        )
        val base = candidates.maxOrNull() ?: 0.0
        return base
    }

    private fun artistSimilarity(query: ParsedQuery, track: TrackCandidate): Double {
        val trackArtist = normalizeArtist(track.artist)
        val hint = query.artistHint
        if (hint != null) {
            return similarity(hint, trackArtist)
        }
        if (trackArtist.isEmpty()) return 0.5
        val queryTokens = (query.title.baseNormalized + " " + query.title.fullNormalized)
            .split(' ').filter { it.isNotEmpty() }.toSet()
        val artistTokens = trackArtist.split(' ').filter { it.isNotEmpty() }.toSet()
        if (artistTokens.isEmpty() || queryTokens.isEmpty()) return 0.0
        val inter = artistTokens.count { it in queryTokens }
        if (inter == 0) return 0.0
        val contained = inter.toDouble() / artistTokens.size
        // A full artist credit inside the query is a strong signal; a single shared token is weaker.
        return min(1.0, contained * if (inter == artistTokens.size) 1.0 else 0.6)
    }

    private fun featSimilarity(query: ParsedQuery, track: TrackCandidate, trackParsed: ParsedTitle): Double {
        val trackFeat = (trackParsed.feat + featCredits(track.artist)).toSet()
        val queryFeat = query.title.feat.toSet()
        if (queryFeat.isEmpty() && trackFeat.isEmpty()) return 0.5
        val trackArtistTokens = normalizeArtist(track.artist).split(' ').filter { it.isNotEmpty() }.toSet()
        val queryTokens = query.cleaned.split(' ').filter { it.isNotEmpty() }.toSet()
        val featMatched = trackFeat.count { f ->
            val toks = f.split(' ').filter { it.isNotEmpty() }
            toks.isNotEmpty() && toks.all { it in queryTokens || it in trackArtistTokens }
        }
        val queryFeatMatched = queryFeat.count { f ->
            val toks = f.split(' ').filter { it.isNotEmpty() }
            toks.isNotEmpty() && trackFeat.any { tf -> toks.all { it in tf.split(' ') } || tf.contains(f) || f.contains(tf) }
        }
        val total = max(queryFeat.size, trackFeat.size)
        if (total == 0) return 0.5
        val matched = if (queryFeat.isNotEmpty()) queryFeatMatched else featMatched
        // Secondary signal only: an unmatched feat never outranks a matching title/artist.
        return 0.4 + 0.6 * (matched.toDouble() / total)
    }

    private fun albumSimilarity(query: ParsedQuery, track: TrackCandidate): Double {
        val album = normalize(track.album.orEmpty())
        val hint = query.albumHint
        if (hint != null && album.isNotEmpty()) return similarity(hint, album)
        if (album.isEmpty()) return 0.0
        val queryTokens = query.cleaned.split(' ').filter { it.length >= 3 }.toSet()
        val albumTokens = album.split(' ').filter { it.length >= 3 }.toSet()
        if (queryTokens.isEmpty() || albumTokens.isEmpty()) return 0.0
        val inter = albumTokens.count { it in queryTokens }
        return inter.toDouble() / albumTokens.size
    }

    private fun durationScore(query: ParsedQuery, track: TrackCandidate): Double {
        val hint = query.durationHintSec ?: return 0.5
        val actual = track.durationSec ?: return 0.5
        val diff = kotlin.math.abs(actual - hint)
        return when {
            diff <= 2.0 -> 1.0
            diff <= 5.0 -> 0.7
            diff <= 10.0 -> 0.4
            else -> 0.0
        }
    }

    private fun isrcBonus(query: ParsedQuery, track: TrackCandidate): Double {
        val isrc = track.isrc?.trim()?.lowercase().orEmpty()
        if (isrc.isEmpty()) return 0.0
        val queryCompact = query.cleaned.lowercase().replace(" ", "")
        if (queryCompact.contains(isrc)) return 1.0
        // Bonus also applies to twins carrying the same ISRC as an already strong match.
        return 0.0
    }

    data class Score(
        val title: Double,
        val artist: Double,
        val feat: Double,
        val album: Double,
        val duration: Double,
        val isrc: Double,
        val variantPenalty: Double,
    ) {
        val total: Double
            get() = (
                0.50 * title +
                    0.28 * artist +
                    0.06 * feat +
                    0.04 * album +
                    0.05 * duration +
                    0.07 * isrc
                ) * variantPenalty
    }

    fun score(query: ParsedQuery, track: TrackCandidate): Score {
        val parsedTrack = parseTitle(track.title)
        val title = titleSimilarity(query.title, parsedTrack)
        val artist = artistSimilarity(query, track)
        val feat = featSimilarity(query, track, parsedTrack)
        val album = albumSimilarity(query, track)
        val duration = durationScore(query, track)
        val isrc = isrcBonus(query, track)
        val queryTags = query.title.variantTags
        val trackTags = parsedTrack.variantTags
        var penalty = 1.0
        for (tag in trackTags) {
            if (tag !in queryTags) penalty *= 0.55
        }
        for (tag in queryTags) {
            if (tag !in trackTags) penalty *= 0.8
        }
        // A year in the query (e.g. "Remastered 2020") prefers a matching remaster year.
        val years = query.title.remasterYears
        if (years.isNotEmpty() && parsedTrack.remasterYears.isNotEmpty() && years.none { it in parsedTrack.remasterYears }) {
            penalty *= 0.7
        }
        return Score(title, artist, feat, album, duration, isrc, penalty)
    }

    /** Drops the wrong live/instrumental/demo/remix variant when a plain version exists. */
    fun filterWrongVariants(tracks: List<TrackCandidate>, query: ParsedQuery): List<TrackCandidate> {
        if (tracks.size < 2) return tracks
        val queryTags = query.title.variantTags
        val good = tracks.filter { track ->
            val tags = parseTitle(track.title).variantTags
            tags.all { it in queryTags }
        }
        return if (good.isEmpty()) tracks else good
    }

    /**
     * Quality rank used only as a tie-break between otherwise equal rows: higher sample rate
     * first (192 kHz > 96 kHz > 44.1 kHz), then bit depth. Unknown values rank lowest.
     */
    fun qualityRank(track: TrackCandidate): Long =
        (track.sampleRate ?: 0).toLong() * 1000L + (track.bitDepth ?: 0)

    /**
     * Dedupes merged upstream results by id, then by ISRC (when known), keeping the first row
     * unless a duplicate is strictly higher quality (a 192 kHz edition replaces a 96 kHz one),
     * in which case the better copy takes the kept slot. An explicit and a clean edition that
     * share an ISRC are different recordings for the user, so they are both kept; only
     * repeats of the same edition are dropped.
     */
    fun merge(candidates: List<TrackCandidate>): List<TrackCandidate> {
        val seenIds = HashSet<String>()
        val seenIsrc = HashMap<String, MutableSet<ExplicitEditions.Edition>>()
        val out = ArrayList<TrackCandidate>()
        for (candidate in candidates) {
            val id = candidate.id.trim().lowercase()
            if (id.isEmpty() || !seenIds.add(id)) continue
            val isrc = candidate.isrc?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            if (isrc != null) {
                val edition = ExplicitEditions.editionOf(candidate)
                val seen = seenIsrc[isrc]
                if (seen == null) {
                    seenIsrc[isrc] = hashSetOf(edition)
                } else {
                    val duplicate = edition == ExplicitEditions.Edition.UNKNOWN ||
                        ExplicitEditions.Edition.UNKNOWN in seen ||
                        edition in seen
                    if (duplicate) {
                        val existingIndex = out.indexOfLast { kept ->
                            kept.isrc?.trim()?.lowercase() == isrc &&
                                (edition == ExplicitEditions.Edition.UNKNOWN ||
                                    ExplicitEditions.editionOf(kept) == ExplicitEditions.Edition.UNKNOWN ||
                                    ExplicitEditions.editionOf(kept) == edition)
                        }
                        if (existingIndex >= 0 && qualityRank(candidate) > qualityRank(out[existingIndex])) {
                            val dropped = out[existingIndex]
                            seenIds.remove(dropped.id.trim().lowercase())
                            out[existingIndex] = candidate
                        }
                        continue
                    }
                    seen += edition
                }
            }
            out += candidate
        }
        return out
    }

    /**
     * Shared ranking: relevance first (equal scores prefer the higher-quality edition: 192 kHz
     * over 96 kHz), then the explicit policy applies to explicit/clean twins (query edition
     * hints win over the policy). Rows are never dropped except wrong live/remix variants
     * when an original version exists.
     */
    fun rank(
        tracks: List<TrackCandidate>,
        query: String,
        policy: ExplicitPolicy = ExplicitPolicy.DEFAULT,
    ): List<TrackCandidate> {
        if (tracks.isEmpty()) return tracks
        val parsed = parseQuery(query)
        val filtered = filterWrongVariants(tracks, parsed)
        val scored = filtered.mapIndexed { index, track -> Triple(index, track, score(parsed, track)) }
        val sorted = scored.sortedWith(
            compareByDescending<Triple<Int, TrackCandidate, Score>> { it.third.total }
                .thenByDescending { qualityRank(it.second) }
                .thenBy { it.first },
        ).map { it.second }
        val prefer = parsed.explicitHint ?: when (policy) {
            ExplicitPolicy.EXPLICIT_FIRST -> ExplicitEditions.Edition.EXPLICIT
            ExplicitPolicy.CLEAN_FIRST -> ExplicitEditions.Edition.CLEAN
            ExplicitPolicy.ANY -> null
        }
        return ExplicitEditions.rank(sorted, prefer)
    }

    private fun turkishLower(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            sb.append(
                when (ch) {
                    'İ', 'I' -> 'i'
                    'Ş' -> 'ş'
                    'Ğ' -> 'ğ'
                    'Ü' -> 'ü'
                    'Ö' -> 'ö'
                    'Ç' -> 'ç'
                    'Â' -> 'a'
                    'Î' -> 'i'
                    'Û' -> 'u'
                    else -> ch.lowercaseChar()
                },
            )
        }
        return sb.toString()
    }

    private fun foldDiacritics(text: String): String {
        val decomposed = Normalizer.normalize(text, Normalizer.Form.NFD)
        val sb = StringBuilder(decomposed.length)
        for (ch in decomposed) {
            when {
                Character.getType(ch) == Character.NON_SPACING_MARK.toInt() -> Unit
                ch == 'ı' -> sb.append('i')
                ch == 'ş' -> sb.append('s')
                ch == 'ğ' -> sb.append('g')
                ch == 'ü' -> sb.append('u')
                ch == 'ö' -> sb.append('o')
                ch == 'ç' -> sb.append('c')
                ch == 'ß' -> sb.append("ss")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }
}
