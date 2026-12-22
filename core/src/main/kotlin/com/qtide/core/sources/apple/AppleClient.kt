package com.qtide.core.sources.apple

import com.qtide.core.audio.NativeAudio
import com.qtide.core.model.AccountInfo
import com.qtide.core.model.AudioFormat
import com.qtide.core.model.CachedAudioMeta
import com.qtide.core.model.Quality
import com.qtide.core.model.QualitySummary
import com.qtide.core.model.ResolvedStream
import com.qtide.core.model.SecretSource
import com.qtide.core.model.Service
import com.qtide.core.model.ServiceBackend
import com.qtide.core.model.ServiceException
import com.qtide.core.model.StreamMeta
import com.qtide.core.model.TrackCandidate
import com.qtide.core.search.ExplicitEditions
import com.qtide.core.server.AudioCache
import java.io.File
import java.util.Locale

/**
 * Apple Music backend. All catalogue and media work happens inside the embedded Hiro
 * runtime through [AppleEngine], so this client is a thin mapping layer:
 *
 * - `search` maps AMP catalogue rows (`audioTraits` → Atmos / Hi-Res / Lossless flags).
 * - `resolveStream` only checks that the session is present and returns a [ResolvedStream.Cached]
 *   shell pointing at the cache key; the actual rendition is determined by the download.
 * - `cachedAudioFile` lets Hiro download the track straight into the cache `.part` file.
 *
 * Quality tiers: `HIRES` and `LOSSLESS` both ask Hiro for its best ALAC (Hiro picks the
 * highest sample rate / bit depth Apple offers, so a "Lossless" request on a Hi-Res track
 * still yields the Hi-Res master); `HIGH` asks for AAC with an ALAC fallback. When the
 * caller asked for Atmos (`atmos=auto`) on the `HIRES` tier, Hiro tries the E-AC-3 JOC
 * rendition first and falls back to ALAC/AAC when Apple has no immersive mix. The
 * effective Atmos decision is part of the cache key so stereo and Atmos renditions never
 * share a cache file.
 *
 * Error mapping: missing/expired session → `signed_out` (404), invalid request → `bad_request`
 * (400), Apple device slot limit → `device_limit` (502), any other Hiro/Apple failure →
 * `upstream_error` (502).
 */
class AppleClient(private val engine: AppleEngine) : ServiceBackend {
    override val service: Service = Service.APPLE

    // ---- account -------------------------------------------------------------

    /**
     * Apple Music has no stored Qtide secret: the session lives in Hiro's state directory, so
     * verification simply asks the bridge whether that session is still loaded.
     */
    override fun verify(secret: SecretSource): AccountInfo? {
        val info = try {
            engine.sessionInfo()
        } catch (e: AppleException) {
            return null
        }
        if (!info.signedIn) return null
        val country = info.country.trim().uppercase().takeIf { it.isNotEmpty() }
        return AccountInfo(plan = PLAN, country = country, qualitySummary = QUALITY_SUMMARY)
    }

    // ---- search --------------------------------------------------------------

    override fun search(query: String, quality: Quality): List<TrackCandidate> {
        val q = ExplicitEditions.cleanQuery(query)
        if (q.isEmpty()) return emptyList()
        val found = try {
            engine.search(q, SEARCH_LIMIT)
        } catch (e: AppleException) {
            throw mapError(e)
        }
        for (c in found) {
            val id = c.id.trim()
            if (id.isNotEmpty() && isTrackId(id)) {
                knownQualities[id] = c.audioQuality?.trim()?.uppercase().orEmpty()
            }
        }
        return found.mapNotNull(::candidateOf)
    }

    /**
     * What AMP's own search row said about a track's masters (`""` = lossy only; absent =
     * never seen in a search). A lossless stream answer must not promise ALAC for a track
     * the catalogue says is AAC-only: the client's quality proof rejects a promised lossless
     * rendition the moment the decoder is handed AAC, and the whole upgrade is dropped.
     */
    private val knownQualities = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun losslessKnown(trackId: String): Boolean? {
        val tag = knownQualities[trackId] ?: return null
        return tag.contains("LOSSLESS") || tag.contains("ATMOS")
    }

    private fun atmosKnown(trackId: String): Boolean? {
        val tag = knownQualities[trackId] ?: return null
        return tag.contains("ATMOS")
    }

    internal fun candidateOf(c: AppleCandidate): TrackCandidate? {
        val id = c.id.trim()
        if (!isTrackId(id)) return null
        val atmos = c.atmos
        val qualityTag = c.audioQuality?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        return TrackCandidate(
            id = id,
            title = c.title.trim(),
            artist = c.artist.trim().takeIf { it.isNotEmpty() },
            album = c.album.trim().takeIf { it.isNotEmpty() },
            durationSec = c.durationMs?.takeIf { it > 0 }?.let { it / 1000.0 },
            isrc = c.isrc?.trim()?.takeIf { it.isNotEmpty() },
            artworkUrl = normalizeArtwork(c.artworkUrl),
            format = when {
                atmos -> FORMAT_ATMOS
                qualityTag == "LOSSLESS" || qualityTag == "HI_RES_LOSSLESS" -> FORMAT_ALAC
                else -> FORMAT_AAC
            },
            audioQuality = qualityTag,
            explicit = c.explicit,
            audioMode = if (atmos) MODE_ATMOS else MODE_STEREO,
            audioModes = if (atmos) listOf(MODE_ATMOS) else listOf(MODE_STEREO),
            atmos = if (atmos) true else null,
        )
    }

    private fun normalizeArtwork(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("http://", ignoreCase = true) -> "https://" + trimmed.substring("http://".length)
            else -> null
        }
    }

    // ---- stream --------------------------------------------------------------

    override fun resolveStream(trackId: String, quality: Quality): ResolvedStream? =
        resolveStream(trackId, quality, atmosWanted = false, nativeFile = true)

    override fun resolveStream(trackId: String, quality: Quality, atmosWanted: Boolean): ResolvedStream? =
        resolveStream(trackId, quality, atmosWanted, nativeFile = true)

    override fun resolveStream(
        trackId: String,
        quality: Quality,
        atmosWanted: Boolean,
        nativeFile: Boolean,
    ): ResolvedStream? {
        if (!isTrackId(trackId)) return null
        val info = try {
            engine.sessionInfo()
        } catch (e: AppleException) {
            throw mapError(e)
        }
        if (!info.signedIn) throw ServiceException("signed_out", 404)
        val atmos = effectiveAtmos(quality, atmosWanted) && atmosKnown(trackId) != false
        // A track the catalogue lists as lossy-only (no lossless trait) will come back AAC
        // however high a tier is asked for; say so up front instead of promising ALAC.
        val honestQuality = if (quality != Quality.HIGH && !atmos && losslessKnown(trackId) == false) {
            Quality.HIGH
        } else {
            quality
        }
        // Playback gets its own cache entry: it is the MP4/fMP4 wrapper the players can
        // seek in (Atmos stays E-AC-3 inside MP4), never the extracted native file.
        val baseKey = AudioCache.keyFor(Service.APPLE, trackId, quality)
        val cacheKey = when {
            nativeFile -> baseKey + if (atmos) ":atmos" else ""
            else -> baseKey + if (atmos) ":atmos-play" else ":play"
        }
        return ResolvedStream.Cached(
            cacheKey = cacheKey,
            meta = metaFor(honestQuality, atmos, nativeFile),
        )
    }

    internal fun metaFor(quality: Quality, atmos: Boolean, nativeFile: Boolean = true): StreamMeta {
        val codec = when {
            atmos -> "eac3"
            quality == Quality.HIGH -> FORMAT_AAC
            else -> FORMAT_ALAC
        }
        // Native downloads keep the real single-file format: raw E-AC-3 (`.eac3` /
        // `audio/eac3`) and MP4-based ALAC (`.alac`). Playback falls back to the MP4/fMP4
        // wrapper (`.m4a` / `audio/mp4`) for ALAC and Atmos: the target players cannot seek
        // in a raw E-AC-3 elementary stream and mismatch `.alac`/`.eac3` suffixes, while
        // both play and seek a faststart/fMP4 MP4 reliably (1.4.0 behaviour).
        val nativeEac3 = atmos && nativeFile
        val extension = when {
            nativeEac3 -> "eac3"
            !nativeFile && (atmos || quality != Quality.HIGH) -> "m4a"
            quality == Quality.HIGH -> "m4a"
            else -> "alac"
        }
        return StreamMeta(
            format = when {
                atmos -> FORMAT_ATMOS
                quality == Quality.HIGH -> FORMAT_AAC
                else -> FORMAT_ALAC
            },
            codec = codec,
            container = if (nativeEac3) "eac3" else "mp4",
            manifest = "none",
            quality = when {
                atmos -> LABEL_ATMOS
                quality == Quality.HIGH -> "AAC"
                quality == Quality.HIRES -> "Hi-Res ALAC"
                else -> "Lossless ALAC"
            },
            contentType = if (nativeEac3) AudioFormat.mimeFor("eac3") else MIME_MP4,
            audioMode = if (atmos) MODE_ATMOS else MODE_STEREO,
            audioModes = if (atmos) listOf(MODE_ATMOS) else listOf(MODE_STEREO),
            atmos = atmos,
            audioQuality = when {
                atmos -> "DOLBY_ATMOS"
                quality == Quality.HIGH -> null
                quality == Quality.HIRES -> "HI_RES_LOSSLESS"
                else -> "LOSSLESS"
            },
            fileExtension = extension,
        )
    }

    // ---- cache fill (download) ----------------------------------------------

    /** Phase breakdown from the last successful Hiro download (for the non-secret fill log). */
    @Volatile
    private var lastTiming: String = ""

    override fun fillNote(): String? = lastTiming.trim().takeIf { it.isNotEmpty() }?.let { "timing $it" }

    override fun cachedAudioFile(
        trackId: String,
        quality: Quality,
        target: File,
        atmosWanted: Boolean,
    ): CachedAudioMeta? = cachedAudioFile(trackId, quality, target, atmosWanted, nativeFile = true)

    override fun cachedAudioFile(
        trackId: String,
        quality: Quality,
        target: File,
        atmosWanted: Boolean,
        nativeFile: Boolean,
    ): CachedAudioMeta? {
        lastTiming = ""
        val result = try {
            engine.download(trackId, quality, effectiveAtmos(quality, atmosWanted), target)
        } catch (e: AppleException) {
            runCatching { target.delete() }
            throw mapError(e)
        }
        lastTiming = result.timings?.trim().orEmpty()
        if (!target.isFile || target.length() <= 0L) {
            runCatching { target.delete() }
            throw ServiceException("upstream_error", 502)
        }
        val reportedCodec = AudioFormat.codecKey(
            result.codec?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                ?: if (quality == Quality.HIGH) FORMAT_AAC else FORMAT_ALAC,
        ) ?: FORMAT_ALAC
        // Verify what actually landed on disk instead of trusting the requested tier.
        val info = NativeAudio.inspectMp4(target)
        var actual = AudioFormat.codecKey(info?.codec) ?: reportedCodec
        var mime = AudioFormat.mimeFor(actual)
        var rate = info?.sampleRate ?: result.sampleRate?.takeIf { it > 0 }
        var depth = info?.bitDepth ?: result.bitDepth?.takeIf { it > 0 }
        if (actual == "eac3" && nativeFile) {
            // Native single file: drop the MP4/fMP4 envelope and keep the raw E-AC-3
            // syncframes (Dolby Atmos JOC data stays intact).
            val extracted = NativeAudio.extractMdatToFile(target)
            val head = ByteArray(2)
            val read = target.inputStream().use { it.read(head) }
            if (extracted > 0L && read == 2 && NativeAudio.sniff(head) == "eac3") {
                actual = "eac3"
                mime = AudioFormat.mimeFor("eac3")
                rate = null
                depth = null
            } else {
                // Conversion could not be verified: keep the playable MP4 answer.
                mime = MIME_MP4
            }
        } else if (actual == "eac3") {
            // Playback: keep the MP4/fMP4 E-AC-3 wrapper so Media3 can index and seek it.
            mime = MIME_MP4
        } else if (actual == "alac") {
            // `.alac` is MP4-based with an `alac` sample entry + ALACSpecificConfig.
            mime = AudioFormat.mimeFor("alac")
        } else if (actual == "aac") {
            mime = AudioFormat.mimeFor("aac")
        }
        return CachedAudioMeta(
            mime = mime,
            codec = actual,
            sampleRate = rate,
            bitDepth = depth,
            bitrate = null,
            label = labelFor(actual, rate, depth),
        )
    }

    private fun mapError(e: AppleException): ServiceException = when (e.code) {
        "signed_out" -> ServiceException("signed_out", 404, cause = e)
        "bad_request" -> ServiceException("bad_request", 400, cause = e)
        // Apple's device slot limit (3058): the account cannot authorize another device.
        "device_limit" -> ServiceException("device_limit", 502, cause = e)
        else -> ServiceException("upstream_error", 502, cause = e)
    }

    companion object {
        const val SEARCH_LIMIT: Int = 20
        const val MIME_MP4: String = "audio/mp4"
        const val PLAN: String = "Appel Music"
        const val QUALITY_SUMMARY: String = QualitySummary.HI_RES_LOSSLESS_ATMOS
        const val FORMAT_ALAC: String = "alac"
        const val FORMAT_ATMOS: String = "eac3-joc"
        const val FORMAT_AAC: String = "aac"
        const val LABEL_ATMOS: String = "Dolby Atmos · E-AC-3 JOC"
        private const val MODE_ATMOS = "DOLBY_ATMOS"
        private const val MODE_STEREO = "STEREO"
        private val TRACK_ID = Regex("[0-9]{1,20}")

        fun isTrackId(trackId: String): Boolean = TRACK_ID.matches(trackId)

        /** Atmos is only offered on the Hi-Res tier (Lossless/High stay stereo). */
        fun effectiveAtmos(quality: Quality, atmosWanted: Boolean): Boolean =
            atmosWanted && quality == Quality.HIRES

        /** Cache key for a rendition; stereo and Atmos fills never collide. */
        fun cacheKey(trackId: String, quality: Quality, atmosWanted: Boolean): String {
            val base = AudioCache.keyFor(Service.APPLE, trackId, quality)
            return if (effectiveAtmos(quality, atmosWanted)) "$base:atmos" else base
        }

        internal fun labelFor(codec: String?, sampleRate: Int?, bitDepth: Int?): String =
            when (codec?.lowercase()) {
                "eac3", "ec-3", "eac3-joc", "ac3", "ac-3" -> LABEL_ATMOS
                "alac" -> {
                    val parts = ArrayList<String>()
                    if (bitDepth != null) parts += "$bitDepth-bit"
                    if (sampleRate != null) parts += "${khz(sampleRate)} kHz"
                    parts += "ALAC"
                    parts.joinToString(" · ")
                }
                "aac", "mp4a" -> "AAC"
                else -> "Appel Music"
            }

        private fun khz(rate: Int): String =
            if (rate % 1000 == 0) "${rate / 1000}" else String.format(Locale.US, "%.1f", rate / 1000.0)
    }
}
