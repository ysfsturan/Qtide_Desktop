package com.qtide.core.server

import com.qtide.core.model.Service
import com.qtide.core.model.ServiceBackend
import com.qtide.core.net.HttpClient
import com.qtide.core.net.OkHttpHttpClient
import com.qtide.core.search.ExplicitPolicy
import com.qtide.core.util.QtideVersion

/**
 * Maps `/<pathKey>/...` routes to the handlers in [Handlers].
 * The `/bc/` prefix selects the BitChord manifest flags and auth gate; `/lw/` selects the
 * LastWave manifest and quality/atmos vocabulary (never the BitChord gate or flags).
 * Mochy routes never require auth and `/audio` is always token-only.
 */
class Router(
    private val pathKey: String,
    /** Port advertised in absolute media URLs (8765 in production, bound port in tests). */
    port: Int,
    backends: (Service) -> ServiceBackend?,
    tokens: TokenManager,
    cache: AudioCache,
    jobs: DownloadJobs,
    httpClient: HttpClient = OkHttpHttpClient(),
    jobAwaitMs: Long = Handlers.DEFAULT_JOB_AWAIT_MS,
    private val bitchordAuthEnabled: Boolean = false,
    version: String = QtideVersion.MANIFEST,
    /** Phase 8 hook: return null to allow, or a ready 401/503 response to reject a `/bc` search/stream call. */
    private val bitChordAuthVerifier: ((HttpRequest) -> HttpResponse?)? = null,
    /** Live flag for the app (SettingsStore); when set it wins over [bitchordAuthEnabled]. */
    private val bitchordAuthEnabledLive: (() -> Boolean)? = null,
    /** Live explicit/clean ordering policy from the app (SettingsStore). */
    private val explicitPolicy: (() -> ExplicitPolicy)? = null,
    /** Optional diagnostic sink for cache-fill results (served format/codec/bytes, failures). */
    private val fillLogger: ((String) -> Unit)? = null,
    /** Live app language ("en"/"tr") for the root add-on links page. */
    private val language: () -> String = { "en" },
    /** Session stats: the real delivered stream of every `/stream` is recorded here. */
    stats: ServerStats? = null,
    handlers: Handlers? = null,
) {
    private val prefix = "/$pathKey/"

    /** Real protocol handlers (health / manifest / search / stream / audio). */
    val handlers: Handlers = handlers ?: Handlers(
        pathKey = pathKey,
        port = port,
        backends = backends,
        tokens = tokens,
        cache = cache,
        jobs = jobs,
        httpClient = httpClient,
        jobAwaitMs = jobAwaitMs,
        version = version,
        explicitPolicy = explicitPolicy ?: { ExplicitPolicy.DEFAULT },
        fillLogger = fillLogger,
        stats = stats,
    )

    fun handle(req: HttpRequest): HttpResponse {
        if (req.method != "GET" && req.method != "HEAD") {
            return HttpResponse.error(405, "method_not_allowed", mapOf("Allow" to "GET, HEAD"))
        }
        val path = req.path
        // Public landing page (no path key): lists every add-on link so a browser on the LAN
        // can grab them. Host validation still applies; the links use the validated Host.
        if (path == "/" || path == "/index.html") return handlers.linksPage(req, language())
        if (!path.startsWith(prefix)) return HttpResponse.error(404, "not_found")
        val rest = path.substring(prefix.length)

        if (rest == "health") return handlers.health()
        if (rest.startsWith("icon/")) return HttpResponse.error(404, "not_found")
        if (rest.startsWith("audio/")) return handlers.audio(req, rest.removePrefix("audio/"))

        val lastWave = rest.startsWith("lw/")
        val bitChord = !lastWave && rest.startsWith("bc/")
        val serviceAndRoute = when {
            lastWave -> rest.removePrefix("lw/")
            bitChord -> rest.removePrefix("bc/")
            else -> rest
        }
        val slash = serviceAndRoute.indexOf('/')
        if (slash <= 0) return HttpResponse.error(404, "not_found")
        val slug = serviceAndRoute.substring(0, slash)
        val route = serviceAndRoute.substring(slash + 1)
        val service = Service.fromSlug(slug) ?: return HttpResponse.error(404, "not_found")

        return when {
            route == "manifest.json" -> {
                val authed = bitChord && authEnabled() && bitChordAuthVerified()
                handlers.manifest(service, bitChord, authed, lastWave)
            }
            route == "search" -> {
                if (bitChord) authGate(req)?.let { return it }
                handlers.search(req, service, lastWave)
            }
            route.startsWith("stream/") -> {
                if (bitChord) authGate(req)?.let { return it }
                handlers.stream(req, service, route.removePrefix("stream/"), lastWave)
            }
            else -> HttpResponse.error(404, "not_found")
        }
    }

    private fun authEnabled(): Boolean = bitchordAuthEnabledLive?.invoke() ?: bitchordAuthEnabled

    /** True when the BitChord manifest may advertise `bitchordAuth: true`. */
    private fun bitChordAuthVerified(): Boolean = bitChordAuthVerifier != null && authEnabled()

    private fun authGate(req: HttpRequest): HttpResponse? {
        if (!authEnabled()) return null
        val verifier = bitChordAuthVerifier ?: return null
        return verifier(req)
    }

    companion object {
        const val DEFAULT_JOB_AWAIT_MS: Long = Handlers.DEFAULT_JOB_AWAIT_MS
    }
}
