package com.qtide.core.server

import com.qtide.core.net.HttpClient
import com.qtide.core.net.StreamCall
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException

/** Where the proxy should fetch from for one request (token grant or fresh re-resolve result). */
data class ProxyTarget(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val contentType: String? = null,
)

/**
 * Progressive upstream pass-through for Qobuz/Tidal (see plan 04 §4.2):
 *  - forwards the client's `Range` header verbatim;
 *  - passes upstream `206` through with its `Content-Range`/`Content-Length`;
 *  - slices an upstream `200` that ignored `Range` (skips `start`, writes `end-start+1`)
 *    and answers `206` with a synthetic `Content-Range`;
 *  - maps upstream `416` to `416` with `Content-Range`;
 *  - on `401/403/404/410` re-resolves once via [reResolve] and retries with the same method/Range;
 *  - maps `429` to `429` + `Retry-After`, timeouts to `504`, other failures to `502`;
 *  - aborts the upstream call when the client disconnects while the body is streaming.
 *
 * The returned streaming [HttpResponse.Body.Stream] owns the upstream call and closes it when
 * the writer finishes (or cancels it on a write/read failure).
 */
class UpstreamProxy(
    private val httpClient: HttpClient,
    private val bufferSize: Int = DEFAULT_BUFFER_SIZE,
) {
    fun respond(
        request: HttpRequest,
        target: ProxyTarget,
        reResolve: (() -> ProxyTarget?)? = null,
    ): HttpResponse = attempt(request, target, reResolve, allowRetry = true)

    private fun attempt(
        request: HttpRequest,
        target: ProxyTarget,
        reResolve: (() -> ProxyTarget?)?,
        allowRetry: Boolean,
    ): HttpResponse {
        val isHead = request.isHead
        val rangeHeader = request.header("Range")
        val headers = LinkedHashMap<String, String>()
        headers.putAll(target.headers)
        if (rangeHeader != null) headers["Range"] = rangeHeader

        val call = try {
            httpClient.openStream(target.url, if (isHead) "HEAD" else "GET", headers)
        } catch (e: IOException) {
            return failureFor(e)
        }
        val status = try {
            call.status
        } catch (e: IOException) {
            runCatching { call.close() }
            return failureFor(e)
        }

        try {
            return when {
                status == 206 -> partialFromUpstream(call, isHead, target)
                status == 200 && isHead -> {
                    val response = headFromUpstream(request, call, target)
                    call.close()
                    response
                }
                status == 200 -> requestOrFull(request, call, target)
                status == 416 -> {
                    val response = rangeNotSatisfiable(call.header("content-range"))
                    call.close()
                    response
                }
                status == 401 || status == 403 || status == 404 || status == 410 -> {
                    call.close()
                    if (allowRetry && reResolve != null) {
                        val fresh = try {
                            reResolve()
                        } catch (e: Exception) {
                            null
                        }
                        if (fresh != null) return attempt(request, fresh, reResolve, allowRetry = false)
                    }
                    HttpResponse.error(502, "upstream_error")
                }
                status == 429 -> {
                    val extra = LinkedHashMap<String, String>()
                    call.header("retry-after")?.let { extra["Retry-After"] = it }
                    call.close()
                    HttpResponse.error(429, "rate_limited", extra)
                }
                isHead && (status == 405 || status == 501) -> {
                    call.close()
                    headViaRangeGet(request, target, headers)
                }
                else -> {
                    call.close()
                    HttpResponse.error(502, "upstream_error")
                }
            }
        } catch (e: Throwable) {
            runCatching { call.close() }
            if (e is IOException) return failureFor(e)
            throw e
        }
    }

    /** Upstream honoured Range: pass 206 through, streaming the body. */
    private fun partialFromUpstream(call: StreamCall, isHead: Boolean, target: ProxyTarget): HttpResponse {
        val h = LinkedHashMap<String, String>()
        h["Content-Type"] = contentTypeFor(call, target)
        h["Accept-Ranges"] = "bytes"
        call.header("content-range")?.let { h["Content-Range"] = it }
        val length = call.header("content-length")?.toLongOrNull()
            ?: contentRangeLength(call.header("content-range"))
        if (length != null) h["Content-Length"] = length.toString()
        if (isHead) {
            call.close()
            return HttpResponse(206, h, HttpResponse.Body.Empty)
        }
        return HttpResponse(206, h, streamingBody(call, skip = 0, limit = null, declaredLength = length))
    }

    /** Upstream ignored Range and sent 200: slice locally when a valid range was requested. */
    private fun requestOrFull(request: HttpRequest, call: StreamCall, target: ProxyTarget): HttpResponse {
        val rangeHeader = request.header("Range")
        val total = call.header("content-length")?.toLongOrNull()
        val type = contentTypeFor(call, target)

        if (rangeHeader == null || total == null || total < 0) {
            val h = LinkedHashMap<String, String>()
            h["Content-Type"] = type
            h["Accept-Ranges"] = "bytes"
            if (total != null) h["Content-Length"] = total.toString()
            return HttpResponse(200, h, streamingBody(call, skip = 0, limit = null, declaredLength = total))
        }
        return when (val parsed = RangeParser.parse(rangeHeader, total)) {
            RangeResult.None -> {
                val h = LinkedHashMap<String, String>()
                h["Content-Type"] = type
                h["Accept-Ranges"] = "bytes"
                h["Content-Length"] = total.toString()
                HttpResponse(200, h, streamingBody(call, skip = 0, limit = total, declaredLength = total))
            }
            is RangeResult.Partial -> {
                val h = LinkedHashMap<String, String>()
                h["Content-Type"] = type
                h["Accept-Ranges"] = "bytes"
                h["Content-Range"] = "bytes ${parsed.start}-${parsed.end}/$total"
                h["Content-Length"] = parsed.length.toString()
                HttpResponse(206, h, streamingBody(call, skip = parsed.start, limit = parsed.length, declaredLength = parsed.length))
            }
            RangeResult.NotSatisfiable -> {
                call.close()
                rangeNotSatisfiable("bytes */$total")
            }
        }
    }

    /** Upstream HEAD response: same status/headers, no body. Applies Range if upstream ignored it. */
    private fun headFromUpstream(request: HttpRequest, call: StreamCall, target: ProxyTarget): HttpResponse {
        val total = call.header("content-length")?.toLongOrNull()
        val type = contentTypeFor(call, target)
        val range = request.header("Range")
        if (range != null) {
            if (total == null) {
                val h = LinkedHashMap<String, String>()
                h["Content-Type"] = type
                h["Accept-Ranges"] = "bytes"
                return HttpResponse(200, h, HttpResponse.Body.Empty)
            }
            when (val parsed = RangeParser.parse(range, total)) {
                is RangeResult.Partial -> {
                    val h = LinkedHashMap<String, String>()
                    h["Content-Type"] = type
                    h["Accept-Ranges"] = "bytes"
                    h["Content-Range"] = "bytes ${parsed.start}-${parsed.end}/$total"
                    h["Content-Length"] = parsed.length.toString()
                    return HttpResponse(206, h, HttpResponse.Body.Empty)
                }
                RangeResult.NotSatisfiable -> return rangeNotSatisfiable("bytes */$total")
                RangeResult.None -> Unit
            }
        }
        val h = LinkedHashMap<String, String>()
        h["Content-Type"] = type
        h["Accept-Ranges"] = "bytes"
        if (total != null) h["Content-Length"] = total.toString()
        return HttpResponse(200, h, HttpResponse.Body.Empty)
    }

    /** Some CDNs reject HEAD (405/501): probe with `Range: bytes=0-0` GET and report headers only. */
    private fun headViaRangeGet(request: HttpRequest, target: ProxyTarget, baseHeaders: Map<String, String>): HttpResponse {
        val headers = LinkedHashMap(baseHeaders)
        headers["Range"] = "bytes=0-0"
        val call = try {
            httpClient.openStream(target.url, "GET", headers)
        } catch (e: IOException) {
            return failureFor(e)
        }
        try {
            val type = contentTypeFor(call, target)
            if (call.status != 200 && call.status != 206) {
                return when (call.status) {
                    416 -> rangeNotSatisfiable(call.header("content-range"))
                    429 -> {
                        val extra = LinkedHashMap<String, String>()
                        call.header("retry-after")?.let { extra["Retry-After"] = it }
                        HttpResponse.error(429, "rate_limited", extra)
                    }
                    else -> HttpResponse.error(502, "upstream_error")
                }
            }
            val total = if (call.status == 206) {
                call.header("content-range")?.substringAfterLast('/')?.toLongOrNull()
            } else {
                call.header("content-length")?.toLongOrNull()
            }
            val range = request.header("Range")
            if (range != null && total != null) {
                when (val parsed = RangeParser.parse(range, total)) {
                    is RangeResult.Partial -> {
                        val h = LinkedHashMap<String, String>()
                        h["Content-Type"] = type
                        h["Accept-Ranges"] = "bytes"
                        h["Content-Range"] = "bytes ${parsed.start}-${parsed.end}/$total"
                        h["Content-Length"] = parsed.length.toString()
                        return HttpResponse(206, h, HttpResponse.Body.Empty)
                    }
                    RangeResult.NotSatisfiable -> return rangeNotSatisfiable("bytes */$total")
                    RangeResult.None -> Unit
                }
            }
            val h = LinkedHashMap<String, String>()
            h["Content-Type"] = type
            h["Accept-Ranges"] = "bytes"
            if (total != null) h["Content-Length"] = total.toString()
            return HttpResponse(200, h, HttpResponse.Body.Empty)
        } finally {
            runCatching { call.close() }
        }
    }

    /**
     * Streams [call]'s body, optionally skipping [skip] bytes (sequentially, without buffering
     * the skipped part) and writing at most [limit] bytes. The writer returns bytes written.
     */
    private fun streamingBody(call: StreamCall, skip: Long, limit: Long?, declaredLength: Long?): HttpResponse.Body =
        HttpResponse.Body.Stream(declaredLength) { out ->
            var written = 0L
            try {
                val body = call.body
                var toSkip = skip
                while (toSkip > 0) {
                    val skipped = body.skip(toSkip)
                    if (skipped <= 0) break
                    toSkip -= skipped
                }
                val buffer = ByteArray(bufferSize)
                var remaining = limit
                while (remaining == null || remaining > 0) {
                    val want = if (remaining == null) buffer.size else minOf(buffer.size.toLong(), remaining).toInt()
                    val n = body.read(buffer, 0, want)
                    if (n < 0) break
                    if (n == 0) continue
                    out.write(buffer, 0, n)
                    out.flush()
                    written += n
                    if (remaining != null) remaining -= n
                }
                written
            } catch (e: IOException) {
                runCatching { call.cancel() }
                throw e
            } finally {
                runCatching { call.close() }
            }
        }

    private fun rangeNotSatisfiable(contentRange: String?): HttpResponse {
        val h = LinkedHashMap<String, String>()
        contentRange?.let { h["Content-Range"] = it }
        h["Accept-Ranges"] = "bytes"
        return HttpResponse.error(416, "range_not_satisfiable", h)
    }

    private fun failureFor(e: IOException): HttpResponse =
        if (e is SocketTimeoutException || e is InterruptedIOException) {
            HttpResponse.error(504, "upstream_timeout")
        } else {
            HttpResponse.error(502, "upstream_error")
        }

    private fun contentTypeOf(target: ProxyTarget): String = target.contentType?.takeIf { it.isNotBlank() } ?: DEFAULT_CONTENT_TYPE

    /**
     * The real content type: upstream's answer unless it is missing/generic, in which case
     * the codec-derived type from the stream metadata wins (`audio/flac`, `audio/mp4`, …).
     */
    private fun contentTypeFor(call: StreamCall, target: ProxyTarget): String {
        val upstream = call.header("content-type")?.trim()?.takeIf { it.isNotEmpty() }
        val normalized = upstream?.substringBefore(';')?.trim()?.lowercase()
        val generic = normalized == null || normalized == "application/octet-stream" ||
            normalized == "binary/octet-stream" || normalized == "application/binary"
        val ours = target.contentType?.takeIf { it.isNotBlank() }
        return if (generic) ours ?: upstream ?: DEFAULT_CONTENT_TYPE else upstream!!
    }

    private fun contentRangeLength(contentRange: String?): Long? {
        if (contentRange == null) return null
        val spec = contentRange.substringAfter(' ', "").substringBefore('/')
        val dash = spec.indexOf('-')
        if (dash <= 0) return null
        val start = spec.substring(0, dash).trim().toLongOrNull() ?: return null
        val end = spec.substring(dash + 1).trim().toLongOrNull() ?: return null
        if (end < start) return null
        return end - start + 1
    }

    companion object {
        const val DEFAULT_BUFFER_SIZE: Int = 64 * 1024
        const val DEFAULT_CONTENT_TYPE: String = "application/octet-stream"
    }
}
