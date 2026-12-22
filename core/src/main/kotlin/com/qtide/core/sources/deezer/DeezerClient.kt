package com.qtide.core.sources.deezer

import com.qtide.core.model.AccountInfo
import com.qtide.core.model.CachedAudio
import com.qtide.core.model.CachedAudioMeta
import com.qtide.core.model.Quality
import com.qtide.core.model.ResolvedStream
import com.qtide.core.model.SecretSource
import com.qtide.core.model.Service
import com.qtide.core.model.ServiceBackend
import com.qtide.core.model.ServiceException
import com.qtide.core.model.StreamMeta
import com.qtide.core.model.TrackCandidate
import com.qtide.core.net.HttpClient
import com.qtide.core.net.OkHttpHttpClient
import com.qtide.core.search.ExplicitEditions
import com.qtide.core.server.AudioCache
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException

/**
 * Deezer backend: ARL session (`deezer.getUserData`), catalog search, licence ladder
 * (`FLAC → MP3_320 → MP3_128`, or `MP3_MISC` for uploads) and the in-job download that
 * fetches chunks, decrypts BF_CBC_STRIPE slices and fills [AudioCache].
 *
 * The 30-second preview is never used; when no full file is granted the stream fails.
 * Secrets come live from [SecretSource] and never appear in logs or error messages.
 */
class DeezerClient(
    private val secrets: SecretSource,
    private val http: HttpClient = OkHttpHttpClient(),
) : ServiceBackend {

    override val service: Service = Service.DEEZER

    /** Non-secret diagnostics (never contains the ARL or the licence/track tokens). */
    @Volatile
    var lastWho: String = ""
        private set

    @Volatile
    var lastReason: String = ""
        private set

    @Volatile
    var lastRefusal: String = ""
        private set

    @Volatile
    var lastTiming: String = ""
        private set

    private val lock = Any()
    private var session: DeezerSession? = null
    private var sessionArl: String? = null

    /**
     * Diagnostics for the app log: what the last fill asked for and what Deezer actually
     * granted/returned (e.g. "the licence granted FLAC but the file is MP3 320"), or the
     * reason the quality ladder failed. Non-secret by construction, null when empty.
     */
    override fun fillNote(): String? = noteOf(lastTiming, lastReason)

    private fun noteOf(vararg parts: String): String? =
        parts.filter { it.isNotBlank() }.joinToString("; ").ifEmpty { null }

    override fun verify(secret: SecretSource): AccountInfo? = DeezerAuth.verify(secret, http)

    override fun search(query: String, quality: Quality): List<TrackCandidate> {
        val q = ExplicitEditions.cleanQuery(query)
        if (q.isEmpty()) return emptyList()
        val arl = arlOrThrow()
        return try {
            synchronized(lock) { ensureSessionLocked(arl) }
            val body = DeezerAuth.search(http, q, SEARCH_LIMIT) ?: return emptyList()
            parseSearch(body)
        } catch (e: IOException) {
            throw ServiceException("upstream_error", 502, cause = e)
        }
    }

    override fun resolveStream(trackId: String, quality: Quality): ResolvedStream? {
        val picked = try {
            synchronized(lock) { pickRungLocked(trackId, quality) }
        } catch (e: IOException) {
            throw ServiceException("upstream_error", 502, cause = e)
        } ?: return null
        return ResolvedStream.Cached(
            cacheKey = AudioCache.keyFor(Service.DEEZER, trackId, quality),
            meta = metaFor(picked.format),
        )
    }

    /**
     * Runs on the download-job thread: resolves a fresh licence URL, downloads all chunks,
     * decrypts and returns the bytes with the metadata found in them. Network work runs
     * outside [lock] so search/stream calls are not blocked behind a large download.
     */
    override fun cachedAudio(trackId: String, quality: Quality): CachedAudio? {
        val picked = try {
            synchronized(lock) { pickRungLocked(trackId, quality) }
        } catch (e: IOException) {
            throw ServiceException("upstream_error", 502, cause = e)
        } ?: throw ServiceException("not_found", 404)
        val startedAt = System.currentTimeMillis()
        val raw = try {
            DeezerDownloader.download(http, picked.url)
        } catch (e: IOException) {
            lastReason = "Deeza file could not be downloaded (connection error)"
            throw ServiceException("upstream_error", 502, cause = e)
        }
        if (raw == null) {
            lastReason = "Deeza file was not downloaded (connection returned empty)"
            throw ServiceException("upstream_error", 502)
        }
        val took = System.currentTimeMillis() - startedAt
        lastTiming = "the ${DeezerDownloader.bytesLabel(picked.format)} file took ${took / 1000} s (${raw.size / 1024} KB)"
        val audio = DeezerDownloader.decode(trackId, picked.format, picked.url, raw)
        return CachedAudio(
            bytes = audio.bytes,
            mime = audio.mime,
            codec = audio.codec,
            sampleRate = audio.sampleRate,
            bitDepth = if (audio.codec == "flac") 16 else null,
            bitrate = audio.bitRate,
            label = audio.label,
        )
    }

    override fun cachedBytes(trackId: String, quality: Quality): ByteArray? = null

    /**
     * Streaming cache fill (plan 08 Faz 9): streams the Range chunks into [target] while
     * decrypting each 6144-byte stripe, so a big FLAC never lives in the Java heap as a
     * single array. Same licence ladder/metadata as [cachedAudio].
     */
    @Suppress("UNUSED_PARAMETER")
    override fun cachedAudioFile(trackId: String, quality: Quality, target: File, atmosWanted: Boolean): CachedAudioMeta? {
        val picked = try {
            synchronized(lock) { pickRungLocked(trackId, quality) }
        } catch (e: IOException) {
            throw ServiceException("upstream_error", 502, cause = e)
        } ?: throw ServiceException("not_found", 404)
        if (DeezerDownloader.isPreviewUrl(picked.url)) throw ServiceException("preview", 502)
        val startedAt = System.currentTimeMillis()
        val decryptKey = if (DeezerDownloader.needsDecrypt(picked.url)) DeezerDownloader.blowfishKey(trackId) else null
        val ready = java.io.File(target.path + ".ready")
        runCatching { ready.delete() }
        val file = try {
            DeezerDownloader.downloadToFile(http, picked.url, target, decryptKey, onReady = { total ->
                val json = "{\"total_bytes\":$total}"
                val tmp = java.io.File(ready.path + ".tmp")
                try {
                    tmp.writeText(json, Charsets.UTF_8)
                    if (!tmp.renameTo(ready)) {
                        ready.writeText(json, Charsets.UTF_8)
                        tmp.delete()
                    }
                } catch (_: Exception) {
                    runCatching { tmp.delete() }
                }
            })
        } catch (e: IOException) {
            lastReason = "Deeza file could not be downloaded (connection error)"
            throw ServiceException("upstream_error", 502, cause = e)
        } finally {
            runCatching { ready.delete() }
            runCatching { java.io.File(ready.path + ".tmp").delete() }
        } ?: run {
            lastReason = "Deeza file was not downloaded (connection returned empty)"
            throw ServiceException("upstream_error", 502)
        }
        val took = System.currentTimeMillis() - startedAt
        lastTiming = "the ${DeezerDownloader.bytesLabel(picked.format)} file took ${took / 1000} s (${file.size / 1024} KB)"
        // Trust the bytes that arrived over the requested format (header sniff).
        val actual = DeezerDownloader.describe(picked.format, file.header)
        if (actual.codec != "flac" && picked.format == "FLAC") {
            lastTiming = "the licence granted ${picked.format} but the file is ${actual.label} " +
                "(${took / 1000} s, ${file.size / 1024} KB)"
        }
        return CachedAudioMeta(
            mime = actual.mime,
            codec = actual.codec,
            sampleRate = actual.sampleRate,
            bitDepth = actual.bitDepth,
            bitrate = actual.bitRate,
            label = actual.label,
        )
    }

    // ---- session -------------------------------------------------------------

    private fun arlOrThrow(): String {
        val arl = secrets.get(SecretSource.DEEZER_ARL)?.trim().orEmpty()
        if (arl.isEmpty()) throw ServiceException("signed_out", 404)
        return arl
    }

    private fun resetLocked() {
        session = null
        sessionArl = null
    }

    private fun ensureSessionLocked(arl: String, force: Boolean = false): DeezerSession {
        if (!force) {
            val current = session
            if (current != null && sessionArl == arl) return current
        }
        resetLocked()
        return when (val opened = DeezerAuth.open(arl, http)) {
            is DeezerOpen.Ok -> {
                session = opened.session
                sessionArl = arl
                lastWho = opened.session.who
                opened.session
            }
            is DeezerOpen.Failed -> {
                lastRefusal = opened.refusal
                lastReason = opened.reason
                throw if (opened.signedOut) {
                    ServiceException("signed_out", 404)
                } else {
                    ServiceException("upstream_error", 502)
                }
            }
        }
    }

    /** `gw-light` call with the session's CSRF token; on a CSRF refusal reopens once. */
    private fun gatewayLocked(arl: String, method: String, args: JsonObject?): GatewayAnswer {
        var active = ensureSessionLocked(arl)
        var answer = DeezerAuth.gateway(http, arl, active.sid, method, args, active.apiToken)
        if (answer.errors.contains("CSRF", ignoreCase = true) && method != "deezer.getUserData") {
            active = ensureSessionLocked(arl, force = true)
            answer = DeezerAuth.gateway(http, arl, active.sid, method, args, active.apiToken)
        }
        if (answer.errors.isNotBlank()) lastRefusal = answer.errors
        return answer
    }

    // ---- resolve / download ---------------------------------------------------

    private data class Picked(val url: String, val format: String)

    /**
     * Resolves the track token, walks the quality ladder and returns the first format the
     * licence API grants a full-file URL for. Null only when the track itself is unknown.
     */
    private fun pickRungLocked(trackId: String, quality: Quality): Picked? {
        val arl = arlOrThrow()
        lastReason = ""
        lastRefusal = ""
        lastTiming = ""
        val active = ensureSessionLocked(arl)
        if (!active.canStream) {
            lastReason = "this Deeza account has no streaming (Free plan)"
            throw ServiceException("not_streamable", 403)
        }
        if (active.licenseToken.isBlank()) {
            lastReason = "Deeza gave no licence token (the ARL's session is dead)"
            throw ServiceException("signed_out", 404)
        }
        val infoAnswer = try {
            gatewayLocked(arl, "song.getData", buildJsonObject { put("SNG_ID", trackId) })
        } catch (e: IOException) {
            throw ServiceException("upstream_error", 502, cause = e)
        }
        if (infoAnswer.status == 401 || infoAnswer.status == 403) {
            resetLocked()
            throw ServiceException("signed_out", 404)
        }
        if (!infoAnswer.httpOk) throw ServiceException("upstream_error", 502)
        if (infoAnswer.errors.isNotBlank()) {
            lastReason = "Deeza's session was refused: ${infoAnswer.errors}"
            throw ServiceException("upstream_error", 502)
        }
        val rawInfo = infoAnswer.result ?: throw ServiceException("upstream_error", 502)
        val info = rawInfo.obj("FALLBACK")?.takeIf { it.isNotEmpty() } ?: rawInfo
        val personal = trackId.trim().startsWith("-")
        val trackToken = info.text("TRACK_TOKEN")?.takeIf { it.isBlank().not() }
        if (trackToken == null) {
            lastReason = "Deeza has no file for this track (region or rights)" +
                if (lastRefusal.isNotBlank()) " — $lastRefusal" else ""
            return null
        }
        val steps = if (personal) listOf("MP3_MISC") else ladder(quality)
        var qualitiesRefused = ""
        for (format in steps) {
            if (format == "FLAC" && !active.canLossless) continue
            val licence = try {
                DeezerAuth.licence(http, active.licenseToken, trackToken, format)
            } catch (e: IOException) {
                lastReason = "Deeza licence call could not be reached"
                throw ServiceException("upstream_error", 502, cause = e)
            }
            when (licence) {
                is DeezerLicence.Ok -> {
                    if (DeezerDownloader.isPreviewUrl(licence.url)) {
                        lastRefusal = "preview"
                        qualitiesRefused = "preview"
                        continue
                    }
                    // The media API may grant a lower format than requested (e.g. FLAC asked,
                    // MP3_320 licensed): the granted format wins everywhere downstream.
                    return Picked(licence.url, grantedFormat(licence.format) ?: format)
                }
                is DeezerLicence.Failed -> {
                    lastRefusal = licence.reason
                    lastReason = "Deeza's licence call failed (${licence.reason})"
                    throw ServiceException("upstream_error", 502)
                }
                is DeezerLicence.Refused -> {
                    lastRefusal = licence.reason
                    if (licence.reason.isNotBlank() && licence.reason != "refused") qualitiesRefused = licence.reason
                }
            }
        }
        lastReason = when {
            quality == Quality.LOSSLESS && !active.canLossless ->
                "Deeza refused a full file: FLAC needs a HiFi plan, and MP3 was refused too"
            qualitiesRefused.isNotBlank() -> "Deeza refused a full file: $qualitiesRefused"
            else -> "Deeza refused every format this chip allows"
        }
        throw ServiceException("stream_unavailable", 404)
    }

    private fun parseSearch(body: JsonObject): List<TrackCandidate> {
        val data = body.array("data") ?: return emptyList()
        return data.mapNotNull { element ->
            val o = element as? JsonObject ?: return@mapNotNull null
            val id = o.text("id")?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val album = o.obj("album")
            val artist = o.obj("artist").text("name")?.takeIf { it.isNotBlank() }
            val artwork = normalizeArtwork(
                album.text("cover_xl")
                    ?: album.text("cover_big")
                    ?: album.text("cover_medium")
                    ?: album.text("cover_small")
                    ?: album.text("cover"),
            )
            val explicit = explicitOf(o)
            TrackCandidate(
                id = id,
                title = o.text("title").orEmpty(),
                artist = artist,
                album = album.text("title")?.takeIf { it.isNotBlank() },
                durationSec = o.long("duration")?.toDouble(),
                isrc = o.text("isrc")?.takeIf { it.isNotBlank() },
                artworkUrl = artwork,
                explicit = explicit,
                // Deezer's public search carries no audio format/quality; leave both null
                // rather than claiming a lossless tier the API never reported.
                format = null,
                audioQuality = null,
            )
        }
    }

    /** Canonical licence format from the media API string, or null when not reported. */
    private fun grantedFormat(raw: String?): String? {
        val text = raw?.trim()?.uppercase().orEmpty()
        if (text.isEmpty()) return null
        return when {
            text.contains("FLAC") || text.contains("ALAC") -> "FLAC"
            text.contains("MISC") -> "MP3_MISC"
            Regex("MP3_(\\d+)").matches(text) -> text
            else -> null
        }
    }

    /** Explicit flag: true/false when the API marked it, null when unrated/unknown. */
    private fun explicitOf(o: JsonObject): Boolean? {
        val lyrics = o["explicit_lyrics"] as? JsonPrimitive
        if (lyrics != null && !lyrics.content.equals("null", ignoreCase = true)) {
            when (lyrics.content.trim().lowercase()) {
                "true", "1" -> return true
                "false", "0" -> return false
            }
        }
        return when (o.long("explicit_content_lyrics")) {
            1L -> true
            0L -> false
            else -> null
        }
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

    companion object {
        const val SEARCH_LIMIT: Int = 20
        private val RUNGS: Map<Quality, List<String>> = mapOf(
            Quality.LOSSLESS to listOf("FLAC", "MP3_320", "MP3_128"),
            Quality.HIGH to listOf("MP3_320", "MP3_128"),
            Quality.LOW to listOf("MP3_128"),
        )

        internal fun ladder(quality: Quality): List<String> =
            RUNGS[quality] ?: RUNGS.getValue(Quality.LOSSLESS)

        internal fun metaFor(format: String): StreamMeta = when (format) {
            "FLAC" -> StreamMeta(
                format = "flac",
                codec = "flac",
                container = "flac",
                manifest = "none",
                quality = "CD · FLAC",
                sampleRate = 44100,
                bitDepth = 16,
                contentType = "audio/flac",
            )
            "MP3_128" -> StreamMeta(
                format = "mp3",
                codec = "mp3",
                container = "mp3",
                manifest = "none",
                quality = "MP3 128",
                sampleRate = 44100,
                bitrate = 128000,
                contentType = "audio/mpeg",
            )
            "MP3_MISC" -> StreamMeta(
                format = "mp3",
                codec = "mp3",
                container = "mp3",
                manifest = "none",
                quality = "Upload · MP3",
                sampleRate = 44100,
                contentType = "audio/mpeg",
            )
            else -> {
                val kbps = Regex("MP3_(\\d+)").find(format)?.groupValues?.get(1)?.toIntOrNull() ?: 320
                StreamMeta(
                    format = "mp3",
                    codec = "mp3",
                    container = "mp3",
                    manifest = "none",
                    quality = if (kbps == 320) "MP3 320" else "MP3 $kbps",
                    sampleRate = 44100,
                    bitrate = kbps * 1000,
                    contentType = "audio/mpeg",
                )
            }
        }
    }
}
