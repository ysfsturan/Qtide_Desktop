package com.qtide.core.sources.amazon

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

/**
 * Amazon Music backend. Catalogue search, DASH selection, Widevine L3 licensing,
 * CENC decrypt and remux all happen in the Python runtime behind [AmazonEngine]; this
 * client is the thin mapping layer:
 *
 * - `search` maps Amazon catalogue rows (`format`/`audioQuality`/`explicit` included so
 *   match ranking sees them).
 * - `resolveStream` asks the engine for the manifest selection only, so the stream answer
 *   states the format Amazon actually grants (UHD/HD FLAC, SD, LD, E-AC-3 JOC / AC-4
 *   Atmos, 360 Reality Audio) instead of promising the requested tier.
 * - `cachedAudioFile` lets the engine license, download, decrypt and write the single
 *   native file straight into the cache `.part` file.
 *
 * Quality mapping: `LOSSLESS` → UHD/HD FLAC (UHD, SD/LD fallback), `HIGH` → SD, `LOW` →
 * LD. The caller's Atmos hint asks for `SPATIAL_ATMOS` (`atmos=auto`: use the immersive
 * rendition when Amazon has one, otherwise the linear one). The effective Atmos decision
 * is part of the cache key so stereo and Atmos renditions never share a cache file.
 *
 * Error mapping: missing/expired credentials → `signed_out` (404), invalid request →
 * `bad_request` (400), no playable rendition → `stream_unavailable` (404), Amazon device
 * limit → `device_limit` (502), any other failure → `upstream_error` (502).
 */
class AmazonClient(
    private val engine: AmazonEngine,
    private val secrets: SecretSource,
) : ServiceBackend {
    override val service: Service = Service.AMAZON

    // ---- account -------------------------------------------------------------

    private fun storedCredentials(): String {
        val raw = secrets.get(SecretSource.AMAZON_CREDENTIALS)?.trim().orEmpty()
        if (raw.isEmpty()) throw ServiceException("signed_out", 404)
        return raw
    }

    override fun verify(secret: SecretSource): AccountInfo? {
        val raw = secret.get(SecretSource.AMAZON_CREDENTIALS)?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val account = try {
            engine.accountInfo(raw)
        } catch (e: AmazonException) {
            return null
        }
        return AccountInfo(
            displayName = account.name.trim().takeIf { it.isNotEmpty() && !it.equals("Unknown", ignoreCase = true) },
            plan = account.plan.trim().takeIf { it.isNotEmpty() } ?: PLAN,
            country = account.country.trim().uppercase().takeIf { it.isNotEmpty() },
            qualitySummary = QUALITY_SUMMARY,
        )
    }

    // ---- search --------------------------------------------------------------

    override fun search(query: String, quality: Quality): List<TrackCandidate> {
        val q = ExplicitEditions.cleanQuery(query)
        if (q.isEmpty()) return emptyList()
        val found = try {
            engine.search(storedCredentials(), q, tierFor(quality), SEARCH_LIMIT)
        } catch (e: AmazonException) {
            throw mapError(e)
        }
        return found.mapNotNull(::candidateOf)
    }

    internal fun candidateOf(c: AmazonCandidate): TrackCandidate? {
        val id = normalizeTrackId(c.id) ?: return null
        val format = c.format?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val audioQuality = c.audioQuality?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        return TrackCandidate(
            id = id,
            title = c.title.trim(),
            artist = c.artist.trim().takeIf { it.isNotEmpty() },
            album = c.album.trim().takeIf { it.isNotEmpty() },
            durationSec = c.durationSec?.takeIf { it > 0 },
            artworkUrl = normalizeArtwork(c.artworkUrl),
            format = format ?: audioQuality?.let { qualityFormat(it) },
            audioQuality = audioQuality,
            explicit = c.explicit,
        )
    }

    private fun qualityFormat(audioQuality: String): String? = when (audioQuality) {
        "LOSSLESS" -> "flac"
        "HIGH" -> "aac"
        "LOW" -> "aac"
        else -> null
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
        val id = normalizeTrackId(trackId) ?: return null
        val prepared = try {
            engine.prepare(storedCredentials(), id, tierFor(quality), atmosWanted, nativeFile)
        } catch (e: AmazonException) {
            throw mapError(e)
        }
        if (prepared.extension.isBlank() && prepared.kind.isBlank()) {
            throw ServiceException("stream_unavailable", 404)
        }
        return ResolvedStream.Cached(
            cacheKey = cacheKeyFor(id, quality, atmosWanted, nativeFile),
            meta = metaFor(prepared),
        )
    }

    internal fun metaFor(prepared: AmazonStream): StreamMeta {
        val codec = codecKeyOf(prepared)
        val audioMode = prepared.audioMode.trim().uppercase().takeIf { it.isNotEmpty() } ?: MODE_STEREO
        val spatial = audioMode != MODE_STEREO
        val extension = prepared.extension.trim().removePrefix(".").takeIf { it.isNotEmpty() }
            ?: AudioFormat.extensionFor(codec, prepared.mime)
        val label = prepared.label.trim().takeIf { it.isNotEmpty() } ?: QUALITY_SUMMARY
        return StreamMeta(
            format = prepared.codec.trim().lowercase().takeIf { it.isNotEmpty() } ?: codec,
            codec = codec,
            container = prepared.container.trim().lowercase().takeIf { it.isNotEmpty() }
                ?: AudioFormat.containerFor(codec),
            manifest = "none",
            quality = label,
            sampleRate = prepared.sampleRate?.takeIf { it > 0 },
            bitDepth = prepared.bitDepth?.takeIf { it > 0 },
            bitrate = prepared.bitrate?.takeIf { it > 0 },
            contentType = prepared.mime.trim().takeIf { it.isNotEmpty() } ?: AudioFormat.mimeFor(codec),
            audioMode = audioMode,
            audioModes = listOf(audioMode),
            atmos = spatial,
            audioQuality = when (audioMode) {
                MODE_ATMOS -> MODE_ATMOS
                MODE_360RA -> MODE_360RA
                else -> prepared.trackType?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
                    ?: prepared.requestedQuality.trim().uppercase().takeIf { it.isNotEmpty() }
            },
            fileExtension = extension,
        )
    }

    private fun codecKeyOf(prepared: AmazonStream): String {
        val fromWire = AudioFormat.codecKey(prepared.codec)
        val raw = fromWire?.takeIf { it.isNotEmpty() && it != "unknown" }
        if (raw != null) return raw
        return when (prepared.kind.trim().lowercase()) {
            "flac" -> "flac"
            "opus" -> "opus"
            "eac3" -> "eac3"
            "ac3" -> "ac3"
            "ac4" -> "ac4"
            "mp4" -> "aac"
            else -> "flac"
        }
    }

    // ---- cache fill (download) ----------------------------------------------

    /** Non-secret note from the last successful download (format label + timings). */
    @Volatile
    private var lastNote: String = ""

    override fun fillNote(): String? = lastNote.trim().takeIf { it.isNotEmpty() }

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
        lastNote = ""
        val id = normalizeTrackId(trackId) ?: throw ServiceException("bad_request", 400)
        val creds = storedCredentials()
        val result = try {
            engine.download(creds, id, tierFor(quality), atmosWanted, nativeFile, target)
        } catch (e: AmazonException) {
            runCatching { target.delete() }
            throw mapError(e)
        }
        if (!target.isFile || target.length() <= 0L) {
            runCatching { target.delete() }
            throw ServiceException("upstream_error", 502)
        }
        val stream = result.stream
        val codec = codecKeyOf(stream)
        val mime = stream.mime.trim().takeIf { it.isNotEmpty() } ?: AudioFormat.mimeFor(codec)
        val label = stream.label.trim().takeIf { it.isNotEmpty() } ?: QUALITY_SUMMARY
        val note = ArrayList<String>()
        note += "media $label"
        result.timings?.trim()?.takeIf { it.isNotEmpty() }?.let { note += "timing $it" }
        lastNote = note.joinToString(" · ")
        return CachedAudioMeta(
            mime = mime,
            codec = codec,
            sampleRate = stream.sampleRate?.takeIf { it > 0 },
            bitDepth = stream.bitDepth?.takeIf { it > 0 },
            bitrate = stream.bitrate?.takeIf { it > 0 },
            label = label,
        )
    }

    private fun mapError(e: AmazonException): ServiceException = when (e.code) {
        "signed_out" -> ServiceException("signed_out", 404, cause = e)
        "bad_request" -> ServiceException("bad_request", 400, cause = e)
        "unavailable" -> ServiceException("stream_unavailable", 404, cause = e)
        "device_limit" -> ServiceException("device_limit", 502, cause = e)
        else -> ServiceException("upstream_error", 502, cause = e)
    }

    companion object {
        const val SEARCH_LIMIT: Int = 20
        const val PLAN: String = "Amazin Music"
        const val QUALITY_SUMMARY: String = QualitySummary.HI_RES_LOSSLESS_ATMOS
        const val MODE_ATMOS: String = "DOLBY_ATMOS"
        const val MODE_360RA: String = "SONY_360RA"
        const val MODE_STEREO: String = "STEREO"
        private val TRACK_ID = Regex("^[A-Z0-9]{10}$")
        private const val CACHE_PLAY_SUFFIX = ":play"

        /** Amazon track ids are 10-character ASINs (upper-case letters and digits). */
        fun normalizeTrackId(raw: String): String? {
            val id = raw.trim().uppercase()
            return id.takeIf { TRACK_ID.matches(it) }
        }

        /** Maps Qtide's quality tier to the engine's Amazon tier name. */
        fun tierFor(quality: Quality): String = when (quality) {
            Quality.HIRES, Quality.LOSSLESS -> "lossless"
            Quality.HIGH -> "high"
            Quality.LOW -> "low"
        }

        /**
         * Cache key for a rendition; stereo/Atmos and native/playback fills never collide.
         * Mirrors the key shape [resolveStream] hands to the token manager.
         */
        fun cacheKeyFor(trackId: String, quality: Quality, atmosWanted: Boolean, nativeFile: Boolean = true): String {
            val base = AudioCache.keyFor(Service.AMAZON, trackId, quality)
            return when {
                nativeFile -> base + if (atmosWanted) ":atmos" else ""
                atmosWanted -> "$base:atmos-play"
                else -> "$base$CACHE_PLAY_SUFFIX"
            }
        }
    }
}
