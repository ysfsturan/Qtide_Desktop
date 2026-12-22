package com.qtide.core.util

import com.qtide.core.model.AccountInfo
import com.qtide.core.model.Service
import org.junit.Assert.assertEquals
import org.junit.Test

class AccountLabelTest {

    @Test
    fun joinsServiceAndPresentPartsWithMiddleDot() {
        assertEquals(
            "Qtide Deeza · Ada · Family · TR",
            AccountLabel.format(Service.DEEZER, "Ada", "Family", "TR"),
        )
        assertEquals("Qtide Kobuz · Ada", AccountLabel.format(Service.QOBUZ, "Ada", null, "  "))
        assertEquals("Qtide Tydal", AccountLabel.format(Service.TIDAL, null, "", " "))
        assertEquals("Qtide Tydal · Bağlı", AccountLabel.forAccount(Service.TIDAL, AccountInfo(displayName = "Bağlı")))
    }

    @Test
    fun forAccountSkipsQualitySummaryAndBlankFields() {
        val info = AccountInfo(displayName = " j***@example.com ", plan = " Premium ", country = null, qualitySummary = "FLAC")
        assertEquals("Qtide Deeza · j***@example.com · Premium", info.labelFor(Service.DEEZER))
        assertEquals("Custom", AccountLabel.format("Custom", " ", null))
    }

    @Test
    fun refreshedSwapsLegacyServicePrefixForTheCurrentName() {
        assertEquals("Qtide Kobuz · Ada · Studio · TR", AccountLabel.refreshed(Service.QOBUZ, "Qtide Qobuz · Ada · Studio · TR"))
        assertEquals("Qtide Deeza · Ada", AccountLabel.refreshed(Service.DEEZER, " Qtide Deezer · Ada "))
        assertEquals("Qtide Tydal", AccountLabel.refreshed(Service.TIDAL, "Qtide Tidal"))
        assertEquals("Qtide Appel Music · TR", AccountLabel.refreshed(Service.APPLE, "Qtide Apple Music · TR"))
        assertEquals("Qtide Amazin Music · Ada", AccountLabel.refreshed(Service.AMAZON, "Qtide Amazon Music · Ada"))
        // Already current, unrelated or empty labels stay as they are.
        assertEquals("Qtide Kobuz · Ada", AccountLabel.refreshed(Service.QOBUZ, "Qtide Kobuz · Ada"))
        assertEquals("Custom", AccountLabel.refreshed(Service.QOBUZ, " Custom "))
        assertEquals("Qtide Qobuz", AccountLabel.refreshed(Service.DEEZER, "Qtide Qobuz"))
        assertEquals("", AccountLabel.refreshed(Service.QOBUZ, " "))
    }

    @Test
    fun maskEmailHidesLocalPartAndLeavesNonEmails() {
        assertEquals("j***@example.com", AccountLabel.maskEmail("john.doe@example.com"))
        assertEquals("a***@b.co", AccountLabel.maskEmail("  a@b.co "))
        assertEquals("no-email", AccountLabel.maskEmail("no-email"))
        assertEquals("", AccountLabel.maskEmail("  "))
        assertEquals("@example.com", AccountLabel.maskEmail("@example.com"))
    }
}
