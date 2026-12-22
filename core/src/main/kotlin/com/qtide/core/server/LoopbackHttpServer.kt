package com.qtide.core.server

import com.qtide.core.util.LocalHosts
import com.qtide.core.util.UrlCodec
import com.qtide.core.util.jsonError
import com.qtide.core.util.toJsonString
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Dependency-free HTTP/1.1 server. With `host = 127.0.0.1` (default) it is loopback-only;
 * with `host = 0.0.0.0` (LAN sharing) it accepts the device's own LAN IP literals in the
 * `Host` header as well (`127.0.0.1`, `localhost`, `[::1]`, interface addresses, plus
 * [extraAllowedHosts]) and still rejects arbitrary / DNS-rebound hostnames.
 * One request per connection (`Connection: close`), GET/HEAD only, strict host/path checks.
 */
class LoopbackHttpServer(
    private val host: String = "127.0.0.1",
    private val port: Int,
    private val handler: (HttpRequest) -> HttpResponse,
    private val logger: ServerLogger = ServerLogger.NONE,
    private val requestLogger: ((HttpRequest, Int, Long?, Long) -> Unit)? = null,
    private val workerThreads: Int = 8,
    private val queueCapacity: Int = 32,
    private val maxRequestLine: Int = 8 * 1024,
    private val maxHeaderBytes: Int = 16 * 1024,
    private val maxHeaders: Int = 64,
    /** Extra host literals (no port) accepted in `Host` in addition to the loopback names. */
    private val extraAllowedHosts: Set<String> = emptySet(),
    /**
     * How many consecutive ports above [port] to try when the requested port is already in use.
     * 0 keeps the old strict behaviour (the first `BindException` propagates). When a fallback
     * binds, [actualPort] reports the port that was really opened.
     */
    private val fallbackAttempts: Int = 0,
) {
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workers: ThreadPoolExecutor? = null

    @Volatile
    private var running = false

    /** Actual bound port (useful when constructed with port = 0 in tests). */
    @Volatile
    var actualPort: Int = port
        private set

    val isRunning: Boolean get() = running

    @Volatile
    private var lanHostsCache: Pair<Long, Set<String>>? = null

    private val wildcardBind: Boolean
        get() = host.trim().let { it == "0.0.0.0" || it == "::" || it == "0:0:0:0:0:0:0:0" }

    /** Own interface literals (cached for a few seconds so Wi-Fi changes are picked up). */
    private fun interfaceHosts(nowMs: Long): Set<String> {
        val cached = lanHostsCache
        if (cached != null && nowMs - cached.first < LAN_HOSTS_TTL_MS) return cached.second
        val fresh = runCatching { LocalHosts.interfaceHosts() }.getOrDefault(emptySet())
        lanHostsCache = nowMs to fresh
        return fresh
    }

    private fun acceptedHosts(localPort: Int): Set<String> {
        val ok = HashSet<String>()
        ok += "127.0.0.1:$localPort"
        ok += "localhost:$localPort"
        ok += "[::1]:$localPort"
        if (wildcardBind) {
            for (h in interfaceHosts(System.currentTimeMillis())) ok += "${LocalHosts.hostLiteral(h)}:$localPort"
        } else {
            val bound = host.trim().lowercase()
            if (bound.isNotEmpty() && bound != "127.0.0.1" && bound != "localhost" && bound != "::1") {
                ok += "${LocalHosts.hostLiteral(bound)}:$localPort"
            }
        }
        for (h in extraAllowedHosts) {
            val literal = LocalHosts.hostLiteral(h)
            if (literal.isNotEmpty()) ok += "$literal:$localPort"
        }
        return ok
    }

    /** Binds and starts accepting. Throws [java.net.BindException] if the port is taken. */
    @Synchronized
    fun start() {
        if (running) return
        val socket = bindWithFallback()
        serverSocket = socket
        actualPort = socket.localPort
        val exec = ThreadPoolExecutor(
            workerThreads,
            workerThreads,
            60L,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(queueCapacity),
            daemonFactory("qtide-http"),
            ThreadPoolExecutor.AbortPolicy(),
        )
        workers = exec
        running = true
        acceptThread = Thread({ acceptLoop(socket, exec) }, "qtide-accept").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Tries [port] first, then up to [fallbackAttempts] next ports (8766, 8767, …) when a bind
     * fails because the address is in use. Other I/O errors (bad host, permissions) propagate
     * immediately. `port == 0` asks the OS for an ephemeral port and never falls back.
     */
    private fun bindWithFallback(): ServerSocket {
        val address = InetAddress.getByName(host)
        val candidates = candidatePorts(port, fallbackAttempts)
        for ((index, candidate) in candidates.withIndex()) {
            val socket = ServerSocket()
            try {
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(address, candidate), 32)
                return socket
            } catch (e: BindException) {
                runCatching { socket.close() }
                if (index == candidates.lastIndex) throw e
            } catch (e: IOException) {
                runCatching { socket.close() }
                throw e
            }
        }
        error("unreachable: candidatePorts is never empty")
    }

    @Synchronized
    fun stop() {
        if (!running && serverSocket == null) return
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        workers?.let { pool ->
            pool.shutdown()
            runCatching { if (!pool.awaitTermination(2, TimeUnit.SECONDS)) pool.shutdownNow() }
        }
        workers = null
    }

    private fun acceptLoop(socket: ServerSocket, exec: ThreadPoolExecutor) {
        while (running) {
            val client = try {
                socket.accept()
            } catch (e: IOException) {
                if (!running) break else continue
            }
            try {
                exec.execute { serve(client) }
            } catch (e: RejectedExecutionException) {
                rejectBusy(client)
            }
        }
    }

    /**
     * Answers a connection that could not enter the worker pool with 503 busy. The request is
     * drained before closing: closing a socket with unread input makes the kernel send RST,
     * which can discard the 503 response before the client reads it.
     */
    private fun rejectBusy(client: Socket) {
        try {
            writeResponse(client.getOutputStream(), "GET", HttpResponse.error(503, "busy"), null)
            runCatching { client.shutdownOutput() }
            runCatching {
                client.soTimeout = 250
                val input = client.getInputStream()
                val buffer = ByteArray(1024)
                while (input.read(buffer) >= 0) {
                    // discard the request bytes so close() sends FIN instead of RST
                }
            }
        } catch (_: IOException) {
            // client went away; nothing to answer
        } finally {
            runCatching { client.close() }
        }
    }

    private fun serve(socket: Socket) {
        val started = System.nanoTime()
        var req: HttpRequest? = null
        try {
            socket.soTimeout = 10_000
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())
            when (val parsed = parseRequest(input, socket)) {
                is ParseResult.Failure -> {
                    val response = HttpResponse.error(parsed.status, parsed.code, parsed.headers)
                    writeResponse(output, "GET", response, null)
                }
                is ParseResult.Ok -> {
                    req = parsed.request
                    val response = try {
                        handler(parsed.request)
                    } catch (e: Throwable) {
                        logger.log("handler error: ${e.javaClass.simpleName}")
                        HttpResponse.error(500, "internal")
                    }
                    val written = writeResponse(output, parsed.request.method, response, parsed.request)
                    val ms = (System.nanoTime() - started) / 1_000_000
                    requestLogger?.invoke(parsed.request, response.status, written, ms)
                }
            }
        } catch (e: IOException) {
            logger.log("io: ${e.javaClass.simpleName}")
        } catch (e: Throwable) {
            logger.log("serve error: ${e.javaClass.simpleName}")
        } finally {
            runCatching { socket.close() }
        }
    }

    private sealed interface ParseResult {
        data class Ok(val request: HttpRequest) : ParseResult
        data class Failure(val status: Int, val code: String, val headers: Map<String, String> = emptyMap()) : ParseResult
    }

    private fun parseRequest(input: BufferedInputStream, socket: Socket): ParseResult {
        // Read until CRLFCRLF (or LFLF) with hard limits.
        val buffer = ByteArrayOutputStream(1024)
        var lineLen = 0
        var prev1 = -1
        var prev2 = -1
        var prev3 = -1
        var total = 0
        var headerEnd = -1
        while (true) {
            val b = input.read()
            if (b < 0) return ParseResult.Failure(400, "bad_request")
            total++
            if (total > maxHeaderBytes) return ParseResult.Failure(431, "request_header_fields_too_large")
            buffer.write(b)
            if (b == '\n'.code) {
                val crlfCrlf = prev1 == '\r'.code && prev2 == '\n'.code && prev3 == '\r'.code
                val lfCrLf = prev1 == '\r'.code && prev2 == '\n'.code
                val lfLf = prev1 == '\n'.code
                if (crlfCrlf || lfCrLf || lfLf) {
                    headerEnd = total
                    break
                }
            }
            prev3 = prev2
            prev2 = prev1
            prev1 = b
            if (b == '\n'.code) {
                lineLen = 0
            } else {
                lineLen++
                if (lineLen > maxRequestLine + 2) {
                    return ParseResult.Failure(431, "request_header_fields_too_large")
                }
            }
        }
        if (headerEnd < 0) return ParseResult.Failure(400, "bad_request")
        val text = String(buffer.toByteArray(), Charsets.ISO_8859_1)
        // Tolerate LF-only clients: normalise line endings.
        val normalised = text.replace("\r\n", "\n").trimEnd('\n', '\r').split('\n')
        val requestLine = normalised.firstOrNull() ?: return ParseResult.Failure(400, "bad_request")
        if (requestLine.length > maxRequestLine) return ParseResult.Failure(431, "request_header_fields_too_large")
        val parts = requestLine.split(' ')
        if (parts.size != 3) return ParseResult.Failure(400, "bad_request")
        val (method, target, version) = parts
        if (!method.matches(Regex("[A-Z]{3,10}"))) return ParseResult.Failure(400, "bad_request")
        if (!version.matches(Regex("HTTP/1\\.[01]"))) return ParseResult.Failure(400, "bad_request")
        if (normalised.size - 1 > maxHeaders) return ParseResult.Failure(431, "request_header_fields_too_large")

        val headers = LinkedHashMap<String, String>()
        for (i in 1 until normalised.size) {
            val line = normalised[i]
            if (line.isEmpty()) continue
            val colon = line.indexOf(':')
            if (colon <= 0) return ParseResult.Failure(400, "bad_request")
            val name = line.substring(0, colon).trim().lowercase()
            if (name.isEmpty() || name.any { it.code <= 0x20 || it.code >= 0x7F }) return ParseResult.Failure(400, "bad_request")
            headers[name] = line.substring(colon + 1).trim()
        }

        // Host check (DNS rebinding defence): only loopback names, the bound address or, while
        // LAN sharing is on, this device's own interface IP literals with the listening port.
        val hostHeader = headers["host"]?.lowercase()
        if (hostHeader == null || hostHeader !in acceptedHosts(socket.localPort)) {
            return ParseResult.Failure(400, "bad_host")
        }

        if (!target.startsWith('/')) return ParseResult.Failure(400, "bad_request")
        val qIdx = target.indexOf('?')
        val rawPath = if (qIdx >= 0) target.substring(0, qIdx) else target
        val rawQuery = if (qIdx >= 0) target.substring(qIdx + 1) else ""
        if (rawPath.contains('\\') || rawPath.contains('\u0000') ||
            rawPath.contains("%00", ignoreCase = true) || rawPath.contains("%5c", ignoreCase = true)
        ) {
            return ParseResult.Failure(400, "bad_request")
        }
        val path = try {
            UrlCodec.percentDecode(rawPath, plusAsSpace = false)
        } catch (e: IllegalArgumentException) {
            return ParseResult.Failure(400, "bad_request")
        }
        if (!path.startsWith('/') || path.contains("..") || path.contains('\\') || path.contains('\u0000')) {
            return ParseResult.Failure(400, "bad_request")
        }
        val query = LinkedHashMap<String, String>()
        if (rawQuery.isNotEmpty()) {
            for (pair in rawQuery.split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                val k = if (eq >= 0) pair.substring(0, eq) else pair
                val v = if (eq >= 0) pair.substring(eq + 1) else ""
                try {
                    val dk = UrlCodec.percentDecode(k, plusAsSpace = true)
                    val dv = UrlCodec.percentDecode(v, plusAsSpace = true)
                    if (dk !in query) query[dk] = dv
                } catch (e: IllegalArgumentException) {
                    return ParseResult.Failure(400, "bad_request")
                }
            }
        }

        if (method != "GET" && method != "HEAD") {
            return ParseResult.Failure(405, "method_not_allowed", mapOf("Allow" to "GET, HEAD"))
        }

        return ParseResult.Ok(
            HttpRequest(
                method = method,
                rawTarget = target,
                path = path,
                query = query,
                headers = headers,
            ),
        )
    }

    private fun writeResponse(
        rawOut: OutputStream,
        method: String,
        response: HttpResponse,
        request: HttpRequest?,
    ): Long {
        val out = if (rawOut is BufferedOutputStream) rawOut else BufferedOutputStream(rawOut)
        val headers = LinkedHashMap(response.headers)
        val body = response.body
        var contentLength: Long? = headers["Content-Length"]?.toLongOrNull() ?: body.length
        if (body.length != null && headers["Content-Length"] == null) {
            headers["Content-Length"] = body.length.toString()
            contentLength = body.length
        }
        if (headers["Connection"] == null) headers["Connection"] = "close"
        if (headers["Server"] == null) headers["Server"] = "Qtide"
        if (response.status == 204 || response.status == 304) {
            headers.remove("Content-Length")
            contentLength = 0
        }

        val head = StringBuilder()
        head.append("HTTP/1.1 ").append(response.status).append(' ').append(reason(response.status)).append("\r\n")
        for ((k, v) in headers) head.append(k).append(": ").append(v).append("\r\n")
        head.append("\r\n")
        out.write(head.toString().toByteArray(Charsets.ISO_8859_1))

        var written = 0L
        if (method != "HEAD") {
            when (body) {
                is HttpResponse.Body.Empty -> Unit
                is HttpResponse.Body.Bytes -> {
                    out.write(body.bytes)
                    written = body.bytes.size.toLong()
                }
                is HttpResponse.Body.FileRegion -> {
                    written = writeFileRegion(out, body)
                }
                is HttpResponse.Body.Stream -> {
                    written = body.write(out)
                }
            }
        }
        out.flush()
        return written
    }

    private fun writeFileRegion(out: OutputStream, region: HttpResponse.Body.FileRegion): Long {
        var remaining = region.length
        RandomAccessFile(region.file, "r").use { raf ->
            raf.seek(region.offset)
            val buffer = ByteArray(64 * 1024)
            var sent = 0L
            while (remaining > 0) {
                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                val n = raf.read(buffer, 0, toRead)
                if (n < 0) break
                out.write(buffer, 0, n)
                sent += n
                remaining -= n
            }
            return sent
        }
    }

    private fun reason(status: Int): String = when (status) {
        200 -> "OK"
        206 -> "Partial Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        410 -> "Gone"
        416 -> "Range Not Satisfiable"
        429 -> "Too Many Requests"
        431 -> "Request Header Fields Too Large"
        500 -> "Internal Server Error"
        502 -> "Bad Gateway"
        503 -> "Service Unavailable"
        504 -> "Gateway Timeout"
        else -> "Status"
    }

    private fun daemonFactory(prefix: String): ThreadFactory {
        val counter = AtomicInteger(1)
        return ThreadFactory { r ->
            Thread(r, "$prefix-${counter.getAndIncrement()}").apply { isDaemon = true }
        }
    }

    @Suppress("unused")
    private fun errorBytes(code: String): ByteArray = jsonError(code).toJsonString().toByteArray(Charsets.UTF_8)

    companion object {
        private const val LAN_HOSTS_TTL_MS: Long = 10_000L

        /**
         * Ports the server tries in order: the configured [port], then up to [attempts] next
         * ports, stopping at 65535. `port <= 0` asks the OS for an ephemeral port (single try).
         */
        fun candidatePorts(port: Int, attempts: Int): List<Int> {
            if (port <= 0) return listOf(port)
            val last = (port.toLong() + attempts.coerceAtLeast(0).toLong()).coerceAtMost(65535L).toInt()
            return (port..last).toList()
        }
    }
}
