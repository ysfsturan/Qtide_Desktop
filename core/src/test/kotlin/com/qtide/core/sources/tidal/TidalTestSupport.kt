package com.qtide.core.sources.tidal

import com.qtide.core.net.HttpClient
import com.qtide.core.net.HttpResult
import com.qtide.core.net.StreamCall
import java.io.IOException
import java.util.Base64

/** Fake HTTP for Tidal tests: records method/url/headers/body and serves queued answers. */
internal class FakeTidalHttp : HttpClient {
    data class Recorded(
        val method: String,
        val url: String,
        val headers: Map<String, String>,
        val body: String = "",
    )

    val requests = ArrayList<Recorded>()
    private val responses = ArrayDeque<() -> HttpResult>()

    fun enqueue(status: Int, body: String = "", headers: Map<String, String> = emptyMap()) {
        val lowered = headers.mapKeys { it.key.lowercase() }
        responses.addLast { HttpResult(status, lowered, body.toByteArray(Charsets.UTF_8)) }
    }

    fun enqueueJson(status: Int, body: String, headers: Map<String, String> = emptyMap()) =
        enqueue(status, body, headers + ("content-type" to "application/json"))

    fun enqueueFailure(error: IOException) {
        responses.addLast { throw error }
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

    override fun openStream(url: String, method: String, headers: Map<String, String>): StreamCall =
        error("unexpected stream: $url")
}

internal fun tokenJson(accessToken: String): String =
    """{"access_token":"$accessToken","token_type":"Bearer","expires_in":3600}"""

internal fun sessionsJson(country: String = "TR"): String =
    """{"countryCode":"$country","sessionId":"s-1","userId":42}"""

internal fun b64(text: String): String =
    Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

internal fun trackPlanJson(vararg modes: String): String {
    val list = modes.joinToString(",") { "\"$it\"" }
    return """{"data":[{"id":123,"audioModes":[$list]}]}"""
}

internal fun playbackDashJson(xml: String, audioQuality: String = "HI_RES_LOSSLESS"): String =
    """{"manifestMimeType":"application/dash+xml","audioQuality":"$audioQuality","manifest":"${b64(xml)}"}"""

internal fun playbackBtsJson(url: String, codecs: String, audioQuality: String): String {
    val manifest = "{\"urls\":[{\"u\":\"$url\"}],\"codecs\":\"$codecs\",\"mimeType\":\"audio/mp4\"}"
    return "{\"manifestMimeType\":\"application/vnd.tidal.bts\",\"audioQuality\":\"$audioQuality\",\"manifest\":\"${b64(manifest)}\"}"
}

internal fun dataDashUri(xml: String): String =
    "data:application/dash+xml;base64,${b64(xml)}"

/** OpenAPI `trackManifests` answer with a base64 DASH data URI. */
internal fun openApiManifestJson(
    xml: String,
    formats: List<String> = listOf("EAC3_JOC"),
    presentation: String = "FULL",
): String {
    val list = formats.joinToString(",") { "\"$it\"" }
    return """{"data":{"id":"123","type":"trackManifests","attributes":{"formats":[$list],"uri":"${dataDashUri(xml)}","trackPresentation":"$presentation"}}}"""
}

/** Queues the three calls `TidalAuth.open` makes: CD exchange, Hi-Res exchange, sessions. */
internal fun enqueueSession(http: FakeTidalHttp, country: String = "TR") {
    http.enqueueJson(200, tokenJson("cd-access"))
    http.enqueueJson(200, tokenJson("hires-access"))
    http.enqueueJson(200, sessionsJson(country))
}
