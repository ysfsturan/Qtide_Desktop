package com.qtide.desktop

import com.qtide.desktop.data.DpapiSecretStore
import com.qtide.desktop.data.SecretNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Windows DPAPI round-trip for the encrypted secret store. Skipped on non-Windows hosts
 * (there DPAPI is unavailable and the store fails closed, like a Keystore failure on Android).
 */
class DpapiSecretStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun requireWindows() {
        assumeTrue("Windows DPAPI test", System.getProperty("os.name").orEmpty().startsWith("Windows"))
    }

    @Test
    fun secretsRoundTripThroughDpapiAndSurviveRestart() {
        requireWindows()
        val file = File(tmp.root, "secrets.dat")
        val store = DpapiSecretStore(file)
        assertTrue(store.put(SecretNames.DEEZER_ARL, "arl-secret-value-1234567890"))
        assertTrue(store.put(SecretNames.TIDAL_REFRESH_TOKEN, "tidal-refresh-token"))
        assertEquals("arl-secret-value-1234567890", store.get(SecretNames.DEEZER_ARL))
        assertEquals("tidal-refresh-token", store.get(SecretNames.TIDAL_REFRESH_TOKEN))

        // The file must not contain plaintext, and a fresh instance decrypts the same values.
        val raw = file.readText()
        assertFalse(raw.contains("arl-secret-value"))
        assertFalse(raw.contains("tidal-refresh-token"))
        val reloaded = DpapiSecretStore(file)
        assertEquals("arl-secret-value-1234567890", reloaded.get(SecretNames.DEEZER_ARL))
        assertEquals("tidal-refresh-token", reloaded.get(SecretNames.TIDAL_REFRESH_TOKEN))

        reloaded.remove(SecretNames.DEEZER_ARL)
        assertNull(reloaded.get(SecretNames.DEEZER_ARL))
        assertNull(DpapiSecretStore(file).get(SecretNames.DEEZER_ARL))
        assertEquals("tidal-refresh-token", reloaded.get(SecretNames.TIDAL_REFRESH_TOKEN))
    }

    @Test
    fun replaceAllAndClearAllKeepStoreConsistent() {
        requireWindows()
        val file = File(tmp.root, "secrets.dat")
        val store = DpapiSecretStore(file)
        store.put(SecretNames.DEEZER_ARL, "old-arl")
        val snapshot = store.snapshot()
        assertEquals(mapOf(SecretNames.DEEZER_ARL to "old-arl"), snapshot)

        assertTrue(
            store.replaceAll(
                mapOf(
                    SecretNames.QOBUZ_USER_TOKEN to "qobuz-token",
                    SecretNames.AMAZON_CREDENTIALS to "{\"refresh_token\":\"r\"}",
                ),
            ),
        )
        assertNull(store.get(SecretNames.DEEZER_ARL))
        assertEquals("qobuz-token", store.get(SecretNames.QOBUZ_USER_TOKEN))
        assertEquals("{\"refresh_token\":\"r\"}", DpapiSecretStore(file).get(SecretNames.AMAZON_CREDENTIALS))

        store.clearAll()
        assertTrue(store.snapshot().isEmpty())
        assertTrue(DpapiSecretStore(file).snapshot().isEmpty())
    }

    @Test
    fun tamperedBlobIsRejectedNotThrown() {
        requireWindows()
        val file = File(tmp.root, "secrets.dat")
        val store = DpapiSecretStore(file)
        assertTrue(store.put(SecretNames.DEEZER_ARL, "arl-secret-value"))
        // Swap the ciphertext of one entry into another entry's slot: DPAPI opens it, the
        // embedded name check must reject it.
        val lines = file.readLines().toMutableList()
        val value = lines.first { it.startsWith("${SecretNames.DEEZER_ARL}=") }.substringAfter('=')
        val tampered = lines.map { if (it.startsWith("${SecretNames.QOBUZ_USER_TOKEN}=")) "${SecretNames.QOBUZ_USER_TOKEN}=$value" else it }
        file.writeText(tampered.joinToString("\n"))
        val reloaded = DpapiSecretStore(file)
        assertNull(reloaded.get(SecretNames.QOBUZ_USER_TOKEN))
        assertEquals("arl-secret-value", reloaded.get(SecretNames.DEEZER_ARL))
    }
}
