package com.qtide.core.server

import com.qtide.core.util.jsonError
import com.qtide.core.util.toJsonString
import kotlinx.serialization.json.JsonElement
import java.io.File
import java.io.OutputStream

/** Response produced by the router; the server writes it with `Connection: close`. */
class HttpResponse(
    val status: Int,
    val headers: LinkedHashMap<String, String> = LinkedHashMap(),
    val body: Body = Body.Empty,
) {
    sealed interface Body {
        val length: Long?

        data object Empty : Body {
            override val length: Long = 0
        }

        class Bytes(val bytes: ByteArray) : Body {
            override val length: Long = bytes.size.toLong()
        }

        class FileRegion(val file: File, val offset: Long, override val length: Long) : Body

        /** Streaming body: writes to the socket and returns the number of body bytes written. */
        class Stream(override val length: Long?, val write: (OutputStream) -> Long) : Body
    }

    fun withHeader(name: String, value: String): HttpResponse = apply { headers[name] = value }

    companion object {
        const val JSON_TYPE = "application/json; charset=utf-8"

        fun json(status: Int, element: JsonElement, extraHeaders: Map<String, String> = emptyMap()): HttpResponse {
            val h = LinkedHashMap<String, String>()
            h["Content-Type"] = JSON_TYPE
            h.putAll(extraHeaders)
            return HttpResponse(status, h, Body.Bytes(element.toJsonString().toByteArray(Charsets.UTF_8)))
        }

        fun error(status: Int, code: String, extraHeaders: Map<String, String> = emptyMap()): HttpResponse =
            json(status, jsonError(code), extraHeaders)

        fun bytes(status: Int, contentType: String, bytes: ByteArray, extraHeaders: Map<String, String> = emptyMap()): HttpResponse {
            val h = LinkedHashMap<String, String>()
            h["Content-Type"] = contentType
            h.putAll(extraHeaders)
            return HttpResponse(status, h, Body.Bytes(bytes))
        }

        fun empty(status: Int, extraHeaders: Map<String, String> = emptyMap()): HttpResponse =
            HttpResponse(status, LinkedHashMap(extraHeaders), Body.Empty)
    }
}
