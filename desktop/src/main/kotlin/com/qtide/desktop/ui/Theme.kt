package com.qtide.desktop.ui

import com.formdev.flatlaf.FlatDarkLaf
import com.formdev.flatlaf.FlatLaf
import com.formdev.flatlaf.FlatLightLaf
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import java.awt.Color
import javax.swing.UIManager

/**
 * Look and feel for the Windows control panel: FlatLaf light/dark themes plus a small set of
 * `Qtide.*` colour keys the panels read. "System" follows the Windows
 * `AppsUseLightTheme` registry value (HKCU\...\Themes\Personalize) through JNA.
 */
object Theme {
    val ACCENT: Color = Color(0x2F6BFF)
    val ACCENT_HOVER: Color = Color(0x4A80FF)
    val ACCENT_PRESSED: Color = Color(0x1F55D6)
    val OK: Color = Color(0x1E9E5A)
    val WARN: Color = Color(0xD9822B)
    val ERROR: Color = Color(0xD64545)

    @Volatile
    var dark: Boolean = false
        private set

    /** True when Windows is set to dark app mode; defaults to light when the key is absent. */
    fun systemPrefersDark(): Boolean = runCatching {
        Advapi32Util.registryGetIntValue(
            WinReg.HKEY_CURRENT_USER,
            "Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize",
            "AppsUseLightTheme",
        ) == 0
    }.getOrDefault(false)

    /** Installs FlatLaf for `system`, `light` or `dark` and refreshes the `Qtide.*` colour keys. */
    fun install(mode: String) {
        dark = when (mode) {
            "dark" -> true
            "light" -> false
            else -> systemPrefersDark()
        }
        UIManager.put("Component.arc", 10)
        UIManager.put("Button.arc", 10)
        UIManager.put("TextComponent.arc", 8)
        UIManager.put("Component.accentColor", ACCENT)
        UIManager.put("Component.focusWidth", 1)
        UIManager.put("Component.innerFocusWidth", 1)
        UIManager.put("ScrollBar.showButtons", false)
        UIManager.put("ScrollBar.width", 12)
        FlatLaf.setup(if (dark) FlatDarkLaf() else FlatLightLaf())
        UIManager.put("Qtide.sidebar", if (dark) Color(0x1B1D21) else Color(0xF3F4F6))
        UIManager.put("Qtide.card", if (dark) Color(0x2E3136) else Color(0xFFFFFF))
        UIManager.put("Qtide.page", if (dark) Color(0x222428) else Color(0xF6F7F9))
        UIManager.put("Qtide.border", if (dark) Color(0x3C4046) else Color(0xE2E5EA))
        UIManager.put("Qtide.muted", if (dark) Color(0x9AA0A6) else Color(0x6B7280))
        UIManager.put("Qtide.navSelected", if (dark) Color(0x30343A) else Color(0xE4E9F5))
        UIManager.put("Qtide.navSelectedText", if (dark) Color(0xFFFFFF) else Color(0x1B3A8F))
    }

    /** Applies a theme to every open window; panels that cached colours should be rebuilt. */
    fun apply(mode: String) {
        install(mode)
        FlatLaf.updateUI()
    }

    fun color(key: String): Color = UIManager.getColor(key) ?: Color.GRAY
}
