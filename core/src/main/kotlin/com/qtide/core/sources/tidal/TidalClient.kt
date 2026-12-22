package com.qtide.core.sources.tidal

import com.qtide.core.audio.NativeAudio
import com.qtide.core.model.AccountInfo
import com.qtide.core.model.AudioFormat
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
import com.qtide.core.net.HttpResult
import com.qtide.core.net.OkHttpHttpClient
import com.qtide.core.search.ExplicitEditions
import com.qtide.core.server.AudioCache
import com.qtide.core.server.DashProxy
import com.qtide.core.util.UrlCodec
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Tidal backend: refresh-token session (CD + Hi-Res client pairs), catalog search, a
 * quality ceiling that falls back (`Hi-Res → CD`, `High → Low`) and the stream answer:
 * DASH manifests are served from `/audio/<token>.mpd` (XML absolutized, never a
 * `data:` URL); progressive FLAC/AAC files are proxied from Tidal's CDN.
 *
 * Tidal's OpenAPI `trackManifests` endpoint is used for Dolby Atmos (`EAC3_JOC`, asked
 * whenever the caller sent an `atmos` hint and falling back to stereo when Tidal has no
 * immersive mix) and as a fallback for Hi-Res FLAC (`FLAC_HIRES`/`FLAC`) when the standard
 * playback endpoint did not produce a lossless answer. DASH XML is inspected codec-aware:
 * the best audio representation decides the codec, sample rate, bit depth and label, and
 * DRM-protected manifests are refused.
 *
 * The client ids/secrets are the public app pairs from the legacy module (plan 06 §4).
 * The user's tokens come live from [SecretSource] and never appear in logs or errors.
 */
class TidalClient(
    private val secrets: SecretSource,
    private val http: HttpClient = OkHttpHttpClient(),
) : ServiceBackend {

    override val service: Service = Service.TIDAL

    /** Non-secret diagnostics (never contains a token). */
    @Volatile
    var lastReason: String = ""
        private set

    @Volatile
    var lastRefusal: String = ""
        private set

    private val lock = Any()
    private var session: TidalSession? = null
    private var sessionToken: String? = null

    /** Tracks Tidal definitively answered "no Atmos" for; avoids an OpenAPI call on every replay. */
    private val noAtmosTracks = ConcurrentHashMap.newKeySet<String>()

    override fun verify(secret: SecretSource): AccountInfo? = TidalAuth.verify(secret, http)

    // ---- session -------------------------------------------------------------

    private fun reset() {
        synchronized(lock) {
            session = null
            sessionToken = null
        }
        noAtmosTracks.clear()
    }

    private fun rememberNoAtmos(trackId: String) {
        if (noAtmosTracks.size >= NO_ATMOS_CACHE_LIMIT) noAtmosTracks.clear()
        noAtmosTracks += trackId
    }

    private fun sessionOrThrow(force: Boolean = false): TidalSession {
        val token = secrets.get(SecretSource.TIDAL_REFRESH_TOKEN)?.trim().orEmpty()
        if (token.isEmpty()) {
            reset()
            throw ServiceException("signed_out", 404)
        }
        if (!force) {
            synchronized(lock) {
                val current = session
                if (current != null && sessionToken == token) return current
            }
        }
        val opened = try {
            TidalAuth.open(http, token)
        } catch (e: IOException) {
            throw ServiceException("upstream_error", 502, cause = e)
        }
        if (opened == null) {
            reset()
            throw ServiceException("signed_out", 404)
        }
        synchronized(lock) {
            session = opened
            sessionToken = token
        }
        return opened
    }

    private fun get(url: String, token: String): HttpResult = try {
        http.get(url, mapOf("Authorization" to "Bearer $token", "Accept" to "application/json"))
    } catch (e: IOException) {
        throw ServiceException("upstream_error", 502, cause = e)
    }

    // ---- search --------------------------------------------------------------

    override fun search(query: String, quality: Quality): List<TrackCandidate> {
        // Edition hint words (`explicit`, `clean`, `sansürsüz`, …) never go upstream.
        val q = ExplicitEditions.parseQuery(query).cleaned
        if (q.isEmpty()) return emptyList()
        var active = sessionOrThrow()
        val url = "https://api.tidal.com/v1/search/tracks?query=${UrlCodec.percentEncode(q)}" +
            "&limit=$SEARCH_LIMIT&countryCode=${UrlCodec.percentEncode(active.country)}"
        var response = get(url, active.accessToken)
        if (response.status == 401) {
            active = sessionOrThrow(force = true)
            response = get(url, active.accessToken)
        }
        if (response.status == 401) throw ServiceException("signed_out", 404)
        if (response.status !in 200..299) return emptyList()
        val body = parseJsonObject(response.bodyText()) ?: return emptyList()
        val items = body.array("items") ?: return emptyList()
        val seenIds = HashSet<String>()
        val seenKeys = HashSet<String>()
        val result = ArrayList<TrackCandidate>()
        for (element in items) {
            val o = element as? JsonObject ?: continue
            val id = o.text("id")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            if (!seenIds.add(id)) continue

            val artists = o.array("artists")
                ?.mapNotNull { artist -> (artist as? JsonObject).text("name")?.takeIf { it.isNotBlank() } }
                ?.joinToString(", ")
                .orEmpty()
            val artist = artists.ifBlank { o.obj("artist").text("name").orEmpty() }
            val album = o.obj("album")

            val rawModes = LinkedHashSet<String>()
            o.stringList("audioModes").forEach { rawModes += it.uppercase() }
            o.text("audioMode")?.trim()?.takeIf { it.isNotEmpty() }?.let { rawModes += it.uppercase() }
            val rawQuality = o.text("audioQuality")?.trim()?.takeIf { it.isNotEmpty() }
            val qualityUpper = rawQuality?.uppercase()
            val atmos = rawModes.any { it == "DOLBY_ATMOS" } ||
                qualityUpper == "DOLBY_ATMOS" ||
                o.bool("atmos") == true
            if (atmos) rawModes += "DOLBY_ATMOS"

            val explicit: Boolean? = if (o.containsKey("explicit") && o["explicit"] !is JsonNull) o.bool("explicit") else null
            val candidate = TrackCandidate(
                id = id,
                title = o.text("title").orEmpty(),
                artist = artist.takeIf { it.isNotBlank() },
                album = album.text("title")?.takeIf { it.isNotBlank() },
                durationSec = o.long("duration")?.toDouble(),
                isrc = o.text("isrc")?.takeIf { it.isNotBlank() },
                artworkUrl = normalizeArtwork(album.text("cover")),
                explicit = explicit,
                format = when {
                    atmos -> "eac3-joc"
                    qualityUpper?.contains("LOSSLESS") == true || qualityUpper == "HI_RES" -> "flac"
                    else -> null
                },
                audioQuality = when {
                    atmos -> "DOLBY_ATMOS"
                    else -> rawQuality
                },
                audioMode = when {
                    atmos -> "DOLBY_ATMOS"
                    "STEREO" in rawModes -> "STEREO"
                    else -> rawModes.firstOrNull()
                },
                audioModes = rawModes.toList(),
                atmos = if (atmos) true else null,
            )
            // Drop catalogue repeats (single/album edition with the same mix) while keeping
            // stereo/Atmos twins and explicit/clean editions, which differ in audioQuality,
            // audioModes, explicit flag or edition marker.
            val key = listOf(
                candidate.title.trim().lowercase(),
                candidate.artist.orEmpty().trim().lowercase(),
                candidate.durationSec?.let { Math.round(it).toString() }.orEmpty(),
                candidate.audioQuality.orEmpty().uppercase(),
                candidate.audioModes.joinToString(","),
                candidate.explicit?.toString().orEmpty(),
                ExplicitEditions.editionMarker(candidate.title)?.name.orEmpty(),
            ).joinToString("|")
            if (!seenKeys.add(key)) continue
            result += candidate
        }
        return result
    }

    private fun normalizeArtwork(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("http://", ignoreCase = true) -> "https://" + trimmed.substring("http://".length)
            TIDAL_COVER_ID.matches(trimmed) -> {
                // Tidal returns album.cover as a bare image UUID (e.g. "abc12345-...");
                // the CDN path splits it into its groups and appends a size.
                val path = trimmed.replace('-', '/').replace('_', '/').lowercase()
                "$TIDAL_IMAGE_BASE$path/$ARTWORK_SIZE.jpg"
            }
            else -> null
        }
    }

    // ---- stream --------------------------------------------------------------

    private data class Attempt(val found: TidalFound?, val status: Int, val refusal: String = "")

    private data class TrackInfo(
        val modes: Set<String>?,
        val unauthorized: Boolean = false,
    )

    override fun resolveStream(trackId: String, quality: Quality): ResolvedStream? =
        resolveStream(trackId, quality, atmosWanted = false)

    override fun resolveStream(trackId: String, quality: Quality, atmosWanted: Boolean): ResolvedStream? {
        val picked = resolveFound(trackId, quality, atmosWanted) ?: return null
        return resolvedFrom(trackId, quality, picked)
    }

    private fun resolveFound(trackId: String, quality: Quality, atmosWanted: Boolean): TidalFound? {
        var active = sessionOrThrow()
        lastReason = ""
        lastRefusal = ""
        var refreshed = false

        fun refreshOnce(): Boolean {
            if (refreshed) return false
            refreshed = true
            active = sessionOrThrow(force = true)
            return true
        }

        // Read the track's own audio modes/quality once (used for planning and the Atmos decision).
        var track = trackInfo(active, trackId)
        if (track.unauthorized && refreshOnce()) track = trackInfo(active, trackId)
        if (track.unauthorized) {
            reset()
            throw ServiceException("signed_out", 404)
        }
        val modes = track.modes
        val found = ArrayList<TidalFound>()
        var lastStatus = 0
        var lastRefusalText = ""
        var lastReasonText = ""

        // 1) Dolby Atmos: OpenAPI trackManifests (EAC3_JOC) whenever the caller asked for it.
        // `/v1/tracks` audioModes are not a reliable Atmos signal (Tidal can omit DOLBY_ATMOS
        // there while the OpenAPI manifest still serves EAC3_JOC), so ask Tidal directly and
        // let the stereo ladder below answer when there is no immersive mix.
        if (atmosWanted && trackId !in noAtmosTracks) {
            var outcome = openApiManifest(active, trackId, listOf("EAC3_JOC"))
            if (outcome.unauthorized && refreshOnce()) {
                outcome = openApiManifest(active, trackId, listOf("EAC3_JOC"))
            }
            if (outcome.unauthorized) {
                reset()
                throw ServiceException("signed_out", 404)
            }
            if (outcome.status != 0) lastStatus = outcome.status
            val atmosFound = if (outcome.attrs != null) buildAtmosFound(outcome.attrs) else null
            if (atmosFound != null) return atmosFound
            // A definite "no Atmos" answer is remembered; transient errors are retried next time.
            if (outcome.permanent || outcome.attrs != null || outcome.reason == "preview") {
                rememberNoAtmos(trackId)
            }
            if (lastRefusal.isNotBlank()) lastRefusalText = lastRefusal
            if (outcome.attrs == null && outcome.reason.isNotBlank()) lastReasonText = "Tydal manifest ${outcome.reason}"
        }

        // 2) Standard playback ladder (Hi-Res → CD → AAC), codec-aware.
        val steps = planFor(quality, modes)
        for (step in steps) {
            var attempt = one(active, trackId, step)
            if (attempt.status == 401 && refreshOnce()) {
                attempt = one(active, trackId, step)
            }
            if (attempt.status != 0) lastStatus = attempt.status
            if (attempt.refusal.isNotBlank()) lastRefusalText = attempt.refusal
            if (attempt.found != null) {
                found += attempt.found
                // Rungs are best-first: the first real lossless answer is the one to play.
                if (attempt.found.codec == "flac" || attempt.found.codec == "alac") break
            }
            if (attempt.status == 401) break
        }

        // 3) Hi-Res OpenAPI fallback when the standard endpoint did not yield a lossless answer.
        var flacFound = found.firstOrNull { it.codec == "flac" || it.codec == "alac" }
        val losslessPossible = modes == null || modes.isEmpty() ||
            modes.any { it == "HIRES_LOSSLESS" || it == "LOSSLESS" }
        if (flacFound == null && (quality == Quality.HIRES || quality == Quality.LOSSLESS) && losslessPossible &&
            !modes.isNullOrEmpty() && lastStatus != 401
        ) {
            var outcome = openApiManifest(active, trackId, listOf("FLAC_HIRES", "FLAC"))
            if (outcome.unauthorized && refreshOnce()) {
                outcome = openApiManifest(active, trackId, listOf("FLAC_HIRES", "FLAC"))
            }
            if (outcome.unauthorized) {
                reset()
                throw ServiceException("signed_out", 404)
            }
            if (outcome.status != 0) lastStatus = outcome.status
            val hiresFound = if (outcome.attrs != null) buildOpenApiFlacFound(outcome.attrs) else null
            if (hiresFound != null) {
                found += hiresFound
                flacFound = hiresFound
            } else {
                if (lastRefusal.isNotBlank()) lastRefusalText = lastRefusal
                if (outcome.attrs == null && outcome.reason.isNotBlank()) lastReasonText = "Tydal manifest ${outcome.reason}"
            }
        }

        // What was asked for is lossless: take the first real FLAC and fall back to AAC only
        // when Tidal had none, with the label saying what it really is.
        val picked = flacFound ?: found.lastOrNull()
        if (picked == null) {
            lastRefusal = lastRefusalText
            lastReason = lastReasonText
            if (lastStatus == 401) {
                reset()
                throw ServiceException("signed_out", 404)
            }
            if (lastStatus == 404) return null
            lastReason = when {
                lastRefusal.isNotBlank() -> "Tydal stream refused: $lastRefusal"
                lastReason.isNotBlank() -> lastReason
                else -> "Tydal refused every quality step"
            }
            throw ServiceException("stream_unavailable", 404)
        }
        return picked
    }

    /**
     * DASH answers (Hi-Res FLAC, Dolby Atmos E-AC-3, ALAC/AAC) are delivered as a native
     * single file through the audio cache: [cachedAudioFile] assembles the init + media
     * segments into `.part` (FLAC frames behind a real `fLaC`+STREAMINFO header, raw
     * E-AC-3 syncframes, or the concatenated fMP4 for ALAC/AAC). Progressive answers stay
     * a passthrough proxy of the upstream URL.
     */
    private fun resolvedFrom(trackId: String, quality: Quality, picked: TidalFound): ResolvedStream? {
        val meta = streamMetaFor(picked)
        return if (picked.xml != null) {
            ResolvedStream.Cached(
                cacheKey = dashCacheKey(trackId, quality, picked),
                meta = meta,
            )
        } else {
            ResolvedStream.Proxy(
                upstreamUrl = picked.url ?: return null,
                headers = emptyMap(),
                meta = meta,
            )
        }
    }

    /** Stream metadata with the real container/extension of what is actually served. */
    private fun streamMetaFor(picked: TidalFound): StreamMeta {
        val codec = AudioFormat.codecKey(picked.codec) ?: picked.codec
        if (picked.xml == null) {
            return StreamMeta(
                format = picked.format,
                codec = picked.codec,
                container = picked.container,
                manifest = picked.manifest,
                quality = picked.label,
                sampleRate = picked.sampleRate,
                bitDepth = picked.bitDepth,
                bitrate = picked.bitrate,
                contentType = picked.contentType,
                audioMode = picked.audioMode,
                audioModes = picked.audioModes,
                atmos = picked.atmos,
                audioQuality = picked.audioQuality,
            )
        }
        val (format, container, mime) = when (codec) {
            "flac" -> Triple("flac", "flac", "audio/flac")
            "eac3" -> Triple(if (picked.atmos == true) "eac3-joc" else "eac3", "eac3", "audio/eac3")
            "alac" -> Triple("alac", "mp4", "audio/mp4")
            else -> Triple("aac", "mp4", "audio/mp4")
        }
        return StreamMeta(
            format = format,
            codec = if (codec == "eac3" || codec == "alac" || codec == "flac") codec else "aac",
            container = container,
            manifest = "none",
            quality = picked.label,
            sampleRate = picked.sampleRate,
            bitDepth = if (codec == "aac") null else picked.bitDepth,
            bitrate = picked.bitrate,
            contentType = mime,
            audioMode = picked.audioMode,
            audioModes = picked.audioModes,
            atmos = picked.atmos,
            audioQuality = picked.audioQuality,
        )
    }

    private fun dashCacheKey(trackId: String, quality: Quality, picked: TidalFound): String {
        val codec = AudioFormat.codecKey(picked.codec) ?: "audio"
        val base = AudioCache.keyFor(Service.TIDAL, trackId, quality)
        return base + "-dash-$codec" + if (picked.atmos == true) "-atmos" else ""
    }

    // ---- DASH → native single file (streaming-friendly cache fill) -------------

    /**
     * Cache fill for a DASH track: re-resolves the manifest, then writes the native file
     * straight into [target]. Whenever the segment sizes can be probed (Tidal answers a
     * small Range GET with `Content-Range`), the expected total is published in the
     * `<target>.ready` marker first so the server can serve the growing `.part` through
     * [com.qtide.core.server.GrowingFileResponder] while the segments are still arriving.
     */
    override fun cachedAudioFile(
        trackId: String,
        quality: Quality,
        target: File,
        atmosWanted: Boolean,
    ): CachedAudioMeta? {
        val picked = resolveFound(trackId, quality, atmosWanted) ?: return null
        val xml = picked.xml ?: return null
        val meta = streamMetaFor(picked)
        // Only `representations` is used below (its init/media URLs are the upstream ones), so
        // the local base passed to rewrite never reaches a client or a request.
        val rewritten = DashProxy.rewrite(xml, "http://127.0.0.1") ?: throw ServiceException("upstream_error", 502)
        val rep = pickDashRepresentation(rewritten.representations, meta.codec)
            ?: throw ServiceException("upstream_error", 502)
        val ready = File(target.path + ".ready")
        try {
            when (meta.codec) {
                "flac" -> assembleFlac(rep, target, ready)
                "eac3" -> assembleEac3(rep, target, ready)
                else -> assembleFmp4(rep, target, ready)
            }
        } catch (e: Exception) {
            runCatching { target.delete() }
            throw e
        } finally {
            runCatching { ready.delete() }
            runCatching { File(ready.path + ".tmp").delete() }
        }
        return CachedAudioMeta(
            mime = meta.contentType ?: AudioFormat.mimeFor(meta.codec),
            codec = meta.codec,
            sampleRate = meta.sampleRate,
            bitDepth = meta.bitDepth,
            bitrate = meta.bitrate,
            label = meta.quality,
        )
    }

    private fun pickDashRepresentation(reps: List<DashProxy.Representation>, codec: String): DashProxy.Representation? {
        val pool = reps.filter { it.mediaUrls.isNotEmpty() || it.initUrl != null }
        if (pool.isEmpty()) return null
        fun kindOf(rep: DashProxy.Representation): String? {
            val c = TidalDash.codecKind(rep.codecs)
            return when {
                c != TidalDash.CodecKind.UNKNOWN -> when (c) {
                    TidalDash.CodecKind.FLAC -> "flac"
                    TidalDash.CodecKind.ALAC -> "alac"
                    TidalDash.CodecKind.EC3 -> "eac3"
                    TidalDash.CodecKind.AAC -> "aac"
                    else -> null
                }
                rep.mimeType.contains("flac", true) -> "flac"
                rep.mimeType.contains("ec-3", true) || rep.mimeType.contains("eac3", true) -> "eac3"
                else -> null
            }
        }
        val matching = pool.filter { kindOf(it) == codec }
        if (matching.isNotEmpty()) {
            return matching.maxByOrNull { it.mediaUrls.size + (if (it.initUrl != null) 1 else 0) }
        }
        // Single-representation manifests without codec attributes fall back to that entry.
        return if (pool.size == 1) pool.first() else null
    }

    private fun assembleFlac(rep: DashProxy.Representation, target: File, ready: File) {
        val initUrl = rep.initUrl ?: throw ServiceException("upstream_error", 502)
        val init = fetchSegment(initUrl, MAX_INIT_BYTES)
        val rawInfo = NativeAudio.streamInfoFromInit(init) ?: throw ServiceException("upstream_error", 502)
        // DASH init segments usually leave STREAMINFO's 36-bit total sample count at 0 (the
        // duration lives in the MPD). A native FLAC with totalSamples = 0 reports no duration
        // to the client's extractor: ExoPlayer never becomes seekable, the upgrade audition
        // waits on `known_duration` forever and the upgrade is dropped. Fill it from the
        // representation's manifest duration so the assembled file carries its real length.
        val rate = NativeAudio.flacSampleRate(NativeAudio.flacHeader(rawInfo))
        val durationMs = rep.durationMs
        val streamInfo = if (NativeAudio.flacTotalSamples(rawInfo) == 0L && durationMs != null && durationMs > 0 && rate != null) {
            NativeAudio.withFlacTotalSamples(rawInfo, (rate.toLong() * durationMs + 500L) / 1000L)
        } else {
            rawInfo
        }
        val header = NativeAudio.flacHeader(streamInfo)
        val urls = rep.mediaUrls
        if (urls.isEmpty()) throw ServiceException("upstream_error", 502)
        val layouts = probeAll(urls)
        FileOutputStream(target).use { out ->
            out.write(header)
            if (layouts != null) {
                writeReady(ready, header.size.toLong() + layouts.sumOf { it.outputBytes })
                for ((i, url) in urls.withIndex()) {
                    val segment = fetchSegment(url)
                    NativeAudio.writePayloads(segment, layouts[i], out)
                    out.flush()
                }
            } else {
                for (url in urls) {
                    val segment = fetchSegment(url)
                    for (range in NativeAudio.payloadRanges(segment)) {
                        out.write(segment, range.first, range.last - range.first + 1)
                    }
                    out.flush()
                }
            }
            out.flush()
        }
    }

    private fun assembleEac3(rep: DashProxy.Representation, target: File, ready: File) {
        val urls = rep.mediaUrls
        if (urls.isEmpty()) throw ServiceException("upstream_error", 502)
        val layouts = probeAll(urls)
        FileOutputStream(target).use { out ->
            if (layouts != null) {
                writeReady(ready, layouts.sumOf { it.outputBytes })
                for ((i, url) in urls.withIndex()) {
                    val segment = fetchSegment(url)
                    NativeAudio.writePayloads(segment, layouts[i], out)
                    out.flush()
                }
            } else {
                for (url in urls) {
                    val segment = fetchSegment(url)
                    for (range in NativeAudio.payloadRanges(segment)) {
                        out.write(segment, range.first, range.last - range.first + 1)
                    }
                    out.flush()
                }
            }
            out.flush()
        }
    }

    /** ALAC/AAC DASH: init + media segments concatenated into one fMP4 file. */
    private fun assembleFmp4(rep: DashProxy.Representation, target: File, ready: File) {
        val urls = rep.mediaUrls
        if (urls.isEmpty()) throw ServiceException("upstream_error", 502)
        val init = rep.initUrl?.let { fetchSegment(it, MAX_INIT_BYTES) } ?: ByteArray(0)
        val layouts = probeAll(urls)
        FileOutputStream(target).use { out ->
            out.write(init)
            if (layouts != null) {
                writeReady(ready, init.size.toLong() + layouts.sumOf { it.totalBytes })
                for ((i, url) in urls.withIndex()) {
                    val segment = fetchSegment(url)
                    if (segment.size.toLong() != layouts[i].totalBytes) {
                        throw ServiceException("upstream_error", 502)
                    }
                    out.write(segment)
                    out.flush()
                }
            } else {
                for (url in urls) {
                    out.write(fetchSegment(url))
                    out.flush()
                }
            }
            out.flush()
        }
    }

    /** Probes every media segment's size/layout in parallel (small Range GETs). Null on any failure. */
    private fun probeAll(urls: List<String>): List<NativeAudio.SegmentLayout>? {
        if (urls.isEmpty()) return null
        val pool = Executors.newFixedThreadPool(minOf(PROBE_THREADS, urls.size))
        try {
            val tasks = urls.map { url -> Callable { probeSegment(url) } }
            val futures = pool.invokeAll(tasks, PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val out = ArrayList<NativeAudio.SegmentLayout>(futures.size)
            for (future in futures) {
                val layout = try {
                    if (future.isCancelled) null else future.get()
                } catch (_: Exception) {
                    null
                }
                out += layout ?: return null
            }
            return out
        } catch (_: Exception) {
            return null
        } finally {
            pool.shutdownNow()
        }
    }

    private fun probeSegment(url: String): NativeAudio.SegmentLayout? {
        var result: com.qtide.core.net.HttpResult? = null
        for (attempt in 0 until 2) {
            result = try {
                http.get(url, mapOf("Range" to PROBE_RANGE), PROBE_MAX_BYTES)
            } catch (_: IOException) {
                null
            } catch (_: Exception) {
                null
            }
            if (result != null) break
        }
        val answer = result ?: return null
        val total = when (answer.status) {
            206 -> answer.header("content-range")?.substringAfterLast('/')?.trim()?.toLongOrNull()
            // A CDN that ignored Range still told us the whole segment size in Content-Length.
            200 -> answer.header("content-length")?.trim()?.toLongOrNull()
            else -> null
        } ?: return null
        if (total <= 0 || total > MAX_SEGMENT_BYTES) return null
        return NativeAudio.layoutFromPrefix(answer.body, total)
    }

    private fun fetchSegment(url: String, maxBytes: Long = MAX_SEGMENT_BYTES): ByteArray {
        val call = try {
            http.openStream(url, "GET", emptyMap())
        } catch (e: IOException) {
            throw ServiceException("upstream_error", 502, cause = e)
        }
        call.use {
            val status = try {
                call.status
            } catch (e: IOException) {
                throw ServiceException("upstream_error", 502, cause = e)
            }
            if (status !in 200..299) {
                throw ServiceException("upstream_error", 502)
            }
            val declared = call.header("content-length")?.toLongOrNull()
            if (declared != null && declared > maxBytes) throw ServiceException("upstream_error", 502)
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            try {
                while (true) {
                    val n = call.body.read(buffer)
                    if (n < 0) break
                    if (n == 0) continue
                    total += n
                    if (total > maxBytes) throw ServiceException("upstream_error", 502)
                    out.write(buffer, 0, n)
                }
            } catch (e: IOException) {
                throw ServiceException("upstream_error", 502, cause = e)
            }
            val bytes = out.toByteArray()
            if (bytes.isEmpty()) throw ServiceException("upstream_error", 502)
            return bytes
        }
    }

    private fun writeReady(ready: File, totalBytes: Long) {
        val json = "{\"total_bytes\":$totalBytes}"
        val tmp = File(ready.path + ".tmp")
        try {
            tmp.writeText(json, Charsets.UTF_8)
            if (!tmp.renameTo(ready)) {
                ready.writeText(json, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Exception) {
            runCatching { tmp.delete() }
        }
    }

    /**
     * Reads `/v1/tracks/{id}` (top-level object, or the legacy `data` array wrapper) and
     * turns `audioModes` + `audioQuality` into the planning set: `LOSSLESS`/`HIRES_LOSSLESS`
     * say which FLAC tiers exist, `STEREO`/`DOLBY_ATMOS` say the track is playable.
     */
    private fun trackInfo(active: TidalSession, trackId: String): TrackInfo {
        val url = "https://api.tidal.com/v1/tracks/$trackId?countryCode=${UrlCodec.percentEncode(active.country)}"
        val response = try {
            get(url, active.accessToken)
        } catch (e: ServiceException) {
            return TrackInfo(null)
        }
        if (response.status == 401) return TrackInfo(null, unauthorized = true)
        if (response.status !in 200..299) return TrackInfo(null)
        val body = parseJsonObject(response.bodyText()) ?: return TrackInfo(null)
        val song = (body.array("data")?.firstOrNull() as? JsonObject)
            ?: body.takeIf {
                it.text("id") != null || it.array("audioModes") != null ||
                    it.text("audioMode") != null || it.text("audioQuality") != null
            }
            ?: return TrackInfo(null)

        val actual = LinkedHashSet<String>()
        song.stringList("audioModes").forEach { actual += it.uppercase() }
        song.text("audioMode")?.trim()?.takeIf { it.isNotEmpty() }?.let { actual += it.uppercase() }
        val rawQuality = song.text("audioQuality")?.trim()?.takeIf { it.isNotEmpty() }
        val qualityUpper = rawQuality?.uppercase()
        if (qualityUpper == "DOLBY_ATMOS" || song.bool("atmos") == true) actual += "DOLBY_ATMOS"

        val effective: Set<String>? = if (actual.isEmpty() && qualityUpper == null) {
            null
        } else {
            LinkedHashSet<String>().also { set ->
                set += actual
                when {
                    qualityUpper == null -> {}
                    qualityUpper.contains("HI_RES") || qualityUpper.contains("HIRES") -> {
                        set += "HIRES_LOSSLESS"
                        set += "LOSSLESS"
                    }
                    qualityUpper.contains("LOSSLESS") -> set += "LOSSLESS"
                    qualityUpper == "HIGH" || qualityUpper == "LOW" || qualityUpper == "NORMAL" -> set += "STEREO"
                    else -> {}
                }
            }
        }
        return TrackInfo(effective)
    }

    private fun one(active: TidalSession, trackId: String, step: String): Attempt {
        val url = "https://api.tidal.com/v1/tracks/$trackId/playbackinfopostpaywall" +
            "?audioquality=$step&playbackmode=STREAM&assetpresentation=FULL" +
            "&countryCode=${UrlCodec.percentEncode(active.country)}"
        val response = get(url, active.tokenFor(step))
        if (response.status !in 200..299) {
            return Attempt(null, response.status, "HTTP ${response.status}")
        }
        val body = parseJsonObject(response.bodyText())
            ?: return Attempt(null, response.status, "bad json")
        val encoded = body.text("manifest")?.takeIf { it.isNotBlank() }
            ?: return Attempt(null, response.status, "missing manifest")
        val manifest = try {
            String(TidalAuth.decodeBase64(encoded), Charsets.UTF_8)
        } catch (e: IllegalArgumentException) {
            return Attempt(null, response.status, "bad manifest")
        }
        val mime = body.text("manifestMimeType").orEmpty()
        if (mime.contains("dash", ignoreCase = true) || manifest.trimStart().startsWith("<")) {
            val found = parseDashFound(manifest, url, body.text("audioQuality")) ?: return Attempt(
                null,
                response.status,
                lastRefusal.ifBlank { "unsupported dash manifest" },
            )
            return Attempt(found, response.status)
        }
        val parsed = parseJsonObject(manifest)
            ?: return Attempt(null, response.status, "bad manifest")
        val first = parsed.array("urls")?.firstOrNull()
        val streamUrl = when (first) {
            is JsonObject -> first.text("u")
            is kotlinx.serialization.json.JsonPrimitive -> first.content
            else -> null
        }?.trim()?.takeIf { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
            ?: return Attempt(null, response.status, "missing url")
        val codecs = parsed.text("codecs").orEmpty()
        val granted = body.text("audioQuality")
        val found = if (codecs.contains("flac", ignoreCase = true)) {
            TidalFound(
                url = streamUrl,
                xml = null,
                format = "flac",
                codec = "flac",
                container = "flac",
                manifest = "none",
                label = "CD · FLAC",
                sampleRate = 44100,
                bitDepth = 16,
                bitrate = null,
                contentType = "audio/flac",
                audioMode = "STEREO",
                audioModes = listOf("STEREO"),
                atmos = false,
                audioQuality = granted ?: "LOSSLESS",
            )
        } else {
            when (granted) {
                "HIGH" -> TidalFound(streamUrl, null, "aac", "aac", "mp4", "none", "AAC 320", 44100, null, 320000, "audio/mp4", audioMode = "STEREO", audioModes = listOf("STEREO"), atmos = false, audioQuality = granted)
                "LOW" -> TidalFound(streamUrl, null, "aac", "aac", "mp4", "none", "AAC 96", 44100, null, 96000, "audio/mp4", audioMode = "STEREO", audioModes = listOf("STEREO"), atmos = false, audioQuality = granted)
                else -> TidalFound(streamUrl, null, "aac", "aac", "mp4", "none", "AAC", 44100, null, null, "audio/mp4", audioMode = "STEREO", audioModes = listOf("STEREO"), atmos = false, audioQuality = granted)
            }
        }
        return Attempt(found, response.status)
    }

    /** Codec-aware DASH answer for the standard playback endpoint. */
    private fun parseDashFound(manifest: String, baseUrl: String?, granted: String?): TidalFound? {
        val analysis = TidalDash.analyze(manifest)
        if (analysis == null) {
            lastRefusal = "bad manifest"
            return null
        }
        if (analysis.protected) {
            lastRefusal = "DRM-protected manifest"
            return null
        }
        val rep = TidalDash.best(analysis)
        if (rep == null) {
            lastRefusal = "no audio representation"
            return null
        }
        val xml = TidalDash.prepare(manifest, baseUrl).toByteArray(Charsets.UTF_8)
        // Older Hi-Res manifests omit `codecs`/`mimeType` on the representation: a lossless
        // grant or a rate above 48 kHz is FLAC, an AAC-tier grant is AAC.
        val kind = if (rep.codecKind != TidalDash.CodecKind.UNKNOWN) {
            rep.codecKind
        } else {
            val upper = granted?.uppercase()
            if (upper == "HIGH" || upper == "LOW") TidalDash.CodecKind.AAC
            else if (upper == null || upper.contains("LOSSLESS") || upper.contains("HI_RES") ||
                (rep.sampleRate ?: 0) > 48000
            ) TidalDash.CodecKind.FLAC
            else TidalDash.CodecKind.AAC
        }
        return when (kind) {
            TidalDash.CodecKind.FLAC -> {
                val rate = rep.sampleRate ?: TidalDash.sampleRate(manifest) ?: TidalDash.DEFAULT_RATE
                val depth = rep.bitDepth ?: TidalDash.bitDepth(manifest, rate) ?: if (rate > 48000) 24 else 16
                TidalFound(
                    url = null,
                    xml = xml,
                    format = "dash",
                    codec = "flac",
                    container = "dash",
                    manifest = "dash",
                    label = "${rate / 1000} kHz · FLAC",
                    sampleRate = rate,
                    bitDepth = depth,
                    bitrate = rep.bandwidth?.toInt(),
                    contentType = "application/dash+xml",
                    baseUrl = baseUrl,
                    audioMode = "STEREO",
                    audioModes = listOf("STEREO"),
                    atmos = false,
                    audioQuality = granted?.takeIf { it.contains("LOSSLESS", true) }
                        ?: if (rate > 48000) "HI_RES_LOSSLESS" else "LOSSLESS",
                )
            }
            TidalDash.CodecKind.EC3 -> TidalFound(
                url = null,
                xml = xml,
                format = "dash",
                codec = "eac3-joc",
                container = "mp4",
                manifest = "dash",
                label = "Dolby Atmos · E-AC-3 JOC",
                sampleRate = rep.sampleRate ?: 48000,
                bitDepth = rep.bitDepth,
                bitrate = rep.bandwidth?.toInt(),
                contentType = "application/dash+xml",
                baseUrl = baseUrl,
                audioMode = "DOLBY_ATMOS",
                audioModes = listOf("DOLBY_ATMOS"),
                atmos = true,
                audioQuality = "DOLBY_ATMOS",
            )
            TidalDash.CodecKind.ALAC -> TidalFound(
                url = null,
                xml = xml,
                format = "dash",
                codec = "alac",
                container = "mp4",
                manifest = "dash",
                label = "ALAC",
                sampleRate = rep.sampleRate,
                bitDepth = rep.bitDepth,
                bitrate = rep.bandwidth?.toInt(),
                contentType = "application/dash+xml",
                baseUrl = baseUrl,
                audioMode = "STEREO",
                audioModes = listOf("STEREO"),
                atmos = false,
                audioQuality = granted,
            )
            TidalDash.CodecKind.AAC -> TidalFound(
                url = null,
                xml = xml,
                format = "dash",
                codec = "aac",
                container = "mp4",
                manifest = "dash",
                label = "AAC",
                sampleRate = rep.sampleRate ?: 44100,
                bitDepth = null,
                bitrate = rep.bandwidth?.toInt(),
                contentType = "application/dash+xml",
                baseUrl = baseUrl,
                audioMode = "STEREO",
                audioModes = listOf("STEREO"),
                atmos = false,
                audioQuality = granted,
            )
            else -> {
                lastRefusal = "unsupported codec"
                null
            }
        }
    }

    // ---- Tidal OpenAPI trackManifests (Atmos + Hi-Res fallback) ---------------

    private fun openApiManifest(active: TidalSession, trackId: String, formats: List<String>): OpenApiOutcome {
        val formatAttempts = if (formats.size > 1) listOf(formats, listOf(formats.last())) else listOf(formats)
        var last = OpenApiOutcome(reason = "unavailable")
        for (usage in listOf("DOWNLOAD", "PLAYBACK")) {
            for (attemptFormats in formatAttempts) {
                val result = openApiManifestOnce(active, trackId, attemptFormats, usage)
                if (result.attrs != null) {
                    if (result.attrs.preview) {
                        // A preview-only answer is never reported as the track; try the other usage.
                        last = OpenApiOutcome(status = result.status, reason = "preview", retryable = true)
                        break
                    }
                    return result
                }
                last = result
                if (result.unauthorized || result.permanent || result.rateLimited) return result
                if (!result.retryable) return result
            }
        }
        return last
    }

    private fun openApiManifestOnce(
        active: TidalSession,
        trackId: String,
        formats: List<String>,
        usage: String,
    ): OpenApiOutcome {
        val query = buildString {
            append("manifestType=MPEG_DASH&uriScheme=DATA&usage=").append(usage).append("&adaptive=false")
            for (format in formats) append("&formats=").append(UrlCodec.percentEncode(format))
        }
        val url = "https://openapi.tidal.com/v2/trackManifests/${UrlCodec.percentEncode(trackId)}?$query"
        val headers = mapOf(
            "Authorization" to "Bearer ${active.hiresToken}",
            "Accept" to "application/vnd.api+json",
        )
        var attempt = 0
        while (attempt < ASSET_NOT_READY_ATTEMPTS) {
            val response = try {
                http.get(url, headers)
            } catch (e: IOException) {
                return OpenApiOutcome(reason = "network error")
            }
            if (response.status == 401 && isAssetNotReady(response)) {
                attempt += 1
                if (attempt < ASSET_NOT_READY_ATTEMPTS) continue
                return OpenApiOutcome(status = 401, reason = "asset not ready")
            }
            if (response.status == 401) return OpenApiOutcome(status = 401, unauthorized = true, reason = "HTTP 401")
            if (response.status == 429) return OpenApiOutcome(status = 429, rateLimited = true, reason = "rate limited")
            if (response.status !in 200..299) {
                val codes = errorCodes(response.bodyText())
                val permanent = "CLIENT_NOT_ENTITLED" in codes || "4022" in codes
                val retryable = !permanent && (
                    "PREREQUISITE_MISSING" in codes ||
                        response.status == 403 || response.status == 404 || response.status == 405
                    )
                return OpenApiOutcome(
                    status = response.status,
                    reason = "HTTP ${response.status}",
                    permanent = permanent,
                    retryable = retryable,
                )
            }
            val body = parseJsonObject(response.bodyText())
                ?: return OpenApiOutcome(status = response.status, reason = "bad json")
            val attrs = body.obj("data")?.obj("attributes")
                ?: return OpenApiOutcome(status = response.status, reason = "missing attributes")
            val listed = attrs.stringList("formats").map { it.uppercase() }
            val preview = attrs.text("trackPresentation").equals("PREVIEW", ignoreCase = true)
            return OpenApiOutcome(
                attrs = OpenApiAttrs(listed, attrs.text("uri"), preview),
                status = response.status,
            )
        }
        return OpenApiOutcome(reason = "asset not ready")
    }

    private fun isAssetNotReady(response: HttpResult): Boolean {
        val body = parseJsonObject(response.bodyText()) ?: return false
        val sub = body.text("subStatus") ?: body.text("sub_status")
        if (sub == "4005") return true
        val message = body.text("userMessage").orEmpty().lowercase()
        return message.contains("not ready for playback") || message.contains("asset is not ready")
    }

    private fun errorCodes(text: String): Set<String> {
        val body = parseJsonObject(text) ?: return emptySet()
        val codes = LinkedHashSet<String>()
        body.array("errors")?.forEach { element ->
            (element as? JsonObject).text("code")?.takeIf { it.isNotBlank() }?.let { codes += it }
        }
        body.text("code")?.takeIf { it.isNotBlank() }?.let { codes += it }
        body.text("subStatus")?.takeIf { it.isNotBlank() }?.let { codes += it }
        body.text("sub_status")?.takeIf { it.isNotBlank() }?.let { codes += it }
        return codes
    }

    /** Decodes an OpenAPI `data:application/dash+xml;base64,<payload>` manifest safely. */
    private fun decodeDashManifest(uri: String?): String? {
        val raw = uri?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val comma = raw.indexOf(',')
        if (comma <= 0) return null
        val header = raw.substring(0, comma).lowercase()
        if (!header.startsWith("data:") || !header.contains(";base64")) return null
        val payload = raw.substring(comma + 1)
        if (payload.isEmpty() || payload.length > 4 * ((TidalDash.MAX_MANIFEST_BYTES + 2) / 3)) return null
        val bytes = try {
            Base64.getDecoder().decode(payload)
        } catch (e: IllegalArgumentException) {
            return null
        }
        if (bytes.isEmpty() || bytes.size > TidalDash.MAX_MANIFEST_BYTES) return null
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (e: Exception) {
            null
        }
    }

    private fun buildAtmosFound(attrs: OpenApiAttrs): TidalFound? {
        if (attrs.formats.none { it.equals("EAC3_JOC", ignoreCase = true) }) {
            lastRefusal = "Atmos format not offered"
            return null
        }
        val xml = decodeDashManifest(attrs.uri) ?: run {
            lastRefusal = "Tydal manifest unreadable"
            return null
        }
        val analysis = TidalDash.analyze(xml) ?: run {
            lastRefusal = "Tydal manifest invalid"
            return null
        }
        if (analysis.protected) {
            lastRefusal = "DRM-protected manifest"
            return null
        }
        val rep = TidalDash.best(analysis, TidalDash.CodecKind.EC3) ?: run {
            lastRefusal = "Atmos audio representation missing"
            return null
        }
        val prepared = TidalDash.prepare(xml, null).toByteArray(Charsets.UTF_8)
        return TidalFound(
            url = null,
            xml = prepared,
            format = "dash",
            codec = "eac3-joc",
            container = "mp4",
            manifest = "dash",
            label = "Dolby Atmos · E-AC-3 JOC",
            sampleRate = rep.sampleRate ?: 48000,
            bitDepth = rep.bitDepth,
            bitrate = rep.bandwidth?.toInt(),
            contentType = "application/dash+xml",
            baseUrl = null,
            audioMode = "DOLBY_ATMOS",
            audioModes = listOf("DOLBY_ATMOS"),
            atmos = true,
            audioQuality = "DOLBY_ATMOS",
        )
    }

    private fun buildOpenApiFlacFound(attrs: OpenApiAttrs): TidalFound? {
        val formats = attrs.formats.map { it.uppercase() }
        val hires = "FLAC_HIRES" in formats
        if (!hires && "FLAC" !in formats) {
            lastRefusal = "FLAC format not offered"
            return null
        }
        val xml = decodeDashManifest(attrs.uri) ?: run {
            lastRefusal = "Tydal manifest unreadable"
            return null
        }
        val analysis = TidalDash.analyze(xml) ?: run {
            lastRefusal = "Tydal manifest invalid"
            return null
        }
        if (analysis.protected) {
            lastRefusal = "DRM-protected manifest"
            return null
        }
        val rep = TidalDash.best(analysis, TidalDash.CodecKind.FLAC) ?: run {
            lastRefusal = "FLAC audio representation missing"
            return null
        }
        val rate = rep.sampleRate ?: TidalDash.sampleRate(xml) ?: TidalDash.DEFAULT_RATE
        val depth = rep.bitDepth ?: TidalDash.bitDepth(xml, rate) ?: if (rate > 48000) 24 else 16
        val prepared = TidalDash.prepare(xml, null).toByteArray(Charsets.UTF_8)
        return TidalFound(
            url = null,
            xml = prepared,
            format = "dash",
            codec = "flac",
            container = "dash",
            manifest = "dash",
            label = "${rate / 1000} kHz · FLAC",
            sampleRate = rate,
            bitDepth = depth,
            bitrate = rep.bandwidth?.toInt(),
            contentType = "application/dash+xml",
            baseUrl = null,
            audioMode = "STEREO",
            audioModes = listOf("STEREO"),
            atmos = false,
            audioQuality = if (hires) "HI_RES_LOSSLESS" else "LOSSLESS",
        )
    }

    companion object {
        const val SEARCH_LIMIT: Int = 20
        private const val PROBE_RANGE = "bytes=0-65535"
        private const val PROBE_MAX_BYTES = 96L * 1024
        private const val PROBE_THREADS = 6
        private const val PROBE_TIMEOUT_SECONDS = 10L
        private const val MAX_INIT_BYTES = 16L * 1024 * 1024
        private const val MAX_SEGMENT_BYTES = 96L * 1024 * 1024
        private const val ASSET_NOT_READY_ATTEMPTS: Int = 2
        private const val NO_ATMOS_CACHE_LIMIT: Int = 512
        private const val TIDAL_IMAGE_BASE = "https://resources.tidal.com/images/"
        private const val ARTWORK_SIZE = "640x640"
        private val TIDAL_COVER_ID = Regex(
            "^[0-9a-fA-F]{8}[-_][0-9a-fA-F]{4}[-_][0-9a-fA-F]{4}[-_][0-9a-fA-F]{4}[-_][0-9a-fA-F]{12}$",
        )

        // Lossless is a floor, not a ceiling: "lossless" chips also start at hi-res so the
        // best stream Tidal has is the one played. Only the lossy chips (HIGH/LOW) stay lossy.
        private val RUNGS: Map<Quality, List<String>> = mapOf(
            Quality.HIRES to listOf("HI_RES_LOSSLESS", "LOSSLESS"),
            Quality.LOSSLESS to listOf("HI_RES_LOSSLESS", "LOSSLESS"),
            Quality.HIGH to listOf("HIGH", "LOW"),
            Quality.LOW to listOf("LOW"),
        )

        internal fun baseSteps(quality: Quality): List<String> =
            RUNGS[quality] ?: RUNGS.getValue(Quality.HIRES)

        /**
         * Filters the chip's ladder by the track's own `audioModes`/`audioQuality`:
         * `STEREO`/`DOLBY_ATMOS` can serve lossy, `LOSSLESS`/`HIRES_LOSSLESS` mean FLAC
         * exists. An empty or unknown set keeps the plain ladder so Tidal itself gets to answer.
         */
        internal fun planFor(quality: Quality, modes: Set<String>?): List<String> {
            val base = baseSteps(quality)
            if (modes.isNullOrEmpty()) return base
            val lossless = "LOSSLESS" in modes || "HIRES_LOSSLESS" in modes
            val hires = "HIRES_LOSSLESS" in modes
            val stereo = "STEREO" in modes || "DOLBY_ATMOS" in modes || lossless ||
                "HIGH" in modes || "LOW" in modes
            val steps = if (quality == Quality.HIRES || quality == Quality.LOSSLESS) {
                when {
                    hires -> listOf("HI_RES_LOSSLESS", "LOSSLESS")
                    lossless -> listOf("LOSSLESS")
                    else -> listOf("HIGH", "LOW")
                }
            } else {
                base
            }
            return steps.filter { step ->
                when (step) {
                    "HI_RES_LOSSLESS" -> hires
                    "LOSSLESS" -> lossless
                    "HIGH", "LOW" -> stereo
                    else -> true
                }
            }
        }
    }
}
