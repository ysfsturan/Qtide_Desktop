package com.qtide.core.net

import java.io.Closeable
import java.io.IOException
import java.io.InputStream

/** Result of a buffered upstream API call. Header names are lower-cased. */
class HttpResult(
    val status: Int,
    val headers: Map<String, String>,
    val body: ByteArray,
) {
    fun header(name: String): String? = headers[name.lowercase()]

    fun bodyText(): String = String(body, Charsets.UTF_8)
}

/** Result of a streaming upstream call. Close to release the connection; cancel() aborts it. */
interface StreamCall : Closeable {
    val status: Int
    val headers: Map<String, String>
    val body: InputStream

    fun header(name: String): String? = headers[name.lowercase()]

    /** Aborts the in-flight call (used when the local client disconnects). */
    fun cancel()
}

/** Small HTTP abstraction so backends/tests do not depend on OkHttp directly. */
interface HttpClient {
    /** Buffered GET with a size cap (default 10 MiB). Call timeout 15 s. */
    @Throws(IOException::class)
    fun get(url: String, headers: Map<String, String> = emptyMap(), maxBytes: Long = DEFAULT_MAX_BYTES): HttpResult

    /**
     * Buffered GET with explicit redirect control. [followRedirects] = false returns the 3xx
     * answer itself so the caller can keep intermediate `Set-Cookie` headers and decide
     * which hosts may be followed. Clients without redirect support may ignore the flag.
     */
    @Throws(IOException::class)
    fun get(
        url: String,
        headers: Map<String, String>,
        maxBytes: Long,
        followRedirects: Boolean,
    ): HttpResult = get(url, headers, maxBytes)

    /**
     * Buffered POST with a raw body (form or JSON; set `Content-Type` in [headers]).
     * Same size cap and timeout as [get].
     */
    @Throws(IOException::class)
    fun post(
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray = ByteArray(0),
        maxBytes: Long = DEFAULT_MAX_BYTES,
    ): HttpResult = throw UnsupportedOperationException("POST not supported by this client")

    /** Streaming request; caller must close the returned [StreamCall]. */
    @Throws(IOException::class)
    fun openStream(
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
    ): StreamCall

    companion object {
        const val DEFAULT_MAX_BYTES: Long = 10L * 1024 * 1024
        const val USER_AGENT: String = "Qtide/1.7.0 (Android)"
    }
}
