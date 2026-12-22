package com.qtide.desktop

import com.qtide.core.model.Service
import com.qtide.desktop.data.DesktopSettings
import com.qtide.desktop.data.MemorySecretStore
import com.qtide.desktop.data.SecretNames
import com.qtide.desktop.data.StoredAccount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DesktopPlatformTest {
    @get:Rule
    val tmp = TemporaryFolder()

    // ---- DesktopPaths ------------------------------------------------------------------------

    @Test
    fun windowsPathsUseAppDataAndLocalAppData() {
        val paths = DesktopPaths.system(
            env = mapOf("APPDATA" to "C:\\Users\\ada\\AppData\\Roaming", "LOCALAPPDATA" to "C:\\Users\\ada\\AppData\\Local"),
            osName = "Windows 11",
            userHome = "C:\\Users\\ada",
        )
        assertEquals(File("C:\\Users\\ada\\AppData\\Roaming\\Qtide"), paths.dataDir)
        assertEquals(File("C:\\Users\\ada\\AppData\\Local\\Qtide\\cache"), paths.cacheDir)
        assertEquals(File(paths.dataDir, "settings.properties"), paths.settingsFile)
        assertEquals(File(paths.dataDir, "secrets.dat"), paths.secretsFile)
        assertEquals(File(paths.cacheDir, "audio"), paths.audioCacheDir)
        assertEquals(File(paths.dataDir, "apple_state"), paths.appleStateDir)
    }

    @Test
    fun environmentOverridesWin() {
        val paths = DesktopPaths.system(
            env = mapOf(
                "APPDATA" to "C:\\Roaming",
                "LOCALAPPDATA" to "C:\\Local",
                "QTIDE_DATA_DIR" to "D:\\portable\\data",
                "QTIDE_CACHE_DIR" to "D:\\portable\\cache",
            ),
            osName = "Windows 11",
        )
        assertEquals(File("D:\\portable\\data"), paths.dataDir)
        assertEquals(File("D:\\portable\\cache"), paths.cacheDir)
    }

    @Test
    fun nonWindowsFallsBackToXdgStyleDirectories() {
        val paths = DesktopPaths.system(env = emptyMap(), osName = "Linux", userHome = "/home/ada")
        assertEquals(File("/home/ada/.config/Qtide"), paths.dataDir)
        assertEquals(File("/home/ada/.cache/Qtide/cache"), paths.cacheDir)
    }

    // ---- DesktopSettings ---------------------------------------------------------------------

    @Test
    fun pathKeyIsStable32HexAndPersisted() {
        val file = File(tmp.root, "settings.properties")
        val settings = DesktopSettings(file)
        val key = settings.pathKey()
        assertTrue(Regex("[0-9a-f]{32}").matches(key))
        assertEquals(key, settings.pathKey())
        assertEquals(key, DesktopSettings(file).pathKey())
    }

    @Test
    fun portAndIdleValuesAreNormalized() {
        val settings = DesktopSettings(File(tmp.root, "settings.properties"))
        assertEquals(DesktopSettings.DEFAULT_PORT, settings.port)
        settings.serverPort = 80
        assertEquals(DesktopSettings.DEFAULT_PORT, settings.port)
        settings.serverPort = 9123
        assertEquals(9123, settings.port)
        assertEquals(30, settings.idleAutoStopMinutes)
        settings.idleAutoStopMinutes = 10
        assertEquals(10, settings.idleAutoStopMinutes)
        settings.idleAutoStopMinutes = 0
        assertEquals(0, settings.idleAutoStopMinutes)
        settings.idleAutoStopMinutes = 7
        assertEquals(30, settings.idleAutoStopMinutes)
        assertEquals("explicit_first", settings.explicitPolicy)
        settings.explicitPolicy = "clean_first"
        assertEquals("clean_first", settings.explicitPolicy)
        settings.language = "tr-TR"
        assertEquals("tr", settings.language)
        settings.language = "de"
        assertEquals("en", settings.language)
    }

    @Test
    fun accountsAndTidalPendingRoundTripAcrossInstances() {
        val file = File(tmp.root, "settings.properties")
        val settings = DesktopSettings(file)
        assertNull(settings.storedAccount(Service.DEEZER))
        settings.saveAccount(Service.DEEZER, StoredAccount("Qtide Deeza · Ada · HiFi · DE", "HiFi", "DE", "FLAC"))
        settings.saveTidalPending("dev", "USER", 1234L, 1000L, "https://link.tidal.com/abc")
        settings.targetMochy = false
        settings.lanSharingEnabled = true

        val reloaded = DesktopSettings(file)
        val account = reloaded.storedAccount(Service.DEEZER)!!
        assertEquals("Qtide Deeza · Ada · HiFi · DE", account.label)
        assertEquals("HiFi", account.plan)
        assertEquals("DE", account.country)
        assertEquals("FLAC", account.qualitySummary)
        assertEquals("dev", reloaded.tidalPending(DesktopSettings.TIDAL_DEVICE_CODE))
        assertEquals("USER", reloaded.tidalPending(DesktopSettings.TIDAL_USER_CODE))
        assertEquals(1234L, reloaded.tidalPendingLong(DesktopSettings.TIDAL_EXPIRES_AT))
        assertEquals("https://link.tidal.com/abc", reloaded.tidalPending(DesktopSettings.TIDAL_LINK))
        assertFalse(reloaded.targetMochy)
        assertTrue(reloaded.lanSharingEnabled)

        reloaded.clearAccount(Service.DEEZER)
        reloaded.clearTidalPending()
        assertNull(DesktopSettings(file).storedAccount(Service.DEEZER))
        assertNull(DesktopSettings(file).tidalPending(DesktopSettings.TIDAL_DEVICE_CODE))
    }

    // ---- DesktopLinks ------------------------------------------------------------------------

    @Test
    fun linksUseLoopbackWithoutLanSharingAndKeepTheAddonFormats() {
        assertEquals("127.0.0.1", DesktopLinks.host(lanSharing = false))
        val key = "0123456789abcdef0123456789abcdef"
        assertEquals("http://127.0.0.1:8765/$key/deezer", DesktopLinks.mochyLink(key, Service.DEEZER, 8765))
        assertEquals("http://127.0.0.1:8765/$key/bc/tidal", DesktopLinks.bitchordLink(key, Service.TIDAL, 8765))
        assertEquals("http://127.0.0.1:8765/$key/lw/apple", DesktopLinks.lastwaveLink(key, Service.APPLE, 8765))
        assertEquals("http://192.168.1.20:9000/$key/bc/qobuz", DesktopLinks.bitchordLink(key, Service.QOBUZ, 9000, "192.168.1.20"))
        val share = DesktopLinks.shareCode(DesktopLinks.bitchordLink(key, Service.QOBUZ, 8765))
        assertTrue(share.isNotEmpty())
        assertFalse(share.contains('='))
        assertFalse(share.contains('+'))
        assertFalse(share.contains('/'))
    }

    // ---- MemorySecretStore (demo mode) -------------------------------------------------------

    @Test
    fun memorySecretStoreKeepsKnownNamesOnly() {
        val store = MemorySecretStore()
        assertTrue(store.put(SecretNames.TIDAL_REFRESH_TOKEN, "refresh-abc"))
        store.put("unknown.name", "ignored-by-snapshot")
        assertEquals("refresh-abc", store.get(SecretNames.TIDAL_REFRESH_TOKEN))
        assertEquals(mapOf(SecretNames.TIDAL_REFRESH_TOKEN to "refresh-abc"), store.snapshot())
        assertTrue(store.replaceAll(mapOf(SecretNames.QOBUZ_USER_TOKEN to "qobuz-token")))
        assertNull(store.get(SecretNames.TIDAL_REFRESH_TOKEN))
        assertEquals("qobuz-token", store.get(SecretNames.QOBUZ_USER_TOKEN))
        store.remove(SecretNames.QOBUZ_USER_TOKEN)
        assertFalse(store.has(SecretNames.QOBUZ_USER_TOKEN))
        assertNotEquals(0, SecretNames.ALL.size)
    }
}
