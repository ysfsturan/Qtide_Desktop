package com.qtide.core.sources.qobuz

import com.qtide.core.net.HttpClient
import com.qtide.core.net.HttpResult
import com.qtide.core.net.StreamCall
import java.io.IOException

internal class FakeHttpClient : HttpClient {
    data class Recorded(val url: String, val headers: Map<String, String>)

    val requests = ArrayList<Recorded>()
    private val responses = ArrayDeque<() -> HttpResult>()

    fun enqueue(
        status: Int,
        body: String = "",
        headers: Map<String, String> = emptyMap(),
    ) {
        val lowered = headers.mapKeys { it.key.lowercase() }
        responses.addLast { HttpResult(status, lowered, body.toByteArray(Charsets.UTF_8)) }
    }

    fun enqueueJson(status: Int, body: String, headers: Map<String, String> = emptyMap()) =
        enqueue(status, body, headers + ("content-type" to "application/json"))

    fun enqueueFailure(error: IOException) {
        responses.addLast { throw error }
    }

    override fun get(url: String, headers: Map<String, String>, maxBytes: Long): HttpResult {
        requests += Recorded(url, headers)
        val next = responses.removeFirstOrNull() ?: error("unexpected HTTP request: $url")
        return next()
    }

    override fun openStream(url: String, method: String, headers: Map<String, String>): StreamCall =
        throw UnsupportedOperationException("openStream is not used by Qobuz API tests")
}
