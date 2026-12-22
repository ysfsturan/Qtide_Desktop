package com.qtide.desktop.python

import java.io.File

/**
 * Splits Hiro's Apple Music state directory into device identity files and session data.
 * Mirrors the Android app's `AppleSessionFiles`: signing out removes only session/token files
 * and keeps the local device identity so the next sign-in reuses the same Apple device slot.
 */
internal object AppleSessionFiles {
    private val identityNames = setOf("device.json", "identity.json", "store-identity.json", "adi.pb")
    private val adiName = Regex("^adi-[0-9a-fA-F]{8}\\.pb$")

    fun isDeviceIdentity(name: String): Boolean =
        name in identityNames || name.startsWith("device.json.bak-") || adiName.matches(name)

    /** Deletes every entry under [dir] except the device identity files; returns entries removed. */
    fun clearSession(dir: File): Int {
        val entries = dir.listFiles() ?: return 0
        var removed = 0
        for (entry in entries) {
            if (entry.isFile && isDeviceIdentity(entry.name)) continue
            val ok = runCatching {
                if (entry.isDirectory) entry.deleteRecursively() else entry.delete()
            }.getOrDefault(false)
            if (ok) removed++
        }
        return removed
    }
}
