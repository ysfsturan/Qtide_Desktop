package com.qtide.desktop.python

import com.qtide.core.sources.amazon.AmazonAccount
import com.qtide.core.sources.amazon.AmazonCandidate
import com.qtide.core.sources.amazon.AmazonCountry
import com.qtide.core.sources.amazon.AmazonDownloadResult
import com.qtide.core.sources.amazon.AmazonEngine
import com.qtide.core.sources.amazon.AmazonException
import com.qtide.core.sources.amazon.AmazonLoginStart
import com.qtide.core.sources.amazon.AmazonStream
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.io.File

/**
 * [AmazonEngine] backed by the Python Amazon Music runtime (`qtide_amazon.py` +
 * `qtide_amazon_api.py`, `qtide_amazon_wv.py`, `qtide_amazon_remux.py`, `qtide_amazon_media.py`)
 * running in a CPython process. The Windows counterpart of the app's `ChaquopyAmazonEngine`:
 * same JSON contract, same locking, credentials still owned by the encrypted secret store.
 */
class PythonAmazonEngine(
    private val bridge: () -> PythonBridgeProcess,
    private val onFailure: (String) -> Unit = {},
) : AmazonEngine {
    private val lock = Any()

    /** Downloads get their own monitor so a long license + download never blocks search. */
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
            throw AmazonException(UPSTREAM_ERROR, e.message ?: "Amazin bridge failure", e)
        }
        return parseBridgeObject(raw) ?: throw AmazonException(UPSTREAM_ERROR, "invalid Amazin bridge response")
    }

    private fun ensureNoError(doc: JsonObject) {
        val error = doc.str("error") ?: return
        throw AmazonException(error, doc.str("message").orEmpty())
    }

    override fun countries(): List<AmazonCountry> {
        val doc = call("countries")
        ensureNoError(doc)
        val rows = doc["countries"] as? JsonArray ?: return emptyList()
        val out = ArrayList<AmazonCountry>(rows.size)
        for (element in rows) {
            val row = element as? JsonObject ?: continue
            val code = row.str("code") ?: continue
            out += AmazonCountry(
                code = code.uppercase(),
                name = row.str("name").orEmpty(),
                region = row.str("region").orEmpty(),
            )
        }
        return out
    }

    override fun loginStart(country: String): AmazonLoginStart {
        val doc = call("login_start", country)
        ensureNoError(doc)
        val url = doc.str("url") ?: throw AmazonException(UPSTREAM_ERROR, "Amazin sign-in URL unavailable")
        return AmazonLoginStart(
            url = url,
            country = doc.str("country").orEmpty(),
            region = doc.str("region").orEmpty(),
        )
    }

    override fun loginCancel() {
        // Nothing can be pending before the Python runtime ever started.
        if (!process.isStarted) return
        try {
            call("login_cancel")
        } catch (_: AmazonException) {
            // No pending browser sign-in to drop.
        }
    }

    override fun loginFinish(callbackUrl: String): AmazonAccount {
        val doc = call("login_finish", callbackUrl)
        ensureNoError(doc)
        return accountFrom(doc)
    }

    override fun accountInfo(credentials: String): AmazonAccount {
        val doc = call("account_info", credentials)
        ensureNoError(doc)
        return accountFrom(doc)
    }

    override fun signOut() {
        // Never start Python just to sign out: without a running interpreter there is no
        // in-process session or manifest cache to clear.
        if (!process.isStarted) return
        try {
            call("sign_out")
        } catch (_: AmazonException) {
            // Best effort; the Kotlin side already removed the stored credentials.
        }
    }

    override fun search(credentials: String, query: String, tier: String, limit: Int): List<AmazonCandidate> {
        val doc = call("search", credentials, query, tier, limit)
        ensureNoError(doc)
        val rows = doc["tracks"] as? JsonArray ?: return emptyList()
        val out = ArrayList<AmazonCandidate>(rows.size)
        for (element in rows) {
            val row = element as? JsonObject ?: continue
            val id = row.str("id") ?: continue
            out += AmazonCandidate(
                id = id.uppercase(),
                title = row.str("title").orEmpty(),
                artist = row.str("artist").orEmpty(),
                album = row.str("album").orEmpty(),
                durationSec = row.doubleOrNull("duration"),
                artworkUrl = row.str("artworkURL"),
                explicit = row.boolOrNull("explicit"),
                format = row.str("format"),
                audioQuality = row.str("audioQuality"),
            )
        }
        return out
    }

    override fun prepare(
        credentials: String,
        trackId: String,
        tier: String,
        atmos: Boolean,
        nativeFile: Boolean,
    ): AmazonStream {
        val doc = call("prepare", credentials, trackId, tier, atmos, nativeFile)
        ensureNoError(doc)
        return streamFrom(doc)
    }

    override fun download(
        credentials: String,
        trackId: String,
        tier: String,
        atmos: Boolean,
        nativeFile: Boolean,
        target: File,
    ): AmazonDownloadResult {
        val doc = try {
            callDownload("download", credentials, trackId, tier, atmos, nativeFile, target.absolutePath)
        } catch (e: AmazonException) {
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
        return AmazonDownloadResult(
            output = doc.str("output").orEmpty(),
            bytes = doc.longOrNull("bytes") ?: 0L,
            timings = doc.str("timings"),
            stream = streamFrom(doc),
        )
    }

    private fun accountFrom(doc: JsonObject): AmazonAccount = AmazonAccount(
        name = doc.str("name").orEmpty(),
        country = doc.str("country").orEmpty(),
        region = doc.str("region").orEmpty(),
        tier = doc.str("tier").orEmpty(),
        plan = doc.str("plan").orEmpty(),
        credentials = doc.str("credentials").orEmpty(),
    )

    private fun streamFrom(doc: JsonObject): AmazonStream = AmazonStream(
        asin = doc.str("asin").orEmpty(),
        codec = doc.str("codec").orEmpty(),
        container = doc.str("container").orEmpty(),
        mime = doc.str("mime").orEmpty(),
        extension = doc.str("extension").orEmpty(),
        kind = doc.str("kind").orEmpty(),
        audioMode = doc.str("audio_mode").orEmpty(),
        requestedQuality = doc.str("requested_quality").orEmpty(),
        label = doc.str("label").orEmpty(),
        hasSpatial = doc.bool("has_spatial", false),
        sampleRate = doc.intOrNull("sample_rate"),
        bitDepth = doc.intOrNull("bit_depth"),
        bitrate = doc.intOrNull("bitrate"),
        trackType = doc.str("track_type"),
        mpdId = doc.str("mpd_id"),
    )

    private companion object {
        const val UPSTREAM_ERROR = "upstream_error"
        const val DEFAULT_TIMEOUT_MS = PythonBridgeProcess.DEFAULT_TIMEOUT_MS
        const val DOWNLOAD_TIMEOUT_MS = 30 * 60 * 1000L
    }
}
