package com.qtide.core.server

import com.qtide.core.util.jsonError
import com.qtide.core.util.toJsonString
import java.io.File

/** Builds 200/206/416 responses for a file region according to the request's Range header. */
object RangeResponder {
    fun respond(
        request: HttpRequest,
        file: File,
        size: Long,
        contentType: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ): HttpResponse {
        val result = RangeParser.parse(request.header("Range"), size)
        val headers = LinkedHashMap<String, String>()
        headers["Content-Type"] = contentType
        headers["Accept-Ranges"] = "bytes"
        headers.putAll(extraHeaders)
        return when (result) {
            RangeResult.None -> {
                headers["Content-Length"] = size.toString()
                val body = if (size <= 0) HttpResponse.Body.Empty else HttpResponse.Body.FileRegion(file, 0, size)
                HttpResponse(200, headers, body)
            }
            is RangeResult.Partial -> {
                val len = result.length
                headers["Content-Range"] = "bytes ${result.start}-${result.end}/$size"
                headers["Content-Length"] = len.toString()
                HttpResponse(206, headers, HttpResponse.Body.FileRegion(file, result.start, len))
            }
            RangeResult.NotSatisfiable -> {
                headers["Content-Range"] = "bytes */$size"
                val bytes = jsonError("range_not_satisfiable").toJsonString().toByteArray(Charsets.UTF_8)
                headers["Content-Length"] = bytes.size.toString()
                HttpResponse(416, headers, HttpResponse.Body.Bytes(bytes))
            }
        }
    }
}
