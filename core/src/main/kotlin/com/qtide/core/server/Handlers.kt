package com.qtide.core.server

import com.qtide.core.model.AudioFormat
import com.qtide.core.model.MediaKind
import com.qtide.core.model.Quality
import com.qtide.core.model.ResolvedStream
import com.qtide.core.model.Service
import com.qtide.core.model.ServiceBackend
import com.qtide.core.model.ServiceException
import com.qtide.core.model.StreamMeta
import com.qtide.core.model.TrackCandidate
import com.qtide.core.net.HttpClient
import com.qtide.core.net.OkHttpHttpClient
import com.qtide.core.protocol.CombinedJson
import com.qtide.core.protocol.ManifestBuilder
import com.qtide.core.search.ExplicitEditions
import com.qtide.core.search.ExplicitPolicy
import com.qtide.core.search.TrackMatcher
import com.qtide.core.util.QtideVersion
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Route handlers behind [Router]: health, manifest, search, stream, and the media routes
 * (`/audio/<token>`, `/audio/<token>.mpd`, `/audio/<token>/d/<index>`). Every error maps to the JSON codes in plan
 * 04 §12; no handler leaks tokens, upstream URLs or stack traces into a response.
 */
class Handlers(
    private val pathKey: String,
    /** Port advertised in absolute media URLs (8765 in production, bound port in tests). */
    port: Int,
    private val backends: (Service) -> ServiceBackend?,
    private val tokens: TokenManager,
    private val cache: AudioCache,
    private val jobs: DownloadJobs,
    httpClient: HttpClient = OkHttpHttpClient(),
    private val jobAwaitMs: Long = DEFAULT_JOB_AWAIT_MS,
    private val version: String = QtideVersion.MANIFEST,
    private val proxy: UpstreamProxy = UpstreamProxy(httpClient),
    /** Live explicit/clean ordering policy from the app (Settings → General). */
    private val explicitPolicy: () -> ExplicitPolicy = { ExplicitPolicy.DEFAULT },
    /** Receives one diagnostic line per cache fill (served format/codec/bytes, failures). */
    private val fillLogger: ((String) -> Unit)? = null,
    /** Session stats: the real delivered stream of every `/stream` is recorded here. */
    private val stats: ServerStats? = null,
) {
    /**
     * Port advertised in absolute media URLs. Starts at the configured port and is updated by
     * [updatePort] when the server fell back to the next free port after a `BindException`.
     */
    @Volatile
    var port: Int = port
        private set

    /** Updates the advertised port after a fallback bind (see [LoopbackHttpServer.actualPort]). */
    fun updatePort(port: Int) {
        this.port = port
    }

    private val prefix = "/$pathKey/"

    /**
     * Authority used for absolute media URLs: the request's validated `Host` header (loopback
     * when LAN sharing is off, the LAN IP:port the client used when it is on), falling back to
     * loopback for direct handler calls in tests. Never trusts a malformed Host value.
     */
    private fun requestBase(req: HttpRequest): String {
        val raw = req.header("Host")?.trim()?.lowercase().orEmpty()
        val safe = raw.isNotEmpty() && raw.length <= 80 &&
            raw.none { it.isWhitespace() || it == '/' || it == '\\' || it == '@' || it == '?' || it == '#' }
        val authority = if (safe) raw else "127.0.0.1:$port"
        return "http://$authority"
    }

    fun health(): HttpResponse = json(200, CombinedJson.healthResponse(version))

    /** Root web page (`/`): add-on links for every service, built from the validated Host. */
    fun linksPage(req: HttpRequest, language: String = "en"): HttpResponse =
        LinksPage.response(requestBase(req), pathKey, language, version)

    fun manifest(
        service: Service,
        bitChord: Boolean,
        bitchordAuth: Boolean,
        lastWave: Boolean = false,
    ): HttpResponse =
        json(
            200,
            if (lastWave) {
                ManifestBuilder.lastWaveManifest(service)
            } else {
                ManifestBuilder.manifest(service, bitChordPath = bitChord, bitchordAuth = bitchordAuth)
            },
            NO_STORE,
        )

    // ---- search -------------------------------------------------------------

    fun search(req: HttpRequest, service: Service, lastWave: Boolean = false): HttpResponse {
        val q = req.queryParam("q")?.trim().orEmpty()
        if (q.isEmpty()) return json(200, CombinedJson.searchResponse(emptyList()), NO_STORE)
        if (q.length > MAX_QUERY_LENGTH) return HttpResponse.error(400, "bad_request")
        // LastWave search sends `quality` (atmos|hi_res|lossless|high|low) and `atmos=auto|none`;
        // search results do not depend on the tier, so the shared parser covers both clients.
        val quality = Quality.parse(service, req.queryParam("quality"))
        val backend = backends(service) ?: return json(200, CombinedJson.searchResponse(emptyList()), NO_STORE)
        // Query expansion (raw/cleaned + title/artist/base variants) runs as at most 3
        // parallel upstream calls inside one 10 s budget; rows are merged by id/ISRC.
        val variants = TrackMatcher.expandQueries(q)
            .map { ExplicitEditions.cleanQuery(it).trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
            .take(TrackMatcher.MAX_EXPANDED_QUERIES)
        val tracks = try {
            searchVariants(backend, q, variants, quality)
        } catch (e: ServiceException) {
            if (e.code == "signed_out") return json(200, CombinedJson.searchResponse(emptyList()), NO_STORE)
            return serviceError(e)
        } catch (e: IOException) {
            return HttpResponse.error(502, "upstream_error")
        } catch (e: Exception) {
            return HttpResponse.error(502, "upstream_error")
        }
        // Shared ranking: normalized title/artist similarity, album, duration hint, ISRC bonus;
        // explicit/clean twins follow the query hint or the user's explicit policy (default
        // explicit-first); clean rows are kept and only moved behind their twin.
        val ranked = TrackMatcher.rank(tracks, q, explicitPolicy())
        return json(200, CombinedJson.searchResponse(ranked), NO_STORE)
    }

    private fun searchVariants(
        backend: ServiceBackend,
        original: String,
        variants: List<String>,
        quality: Quality,
    ): List<TrackCandidate> {
        val first = variants.firstOrNull() ?: original
        if (variants.size <= 1) return backend.search(first, quality)
        val pending = variants.map { variant ->
            SEARCH_POOL.submit(Callable { backend.search(variant, quality) })
        }
        val deadline = System.nanoTime() + SEARCH_TIMEOUT_MS * 1_000_000L
        val merged = ArrayList<TrackCandidate>()
        var failure: Throwable? = null
        var succeeded = 0
        for (future in pending) {
            val remaining = deadline - System.nanoTime()
            try {
                merged += future.get(remaining.coerceAtLeast(0L), TimeUnit.NANOSECONDS)
                succeeded++
            } catch (e: TimeoutException) {
                future.cancel(true)
            } catch (e: ExecutionException) {
                if (failure == null) failure = e.cause ?: e
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                pending.forEach { it.cancel(true) }
                throw IOException("search interrupted", e)
            }
        }
        if (succeeded == 0 && failure != null) throw failure
        return TrackMatcher.merge(merged)
    }

    // ---- stream -------------------------------------------------------------

    fun stream(req: HttpRequest, service: Service, trackId: String, lastWave: Boolean = false): HttpResponse {
        if (trackId.isEmpty() || trackId.length > MAX_TRACK_ID || trackId.contains('/')) {
            return HttpResponse.error(400, "bad_request")
        }
        val base = requestBase(req)
        val qualityRaw = req.queryParam("quality")
        val quality = Quality.parse(service, qualityRaw)
        val atmosWanted = if (lastWave) {
            lastWaveWantsAtmos(qualityRaw, req.queryParam("atmos"))
        } else {
            wantsAtmos(req.queryParam("atmos"))
        }
        val nativeFile = requestsNativeFile(req)
        val backend = backends(service) ?: return HttpResponse.error(404, "not_found")
        val resolved = try {
            backend.resolveStream(trackId, quality, atmosWanted, nativeFile)
        } catch (e: ServiceException) {
            return serviceError(e)
        } catch (e: IOException) {
            return HttpResponse.error(502, "upstream_error")
        } catch (e: Exception) {
            return HttpResponse.error(502, "upstream_error")
        } ?: return HttpResponse.error(404, "not_found")

        val grant: MediaGrant
        val meta: StreamMeta
        val url: String
        when (resolved) {
            is ResolvedStream.Cached -> {
                meta = resolved.meta
                grant = tokens.issue(
                    service = service,
                    trackId = trackId,
                    quality = quality,
                    kind = MediaKind.CACHE_FILE,
                    cacheKey = resolved.cacheKey,
                    contentType = resolved.meta.contentType,
                    meta = resolved.meta,
                    nativeFile = nativeFile,
                )
                url = "$base${prefix}audio/${grant.token}." +
                    mediaExtension(resolved.meta)
            }
            is ResolvedStream.Proxy -> {
                meta = resolved.meta
                grant = tokens.issue(
                    service = service,
                    trackId = trackId,
                    quality = quality,
                    kind = MediaKind.PROXY,
                    upstreamUrl = resolved.upstreamUrl,
                    upstreamHeaders = resolved.headers,
                    contentType = resolved.meta.contentType,
                    sizeBytes = resolved.sizeBytes,
                    meta = resolved.meta,
                    nativeFile = nativeFile,
                )
                url = "$base${prefix}audio/${grant.token}." +
                    mediaExtension(resolved.meta)
            }
            is ResolvedStream.Dash -> {
                meta = resolved.meta
                val issued = tokens.issue(
                    service = service,
                    trackId = trackId,
                    quality = quality,
                    kind = MediaKind.DASH_MANIFEST,
                    dashXml = resolved.xml,
                    contentType = "application/dash+xml",
                    meta = resolved.meta,
                )
                // Rewrite the manifest so segments are fetched through the loopback server
                // (`/audio/<token>/d/<index>`) instead of the upstream CDN; client add-ons
                // block unknown/signed CDN hosts on adaptive streams. If a manifest cannot be
                // rewritten, keep serving it unchanged (previous behaviour).
                val localBase = "$base${prefix}audio/${issued.token}"
                val rewritten = try {
                    DashProxy.rewrite(resolved.xml, localBase)
                } catch (_: Exception) {
                    null
                }
                grant = if (rewritten != null) {
                    tokens.attachDash(issued.token, rewritten.xml, rewritten.segments) ?: issued
                } else {
                    issued
                }
                url = "$base${prefix}audio/${issued.token}.mpd"
            }
        }
        stats?.recordDelivered(service, meta)
        logStream(service, quality, meta)
        return json(200, CombinedJson.streamResponse(url, meta), NO_STORE)
    }

    // ---- audio --------------------------------------------------------------

    fun audio(req: HttpRequest, tokenPart: String): HttpResponse {
        // DASH segments are addressed as `/audio/<token>/d/<index>` (no `.mpd` suffix).
        val slash = tokenPart.indexOf('/')
        if (slash >= 0) {
            val token = tokenPart.substring(0, slash)
            val tail = tokenPart.substring(slash + 1)
            if (!TokenManager.isValidTokenFormat(token)) return HttpResponse.error(404, "unknown_token")
            val grant = when (val looked = tokens.lookup(token)) {
                is TokenLookup.Found -> looked.grant
                TokenLookup.Expired -> return HttpResponse.error(410, "token_expired")
                TokenLookup.NotFound -> return HttpResponse.error(404, "unknown_token")
            }
            return handleDashSegment(req, grant, tail)
        }
        // `<token>.<ext>` where the suffix names the real container (`.flac`, `.alac`, `.eac3`,
        // `.m4a`, `.mp3`, …) or is `.mpd` for a DASH manifest. Base64url tokens never contain a dot.
        val dot = tokenPart.indexOf('.')
        val token = if (dot >= 0) tokenPart.substring(0, dot) else tokenPart
        val ext = if (dot >= 0) tokenPart.substring(dot + 1).lowercase() else ""
        if (dot >= 0 && ext.isEmpty()) return HttpResponse.error(404, "unknown_token")
        if (!TokenManager.isValidTokenFormat(token)) return HttpResponse.error(404, "unknown_token")
        val grant = when (val looked = tokens.lookup(token)) {
            is TokenLookup.Found -> looked.grant
            TokenLookup.Expired -> return HttpResponse.error(410, "token_expired")
            TokenLookup.NotFound -> return HttpResponse.error(404, "unknown_token")
        }
        if (ext == "mpd") return handleDash(grant)
        return when (grant.kind) {
            MediaKind.CACHE_FILE -> handleCachedAudio(req, grant)
            MediaKind.PROXY -> handleProxyAudio(req, grant)
            MediaKind.DASH_MANIFEST -> HttpResponse.error(404, "not_found")
        }
    }

    private fun handleDash(grant: MediaGrant): HttpResponse {
        if (grant.kind != MediaKind.DASH_MANIFEST) return HttpResponse.error(404, "not_found")
        val xml = grant.dashXml ?: return HttpResponse.error(404, "not_found")
        val headers = LinkedHashMap<String, String>()
        headers["Content-Type"] = "application/dash+xml"
        headers["Cache-Control"] = "no-store"
        headers["Content-Length"] = xml.size.toString()
        return HttpResponse(200, headers, HttpResponse.Body.Bytes(xml))
    }

    private fun handleDashSegment(req: HttpRequest, grant: MediaGrant, tail: String): HttpResponse {
        if (grant.kind != MediaKind.DASH_MANIFEST) return HttpResponse.error(404, "not_found")
        val match = DASH_SEGMENT_PATH.matchEntire(tail) ?: return HttpResponse.error(404, "not_found")
        val index = match.groupValues[1].toIntOrNull() ?: return HttpResponse.error(404, "not_found")
        val segments = grant.dashSegments
        if (index !in segments.indices) return HttpResponse.error(404, "not_found")
        val target = ProxyTarget(segments[index])
        val reResolve: () -> ProxyTarget? = {
            val fresh = try {
                backends(grant.service)?.resolveStream(grant.trackId, grant.quality, grant.meta?.atmos == true)
            } catch (_: Exception) {
                null
            }
            val dash = fresh as? ResolvedStream.Dash
            val localBase = "${requestBase(req)}${prefix}audio/${grant.token}"
            val rewritten = if (dash == null) null else try {
                DashProxy.rewrite(dash.xml, localBase)
            } catch (_: Exception) {
                null
            }
            // Only accept a refresh with the same segment layout so `index` still maps to the
            // same segment; store it on the grant so later requests skip the dead URLs.
            if (rewritten == null || rewritten.segments.size != segments.size) {
                null
            } else {
                tokens.attachDash(grant.token, rewritten.xml, rewritten.segments)
                ProxyTarget(rewritten.segments[index])
            }
        }
        return proxy.respond(req, target, reResolve)
    }

    private fun handleCachedAudio(req: HttpRequest, grant: MediaGrant): HttpResponse {
        val key = grant.cacheKey ?: return HttpResponse.error(404, "not_found")
        var meta = cache.get(key)
        if (meta == null) {
            val backend = backends(grant.service) ?: return HttpResponse.error(404, "signed_out")
            val metaSpec = grant.meta
            val readyFile = cache.readyFile(key)
            val outcome = jobs.ensure(key) {
                val fillStartedAt = System.currentTimeMillis()
                try {
                    // Prefer the streaming fill (Deezer/Apple): the file is written + decrypted
                    // straight into the cache `.part` file, so big files never sit in the heap.
                    val streamed = backend.cachedAudioFile(
                        grant.trackId,
                        grant.quality,
                        cache.partFile(key),
                        atmosWanted = grant.meta?.atmos == true,
                        nativeFile = grant.nativeFile,
                    )
                    if (streamed != null) {
                        val partBytes = runCatching { cache.partFile(key).length() }.getOrDefault(0L)
                        cache.storeFromPart(
                            key = key,
                            service = grant.service,
                            trackId = grant.trackId,
                            quality = grant.quality,
                            mime = streamed.mime,
                            codec = streamed.codec ?: metaSpec?.codec ?: metaSpec?.format,
                            sampleRate = streamed.sampleRate ?: metaSpec?.sampleRate,
                            bitDepth = streamed.bitDepth ?: metaSpec?.bitDepth,
                            bitrate = streamed.bitrate ?: metaSpec?.bitrate,
                            label = streamed.label ?: metaSpec?.quality,
                        )
                        logFill(
                            backend, grant, fillStartedAt,
                            "file codec=${streamed.codec ?: "?"} mime=${streamed.mime} " +
                                "label=${streamed.label ?: metaSpec?.quality ?: "?"} bytes=$partBytes",
                        )
                        return@ensure
                    }
                    val detailed = backend.cachedAudio(grant.trackId, grant.quality)
                    if (detailed != null) {
                        cache.store(
                            key = key,
                            service = grant.service,
                            trackId = grant.trackId,
                            quality = grant.quality,
                            bytes = detailed.bytes,
                            mime = detailed.mime,
                            codec = detailed.codec ?: metaSpec?.codec ?: metaSpec?.format,
                            sampleRate = detailed.sampleRate ?: metaSpec?.sampleRate,
                            bitDepth = detailed.bitDepth ?: metaSpec?.bitDepth,
                            bitrate = detailed.bitrate ?: metaSpec?.bitrate,
                            label = detailed.label ?: metaSpec?.quality,
                        )
                        logFill(
                            backend, grant, fillStartedAt,
                            "blob codec=${detailed.codec ?: "?"} mime=${detailed.mime} " +
                                "label=${detailed.label ?: "?"} bytes=${detailed.bytes.size}",
                        )
                    } else {
                        val bytes = backend.cachedBytes(grant.trackId, grant.quality)
                            ?: throw IOException("no cached bytes for ${grant.service.slug}")
                        cache.store(
                            key = key,
                            service = grant.service,
                            trackId = grant.trackId,
                            quality = grant.quality,
                            bytes = bytes,
                            mime = metaSpec?.contentType ?: AudioCache.mimeFor(metaSpec?.format ?: metaSpec?.codec),
                            codec = metaSpec?.codec ?: metaSpec?.format,
                            sampleRate = metaSpec?.sampleRate,
                            bitDepth = metaSpec?.bitDepth,
                            bitrate = metaSpec?.bitrate,
                            label = metaSpec?.quality,
                        )
                        logFill(
                            backend, grant, fillStartedAt,
                            "bytes label=${metaSpec?.quality ?: "?"} bytes=${bytes.size}",
                        )
                    }
                } catch (e: Exception) {
                    logFill(
                        backend, grant, fillStartedAt,
                        "failed ${e.javaClass.simpleName}: ${e.message ?: ""}".trim(),
                    )
                    throw e
                } finally {
                    runCatching { readyFile.delete() }
                    runCatching { File(readyFile.path + ".tmp").delete() }
                }
            }
            when (outcome) {
                is DownloadJobs.EnsureOutcome.Started, is DownloadJobs.EnsureOutcome.Joined -> {
                    val job = outcome.job!!
                    // Apple's streaming fill writes a `.ready` marker (expected total bytes)
                    // after the init segment lands; serve the growing `.part` from that point on.
                    val readyTotal = awaitReadyTotal(readyFile, job, jobAwaitMs)
                    if (readyTotal != null && readyTotal > 0 && !job.isDone) {
                        val part = cache.partFile(key)
                        val reader = try {
                            RandomAccessFile(part, "r")
                        } catch (e: IOException) {
                            null
                        }
                        if (reader != null) {
                            val contentType = metaSpec?.contentType?.takeIf { it.isNotBlank() }
                                ?: AudioCache.mimeFor(metaSpec?.format ?: metaSpec?.codec)
                            return GrowingFileResponder.respond(
                                request = req,
                                reader = reader,
                                job = job,
                                totalBytes = readyTotal,
                                contentType = contentType,
                                extraHeaders = audioHeaders(grant, metaSpec?.codec ?: metaSpec?.format, contentType),
                            )
                        }
                    }
                    val finished = job.await(jobAwaitMs)
                    if (!finished) return HttpResponse.error(504, "upstream_timeout")
                    val err = job.error
                    if (job.state == DownloadJobs.State.FAILED || err != null) {
                        return when (err) {
                            is ServiceException -> serviceError(err)
                            is RejectedExecutionException -> HttpResponse.error(503, "busy", RETRY_AFTER_ONE)
                            is CancellationException -> HttpResponse.error(503, "busy", RETRY_AFTER_ONE)
                            else -> HttpResponse.error(502, "audio_unavailable")
                        }
                    }
                }
                DownloadJobs.EnsureOutcome.Busy ->
                    return HttpResponse.error(503, "busy", RETRY_AFTER_ONE)
            }
            meta = cache.get(key) ?: return HttpResponse.error(502, "audio_unavailable")
        }
        val file = cache.file(meta)
        if (!file.isFile) {
            // Cache entry vanished (LRU or external delete): let the next request restart the job.
            return HttpResponse.error(502, "audio_unavailable")
        }
        val contentType = meta.mime.ifBlank { grant.contentType ?: "application/octet-stream" }
        return RangeResponder.respond(req, file, meta.sizeBytes, contentType, audioHeaders(grant, meta.codec, contentType))
    }

    /**
     * One non-secret diagnostic line per resolved stream: requested tier, actual delivered
     * quality/bit depth/sample rate. Shows transparently when a request falls below the tier
     * asked for (e.g. Qobuz refusing format 27 and granting 24-bit/96 kHz or CD).
     */
    private fun logStream(service: Service, requested: Quality, meta: StreamMeta) {
        val log = fillLogger ?: return
        val khz = meta.sampleRate?.takeIf { it > 0 }?.let {
            if (it % 1000 == 0) "${it / 1000}" else String.format(java.util.Locale.US, "%.1f", it / 1000.0)
        }
        val bits = meta.bitDepth?.takeIf { it > 0 }?.let { "$it-bit" }
        val delivered = listOfNotNull(
            bits,
            khz?.let { "$it kHz" },
            meta.format?.uppercase()?.takeIf { it.isNotBlank() },
        ).joinToString(" · ").ifBlank { meta.quality.orEmpty() }
        val line = "stream ${service.slug} requested=${requested.value} delivered=\"$delivered\"" +
            (if (!meta.quality.isNullOrBlank()) " label=\"${meta.quality}\"" else "")
        runCatching { log(line) }
    }

    /** One non-secret diagnostic line per cache fill, tagged with the backend's own note. */
    private fun logFill(backend: ServiceBackend, grant: MediaGrant, startedAt: Long, result: String) {
        val log = fillLogger ?: return
        val ms = System.currentTimeMillis() - startedAt
        val note = runCatching { backend.fillNote() }.getOrNull()?.takeIf { it.isNotBlank() }
        val line = "cache ${grant.service.slug} track=${grant.trackId} quality=${grant.quality.name.lowercase()} " +
            "$result ${ms}ms" + if (note != null) " — $note" else ""
        runCatching { log(line) }
    }

    private fun awaitReadyTotal(readyFile: File, job: DownloadJobs.Job, timeoutMs: Long): Long? {
        val deadline = System.currentTimeMillis() + maxOf(1_000L, timeoutMs)
        while (true) {
            readReadyTotal(readyFile)?.let { return it }
            if (job.isDone) return readReadyTotal(readyFile)
            if (System.currentTimeMillis() >= deadline) return null
            try {
                Thread.sleep(15L)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
    }

    private fun readReadyTotal(file: File): Long? {
        if (!file.isFile) return null
        return try {
            val text = file.readText(Charsets.UTF_8)
            Regex("\"total_bytes\"\\s*:\\s*(\\d+)").find(text)?.groupValues?.get(1)?.toLongOrNull()
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Every service's media download gets `Content-Disposition: attachment; filename="qtide-<id>.<ext>"`
     * with the real container extension for the codec being served.
     */
    private fun audioHeaders(grant: MediaGrant, codec: String?, contentType: String?): Map<String, String> {
        val safeId = grant.trackId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
            .take(48)
            .ifEmpty { "audio" }
        val ext = grant.meta?.fileExtension?.takeIf { it.isNotBlank() }
            ?: AudioFormat.extensionFor(codec, contentType, grant.meta?.format)
        return mapOf("Content-Disposition" to "attachment; filename=\"qtide-$safeId.$ext\"")
    }

    private fun mediaExtension(meta: StreamMeta): String =
        meta.fileExtension?.takeIf { it.isNotBlank() }
            ?: AudioFormat.extensionFor(meta.codec, meta.contentType, meta.format)

    private fun proxyAudioHeaders(grant: MediaGrant): Map<String, String> =
        audioHeaders(grant, grant.meta?.codec, grant.contentType)

    private fun handleProxyAudio(req: HttpRequest, grant: MediaGrant): HttpResponse {
        val url = grant.upstreamUrl ?: return HttpResponse.error(404, "not_found")
        val target = ProxyTarget(url, grant.upstreamHeaders, grant.contentType)
        val reResolve: () -> ProxyTarget? = {
            val backend = backends(grant.service)
            val fresh = try {
                backend?.resolveStream(grant.trackId, grant.quality)
            } catch (e: Exception) {
                null
            }
            val proxyResolved = fresh as? ResolvedStream.Proxy
            if (proxyResolved == null) {
                null
            } else {
                // Keep the fresh URL on the same token so later Range requests skip the dead URL.
                tokens.updateProxy(
                    token = grant.token,
                    upstreamUrl = proxyResolved.upstreamUrl,
                    upstreamHeaders = proxyResolved.headers,
                    contentType = proxyResolved.meta.contentType,
                )
                ProxyTarget(proxyResolved.upstreamUrl, proxyResolved.headers, proxyResolved.meta.contentType)
            }
        }
        val response = proxy.respond(req, target, reResolve)
        if (response.status == 200 || response.status == 206) {
            response.headers.putAll(proxyAudioHeaders(grant))
        }
        return response
    }

    fun serviceError(e: ServiceException): HttpResponse {
        val headers = LinkedHashMap<String, String>()
        e.retryAfterSeconds?.let { headers["Retry-After"] = it.toString() }
        val status = if (e.code == "signed_out") 404 else e.httpStatus
        return HttpResponse.error(status, e.code, headers)
    }

    private fun json(status: Int, element: kotlinx.serialization.json.JsonElement, headers: Map<String, String> = emptyMap()): HttpResponse =
        HttpResponse.json(status, element, headers)

    companion object {
        const val DEFAULT_JOB_AWAIT_MS: Long = 60_000
        const val MAX_QUERY_LENGTH: Int = 256
        const val MAX_TRACK_ID: Int = 64
        private val NO_STORE = mapOf("Cache-Control" to "no-store")
        private val DASH_SEGMENT_PATH = Regex("d/([0-9]{1,7})")
        private val RETRY_AFTER_ONE = mapOf("Retry-After" to "1")
        const val SEARCH_TIMEOUT_MS: Long = 10_000
        private val SEARCH_POOL: ExecutorService = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "qtide-search").apply { isDaemon = true }
        }

        /** `atmos=auto` / `on` / `1` / `true` ask for Atmos when the track has it; off/absent do not. */
        private val ATMOS_ON = setOf("auto", "on", "1", "true", "yes", "dolby", "atmos", "eac3-joc", "dolby_atmos")

        internal fun wantsAtmos(raw: String?): Boolean {
            val key = raw?.trim()?.lowercase() ?: return false
            return key in ATMOS_ON
        }

        /**
         * LastWave sends `quality=atmos&atmos=auto` for the Atmos tier and `atmos=none` for
         * every stereo tier. An explicit `atmos=none` (or any off value) always wins so a
         * stereo request can never come back with an Atmos stream; without the parameter
         * `quality=atmos` implies the caller wants Atmos.
         */
        internal fun lastWaveWantsAtmos(qualityRaw: String?, atmosRaw: String?): Boolean {
            val atmos = atmosRaw?.trim()?.lowercase().orEmpty()
            if (atmos.isNotEmpty()) return wantsAtmos(atmos)
            return qualityRaw?.trim()?.lowercase() == "atmos"
        }

        /**
         * True only for an explicit download request (LastWave sends `X-LW-Intent: download`
         * with `User-Agent: LastWave-Downloader/1.0`). BitChord/Mochy playback and downloads
         * send no such header and get the playable MP4/fMP4 wrapper, which their downloaders
         * can also save; LastWave's Atmos download uses stream intent too and gets MP4.
         */
        internal fun requestsNativeFile(req: HttpRequest): Boolean {
            if (req.header("X-LW-Intent")?.trim()?.equals("download", ignoreCase = true) == true) {
                return true
            }
            return req.header("User-Agent")?.contains("LastWave-Downloader", ignoreCase = true) == true
        }
    }
}
