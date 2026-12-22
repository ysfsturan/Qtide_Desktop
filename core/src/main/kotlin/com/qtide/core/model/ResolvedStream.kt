package com.qtide.core.model

/** What a backend returns for a stream request, before a media token is issued. */
sealed class ResolvedStream {
    /** File served from [com.qtide.core.server.AudioCache]; download job fills the cache if missing. */
    data class Cached(
        val cacheKey: String,
        val meta: StreamMeta,
    ) : ResolvedStream()

    /** Progressive passthrough of an upstream URL (Qobuz/Tidal). */
    data class Proxy(
        val upstreamUrl: String,
        val headers: Map<String, String> = emptyMap(),
        val meta: StreamMeta,
        /** Known total size when the backend already has it (optional; upstream length wins). */
        val sizeBytes: Long? = null,
    ) : ResolvedStream()

    /** DASH manifest served from memory at `<token>.mpd` (Tidal Hi-Res). */
    class Dash(
        val xml: ByteArray,
        val meta: StreamMeta,
        /** Original manifest URL; relative segment URLs are already resolved in [xml]. */
        val baseUrl: String? = null,
    ) : ResolvedStream()
}
