package com.qtide.desktop.python

import com.qtide.core.model.Quality
import com.qtide.core.sources.apple.AppleCandidate
import com.qtide.core.sources.apple.AppleDeviceSlot
import com.qtide.core.sources.apple.AppleDeviceSlots
import com.qtide.core.sources.apple.AppleDownloadResult
import com.qtide.core.sources.apple.AppleEngine
import com.qtide.core.sources.apple.AppleException
import com.qtide.core.sources.apple.AppleLoginResult
import com.qtide.core.sources.apple.AppleLoginStatus
import com.qtide.core.sources.apple.AppleSessionInfo
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.io.File

/**
 * [AppleEngine] backed by the vendored Hiro runtime running in a CPython process
 * (`qtide_apple.py` + `hiro/` + `kotone/`, the same unmodified sources the Android app
 * ships through Chaquopy). The Windows counterpart of the app's `ChaquopyAppleEngine`:
 * same JSON contract, same locking (downloads get their own monitor so a long fill never
 * blocks search or session calls), same lazy start and credential-free error mapping.
 */
class PythonAppleEngine(
    private val stateDir: File,
    private val bridge: () -> PythonBridgeProcess,
    private val onFailure: (String) -> Unit = {},
) : AppleEngine {
    private val lock = Any()

    /** Downloads get their own monitor so a long streaming fill never blocks search or session calls. */
    private val downloadLock = Any()
    private val process: PythonBridgeProcess by lazy { bridge() }

    private fun call(function: String, vararg args: Any?): JsonObject = synchronized(lock) {
        invoke(function, *args)
    }

    private fun callDownload(function: String, vararg args: Any?): JsonObject = synchronized(downloadLock) {
        invoke(function, *args, timeoutMs = DOWNLOAD_TIMEOUT_MS)
    }

    private fun invoke(function: String, vararg args: Any?, timeoutMs: Long = DEFAULT_TIMEOUT_MS): JsonObject {
        val raw = try {
            process.call(function, *args, timeoutMs = timeoutMs)
        } catch (e: BridgeException) {
            throw AppleException(UPSTREAM_ERROR, e.message ?: "Hiro bridge failure", e)
        }
        return parseBridgeObject(raw) ?: throw AppleException(UPSTREAM_ERROR, "invalid Hiro bridge response")
    }

    private fun ensureNoError(doc: JsonObject) {
        val error = doc.str("error") ?: return
        throw AppleException(error, doc.str("message").orEmpty())
    }

    override fun sessionInfo(): AppleSessionInfo {
        val doc = call("session_info", stateDir.absolutePath)
        return AppleSessionInfo(
            signedIn = doc.bool("signed_in", false),
            country = doc.str("country").orEmpty(),
            storefront = doc.str("storefront").orEmpty(),
        )
    }

    override fun login(email: String, password: String, code: String): AppleLoginResult {
        val doc = call("login", stateDir.absolutePath, email, password, code)
        val status = when (doc.str("status")?.lowercase()) {
            "ok" -> AppleLoginStatus.OK
            "needs_2fa" -> AppleLoginStatus.NEEDS_TWO_FACTOR
            "bad_2fa" -> AppleLoginStatus.BAD_TWO_FACTOR
            else -> AppleLoginStatus.FAILED
        }
        return AppleLoginResult(
            status = status,
            country = doc.str("country").orEmpty(),
            reason = doc.str("reason").orEmpty(),
            message = doc.str("message").orEmpty(),
        )
    }

    override fun signOut() {
        // Never start Python just to sign out: without a running interpreter there is no
        // in-process token cache, so clearing the session files is enough.
        if (!process.isStarted) {
            AppleSessionFiles.clearSession(stateDir)
            return
        }
        try {
            call("sign_out", stateDir.absolutePath)
        } catch (e: AppleException) {
            AppleSessionFiles.clearSession(stateDir)
        }
    }

    override fun deviceSlots(): AppleDeviceSlots {
        val doc = try {
            call("device_slots", stateDir.absolutePath)
        } catch (e: AppleException) {
            onFailure("device slots failed [${e.code}]")
            throw e
        }
        val error = doc.str("error")
        if (error != null) {
            val message = doc.str("message").orEmpty()
            onFailure("device slots failed [$error]: $message")
            throw AppleException(error, message)
        }
        val rows = doc["slots"] as? JsonArray ?: return AppleDeviceSlots(emptyList())
        val out = ArrayList<AppleDeviceSlot>(rows.size)
        for ((i, element) in rows.withIndex()) {
            val row = element as? JsonObject ?: continue
            val position = row.intOrNull("index") ?: (i + 1)
            out += AppleDeviceSlot(
                index = position,
                deviceName = row.str("device_name").orEmpty(),
                productName = row.str("product_name").orEmpty(),
                registerDate = row.str("register_date").orEmpty(),
                removable = row.boolOrNull("removable") ?: !row.bool("unlink_disabled", false),
                daysRemaining = row.str("days_remaining"),
                currentDevice = row.bool("is_current_device", false),
            )
        }
        return AppleDeviceSlots(
            slots = out,
            limit = doc.intOrNull("limit") ?: 10,
            atLimit = doc.bool("at_limit", false),
        )
    }

    override fun unbindDeviceSlot(index: Int) {
        val doc = call("unbind_device_slot", stateDir.absolutePath, index)
        val error = doc.str("error")
        if (error != null) {
            val message = doc.str("message").orEmpty()
            onFailure("unbind device slot $index failed [$error]: $message")
            throw AppleException(error, message)
        }
        if (!doc.bool("removed", false)) {
            onFailure("unbind device slot $index was not confirmed")
            throw AppleException(UPSTREAM_ERROR, "unbind was not confirmed")
        }
    }

    override fun search(query: String, limit: Int): List<AppleCandidate> {
        val doc = call("search", stateDir.absolutePath, query, limit)
        ensureNoError(doc)
        val rows = doc["results"] as? JsonArray ?: return emptyList()
        val out = ArrayList<AppleCandidate>(rows.size)
        for (element in rows) {
            val row = element as? JsonObject ?: continue
            val id = row.str("id") ?: continue
            out += AppleCandidate(
                id = id,
                title = row.str("title").orEmpty(),
                artist = row.str("artist").orEmpty(),
                album = row.str("album").orEmpty(),
                durationMs = row.longOrNull("duration_ms"),
                isrc = row.str("isrc"),
                artworkUrl = row.str("artwork_url"),
                explicit = row.boolOrNull("explicit"),
                atmos = row.bool("atmos", false),
                audioQuality = row.str("audio_quality"),
            )
        }
        return out
    }

    override fun download(trackId: String, quality: Quality, atmos: Boolean, target: File): AppleDownloadResult {
        val doc = try {
            callDownload("download", stateDir.absolutePath, trackId, quality.name.lowercase(), atmos, target.absolutePath)
        } catch (e: AppleException) {
            onFailure("download $trackId failed [${e.code}]: ${e.message.orEmpty()}")
            runCatching { target.delete() }
            throw e
        }
        if (doc.str("error") != null) {
            val code = doc.str("error").orEmpty()
            val message = doc.str("message").orEmpty()
            onFailure("download $trackId failed [$code]: $message")
            runCatching { target.delete() }
            ensureNoError(doc)
        }
        return AppleDownloadResult(
            output = doc.str("output").orEmpty(),
            codec = doc.str("codec"),
            sampleRate = doc.intOrNull("sample_rate"),
            bitDepth = doc.intOrNull("bit_depth"),
            durationMs = doc.longOrNull("duration_ms"),
            bytes = doc.longOrNull("bytes") ?: 0L,
            timings = doc.str("timings"),
        )
    }

    private companion object {
        const val UPSTREAM_ERROR = "upstream_error"
        const val DEFAULT_TIMEOUT_MS = PythonBridgeProcess.DEFAULT_TIMEOUT_MS
        const val DOWNLOAD_TIMEOUT_MS = 30 * 60 * 1000L
    }
}
