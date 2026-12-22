package com.qtide.core.server

import java.io.ByteArrayOutputStream
import java.net.Socket

/** Minimal raw-socket HTTP client for tests (lets us send bad Host headers, POST, huge lines...). */
data class RawResponse(val status: Int, val headers: Map<String, String>, val body: ByteArray) {
    fun header(name: String): String? = headers[name.lowercase()]
    fun text(): String = String(body, Charsets.UTF_8)
}

object TestHttp {
    fun request(
        port: Int,
        method: String,
        target: String,
        headers: Map<String, String> = emptyMap(),
        host: String? = "127.0.0.1:$port",
        timeoutMs: Int = 8000,
    ): RawResponse {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = timeoutMs
            val head = StringBuilder()
            head.append(method).append(' ').append(target).append(" HTTP/1.1\r\n")
            if (host != null) head.append("Host: ").append(host).append("\r\n")
            for ((k, v) in headers) head.append(k).append(": ").append(v).append("\r\n")
            head.append("\r\n")
            val out = socket.getOutputStream()
            out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
            if (method == "POST") out.write(ByteArray(0))
            out.flush()
            val bytes = readAll(socket)
            return parse(bytes)
        }
    }

    /** Sends a raw pre-built request string and parses whatever comes back. */
    fun raw(port: Int, requestText: String, timeoutMs: Int = 8000): RawResponse {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = timeoutMs
            socket.getOutputStream().write(requestText.toByteArray(Charsets.ISO_8859_1))
            socket.getOutputStream().flush()
            return parse(readAll(socket))
        }
    }

    private fun readAll(socket: Socket): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        val input = socket.getInputStream()
        while (true) {
            val n = try {
                input.read(buf)
            } catch (e: java.io.IOException) {
                break
            }
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    fun parse(bytes: ByteArray): RawResponse {
        var end = -1
        for (i in 0 until bytes.size - 3) {
            if (bytes[i] == '\r'.code.toByte() && bytes[i + 1] == '\n'.code.toByte() &&
                bytes[i + 2] == '\r'.code.toByte() && bytes[i + 3] == '\n'.code.toByte()
            ) {
                end = i
                break
            }
        }
        if (end < 0) throw IllegalStateException("no header terminator in response: ${String(bytes, Charsets.ISO_8859_1)}")
        val lines = String(bytes, 0, end, Charsets.ISO_8859_1).split("\r\n")
        val status = lines.first().split(' ')[1].toInt()
        val headers = LinkedHashMap<String, String>()
        for (i in 1 until lines.size) {
            val colon = lines[i].indexOf(':')
            if (colon > 0) headers[lines[i].substring(0, colon).trim().lowercase()] = lines[i].substring(colon + 1).trim()
        }
        val body = bytes.copyOfRange(end + 4, bytes.size)
        return RawResponse(status, headers, body)
    }
}
