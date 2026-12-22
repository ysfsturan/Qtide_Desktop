package com.qtide.core.sources.deezer

import com.qtide.core.net.HttpClient
import com.qtide.core.net.HttpResult
import com.qtide.core.net.StreamCall
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

/** Fake HTTP for Deezer tests: records method/url/headers/body and serves queued answers. */
internal class FakeDeezerHttp : HttpClient {
    data class Recorded(
        val method: String,
        val url: String,
        val headers: Map<String, String>,
        val body: String = "",
    )

    val requests = ArrayList<Recorded>()
    private val responses = ArrayDeque<() -> HttpResult>()
    private val streams = ArrayDeque<() -> StreamCall>()

    fun enqueue(status: Int, body: String = "", headers: Map<String, String> = emptyMap()) {
        val lowered = headers.mapKeys { it.key.lowercase() }
        responses.addLast { HttpResult(status, lowered, body.toByteArray(Charsets.UTF_8)) }
    }

    fun enqueueJson(status: Int, body: String, headers: Map<String, String> = emptyMap()) =
        enqueue(status, body, headers + ("content-type" to "application/json"))

    fun enqueueFailure(error: IOException) {
        responses.addLast { throw error }
    }

    fun enqueueStream(status: Int, bytes: ByteArray, headers: Map<String, String> = emptyMap()) {
        val lowered = headers.mapKeys { it.key.lowercase() }
        streams.addLast {
            object : StreamCall {
                override val status: Int = status
                override val headers: Map<String, String> = lowered
                override val body: InputStream = ByteArrayInputStream(bytes)
                override fun cancel() {}
                override fun close() {
                    body.close()
                }
            }
        }
    }

    fun enqueueStreamFailure(error: IOException) {
        streams.addLast { throw error }
    }

    override fun get(url: String, headers: Map<String, String>, maxBytes: Long): HttpResult {
        requests += Recorded("GET", url, headers)
        val next = responses.removeFirstOrNull() ?: error("unexpected GET: $url")
        return next()
    }

    override fun post(url: String, headers: Map<String, String>, body: ByteArray, maxBytes: Long): HttpResult {
        requests += Recorded("POST", url, headers, String(body, Charsets.UTF_8))
        val next = responses.removeFirstOrNull() ?: error("unexpected POST: $url")
        return next()
    }

    override fun openStream(url: String, method: String, headers: Map<String, String>): StreamCall {
        requests += Recorded(method, url, headers)
        val next = streams.removeFirstOrNull() ?: error("unexpected stream: $url")
        return next()
    }
}

internal const val TEST_ARL: String = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef" +
    "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef" +
    "0123456789abcdef0123456789abcdef"

internal fun userDataJson(
    userId: Long = 1001,
    offer: String = "Deezer HiFi",
    country: String = "TR",
    lossless: Boolean = true,
    streaming: Boolean = true,
    licenseToken: String = "license-token",
    who: String = "Ada",
): String = """
    {"results":{"checkForm":"csrf-1","SESSION_ID":"sid-1","VALID_TOKEN_REQUIRED":"",
      "OFFER_NAME":"$offer","COUNTRY":"$country",
      "USER":{"USER_ID":$userId,"BLOG_NAME":"$who",
        "OPTIONS":{"license_token":"$licenseToken","web_lossless":$lossless,"mobile_lossless":false,
                   "web_streaming":$streaming,"mobile_streaming":false,"web_hq":false,"mobile_hq":false}}}}
""".trimIndent()

internal fun songDataJson(trackToken: String = "track-token", fallbackToken: String? = null): String {
    val fallback = if (fallbackToken != null) ""","FALLBACK":{"TRACK_TOKEN":"$fallbackToken"}""" else ""
    return """{"results":{"TRACK_TOKEN":"$trackToken"$fallback}}"""
}

internal fun licenceUrlJson(url: String): String =
    """{"data":[{"media":[{"sources":[{"url":"$url"}]}]}]}"""

internal fun licenceErrorJson(message: String, code: Int = 4): String =
    """{"errors":[{"message":"$message","code":$code}]}"""
