package com.qtide.desktop.server

import com.qtide.core.auth.BitChordAddonAuth
import com.qtide.core.model.Service
import com.qtide.core.model.ServiceBackend
import com.qtide.core.net.HttpClient
import com.qtide.core.net.OkHttpHttpClient
import com.qtide.core.search.ExplicitPolicy
import com.qtide.core.server.AudioCache
import com.qtide.core.server.DownloadJobs
import com.qtide.core.server.HttpRequest
import com.qtide.core.server.IdleAutoStop
import com.qtide.core.server.LoopbackHttpServer
import com.qtide.core.server.RequestLogMasker
import com.qtide.core.server.Router
import com.qtide.core.server.ServerStats
import com.qtide.core.server.TokenManager
import com.qtide.desktop.DesktopAppContainer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.IOException
import java.net.BindException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

sealed interface ServerState {
    data object Stopped : ServerState
    data object Starting : ServerState
    data class Running(val port: Int) : ServerState
    data class PortBusy(val port: Int) : ServerState
    data class Error(val message: String) : ServerState
}

/**
 * Owns the core server objects for one server lifetime: token manager, audio cache,
 * download jobs, router and the loopback socket server. JVM twin of the Android app's
 * `ProtocolService` (the only Android dependency there was `Context.cacheDir`).
 */
class DesktopProtocol(
    val pathKey: String,
    val port: Int,
    backends: (Service) -> ServiceBackend?,
    val tokens: TokenManager = TokenManager(),
    val cache: AudioCache,
    val jobs: DownloadJobs = DownloadJobs(),
    httpClient: HttpClient = OkHttpHttpClient(),
    private val requestLogger: ((HttpRequest, Int, Long?, Long) -> Unit)? = null,
    private val onRequestStarted: () -> Unit = {},
    private val onRequestFinished: () -> Unit = {},
    private val bitchordAuthEnabled: () -> Boolean = { false },
    private val explicitPolicy: () -> ExplicitPolicy = { ExplicitPolicy.DEFAULT },
    private val stats: ServerStats? = null,
    private val bindHost: String = LOOPBACK_BIND_HOST,
    private val fillLogger: ((String) -> Unit)? = null,
    private val language: () -> String = { "en" },
    private val fallbackAttempts: Int = DEFAULT_FALLBACK_ATTEMPTS,
) {
    private val addonAuth = BitChordAddonAuth(httpClient)

    private val router = Router(
        pathKey = pathKey,
        port = port,
        backends = backends,
        tokens = tokens,
        cache = cache,
        jobs = jobs,
        httpClient = httpClient,
        bitChordAuthVerifier = { req -> addonAuth.verify(req) },
        bitchordAuthEnabledLive = bitchordAuthEnabled,
        explicitPolicy = explicitPolicy,
        fillLogger = fillLogger,
        language = language,
        stats = stats,
    )

    @Volatile
    private var server: LoopbackHttpServer? = null

    val isRunning: Boolean get() = server?.isRunning == true

    /** Port the server is actually listening on (configured port or the next free fallback port). */
    val actualPort: Int get() = server?.actualPort ?: port

    /** True while a cache download/decrypt job is still running (idle auto-stop must wait for it). */
    fun hasActiveDownloads(): Boolean = jobs.hasActiveJobs()

    /** Binds [bindHost]:[port] and starts accepting; throws BindException when every port is taken. */
    @Throws(IOException::class)
    @Synchronized
    fun start() {
        if (server != null) return
        val audioPrefix = "/$pathKey/audio/"
        val requestDone: (HttpRequest, Int, Long?, Long) -> Unit = { req, status, bytes, ms ->
            try {
                if (stats != null) {
                    val audioService = if (req.path.startsWith(audioPrefix)) {
                        val token = req.path.removePrefix(audioPrefix)
                            .substringBefore('/')
                            .substringBefore('.')
                        tokens.serviceOf(token)
                    } else {
                        null
                    }
                    stats.record(req, status, bytes, audioService)
                }
                requestLogger?.invoke(req, status, bytes, ms)
            } finally {
                stats?.requestFinished()
                onRequestFinished()
            }
        }
        val s = LoopbackHttpServer(
            host = bindHost,
            port = port,
            handler = { req ->
                onRequestStarted()
                stats?.requestStarted()
                router.handle(req)
            },
            requestLogger = requestDone,
            fallbackAttempts = fallbackAttempts,
        )
        s.start()
        server = s
        // Advertised media URLs must carry the port that was really bound after a fallback.
        router.handlers.updatePort(s.actualPort)
    }

    @Synchronized
    fun stop() {
        server?.stop()
        server = null
        tokens.clear()
        jobs.shutdownNow()
    }

    companion object {
        /** How many ports above the configured one the server tries before reporting PortBusy. */
        const val DEFAULT_FALLBACK_ATTEMPTS: Int = 16
        const val LOOPBACK_BIND_HOST = "127.0.0.1"
        const val LAN_BIND_HOST = "0.0.0.0"
    }
}

/**
 * Desktop twin of the Android `LocalServerService`: starts/stops/restarts the loopback HTTP
 * server, applies the idle auto-stop policy (same [IdleAutoStop] as Android), records masked
 * request lines into the app log and exposes the observable [state].
 *
 * Android-only pieces that have no desktop equivalent are simply absent: foreground-service
 * notification, wake lock and the watchdog/boot receivers — a desktop process keeps running
 * while its window is open, and closing the window stops the server.
 */
class DesktopServer(private val container: DesktopAppContainer) {
    private val _state = MutableStateFlow<ServerState>(ServerState.Stopped)

    /** Observable server state shared by the UI. */
    val state: StateFlow<ServerState> = _state

    @Volatile
    private var protocol: DesktopProtocol? = null

    @Volatile
    private var activeCache: AudioCache? = null

    private val activeRequests = AtomicInteger(0)
    private val idleAutoStop = IdleAutoStop()
    private val lock = Any()
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "qtide-idle").apply { isDaemon = true }
    }
    private var idleTask: java.util.concurrent.ScheduledFuture<*>? = null

    val isRunning: Boolean get() = protocol?.isRunning == true

    /** Port currently bound, or the configured port while stopped. */
    val actualPort: Int get() = protocol?.actualPort ?: container.settings.port

    fun start() {
        synchronized(lock) {
            val existing = protocol
            if (existing != null && existing.isRunning) {
                idleAutoStop.noteActivity()
                return
            }
            _state.value = ServerState.Starting
            val settings = container.settings
            val port = settings.port
            val pathKey = settings.pathKey()
            val lanSharing = settings.lanSharingEnabled
            val cache = AudioCache(
                dir = container.audioCacheDir(),
                maxBytes = settings.cacheMaxMb.toLong() * 1024L * 1024L,
                maxFiles = settings.cacheMaxFiles,
            )
            val p = DesktopProtocol(
                pathKey = pathKey,
                port = port,
                backends = { container.backends[it] },
                cache = cache,
                requestLogger = { req, status, bytes, ms ->
                    val line = RequestLogMasker.format(
                        method = req.method,
                        path = req.path,
                        query = req.query,
                        pathKey = pathKey,
                        status = status,
                        bytes = bytes,
                        ms = ms,
                    )
                    container.log.info("http", line)
                },
                onRequestStarted = {
                    idleAutoStop.noteActivity()
                    activeRequests.incrementAndGet()
                },
                onRequestFinished = {
                    activeRequests.decrementAndGet().coerceAtLeast(0)
                    idleAutoStop.noteActivity()
                },
                bitchordAuthEnabled = { settings.bitchordAuthEnabled },
                explicitPolicy = { ExplicitPolicy.fromKey(settings.explicitPolicy) },
                stats = container.serverStats,
                bindHost = if (lanSharing) DesktopProtocol.LAN_BIND_HOST else DesktopProtocol.LOOPBACK_BIND_HOST,
                fillLogger = { line -> container.log.info("fill", line) },
                language = { settings.language },
            )
            try {
                container.serverStats.onServerStarted()
                p.start()
                protocol = p
                activeCache = cache
                val actualPort = p.actualPort
                if (actualPort != port) {
                    container.log.warn("service", "port $port is in use; server moved to $actualPort")
                }
                _state.value = ServerState.Running(actualPort)
                idleAutoStop.noteActivity()
                startIdleWatch()
                container.log.info(
                    "service",
                    "server started on ${if (lanSharing) "0.0.0.0" else "127.0.0.1"}:$actualPort (LAN sharing ${if (lanSharing) "on" else "off"})",
                )
            } catch (e: BindException) {
                container.serverStats.onServerStopped()
                _state.value = ServerState.PortBusy(port)
                container.log.warn("service", "port $port is busy")
            } catch (e: Exception) {
                container.serverStats.onServerStopped()
                _state.value = ServerState.Error(e.javaClass.simpleName)
                settings.serverShouldRun = false
                container.log.error("service", "server failed to start: ${e.javaClass.simpleName}")
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            stopIdleWatch()
            protocol?.stop()
            protocol = null
            activeCache = null
            activeRequests.set(0)
            container.serverStats.onServerStopped()
            _state.value = ServerState.Stopped
        }
    }

    fun restart() {
        stop()
        start()
    }

    /** Applies changed cache limits to the running server without a restart. */
    fun updateCacheLimits() {
        activeCache?.updateLimits(
            maxBytes = container.settings.cacheMaxMb.toLong() * 1024L * 1024L,
            maxFiles = container.settings.cacheMaxFiles,
        )
    }

    /** Stops the server and the idle timer (called when the window closes). */
    fun shutdown() {
        stop()
        scheduler.shutdownNow()
    }

    // ---- idle auto-stop (LAN sharing on or off) --------------------------------------------

    private fun startIdleWatch() {
        idleTask?.cancel(false)
        idleTask = scheduler.scheduleWithFixedDelay({ checkIdle() }, IDLE_CHECK_SECONDS, IDLE_CHECK_SECONDS, TimeUnit.SECONDS)
    }

    private fun stopIdleWatch() {
        idleTask?.cancel(false)
        idleTask = null
    }

    private fun checkIdle() {
        val p = protocol ?: return
        if (!p.isRunning) return
        val timeoutMinutes = container.settings.idleAutoStopMinutes
        val active = activeRequests.get()
        val downloads = p.hasActiveDownloads()
        // A long transfer / download keeps the server alive and restarts the idle window when it ends.
        if (active > 0 || downloads) idleAutoStop.noteActivity()
        val stop = idleAutoStop.shouldStop(
            timeoutMinutes = timeoutMinutes,
            activeRequests = active,
            activeDownloads = downloads,
            wakeLockHeld = false,
        )
        if (stop) {
            container.log.info("service", "idle auto-stop after $timeoutMinutes min without requests")
            container.settings.serverShouldRun = false
            stop()
        }
    }

    private companion object {
        const val IDLE_CHECK_SECONDS = 15L
    }
}
