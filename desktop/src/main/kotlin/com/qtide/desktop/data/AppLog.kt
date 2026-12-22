package com.qtide.desktop.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.Executors

enum class LogLevel { DEBUG, INFO, WARN, ERROR }

data class LogEntry(
    val timestampMs: Long,
    val level: LogLevel,
    val tag: String,
    val message: String,
) {
    /** Wall-clock `HH:mm:ss` of this entry. */
    fun time(): String = synchronized(TIME_FORMAT) { TIME_FORMAT.format(Date(timestampMs)) }

    /** `HH:mm:ss L TAG message`, e.g. `12:04:09 I http GET /***/deezer/search?q=... 200 0 4`. */
    fun format(): String = "${time()} ${level.name.first()} $tag $message"

    companion object {
        private val TIME_FORMAT = SimpleDateFormat("HH:mm:ss", Locale.US)
    }
}

/**
 * Masks secrets before anything reaches the log ring buffer or the optional log file:
 * media tokens in `/audio/<token>`, bearer values, password/token/arl query & JSON values,
 * and literal secrets registered at runtime (pathKey, ARL, refresh tokens...).
 * Same rules as the Android app's `LogMasker` so desktop logs are equally safe to share.
 */
object LogMasker {
    private val AUDIO_TOKEN = Regex("(audio/)[A-Za-z0-9_-]{22,43}")
    private val BEARER = Regex("(?i)Bearer\\s+[A-Za-z0-9._~+/=-]+")
    private val KEY_VALUE = Regex(
        "(?i)(\"?(?:access_token|refresh_token|user_?token|x-user-auth-token|token|arl|password|passwd|authorization|refresh)\"?)(\\s*[:=]\\s*)(\"?)([^\"\\s&,;}]+)\\3",
    )

    fun mask(text: String, literals: Collection<String> = emptyList()): String {
        var out = AUDIO_TOKEN.replace(text) { "${it.groupValues[1]}***" }
        out = BEARER.replace(out) { "***" }
        out = KEY_VALUE.replace(out) { m ->
            val quote = m.groupValues[3]
            "${m.groupValues[1]}${m.groupValues[2]}$quote***$quote"
        }
        for (literal in literals) {
            if (literal.length >= MIN_LITERAL_LENGTH) out = out.replace(literal, "***")
        }
        return out
    }

    private const val MIN_LITERAL_LENGTH = 8
}

/**
 * In-memory masked log ring buffer (max 500 lines) plus an optional rotated file sink
 * (`%APPDATA%\Qtide\logs\qtide.log` + `.1`, max 1 MB each). Pure JVM.
 */
class AppLog(
    private val maxEntries: Int = 500,
    private val now: () -> Long = System::currentTimeMillis,
    private val file: File? = null,
    private val fileEnabled: () -> Boolean = { false },
    private val fileExecutor: Executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "qtide-log").apply { isDaemon = true }
    },
) {
    private val lock = Any()
    private val fileLock = Any()
    private val buffer = ArrayDeque<LogEntry>()
    private val literals = CopyOnWriteArrayList<String>()
    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())

    /** Snapshot list of retained entries, oldest first. */
    val entries: StateFlow<List<LogEntry>> = _entries

    /** Registers a literal secret (pathKey, ARL, tokens) that is replaced by `***` in every line. */
    fun addLiteralSecret(value: String?) {
        if (value.isNullOrEmpty() || value.length < MIN_LITERAL_LENGTH) return
        if (!literals.contains(value)) literals.add(value)
    }

    fun log(level: LogLevel, tag: String, message: String) {
        val masked = LogMasker.mask(message, literals)
        val entry = LogEntry(now(), level, tag, masked)
        synchronized(lock) {
            buffer.addLast(entry)
            while (buffer.size > maxEntries) buffer.removeFirst()
            _entries.value = buffer.toList()
        }
        appendToFile(entry)
    }

    fun debug(tag: String, message: String) = log(LogLevel.DEBUG, tag, message)
    fun info(tag: String, message: String) = log(LogLevel.INFO, tag, message)
    fun warn(tag: String, message: String) = log(LogLevel.WARN, tag, message)
    fun error(tag: String, message: String) = log(LogLevel.ERROR, tag, message)

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _entries.value = emptyList()
        }
        val target = file ?: return
        runCatching {
            fileExecutor.execute {
                synchronized(fileLock) {
                    runCatching { target.delete() }
                    runCatching { File(target.parentFile, target.name + ".1").delete() }
                }
            }
        }
    }

    fun snapshot(): List<LogEntry> = synchronized(lock) { buffer.toList() }

    fun formatAll(): String = snapshot().joinToString("\n") { it.format() }

    private fun appendToFile(entry: LogEntry) {
        val target = file ?: return
        if (!fileEnabled()) return
        val line = entry.format() + "\n"
        runCatching {
            fileExecutor.execute {
                synchronized(fileLock) {
                    runCatching {
                        target.parentFile?.mkdirs()
                        if (target.length() >= MAX_FILE_BYTES) {
                            val rotated = File(target.parentFile, target.name + ".1")
                            if (rotated.exists()) rotated.delete()
                            target.renameTo(rotated)
                        }
                        FileOutputStream(target, true).use { it.write(line.toByteArray(Charsets.UTF_8)) }
                    }
                }
            }
        }
    }

    companion object {
        private const val MIN_LITERAL_LENGTH = 8
        const val MAX_FILE_BYTES: Long = 1024L * 1024L
    }
}
