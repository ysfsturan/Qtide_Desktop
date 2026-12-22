package com.qtide.core.server

import com.qtide.core.util.jsonError
import com.qtide.core.util.toJsonString
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Serves a still-growing cache file as a normal HTTP resource with `Content-Length` and
 * byte-range support. Bytes already written are sent immediately; when the reader catches
 * up, the response waits for the producer to append more (or for the job to finish/fail).
 *
 * Used by the Apple Music streaming fill: the file is raw fragmented MP4 whose total size
 * is known from the HLS byte ranges before the first media segment is downloaded.
 */
object GrowingFileResponder {
    fun respond(
        request: HttpRequest,
        reader: RandomAccessFile,
        job: DownloadJobs.Job,
        totalBytes: Long,
        contentType: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ): HttpResponse {
        val result = RangeParser.parse(request.header("Range"), totalBytes)
        val headers = LinkedHashMap<String, String>()
        headers["Content-Type"] = contentType
        headers["Accept-Ranges"] = "bytes"
        headers.putAll(extraHeaders)
        val closed = AtomicBoolean(false)
        try {
            return when (result) {
                RangeResult.None -> {
                    headers["Content-Length"] = totalBytes.toString()
                    if (request.method == "HEAD") {
                        HttpResponse(200, headers, HttpResponse.Body.Empty)
                    } else {
                        HttpResponse(
                            200,
                            headers,
                            HttpResponse.Body.Stream(totalBytes, growingWriter(reader, job, 0, totalBytes, closed)),
                        )
                    }
                }
                is RangeResult.Partial -> {
                    headers["Content-Range"] = "bytes ${result.start}-${result.end}/$totalBytes"
                    headers["Content-Length"] = result.length.toString()
                    if (request.method == "HEAD") {
                        HttpResponse(206, headers, HttpResponse.Body.Empty)
                    } else {
                        HttpResponse(
                            206,
                            headers,
                            HttpResponse.Body.Stream(
                                result.length,
                                growingWriter(reader, job, result.start, result.length, closed),
                            ),
                        )
                    }
                }
                RangeResult.NotSatisfiable -> {
                    headers["Content-Range"] = "bytes */$totalBytes"
                    val bytes = jsonError("range_not_satisfiable").toJsonString().toByteArray(Charsets.UTF_8)
                    headers["Content-Type"] = HttpResponse.JSON_TYPE
                    headers["Content-Length"] = bytes.size.toString()
                    HttpResponse(416, headers, HttpResponse.Body.Bytes(bytes))
                }
            }
        } finally {
            if (request.method == "HEAD" || result is RangeResult.NotSatisfiable) {
                if (closed.compareAndSet(false, true)) runCatching { reader.close() }
            }
        }
    }

    private fun growingWriter(
        reader: RandomAccessFile,
        job: DownloadJobs.Job,
        start: Long,
        length: Long,
        closed: AtomicBoolean,
    ): (OutputStream) -> Long = { out ->
        var written = 0L
        try {
            // Push headers out right away: the client should see 200/206 before the first
            // segment finishes downloading.
            out.flush()
            val end = start + length
            var pos = start
            val buffer = ByteArray(64 * 1024)
            var flushedAt = 0L
            while (pos < end) {
                val known = reader.length()
                if (pos < known) {
                    val toRead = minOf(buffer.size.toLong(), minOf(known, end) - pos).toInt()
                    reader.seek(pos)
                    val n = reader.read(buffer, 0, toRead)
                    if (n <= 0) break
                    out.write(buffer, 0, n)
                    pos += n
                    written += n
                    if (pos >= minOf(known, end) || written - flushedAt >= 256L * 1024L) {
                        out.flush()
                        flushedAt = written
                    }
                    continue
                }
                if (job.isDone) {
                    if (pos < reader.length()) continue
                    if (pos < end) throw IOException("growing stream ended early")
                    break
                }
                try {
                    Thread.sleep(15L)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("interrupted while waiting for stream data")
                }
            }
            out.flush()
        } finally {
            if (closed.compareAndSet(false, true)) runCatching { reader.close() }
        }
        written
    }
}
