package com.qtide.desktop.data

import com.qtide.core.model.Service
import com.qtide.core.search.ExplicitPolicy
import com.qtide.core.util.AccountLabel
import com.qtide.core.util.Hash
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.SecureRandom
import java.util.Properties

/** Non-secret account label cached after a successful sign-in (cleared on sign-out). */
data class StoredAccount(
    val label: String,
    val plan: String? = null,
    val country: String? = null,
    val qualitySummary: String? = null,
)

/**
 * Persistent desktop settings, stored as a `java.util.Properties` file under
 * `%APPDATA%\Qtide\settings.properties` (no Windows registry writes, easy to back up or
 * delete). Keys, defaults and limits mirror the Android `SettingsStore` so both builds
 * describe the same server configuration. Secrets never live here — they go to the
 * DPAPI-encrypted [DpapiSecretStore].
 */
class DesktopSettings(private val file: File) {
    private val lock = Any()
    private val props = Properties()
    private val _revision = MutableStateFlow(0)

    /** Bumped after every write so UI state recomputes. */
    val revision: StateFlow<Int> = _revision

    init {
        load()
    }

    private fun load() {
        if (!file.isFile) return
        runCatching { FileInputStream(file).use { props.load(it) } }
    }

    private fun saveLocked() {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            FileOutputStream(tmp).use { props.store(it, "Qtide desktop settings") }
            replaceFile(tmp, file)
        }
    }

    /** Replaces [dst] with [src] in one step; Windows `File.renameTo` cannot overwrite. */
    private fun replaceFile(src: File, dst: File) {
        try {
            java.nio.file.Files.move(
                src.toPath(), dst.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (e: Exception) {
            java.nio.file.Files.move(src.toPath(), dst.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun edited(block: (Properties) -> Unit) {
        synchronized(lock) {
            block(props)
            saveLocked()
            _revision.value = _revision.value + 1
        }
    }

    private fun get(key: String): String? = synchronized(lock) { props.getProperty(key) }

    private fun put(key: String, value: String?) = edited { p ->
        if (value == null) p.remove(key) else p.setProperty(key, value)
    }

    private fun getInt(key: String, default: Int): Int = get(key)?.trim()?.toIntOrNull() ?: default

    private fun getBool(key: String, default: Boolean): Boolean = when (get(key)?.trim()?.lowercase()) {
        "true" -> true
        "false" -> false
        else -> default
    }

    /** 32 hex chars generated once on first access and kept forever (links depend on it). */
    fun pathKey(): String {
        synchronized(lock) {
            val existing = props.getProperty(KEY_PATH)
            if (existing != null && VALID_PATH_KEY.matches(existing)) return existing
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            val key = Hash.hex(bytes)
            props.setProperty(KEY_PATH, key)
            saveLocked()
            _revision.value = _revision.value + 1
            return key
        }
    }

    /** Local server port (default 8765); changing it rebinds on the next server restart. */
    var serverPort: Int
        get() = normalizePort(getInt(KEY_PORT, DEFAULT_PORT))
        set(value) = put(KEY_PORT, normalizePort(value).toString())

    val port: Int get() = serverPort

    /** Start the local server when the app opens (default on). */
    var serverAutostart: Boolean
        get() = getBool(KEY_AUTOSTART, true)
        set(value) = put(KEY_AUTOSTART, value.toString())

    /** True while the user wants the server running; cleared on explicit stop or idle auto-stop. */
    var serverShouldRun: Boolean
        get() = getBool(KEY_SERVER_SHOULD_RUN, false)
        set(value) = put(KEY_SERVER_SHOULD_RUN, value.toString())

    var cacheMaxMb: Int
        get() = getInt(KEY_CACHE_MB, DEFAULT_CACHE_MB).coerceIn(MIN_CACHE_MB, MAX_CACHE_MB)
        set(value) = put(KEY_CACHE_MB, value.coerceIn(MIN_CACHE_MB, MAX_CACHE_MB).toString())

    var cacheMaxFiles: Int
        get() = getInt(KEY_CACHE_FILES, DEFAULT_CACHE_FILES).coerceIn(MIN_CACHE_FILES, MAX_CACHE_FILES)
        set(value) = put(KEY_CACHE_FILES, value.coerceIn(MIN_CACHE_FILES, MAX_CACHE_FILES).toString())

    var logToFile: Boolean
        get() = getBool(KEY_LOG_TO_FILE, false)
        set(value) = put(KEY_LOG_TO_FILE, value.toString())

    /** Experimental BitChord addon auth gate (off by default). */
    var bitchordAuthEnabled: Boolean
        get() = getBool(KEY_BITCHORD_AUTH, false)
        set(value) = put(KEY_BITCHORD_AUTH, value.toString())

    /** App language: `en` (default) or `tr`. */
    var language: String
        get() = sanitizeLanguage(get("language"))
        set(value) = put("language", sanitizeLanguage(value))

    /** Appearance mode: `system`, `light` or `dark`. */
    var themeMode: String
        get() = get(KEY_THEME_MODE)?.takeIf { it == THEME_LIGHT || it == THEME_DARK } ?: THEME_SYSTEM
        set(value) = put(KEY_THEME_MODE, if (value == THEME_LIGHT || value == THEME_DARK) value else THEME_SYSTEM)

    /** Selected target app checkboxes (Mochy / BitChord / LastWave). */
    var targetMochy: Boolean
        get() = getBool(KEY_TARGET_MOCHY, true)
        set(value) = put(KEY_TARGET_MOCHY, value.toString())

    var targetBitchord: Boolean
        get() = getBool(KEY_TARGET_BITCHORD, true)
        set(value) = put(KEY_TARGET_BITCHORD, value.toString())

    var targetLastWave: Boolean
        get() = getBool(KEY_TARGET_LASTWAVE, true)
        set(value) = put(KEY_TARGET_LASTWAVE, value.toString())

    /** Explicit/clean ordering preference: explicit_first (default), clean_first or any. */
    var explicitPolicy: String
        get() = ExplicitPolicy.fromKey(get(KEY_EXPLICIT_POLICY)).key
        set(value) = put(KEY_EXPLICIT_POLICY, ExplicitPolicy.fromKey(value).key)

    /** LAN sharing (default off): binds 0.0.0.0 and accepts this PC's LAN IPv4 in the Host header. */
    var lanSharingEnabled: Boolean
        get() = getBool(KEY_LAN_SHARING, false)
        set(value) = put(KEY_LAN_SHARING, value.toString())

    /** Idle auto-stop for the running server, minutes; 0 = Never (default 30). */
    var idleAutoStopMinutes: Int
        get() = normalizeIdleAutoStopMinutes(getInt(KEY_IDLE_AUTO_STOP_MINUTES, DEFAULT_IDLE_AUTO_STOP_MINUTES))
        set(value) = put(KEY_IDLE_AUTO_STOP_MINUTES, normalizeIdleAutoStopMinutes(value).toString())

    fun storedAccount(service: Service): StoredAccount? {
        val label = get(accountKey(service, "label"))?.takeIf { it.isNotBlank() } ?: return null
        return StoredAccount(
            label = AccountLabel.refreshed(service, label),
            plan = get(accountKey(service, "plan")),
            country = get(accountKey(service, "country")),
            qualitySummary = get(accountKey(service, "quality")),
        )
    }

    fun saveAccount(service: Service, account: StoredAccount) = edited { p ->
        p.setProperty(accountKey(service, "label"), account.label)
        putOrRemove(p, accountKey(service, "plan"), account.plan)
        putOrRemove(p, accountKey(service, "country"), account.country)
        putOrRemove(p, accountKey(service, "quality"), account.qualitySummary)
    }

    fun clearAccount(service: Service) = edited { p ->
        p.remove(accountKey(service, "label"))
        p.remove(accountKey(service, "plan"))
        p.remove(accountKey(service, "country"))
        p.remove(accountKey(service, "quality"))
    }

    // ---- pending Tidal device login (non-secret, short-lived: keys tidal.pending.*) ----

    fun tidalPending(key: String): String? = get("$KEY_TIDAL_PENDING$key")

    fun tidalPendingLong(key: String): Long? = get("$KEY_TIDAL_PENDING$key")?.trim()?.toLongOrNull()

    fun saveTidalPending(
        deviceCode: String,
        userCode: String,
        expiresAt: Long,
        requestedAt: Long,
        link: String?,
    ) = edited { p ->
        p.setProperty("$KEY_TIDAL_PENDING$TIDAL_DEVICE_CODE", deviceCode)
        p.setProperty("$KEY_TIDAL_PENDING$TIDAL_USER_CODE", userCode)
        p.setProperty("$KEY_TIDAL_PENDING$TIDAL_EXPIRES_AT", expiresAt.toString())
        p.setProperty("$KEY_TIDAL_PENDING$TIDAL_REQUESTED_AT", requestedAt.toString())
        putOrRemove(p, "$KEY_TIDAL_PENDING$TIDAL_LINK", link)
    }

    fun clearTidalPending() = edited { p ->
        p.remove("$KEY_TIDAL_PENDING$TIDAL_DEVICE_CODE")
        p.remove("$KEY_TIDAL_PENDING$TIDAL_USER_CODE")
        p.remove("$KEY_TIDAL_PENDING$TIDAL_EXPIRES_AT")
        p.remove("$KEY_TIDAL_PENDING$TIDAL_REQUESTED_AT")
        p.remove("$KEY_TIDAL_PENDING$TIDAL_LINK")
    }

    private fun putOrRemove(p: Properties, key: String, value: String?) {
        if (value.isNullOrBlank()) p.remove(key) else p.setProperty(key, value)
    }

    private fun accountKey(service: Service, field: String) = "account.${service.slug}.$field"

    companion object {
        const val DEFAULT_PORT: Int = 8765
        const val MIN_PORT: Int = 1024
        const val MAX_PORT: Int = 65535
        const val DEFAULT_CACHE_MB: Int = 500
        const val MIN_CACHE_MB: Int = 100
        const val MAX_CACHE_MB: Int = 2000
        const val DEFAULT_CACHE_FILES: Int = 10
        const val MIN_CACHE_FILES: Int = 5
        const val MAX_CACHE_FILES: Int = 50
        const val DEFAULT_IDLE_AUTO_STOP_MINUTES: Int = 30
        val IDLE_AUTO_STOP_OPTIONS: List<Int> = listOf(5, 10, 15, 30, 60, 0)
        const val IDLE_AUTO_STOP_NEVER: Int = 0
        const val THEME_SYSTEM = "system"
        const val THEME_LIGHT = "light"
        const val THEME_DARK = "dark"

        fun normalizePort(value: Int): Int =
            if (value in MIN_PORT..MAX_PORT) value else DEFAULT_PORT

        fun normalizeIdleAutoStopMinutes(value: Int): Int =
            if (value in IDLE_AUTO_STOP_OPTIONS) value else DEFAULT_IDLE_AUTO_STOP_MINUTES

        fun sanitizeLanguage(raw: String?): String = when {
            raw == null -> "en"
            raw.equals("tr", ignoreCase = true) || raw.startsWith("tr", ignoreCase = true) -> "tr"
            else -> "en"
        }

        private const val KEY_PATH = "path_key"
        private const val KEY_AUTOSTART = "server_autostart"
        private const val KEY_PORT = "server_port"
        private const val KEY_SERVER_SHOULD_RUN = "server_should_run"
        private const val KEY_CACHE_MB = "cache_max_mb"
        private const val KEY_CACHE_FILES = "cache_max_files"
        private const val KEY_LOG_TO_FILE = "log_to_file"
        private const val KEY_BITCHORD_AUTH = "bitchord_auth_enabled"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_TARGET_MOCHY = "target_mochy"
        private const val KEY_TARGET_BITCHORD = "target_bitchord"
        private const val KEY_TARGET_LASTWAVE = "target_lastwave"
        private const val KEY_EXPLICIT_POLICY = "explicit_policy"
        private const val KEY_LAN_SHARING = "lan_sharing_enabled"
        private const val KEY_IDLE_AUTO_STOP_MINUTES = "idle_auto_stop_minutes"
        private const val KEY_TIDAL_PENDING = "tidal.pending."
        const val TIDAL_REQUESTED_AT = "deviceRequestedAt"
        const val TIDAL_DEVICE_CODE = "deviceCode"
        const val TIDAL_USER_CODE = "deviceUserCode"
        const val TIDAL_EXPIRES_AT = "deviceExpiresAt"
        const val TIDAL_LINK = "deviceLink"
        private val VALID_PATH_KEY = Regex("[0-9a-f]{32}")
    }
}
