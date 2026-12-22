package com.qtide.desktop

import java.io.File

/**
 * Windows-friendly data locations for the desktop build.
 *
 * Android hands the app `Context.filesDir` / `Context.cacheDir`; on Windows the equivalent
 * split is:
 *  - user data (settings, encrypted secrets, logs, Hiro's Apple session, Python venv):
 *    `%APPDATA%\Qtide` (roaming profile, survives reboots and profile sync);
 *  - throwaway data (audio cache, extracted Python bridge sources):
 *    `%LOCALAPPDATA%\Qtide\cache`.
 *
 * `QTIDE_DATA_DIR` / `QTIDE_CACHE_DIR` override both locations (portable installs, tests).
 * On non-Windows systems the XDG-style `~/.config/Qtide` and `~/.cache/Qtide` are used so the
 * module still runs on other JVMs.
 */
class DesktopPaths(
    val dataDir: File,
    val cacheDir: File,
) {
    val logsDir: File get() = File(dataDir, "logs")
    val logFile: File get() = File(logsDir, "qtide.log")
    val settingsFile: File get() = File(dataDir, "settings.properties")
    val secretsFile: File get() = File(dataDir, "secrets.dat")
    val appleStateDir: File get() = File(dataDir, "apple_state")
    val pythonEnvDir: File get() = File(dataDir, "python-env")
    val pythonBundleDir: File get() = File(cacheDir, "python-bundle")
    val audioCacheDir: File get() = File(cacheDir, "audio")

    fun ensure() {
        dataDir.mkdirs()
        cacheDir.mkdirs()
        logsDir.mkdirs()
    }

    companion object {
        fun system(
            env: Map<String, String> = System.getenv(),
            osName: String = System.getProperty("os.name").orEmpty(),
            userHome: String = System.getProperty("user.home").orEmpty(),
        ): DesktopPaths {
            val windows = osName.startsWith("Windows", ignoreCase = true)
            val roaming = env["APPDATA"]?.takeIf { it.isNotBlank() }
                ?: File(userHome, if (windows) "AppData/Roaming" else ".config").path
            val local = env["LOCALAPPDATA"]?.takeIf { it.isNotBlank() }
                ?: File(userHome, if (windows) "AppData/Local" else ".cache").path
            val data = env["QTIDE_DATA_DIR"]?.takeIf { it.isNotBlank() }?.let { File(it) }
                ?: File(roaming, "Qtide")
            val cache = env["QTIDE_CACHE_DIR"]?.takeIf { it.isNotBlank() }?.let { File(it) }
                ?: File(local, "Qtide/cache")
            return DesktopPaths(data, cache)
        }
    }
}
