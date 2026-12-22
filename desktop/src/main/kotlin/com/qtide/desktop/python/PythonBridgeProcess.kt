package com.qtide.desktop.python

import com.qtide.desktop.data.AppLog
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Raised when the Python bridge process cannot be started, dies, or reports an error. */
class BridgeException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * One CPython process hosting a bridge module (`qtide_apple` or `qtide_amazon`) behind the
 * JSON-lines stdio protocol implemented by `qtide_desktop_bridge.py`.
 *
 * This is the Windows replacement for Chaquopy's `Python.getModule(...).callAttr(...)`:
 * [call] sends `{"id", "fn", "args"}` and returns the JSON string the bridge function
 * produced. Calls block the caller (never the UI thread), are thread-safe, and the process
 * is started lazily on first use and restarted transparently if it exited.
 */
class PythonBridgeProcess(
    private val python: File,
    private val script: File,
    private val module: String,
    private val workDir: File,
    private val log: AppLog,
    private val tag: String,
) : AutoCloseable {
    private val json = Json { ignoreUnknownKeys = true }
    private val stateLock = Any()
    private val writeLock = Any()
    private val pending = ConcurrentHashMap<Long, CompletableFuture<JsonObject>>()
    private val nextId = AtomicLong(1)
    private val stderrTail = ArrayDeque<String>()
    private val pinged = AtomicBoolean(false)

    @Volatile
    private var process: Process? = null

    /** True once a bridge process was started (used by sign-out to avoid starting Python needlessly). */
    val isStarted: Boolean get() = process?.isAlive == true

    /**
     * Calls one bridge function and returns the JSON string it produced.
     * Throws [BridgeException] when Python is unavailable, the module failed to import,
     * the call timed out or the bridge function raised.
     */
    fun call(function: String, vararg args: Any?, timeoutMs: Long = DEFAULT_TIMEOUT_MS): String {
        val p = ensureProcess()
        if (pinged.compareAndSet(false, true)) {
            try {
                request(p, "__ping__", emptyArray(), PING_TIMEOUT_MS)
            } catch (e: BridgeException) {
                pinged.set(false)
                throw BridgeException("${e.message}${stderrSuffix()}", e)
            }
        }
        return request(p, function, args, timeoutMs)
    }

    private fun ensureProcess(): Process {
        synchronized(stateLock) {
            val current = process
            if (current != null && current.isAlive) return current
            pinged.set(false)
            val pb = ProcessBuilder(python.absolutePath, script.absolutePath, module)
                .directory(workDir)
            pb.environment()["PYTHONUTF8"] = "1"
            pb.environment()["PYTHONIOENCODING"] = "utf-8"
            pb.environment()["PYTHONUNBUFFERED"] = "1"
            val started = try {
                pb.start()
            } catch (e: IOException) {
                throw BridgeException("Could not start Python (${python.absolutePath}): ${e.message}", e)
            }
            process = started
            startReaders(started)
            log.info(tag, "Python runtime started (${python.name}, module $module, pid ${started.pid()})")
            return started
        }
    }

    private fun request(p: Process, fn: String, args: Array<out Any?>, timeoutMs: Long): String {
        val id = nextId.getAndIncrement()
        val payload = buildJsonObject {
            put("id", id)
            put("fn", fn)
            putJsonArray("args") { args.forEach { add(toJson(it)) } }
        }
        val future = CompletableFuture<JsonObject>()
        pending[id] = future
        try {
            synchronized(writeLock) {
                val out = p.outputStream
                out.write((payload.toString() + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
            }
        } catch (e: IOException) {
            pending.remove(id)
            throw BridgeException("Python bridge is not running: ${e.message}", e)
        }
        val response = try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            pending.remove(id)
            throw BridgeException("Python bridge call '$fn' timed out after ${timeoutMs / 1000}s")
        } catch (e: ExecutionException) {
            throw BridgeException(e.cause?.message ?: "Python bridge stopped", e.cause)
        } catch (e: InterruptedException) {
            pending.remove(id)
            Thread.currentThread().interrupt()
            throw BridgeException("Python bridge call '$fn' was interrupted", e)
        }
        if (response["ok"]?.jsonPrimitive?.booleanOrNull == true) {
            return response["result"]?.jsonPrimitive?.contentOrNull.orEmpty()
        }
        val error = response["error"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "unknown Python error" }
        throw BridgeException(error)
    }

    private fun toJson(value: Any?): JsonPrimitive = when (value) {
        null -> JsonNull
        is String -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        else -> JsonPrimitive(value.toString())
    }

    private fun startReaders(p: Process) {
        Thread({
            try {
                p.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (line in lines) {
                        if (line.isBlank()) continue
                        val obj = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
                        val id = obj["id"]?.jsonPrimitive?.longOrNull ?: continue
                        pending.remove(id)?.complete(obj)
                    }
                }
            } catch (_: Exception) {
                // Stream closed: handled by onProcessGone below.
            } finally {
                onProcessGone(p)
            }
        }, "qtide-python-$module-out").apply { isDaemon = true; start() }

        Thread({
            try {
                p.errorStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (line in lines) {
                        if (line.isBlank()) continue
                        synchronized(stderrTail) {
                            stderrTail.addLast(line.trim().take(400))
                            while (stderrTail.size > STDERR_TAIL) stderrTail.removeFirst()
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }, "qtide-python-$module-err").apply { isDaemon = true; start() }
    }

    private fun onProcessGone(p: Process) {
        synchronized(stateLock) {
            if (process === p) process = null
        }
        pinged.set(false)
        val code = runCatching { p.exitValue() }.getOrDefault(-1)
        val tail = stderrTail.lastOrNull { !it.contains("INFO") } ?: stderrTail.lastOrNull().orEmpty()
        val message = "Python runtime exited (code $code)" + if (tail.isNotBlank()) ": $tail" else ""
        val iterator = pending.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            iterator.remove()
            entry.value.completeExceptionally(BridgeException(message))
        }
        log.warn(tag, "Python runtime stopped (exit $code)")
    }

    private fun stderrSuffix(): String {
        val tail = synchronized(stderrTail) { stderrTail.takeLast(3).joinToString(" | ") }
        return if (tail.isBlank()) "" else " — $tail"
    }

    /** Stops the interpreter process (called on app exit). */
    override fun close() {
        val p = synchronized(stateLock) {
            val current = process
            process = null
            current
        } ?: return
        pinged.set(false)
        runCatching {
            p.destroy()
            if (!p.waitFor(2, TimeUnit.SECONDS)) p.destroyForcibly()
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 5 * 60 * 1000L
        const val PING_TIMEOUT_MS: Long = 60 * 1000L
        private const val STDERR_TAIL = 40
    }
}
