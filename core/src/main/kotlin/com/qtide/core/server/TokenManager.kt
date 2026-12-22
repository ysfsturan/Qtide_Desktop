package com.qtide.core.server

import com.qtide.core.model.MediaKind
import com.qtide.core.model.Quality
import com.qtide.core.model.Service
import com.qtide.core.model.StreamMeta
import com.qtide.core.util.UrlCodec
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/** Immutable view of a media grant. `expiresAtMs` only moves through [TokenManager.touch]/[TokenManager.lookup]. */
data class MediaGrant(
    val token: String,
    val service: Service,
    val trackId: String,
    val quality: Quality,
    val kind: MediaKind,
    val cacheKey: String? = null,
    val upstreamUrl: String? = null,
    val upstreamHeaders: Map<String, String> = emptyMap(),
    val dashXml: ByteArray? = null,
    /** Upstream URL behind each `/audio/<token>/d/<index>` route of a rewritten DASH manifest. */
    val dashSegments: List<String> = emptyList(),
    val contentType: String? = null,
    val sizeBytes: Long? = null,
    val meta: StreamMeta? = null,
    /** True when the caller asked for a native single-file download, not playback. */
    val nativeFile: Boolean = false,
    val createdAtMs: Long = 0,
    val expiresAtMs: Long = 0,
    val absoluteExpiresAtMs: Long = 0,
)

sealed interface TokenLookup {
    data class Found(val grant: MediaGrant) : TokenLookup
    data object Expired : TokenLookup
    data object NotFound : TokenLookup
}

/**
 * Issues random 32-char media tokens with a sliding 30-minute TTL and a 2-hour
 * absolute cap. Expired entries are dropped by periodic [cleanup].
 */
class TokenManager(
    private val clock: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val absoluteMs: Long = DEFAULT_ABSOLUTE_MS,
    private val maxTokens: Int = DEFAULT_MAX_TOKENS,
    private val random: SecureRandom = SecureRandom(),
) {
    private val grants = ConcurrentHashMap<String, MediaGrant>()

    @Volatile
    private var lastCleanupMs: Long = Long.MIN_VALUE

    fun issue(
        service: Service,
        trackId: String,
        quality: Quality,
        kind: MediaKind,
        cacheKey: String? = null,
        upstreamUrl: String? = null,
        upstreamHeaders: Map<String, String> = emptyMap(),
        dashXml: ByteArray? = null,
        contentType: String? = null,
        sizeBytes: Long? = null,
        meta: StreamMeta? = null,
        nativeFile: Boolean = false,
    ): MediaGrant {
        val now = clock()
        val token = newToken()
        val grant = MediaGrant(
            token = token,
            service = service,
            trackId = trackId,
            quality = quality,
            kind = kind,
            cacheKey = cacheKey,
            upstreamUrl = upstreamUrl,
            upstreamHeaders = upstreamHeaders,
            dashXml = dashXml,
            contentType = contentType,
            sizeBytes = sizeBytes,
            meta = meta,
            nativeFile = nativeFile,
            createdAtMs = now,
            expiresAtMs = minOf(now + ttlMs, now + absoluteMs),
            absoluteExpiresAtMs = now + absoluteMs,
        )
        grants[token] = grant
        if (grants.size > maxTokens) cleanup(now)
        maybeCleanup(now)
        return grant
    }

    /** Looks up a token, slides its TTL if still valid, and reports Expired vs NotFound. */
    fun lookup(token: String): TokenLookup {
        val now = clock()
        val g = grants[token] ?: return TokenLookup.NotFound
        if (now >= g.expiresAtMs || now >= g.absoluteExpiresAtMs) return TokenLookup.Expired
        val newExpiry = minOf(now + ttlMs, g.absoluteExpiresAtMs)
        val updated = if (newExpiry > g.expiresAtMs) g.copy(expiresAtMs = newExpiry) else g
        if (updated !== g) grants[token] = updated
        maybeCleanup(now)
        return TokenLookup.Found(updated)
    }

    /** Slides the TTL of a live token and returns the updated copy, or null if unknown/expired. */
    fun touch(token: String): MediaGrant? = when (val r = lookup(token)) {
        is TokenLookup.Found -> r.grant
        else -> null
    }

    /**
     * Replaces the upstream target of a live PROXY grant (after a 403/410 re-resolve)
     * without changing its token or expiry. Returns the updated copy, or null when the
     * token is unknown/expired/not a PROXY grant.
     */
    fun updateProxy(
        token: String,
        upstreamUrl: String,
        upstreamHeaders: Map<String, String>,
        contentType: String? = null,
    ): MediaGrant? {
        val now = clock()
        var updated: MediaGrant? = null
        grants.computeIfPresent(token) { _, g ->
            val expired = now >= g.expiresAtMs || now >= g.absoluteExpiresAtMs
            if (expired || g.kind != MediaKind.PROXY) {
                g
            } else {
                g.copy(
                    upstreamUrl = upstreamUrl,
                    upstreamHeaders = upstreamHeaders,
                    contentType = contentType ?: g.contentType,
                ).also { updated = it }
            }
        }
        return updated
    }

    /**
     * Replaces the rewritten manifest and segment map of a live DASH grant (used after the
     * token is issued, and after a 403/410 re-resolve refreshed the signed segment URLs)
     * without changing its token or expiry. Null when the token is unknown/expired/not DASH.
     */
    fun attachDash(token: String, xml: ByteArray, segments: List<String>): MediaGrant? {
        val now = clock()
        var updated: MediaGrant? = null
        grants.computeIfPresent(token) { _, g ->
            val expired = now >= g.expiresAtMs || now >= g.absoluteExpiresAtMs
            if (expired || g.kind != MediaKind.DASH_MANIFEST) {
                g
            } else {
                g.copy(dashXml = xml, dashSegments = segments).also { updated = it }
            }
        }
        return updated
    }

    /** Drops expired tokens and evicts the oldest ones above [maxTokens]. */
    fun cleanup(now: Long = clock()) {
        lastCleanupMs = now
        val it = grants.entries.iterator()
        while (it.hasNext()) {
            val g = it.next().value
            if (now >= g.expiresAtMs || now >= g.absoluteExpiresAtMs) it.remove()
        }
        if (grants.size > maxTokens) {
            val excess = grants.size - maxTokens
            grants.values.asSequence()
                .sortedWith(compareBy<MediaGrant> { it.createdAtMs }.thenBy { it.expiresAtMs })
                .take(excess)
                .map { it.token }
                .toList()
                .forEach { grants.remove(it) }
        }
    }

    /** Non-sliding lookup used only to attribute `/audio/` requests in [ServerStats]. */
    fun serviceOf(token: String): Service? = grants[token]?.service

    fun size(): Int = grants.size

    fun clear() = grants.clear()

    private fun maybeCleanup(now: Long) {
        val last = lastCleanupMs
        if (last == Long.MIN_VALUE || now - last >= CLEANUP_INTERVAL_MS || now < last) cleanup(now)
    }

    private fun newToken(): String {
        val bytes = ByteArray(24)
        while (true) {
            random.nextBytes(bytes)
            val token = UrlCodec.base64UrlNoPad(bytes)
            if (!grants.containsKey(token)) return token
        }
    }

    companion object {
        const val DEFAULT_TTL_MS: Long = 30L * 60 * 1000
        const val DEFAULT_ABSOLUTE_MS: Long = 2L * 60 * 60 * 1000
        const val DEFAULT_MAX_TOKENS: Int = 500
        const val CLEANUP_INTERVAL_MS: Long = 5L * 60 * 1000
        val TOKEN_REGEX = Regex("[A-Za-z0-9_-]{22,43}")
        fun isValidTokenFormat(token: String): Boolean = TOKEN_REGEX.matches(token)
    }
}
