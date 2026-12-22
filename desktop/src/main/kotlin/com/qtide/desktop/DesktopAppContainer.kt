package com.qtide.desktop

import com.qtide.core.dummy.DummyBackend
import com.qtide.core.model.SecretSource
import com.qtide.core.model.Service
import com.qtide.core.model.ServiceBackend
import com.qtide.core.net.HttpClient
import com.qtide.core.net.OkHttpHttpClient
import com.qtide.core.server.ServerStats
import com.qtide.core.sources.amazon.AmazonClient
import com.qtide.core.sources.amazon.AmazonEngine
import com.qtide.core.sources.apple.AppleClient
import com.qtide.core.sources.apple.AppleEngine
import com.qtide.core.sources.deezer.DeezerClient
import com.qtide.core.sources.qobuz.QobuzClient
import com.qtide.core.sources.tidal.TidalClient
import com.qtide.desktop.data.AppLog
import com.qtide.desktop.data.DesktopSettings
import com.qtide.desktop.data.DpapiSecretStore
import com.qtide.desktop.data.MemorySecretStore
import com.qtide.desktop.data.SecretNames
import com.qtide.desktop.data.SecretStore
import com.qtide.desktop.python.AppleSessionFiles
import com.qtide.desktop.python.BridgeException
import com.qtide.desktop.python.PythonAmazonEngine
import com.qtide.desktop.python.PythonAppleEngine
import com.qtide.desktop.python.PythonBridgeProcess
import com.qtide.desktop.python.PythonRuntime
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Desktop counterpart of the Android app's `AppContainer`: settings, encrypted secrets,
 * masked log, Python runtime and the live service backends shared by the HTTP server.
 *
 * Platform differences handled here:
 *  - data/cache directories come from [DesktopPaths] (`%APPDATA%` / `%LOCALAPPDATA%`)
 *    instead of `Context.filesDir` / `Context.cacheDir`;
 *  - secrets are sealed with Windows DPAPI instead of an Android Keystore key;
 *  - Appel Music and Amazin Music engines run the same Python bridge modules in a CPython
 *    process instead of Chaquopy;
 *  - `--demo` swaps every backend for [DummyBackend] (embedded test tone) so the server and
 *    UI can be exercised without accounts or Python.
 */
class DesktopAppContainer(
    val paths: DesktopPaths,
    val demo: Boolean = false,
) {
    init {
        paths.ensure()
    }

    val settings: DesktopSettings = DesktopSettings(paths.settingsFile)
    val secrets: SecretStore = if (demo) MemorySecretStore() else DpapiSecretStore(paths.secretsFile)

    /** Live secret lookup for backends; sign-in/sign-out takes effect without restarting the server. */
    val secretSource: SecretSource = SecretSource { name -> secrets.get(name) }

    val log: AppLog = AppLog(
        file = paths.logFile,
        fileEnabled = { settings.logToFile },
    )

    val python: PythonRuntime = PythonRuntime(paths, log)
    private val processes = CopyOnWriteArrayList<PythonBridgeProcess>()

    /** Embedded Hiro runtime for Appel Music, run by CPython instead of Chaquopy. */
    val appleEngine: AppleEngine by lazy {
        PythonAppleEngine(paths.appleStateDir, { newProcess("qtide_apple", "apple") }) { message ->
            log.warn("apple", message)
        }
    }

    /** Amazin Music runtime (OAuth, catalogue, DASH, Widevine L3, decrypt/remux), run by CPython. */
    val amazonEngine: AmazonEngine by lazy {
        PythonAmazonEngine({ newProcess("qtide_amazon", "amazon") }) { message ->
            log.warn("amazon", message)
        }
    }

    private val http: HttpClient by lazy { OkHttpHttpClient() }

    /** Session-scoped server counters (uptime, requests, bytes sent, last request). */
    val serverStats: ServerStats = ServerStats(settings.pathKey())

    /** Live service clients shared by the HTTP server (and account verification). */
    val backends: Map<Service, ServiceBackend> by lazy {
        if (demo) {
            Service.entries.associateWith { DummyBackend(it) }
        } else {
            mapOf(
                Service.DEEZER to DeezerClient(secretSource, http),
                Service.QOBUZ to QobuzClient(secretSource, http),
                Service.TIDAL to TidalClient(secretSource, http),
                Service.APPLE to AppleClient(appleEngine),
                Service.AMAZON to AmazonClient(amazonEngine, secretSource),
            )
        }
    }

    init {
        // pathKey is never printed in logs/reports; register it as a literal secret.
        log.addLiteralSecret(settings.pathKey())
    }

    private fun newProcess(module: String, tag: String): PythonBridgeProcess {
        val status = python.probe()
        val exe = status.interpreter
            ?: throw BridgeException("Python 3 was not found (3.13 recommended). Install 64-bit Python or set QTIDE_PYTHON.")
        if (!status.ready) {
            throw BridgeException(
                "Python runtime is not ready (${status.detail}). Open Settings > Python runtime and press " +
                    "\"Set up Python environment\".",
            )
        }
        val script = python.bridgeScript()
        return PythonBridgeProcess(exe, script, module, script.parentFile ?: paths.cacheDir, log, tag)
            .also { processes += it }
    }

    /** Services the user is signed in to (used for the Add-ons tab and account verification). */
    fun connectedServices(): List<Service> = Service.entries.filter { svc ->
        if (svc == Service.APPLE) {
            settings.storedAccount(Service.APPLE) != null
        } else {
            val secretName = when (svc) {
                Service.DEEZER -> SecretNames.DEEZER_ARL
                Service.QOBUZ -> SecretNames.QOBUZ_USER_TOKEN
                Service.TIDAL -> SecretNames.TIDAL_REFRESH_TOKEN
                Service.AMAZON -> SecretNames.AMAZON_CREDENTIALS
                Service.APPLE -> ""
            }
            !secrets.get(secretName).isNullOrBlank()
        }
    }

    /** Stores a secret and registers its value with the log masker. */
    fun putSecret(name: String, value: String): Boolean {
        val ok = secrets.put(name, value)
        if (ok) log.addLiteralSecret(value)
        return ok
    }

    /** Removes stored session secrets, cached account labels and engine sessions for one service. */
    fun clearAccount(service: Service) {
        when (service) {
            Service.DEEZER -> secrets.remove(SecretNames.DEEZER_ARL)
            Service.QOBUZ -> {
                secrets.remove(SecretNames.QOBUZ_USER_TOKEN)
                secrets.remove(SecretNames.QOBUZ_APP_PAIR)
            }
            Service.TIDAL -> secrets.remove(SecretNames.TIDAL_REFRESH_TOKEN)
            Service.APPLE -> {
                runCatching { appleEngine.signOut() }
                // Even when the Python runtime is unavailable, drop Hiro's persisted session
                // while keeping the local device identity so a new sign-in reuses the slot.
                runCatching { AppleSessionFiles.clearSession(paths.appleStateDir) }
            }
            Service.AMAZON -> {
                secrets.remove(SecretNames.AMAZON_CREDENTIALS)
                runCatching { amazonEngine.signOut() }
            }
        }
        settings.clearAccount(service)
        log.info("account", "${service.slug}: account removed")
    }

    fun audioCacheDir(): File = paths.audioCacheDir

    fun audioCacheBytes(): Long {
        val files = paths.audioCacheDir.listFiles() ?: return 0L
        return files.sumOf { if (it.isFile) it.length() else 0L }
    }

    /** Deletes every file under the audio cache directory; returns the deleted file count. */
    fun clearAudioCache(): Int {
        val files = paths.audioCacheDir.listFiles() ?: return 0
        var removed = 0
        for (f in files) {
            if (f.isFile && f.delete()) removed++
        }
        return removed
    }

    /** Stops any running Python bridge processes (called on app exit). */
    fun close() {
        processes.forEach { it.close() }
        processes.clear()
    }
}
