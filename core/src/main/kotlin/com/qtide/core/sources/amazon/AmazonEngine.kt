package com.qtide.core.sources.amazon

import java.io.File

/** One Amazon Music marketplace the browser sign-in can target. */
data class AmazonCountry(
    val code: String,
    val name: String,
    val region: String = "",
)

/** Start of a browser OAuth sign-in: the URL to open in the in-app browser. */
data class AmazonLoginStart(
    val url: String,
    val country: String = "",
    val region: String = "",
)

/**
 * Non-secret account identity plus the credentials blob to store. [credentials] is the
 * JSON string Qtide keeps in the encrypted `amazon.credentials` secret and passes back to
 * every engine call; it is never logged or shown in the UI.
 */
data class AmazonAccount(
    val name: String = "",
    val country: String = "",
    val region: String = "",
    val tier: String = "",
    val plan: String = "",
    val credentials: String = "",
)

/** One catalogue track row returned by the Amazon Music search. */
data class AmazonCandidate(
    val id: String,
    val title: String,
    val artist: String = "",
    val album: String = "",
    val durationSec: Double? = null,
    val artworkUrl: String? = null,
    /** True when Amazon marks the row explicit, false when clean, null when unrated. */
    val explicit: Boolean? = null,
    /** `flac` when the search ran on the lossless tier, otherwise null. */
    val format: String? = null,
    /** `LOSSLESS`, `HIGH` or `LOW` (the tier the search ran at). */
    val audioQuality: String? = null,
)

/**
 * The honest rendition answer from the manifest: the codec Amazon actually serves for
 * the requested tier/Atmos mode, with its single-file contract (extension, container,
 * MIME, label) and the decrypted media [kind] the remuxer produces.
 */
data class AmazonStream(
    val asin: String = "",
    /** Wire codec spelling, e.g. `flac`, `eac3-joc`, `ac-4`, `ec-3`, `opus`, `mha1`. */
    val codec: String = "",
    val container: String = "",
    val mime: String = "",
    /** File extension including the leading dot (`.flac`, `.eac3`, `.ac4`, `.m4a`). */
    val extension: String = "",
    /** Decrypted media kind: `flac`, `opus`, `eac3`, `ac3`, `ac4` or `mp4`. */
    val kind: String = "",
    /** `STEREO`, `DOLBY_ATMOS` or `SONY_360RA`. */
    val audioMode: String = "",
    /** Amazon quality the selection asked for (`UHD`, `SD`, `LD`, `SPATIAL_ATMOS`). */
    val requestedQuality: String = "",
    val label: String = "",
    val hasSpatial: Boolean = false,
    val sampleRate: Int? = null,
    val bitDepth: Int? = null,
    val bitrate: Int? = null,
    val trackType: String? = null,
    val mpdId: String? = null,
) {
    val spatial: Boolean get() = audioMode.equals("DOLBY_ATMOS", true) || audioMode.equals("SONY_360RA", true)
}

/** Result of a completed download/decrypt written to the requested target file. */
data class AmazonDownloadResult(
    val output: String = "",
    val bytes: Long = 0,
    /** Non-secret phase breakdown, e.g. `total=… manifest=… license=… download=… decrypt=…`. */
    val timings: String? = null,
    val stream: AmazonStream = AmazonStream(),
)

/**
 * Failure raised by an [AmazonEngine]: [code] is `signed_out` (missing/expired
 * credentials), `bad_request` (invalid id/country/callback), `unavailable` (the track
 * has no playable rendition for this account), `device_limit` (Amazon device limit) or
 * `upstream_error` (Amazon/network/Widevine failure).
 */
class AmazonException(val code: String, message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Bridge between [AmazonClient] and the embedded Python Amazon Music runtime
 * (`qtide_amazon.py` through Chaquopy in the app, fakes in core tests). Implementations
 * block and throw [AmazonException] for the error codes above; they never log
 * credentials.
 */
interface AmazonEngine {
    /** Amazon Music marketplaces for the country picker. */
    fun countries(): List<AmazonCountry>

    /** Builds the OAuth URL for [country] (ISO 3166-1 alpha-2) and remembers the PKCE state. */
    fun loginStart(country: String): AmazonLoginStart

    /** Drops a pending browser sign-in. */
    fun loginCancel()

    /**
     * Finishes browser OAuth with the callback URL the in-app browser landed on and
     * registers/authorizes the device. Returns the account identity and the credentials
     * blob to store.
     */
    fun loginFinish(callbackUrl: String): AmazonAccount

    /** Validates stored credentials and returns the non-secret account identity. */
    fun accountInfo(credentials: String): AmazonAccount

    /** Drops the in-process sessions, pending sign-in state and cached manifests. */
    fun signOut()

    /** Catalogue track search at the given tier (`lossless` → UHD/HD, `high` → SD, `low` → LD). */
    fun search(credentials: String, query: String, tier: String, limit: Int = 20): List<AmazonCandidate>

    /**
     * Fetches the manifest and selects the rendition that would be served, without
     * licensing or downloading. [nativeFile] asks for the downloadable single file
     * (raw `.eac3`/`.ac4`/`.ac3`), false for the playable wrapper.
     */
    fun prepare(
        credentials: String,
        trackId: String,
        tier: String,
        atmos: Boolean,
        nativeFile: Boolean,
    ): AmazonStream

    /**
     * Downloads, decrypts and remuxes one track into [target] (the cache `.part` file),
     * then returns its metadata. Deletes [target] before throwing on failure.
     */
    fun download(
        credentials: String,
        trackId: String,
        tier: String,
        atmos: Boolean,
        nativeFile: Boolean,
        target: File,
    ): AmazonDownloadResult
}
