package com.qtide.core.sources.deezer

/**
 * Tiny cookie jar for the three connect.deezer.com login calls. Deezer sets several
 * cookies beside `sid` (`dzr_uniq_id`, `_abck`, `bm_sz`, ...); every one of them has to be
 * carried to the next call or the bot protection may reject the login.
 *
 * Pure Kotlin so the parsing rules are unit-tested without Android/OkHttp. Cookie names are
 * stored lower-case; cookie values are kept verbatim (never logged).
 */
internal class DeezerCookieJar {
    private val cookies = LinkedHashMap<String, String>()

    /** Absorbs every `Set-Cookie` header value (also handles several cookies joined by `, `). */
    fun absorb(setCookieHeaders: Collection<String>) {
        for (header in setCookieHeaders) absorbJoined(header)
    }

    /** Absorbs one header value, which may contain several comma-joined cookies. */
    fun absorbJoined(header: String?) {
        if (header.isNullOrBlank()) return
        for (chunk in splitCookies(header)) {
            val pair = chunk.substringBefore(';').trim()
            val equals = pair.indexOf('=')
            if (equals <= 0) continue
            val name = pair.substring(0, equals).trim().lowercase()
            if (name.isEmpty() || name in ATTRIBUTES) continue
            val value = pair.substring(equals + 1).trim()
            if (value.isEmpty()) cookies.remove(name) else cookies[name] = value
        }
    }

    /** Case-insensitive `sid` lookup; null when no non-empty sid cookie was set. */
    fun sid(): String? = cookies["sid"]?.takeIf { it.isNotBlank() }

    /** Value of one cookie (lower-case name), for tests/diagnostics that do not print secrets. */
    fun has(name: String): Boolean = cookies.containsKey(name.lowercase())

    fun names(): Set<String> = cookies.keys.toSet()

    /** `name=value; name=value` for the `Cookie` request header; empty when jar is empty. */
    fun header(): String = cookies.entries.joinToString("; ") { (name, value) -> "$name=$value" }

    private fun splitCookies(joined: String): List<String> {
        val out = ArrayList<String>()
        var start = 0
        var i = 0
        while (i < joined.length) {
            if (joined[i] == ',') {
                var j = i + 1
                while (j < joined.length && joined[j] == ' ') j++
                if (looksLikeCookieStart(joined, j)) {
                    val part = joined.substring(start, i).trim()
                    if (part.isNotEmpty()) out += part
                    start = j
                    i = j
                    continue
                }
            }
            i++
        }
        val tail = joined.substring(start).trim()
        if (tail.isNotEmpty()) out += tail
        return out
    }

    /** True when `name=` starts at [from] (so an Expires `Wed, 21 Oct ...` comma is not a boundary). */
    private fun looksLikeCookieStart(text: String, from: Int): Boolean {
        var i = from
        while (i < text.length) {
            val ch = text[i]
            val allowed = ch.isLetterOrDigit() || ch in "-_!#$%&'*+.^`|~"
            if (ch == '=') return i > from
            if (!allowed) return false
            i++
        }
        return false
    }

    private companion object {
        val ATTRIBUTES = setOf(
            "path", "domain", "expires", "max-age", "samesite", "secure", "httponly",
            "partitioned", "priority", "version", "comment",
        )
    }
}
