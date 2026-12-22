package com.qtide.core.server

/** Single-line masked request log sink (ring buffer lives in the app; tests use the default). */
fun interface ServerLogger {
    fun log(line: String)

    companion object {
        val NONE = ServerLogger { }
    }
}

object RequestLogMasker {
    /** Replaces the path root key and any media token with `***`. */
    fun maskPath(path: String, pathKey: String): String {
        var masked = path
        if (pathKey.isNotEmpty()) masked = masked.replace(pathKey, "***")
        masked = masked.replace(Regex("(audio/)[A-Za-z0-9_-]{22,43}"), "$1***")
        return masked
    }

    fun maskQuery(query: Map<String, String>): String {
        if (query.isEmpty()) return ""
        val sensitive = setOf("token", "arl", "access_token", "refresh_token", "password", "authorization")
        return query.entries.joinToString("&", prefix = "?") { (k, v) ->
            if (k.lowercase() in sensitive) "$k=***" else "$k=$v"
        }
    }

    fun format(method: String, path: String, query: Map<String, String>, pathKey: String, status: Int, bytes: Long?, ms: Long): String =
        "$method ${maskPath(path, pathKey)}${maskQuery(query)} $status ${bytes ?: 0} $ms"
}
