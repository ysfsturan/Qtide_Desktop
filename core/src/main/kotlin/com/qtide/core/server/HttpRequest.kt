package com.qtide.core.server

/**
 * Parsed HTTP request handed to the router. [path] is percent-decoded once (UTF-8)
 * and always starts with `/`; [query] values are percent-decoded with `+` = space.
 */
data class HttpRequest(
    val method: String,
    val rawTarget: String,
    val path: String,
    val query: Map<String, String>,
    private val headers: Map<String, String>,
) {
    fun header(name: String): String? = headers[name.lowercase()]

    fun queryParam(name: String): String? = query[name]

    val isHead: Boolean get() = method == "HEAD"

    companion object {
        fun of(method: String, path: String, query: Map<String, String> = emptyMap(), headers: Map<String, String> = emptyMap()): HttpRequest =
            HttpRequest(method, path, path, query, headers.mapKeys { it.key.lowercase() })
    }
}
