package com.qtide.core.net

import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

/** OkHttp-backed [HttpClient]. One shared connection pool, sane timeouts, HTTPS only for upstream. */
class OkHttpHttpClient(
    private val client: OkHttpClient = defaultClient(),
    private val userAgent: String = HttpClient.USER_AGENT,
) : HttpClient {

    private val bufferClient: OkHttpClient by lazy {
        client.newBuilder().callTimeout(15, TimeUnit.SECONDS).build()
    }

    // OkHttp 5 no longer exposes a per-request redirect switch; callers that handle
    // redirects themselves (Deezer login cookie jar) use a client that never follows them.
    private val noRedirectBufferClient: OkHttpClient by lazy {
        bufferClient.newBuilder().followRedirects(false).followSslRedirects(false).build()
    }

    override fun get(url: String, headers: Map<String, String>, maxBytes: Long): HttpResult =
        get(url, headers, maxBytes, followRedirects = true)

    override fun get(
        url: String,
        headers: Map<String, String>,
        maxBytes: Long,
        followRedirects: Boolean,
    ): HttpResult {
        val http = if (followRedirects) bufferClient else noRedirectBufferClient
        return executeBuffered(buildRequest(url, "GET", headers), maxBytes, http)
    }

    override fun post(
        url: String,
        headers: Map<String, String>,
        body: ByteArray,
        maxBytes: Long,
    ): HttpResult {
        val contentType = headers.entries.firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }?.value
        val mediaType = contentType?.toMediaTypeOrNull()
        val builder = Request.Builder().url(url)
        var hasUa = false
        for ((name, value) in headers) {
            if (name.equals("User-Agent", ignoreCase = true)) hasUa = true
            if (name.equals("Content-Type", ignoreCase = true)) continue
            builder.header(name, value)
        }
        if (!hasUa) builder.header("User-Agent", userAgent)
        builder.post(body.toRequestBody(mediaType))
        return executeBuffered(builder.build(), maxBytes, bufferClient)
    }

    private fun executeBuffered(
        request: Request,
        maxBytes: Long,
        http: OkHttpClient = bufferClient,
    ): HttpResult {
        http.newCall(request).execute().use { response ->
            val body = response.body
            if (body.contentLength() > maxBytes) throw IOException("upstream body too large")
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            body.byteStream().use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) throw IOException("upstream body too large")
                    out.write(buffer, 0, n)
                }
            }
            return HttpResult(response.code, lowerHeaders(response), out.toByteArray())
        }
    }

    override fun openStream(url: String, method: String, headers: Map<String, String>): StreamCall {
        val request = buildRequest(url, method, headers)
        val call = client.newCall(request)
        val response = call.execute()
        return OkStreamCall(call, response)
    }

    private fun buildRequest(
        url: String,
        method: String,
        headers: Map<String, String>,
    ): Request {
        val builder = Request.Builder().url(url)
        var hasUa = false
        for ((name, value) in headers) {
            if (name.equals("User-Agent", ignoreCase = true)) hasUa = true
            builder.header(name, value)
        }
        if (!hasUa) builder.header("User-Agent", userAgent)
        if (method == "HEAD") builder.head() else builder.get()
        return builder.build()
    }

    private fun lowerHeaders(response: Response): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (i in 0 until response.headers.size) {
            val name = response.headers.name(i).lowercase()
            val value = response.headers.value(i)
            // Set-Cookie repeats; Deezer's login sid may be in any of them — keep all like Mochy did.
            if (name == "set-cookie" && out.containsKey(name)) {
                out[name] = out[name] + ", " + value
            } else {
                out[name] = value
            }
        }
        return out
    }

    private class OkStreamCall(private val call: Call, private val response: Response) : StreamCall {
        override val status: Int = response.code
        override val headers: Map<String, String> = buildMap {
            for (i in 0 until response.headers.size) put(response.headers.name(i).lowercase(), response.headers.value(i))
        }
        override val body: InputStream = response.body.byteStream()

        override fun cancel() {
            call.cancel()
            runCatching { response.close() }
        }

        override fun close() {
            runCatching { response.close() }
        }
    }

    companion object {
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
