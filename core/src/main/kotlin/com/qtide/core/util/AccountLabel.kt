package com.qtide.core.util

import com.qtide.core.model.AccountInfo
import com.qtide.core.model.Service

/**
 * One line for the account / module page: the service, then whoever and whatever plan it
 * could name ("Qtide Deeza · Name · Family · DE"). Empty or blank parts are skipped.
 */
object AccountLabel {
    const val SEPARATOR = " · "

    fun format(service: String, vararg parts: String?): String {
        val rest = parts.mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }.joinToString(SEPARATOR)
        return if (rest.isEmpty()) service else "$service$SEPARATOR$rest"
    }

    fun format(service: Service, vararg parts: String?): String = format(service.displayName, *parts)

    fun forAccount(service: Service, info: AccountInfo): String =
        format(service, info.displayName, info.plan, info.country)

    /** Service names cached in labels before 1.5.0 ("Qtide Qobuz · Ada"). */
    private val LEGACY_DISPLAY_NAMES: Map<Service, String> = mapOf(
        Service.DEEZER to "Qtide Deezer",
        Service.QOBUZ to "Qtide Qobuz",
        Service.TIDAL to "Qtide Tidal",
        Service.APPLE to "Qtide Apple Music",
        Service.AMAZON to "Qtide Amazon Music",
    )

    /**
     * Refreshes a label cached by an older version so its prefix is the current
     * [Service.displayName]: "Qtide Qobuz · Ada" becomes "Qtide Kobuz · Ada". Labels that do
     * not start with a legacy prefix are returned trimmed and unchanged.
     */
    fun refreshed(service: Service, label: String): String {
        val trimmed = label.trim()
        val legacy = LEGACY_DISPLAY_NAMES[service] ?: return trimmed
        if (legacy == service.displayName) return trimmed
        return when {
            trimmed == legacy -> service.displayName
            trimmed.startsWith("$legacy$SEPARATOR") -> service.displayName + trimmed.substring(legacy.length)
            else -> trimmed
        }
    }

    /** Masks an e-mail for display: `j***@example.com`. Non-e-mails are returned trimmed. */
    fun maskEmail(email: String): String {
        val trimmed = email.trim()
        val at = trimmed.indexOf('@')
        if (at <= 0) return trimmed
        return "${trimmed.first()}***${trimmed.substring(at)}"
    }
}
