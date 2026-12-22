package com.qtide.core.server

import com.qtide.core.model.Service
import com.qtide.core.model.StreamMeta
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Request counters accumulated for one service during the current server run. */
data class ServiceRequestStats(
    val requests: Long = 0L,
    val failed: Long = 0L,
    val bytesSent: Long = 0L,
    val lastRequestAt: Long = 0L,
)

/** Summary of the last finished request; never carries tokens, track ids or URLs. */
data class LastRequest(
    val at: Long,
    val serviceSlug: String?,
    val endpoint: String,
    val status: Int,
)

/**
 * What the server actually delivered on the most recent `/stream` for one service (the real
 * `StreamMeta` of the resolved stream, never the requested tier). Carries no tokens, track
 * ids or URLs.
 */
data class DeliveredStream(
    val service: Service,
    val quality: String?,
    val format: String?,
    val bitDepth: Int?,
    val sampleRate: Int?,
    val at: Long,
) {
    /** Short human label, e.g. `24-bit · 192 kHz · FLAC`; falls back to the meta quality text. */
    fun label(): String {
        val parts = ArrayList<String>()
        if (bitDepth != null && bitDepth > 0) parts += "$bitDepth-bit"
        if (sampleRate != null && sampleRate > 0) {
            val khz = if (sampleRate % 1000 == 0) "${sampleRate / 1000}" else String.format(java.util.Locale.US, "%.1f", sampleRate / 1000.0)
            parts += "$khz kHz"
        }
        val codec = format?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        if (codec != null) parts += codec
        return if (parts.isEmpty()) quality?.takeIf { it.isNotBlank() } ?: "" else parts.joinToString(" · ")
    }
}

/** Immutable view of the session server statistics shown on Home and Diagnostics. */
data class ServerStatsSnapshot(
    val startedAt: Long? = null,
    val totalRequests: Long = 0L,
    val activeRequests: Int = 0,
    val failedRequests: Long = 0L,
    val bytesSent: Long = 0L,
    val perService: Map<Service, ServiceRequestStats> = emptyMap(),
    val lastRequest: LastRequest? = null,
    /** Per service, the last stream this server run actually delivered. */
    val lastDelivered: Map<Service, DeliveredStream> = emptyMap(),
) {
    /** Time since the current server run started (0 when the server is not running). */
    fun uptimeMs(now: Long = System.currentTimeMillis()): Long =
        startedAt?.let { (now - it).coerceAtLeast(0L) } ?: 0L
}

/**
 * Thread-safe, session-scoped server statistics: uptime, totals, active/failed requests,
 * bytes sent, per-service breakdown and the last request. Updated from the request hooks of
 * [ProtocolService]; exposed as a [StateFlow] so Home and Diagnostics observe live values.
 */
class ServerStats(
    pathKey: String,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    @Volatile
    private var pathKey: String = pathKey
    private val lock = Any()
    private val _state = MutableStateFlow(ServerStatsSnapshot())

    val state: StateFlow<ServerStatsSnapshot> = _state

    private var startedAt: Long? = null
    private var total = 0L
    private var active = 0
    private var failed = 0L
    private var bytes = 0L
    private val perService = LinkedHashMap<Service, ServiceRequestStats>()
    private var last: LastRequest? = null
    private val lastDelivered = LinkedHashMap<Service, DeliveredStream>()

    /** Updates the route root prefix after a backup restore replaced the link key. */
    fun updatePathKey(key: String) {
        pathKey = key
    }

    /** Marks a server start: uptime restarts and counters are cleared. */
    fun onServerStarted() = synchronized(lock) {
        startedAt = clock()
        total = 0L
        active = 0
        failed = 0L
        bytes = 0L
        perService.clear()
        last = null
        lastDelivered.clear()
        publishLocked()
    }

    /** Marks the server stopped; counters stay readable for the last run. */
    fun onServerStopped() = synchronized(lock) {
        startedAt = null
        active = 0
        publishLocked()
    }

    /** Clears request counters and the last request; uptime keeps running. */
    fun reset() = synchronized(lock) {
        total = 0L
        failed = 0L
        bytes = 0L
        perService.clear()
        last = null
        lastDelivered.clear()
        publishLocked()
    }

    /** Records the real quality of the stream most recently resolved for [service]. */
    fun recordDelivered(service: Service, meta: StreamMeta) = synchronized(lock) {
        lastDelivered[service] = DeliveredStream(
            service = service,
            quality = meta.quality,
            format = meta.format,
            bitDepth = meta.bitDepth,
            sampleRate = meta.sampleRate,
            at = clock(),
        )
        publishLocked()
    }

    fun requestStarted() = synchronized(lock) {
        active += 1
        publishLocked()
    }

    fun requestFinished() = synchronized(lock) {
        active = (active - 1).coerceAtLeast(0)
        publishLocked()
    }

    /**
     * Records one finished request. `/audio/<token>` paths are token-only, so the caller
     * passes [audioService] resolved from the token manager for per-service attribution.
     */
    fun record(
        req: HttpRequest,
        status: Int,
        bytesSent: Long?,
        audioService: Service? = null,
    ) = synchronized(lock) {
        val now = clock()
        val (service, endpoint) = classify(req.path, audioService)
        total += 1
        val isError = status >= 400
        if (isError) failed += 1
        val sent = (bytesSent ?: 0L).coerceAtLeast(0L)
        bytes += sent
        if (service != null) {
            val current = perService[service] ?: ServiceRequestStats()
            perService[service] = current.copy(
                requests = current.requests + 1,
                failed = current.failed + (if (isError) 1 else 0),
                bytesSent = current.bytesSent + sent,
                lastRequestAt = now,
            )
        }
        last = LastRequest(at = now, serviceSlug = service?.slug, endpoint = endpoint, status = status)
        publishLocked()
    }

    private fun classify(path: String, audioService: Service?): Pair<Service?, String> {
        val prefix = "/$pathKey/"
        val rest = if (path.startsWith(prefix)) path.substring(prefix.length) else path.trimStart('/')
        if (rest == "health") return null to "health"
        if (rest.startsWith("audio/")) return audioService to "audio"
        val body = when {
            rest.startsWith("bc/") -> rest.removePrefix("bc/")
            rest.startsWith("lw/") -> rest.removePrefix("lw/")
            else -> rest
        }
        val slash = body.indexOf('/')
        if (slash <= 0) return null to "other"
        val service = Service.fromSlug(body.substring(0, slash))
        val route = body.substring(slash + 1)
        val endpoint = when {
            route == "manifest.json" -> "manifest"
            route == "search" -> "search"
            route.startsWith("stream/") -> "stream"
            else -> "other"
        }
        return service to endpoint
    }

    private fun publishLocked() {
        _state.value = ServerStatsSnapshot(
            startedAt = startedAt,
            totalRequests = total,
            activeRequests = active,
            failedRequests = failed,
            bytesSent = bytes,
            perService = perService.toMap(),
            lastRequest = last,
            lastDelivered = lastDelivered.toMap(),
        )
    }
}
