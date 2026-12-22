package com.qtide.core.sources.apple

import com.qtide.core.model.Quality
import java.io.File

/** Result status of a Hiro store sign-in attempt (`login` in `qtide_apple.py`). */
enum class AppleLoginStatus { OK, NEEDS_TWO_FACTOR, BAD_TWO_FACTOR, FAILED }

/**
 * Outcome of one sign-in step. [country] is the upper-case storefront country (e.g. `US`)
 * when [status] is [AppleLoginStatus.OK]; [reason] classifies failures (`device_limit`,
 * `storage`, `network`, `rejected`). [message] is a short diagnostic and never contains
 * the password or 2FA code.
 */
data class AppleLoginResult(
    val status: AppleLoginStatus,
    val country: String = "",
    val reason: String = "",
    val message: String = "",
)

/** Non-secret persisted session state. */
data class AppleSessionInfo(
    val signedIn: Boolean,
    val country: String = "",
    val storefront: String = "",
)

/** One catalogue song returned by the AMP search. */
data class AppleCandidate(
    val id: String,
    val title: String,
    val artist: String = "",
    val album: String = "",
    val durationMs: Long? = null,
    val isrc: String? = null,
    val artworkUrl: String? = null,
    /** True when AMP marks the song explicit, false when clean, null when unrated. */
    val explicit: Boolean? = null,
    val atmos: Boolean = false,
    /** `DOLBY_ATMOS`, `HI_RES_LOSSLESS`, `LOSSLESS` or null (lossy only). */
    val audioQuality: String? = null,
)

/** Result of a completed Hiro download written to the requested target file. */
data class AppleDownloadResult(
    val output: String,
    val codec: String? = null,
    val sampleRate: Int? = null,
    val bitDepth: Int? = null,
    val durationMs: Long? = null,
    val bytes: Long = 0,
    /** Non-secret phase breakdown for diagnostics, e.g. `total=… setup=… segments=…`. */
    val timings: String? = null,
)

/**
 * One Apple device associated with the signed-in account for playback/downloads. No
 * device GUID is exposed to the UI; [index] is the 1-based remote slot position re-checked
 * when unbinding.
 */
data class AppleDeviceSlot(
    val index: Int,
    val deviceName: String = "",
    val productName: String = "",
    val registerDate: String = "",
    val removable: Boolean = true,
    val daysRemaining: String? = null,
    /** True when the slot matches this app's local device identity (never unbound here). */
    val currentDevice: Boolean = false,
)

/** Remote Apple device-slot listing: [slots] and the account [limit] (10 slots). */
data class AppleDeviceSlots(
    val slots: List<AppleDeviceSlot> = emptyList(),
    val limit: Int = 10,
    val atLimit: Boolean = false,
)

/**
 * Failure raised by an [AppleEngine]: [code] is `signed_out` (no/expired session),
 * `bad_request` (invalid id/path), `device_limit` (Apple device slot limit, 3058) or
 * `upstream_error` (Hiro/Apple failure). Device-slot calls may also report `reauth`,
 * `network`, `locked` (unbind cooldown) or `current_device`.
 */
class AppleException(val code: String, message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Bridge between [AppleClient] and the embedded Hiro runtime (`qtide_apple.py` through
 * Chaquopy in the app, fakes in core tests). Implementations block and throw
 * [AppleException] for the error codes above; they never log credentials.
 */
interface AppleEngine {
    fun sessionInfo(): AppleSessionInfo

    /** One login attempt with the account e-mail, password and optional 2FA code. */
    fun login(email: String, password: String, code: String = ""): AppleLoginResult

    /** Drops the persisted Hiro session and cached AMP tokens; the device identity is kept. */
    fun signOut()

    fun search(query: String, limit: Int = 20): List<AppleCandidate>

    /**
     * Lists the Apple devices associated with the signed-in account so old slots can be
     * removed when playback reports the device slot limit (3058).
     */
    fun deviceSlots(): AppleDeviceSlots

    /** Unbinds the remote Apple device slot at [index] (chosen and confirmed by the user). */
    fun unbindDeviceSlot(index: Int)

    /**
     * Downloads one track into [target] (the cache `.part` file) using the given tier and
     * Atmos preference. Deletes [target] before throwing on failure.
     */
    fun download(trackId: String, quality: Quality, atmos: Boolean, target: File): AppleDownloadResult
}
