package com.qtide.desktop.data

import com.qtide.core.model.SecretSource
import com.sun.jna.platform.win32.Crypt32Util
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Base64
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap

/** Names of the encrypted values kept in the desktop secret store; single source is core [SecretSource]. */
object SecretNames {
    const val DEEZER_ARL = SecretSource.DEEZER_ARL
    const val QOBUZ_USER_TOKEN = SecretSource.QOBUZ_USER_TOKEN
    const val QOBUZ_APP_PAIR = SecretSource.QOBUZ_APP_PAIR
    const val TIDAL_REFRESH_TOKEN = SecretSource.TIDAL_REFRESH_TOKEN
    const val AMAZON_CREDENTIALS = SecretSource.AMAZON_CREDENTIALS

    /** Every known secret name, in export order. */
    val ALL: List<String> = listOf(
        DEEZER_ARL,
        QOBUZ_USER_TOKEN,
        QOBUZ_APP_PAIR,
        TIDAL_REFRESH_TOKEN,
        AMAZON_CREDENTIALS,
    )
}

/**
 * Encrypted secret storage. The Android build uses an Android Keystore AES-256-GCM key; on
 * Windows the same contract is implemented by [DpapiSecretStore] (Windows DPAPI, user scope).
 */
interface SecretStore {
    fun put(name: String, value: String): Boolean

    /** Returns null when absent or undecryptable (key lost / restored backup → re-sign-in required). */
    fun get(name: String): String?

    fun remove(name: String)

    fun clearAll()

    fun has(name: String): Boolean

    /** Decrypted values of the present [SecretNames.ALL] entries. */
    fun snapshot(): Map<String, String>

    /** Replaces every stored secret with [values] in one write; a failure leaves the old values untouched. */
    fun replaceAll(values: Map<String, String>): Boolean
}

/** In-memory store used by demo mode and unit tests. */
class MemorySecretStore : SecretStore {
    private val values = ConcurrentHashMap<String, String>()

    override fun put(name: String, value: String): Boolean {
        values[name] = value
        return true
    }

    override fun get(name: String): String? = values[name]

    override fun remove(name: String) {
        values.remove(name)
    }

    override fun clearAll() = values.clear()

    override fun has(name: String): Boolean = values.containsKey(name)

    override fun snapshot(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (name in SecretNames.ALL) values[name]?.let { out[name] = it }
        return out
    }

    override fun replaceAll(values: Map<String, String>): Boolean {
        this.values.clear()
        for (name in SecretNames.ALL) {
            val value = values[name]?.takeIf { it.isNotEmpty() } ?: continue
            this.values[name] = value
        }
        return true
    }
}

/**
 * Secrets sealed with Windows DPAPI (`CryptProtectData` / `CryptUnprotectData`, user scope),
 * the Windows counterpart of the Android Keystore key:
 *  - the ciphertext can only be decrypted by the same Windows user on this machine, so a
 *    copied `secrets.dat` is useless on another account or PC;
 *  - every value is stored as `name \0 value` inside the DPAPI blob and the name is checked
 *    again on read, so entries cannot be swapped between names;
 *  - the file lives at `%APPDATA%\Qtide\secrets.dat` as base64 blobs (one `name=blob` line
 *    each), never logged. If DPAPI is unavailable the write fails cleanly (like a Keystore
 *    failure on Android) and the UI asks the user to sign in again.
 */
class DpapiSecretStore(private val file: File) : SecretStore {
    private val lock = Any()
    private val values = Properties()

    init {
        load()
    }

    private fun load() {
        if (!file.isFile) return
        runCatching { FileInputStream(file).use { values.load(it) } }
    }

    private fun saveLocked(): Boolean = runCatching {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(tmp).use { values.store(it, "Qtide encrypted secrets (Windows DPAPI)") }
        try {
            java.nio.file.Files.move(
                tmp.toPath(), file.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (e: Exception) {
            java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
        true
    }.getOrDefault(false)

    override fun put(name: String, value: String): Boolean = synchronized(lock) {
        val sealed = seal(name, value) ?: return false
        values.setProperty(name, Base64.getEncoder().encodeToString(sealed))
        if (!saveLocked()) {
            values.remove(name)
            return false
        }
        true
    }

    override fun get(name: String): String? = synchronized(lock) {
        val stored = values.getProperty(name) ?: return null
        val blob = runCatching { Base64.getDecoder().decode(stored) }.getOrNull() ?: return null
        open(name, blob)
    }

    override fun remove(name: String) = synchronized(lock) {
        if (values.remove(name) != null) saveLocked()
        Unit
    }

    override fun clearAll() = synchronized(lock) {
        values.clear()
        saveLocked()
        Unit
    }

    override fun has(name: String): Boolean = synchronized(lock) { values.containsKey(name) }

    override fun snapshot(): Map<String, String> = synchronized(lock) {
        val out = LinkedHashMap<String, String>()
        for (name in SecretNames.ALL) get(name)?.let { out[name] = it }
        out
    }

    override fun replaceAll(values: Map<String, String>): Boolean = synchronized(lock) {
        val next = Properties()
        for (name in SecretNames.ALL) {
            val value = values[name]?.takeIf { it.isNotEmpty() } ?: continue
            val sealed = seal(name, value) ?: return false
            next.setProperty(name, Base64.getEncoder().encodeToString(sealed))
        }
        val previous = Properties()
        previous.putAll(this.values)
        this.values.clear()
        this.values.putAll(next)
        if (!saveLocked()) {
            this.values.clear()
            this.values.putAll(previous)
            return false
        }
        true
    }

    private fun seal(name: String, value: String): ByteArray? = runCatching {
        Crypt32Util.cryptProtectData(payload(name, value))
    }.getOrNull()

    private fun open(name: String, blob: ByteArray): String? = runCatching {
        val raw = Crypt32Util.cryptUnprotectData(blob)
        val separator = raw.indexOf(0.toByte())
        if (separator <= 0) return null
        val storedName = String(raw, 0, separator, Charsets.UTF_8)
        if (storedName != name) return null
        String(raw, separator + 1, raw.size - separator - 1, Charsets.UTF_8)
    }.getOrNull()

    private fun payload(name: String, value: String): ByteArray {
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        val valueBytes = value.toByteArray(Charsets.UTF_8)
        return ByteArray(nameBytes.size + 1 + valueBytes.size).also { out ->
            System.arraycopy(nameBytes, 0, out, 0, nameBytes.size)
            out[nameBytes.size] = 0
            System.arraycopy(valueBytes, 0, out, nameBytes.size + 1, valueBytes.size)
        }
    }

    private fun ByteArray.indexOf(byte: Byte): Int {
        for (i in indices) if (this[i] == byte) return i
        return -1
    }
}
