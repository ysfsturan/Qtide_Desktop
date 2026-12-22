package com.qtide.core.model

/**
 * Contract every service client implements and the local server calls.
 *
 * All methods are blocking (OkHttp is synchronous); the HTTP server invokes search/resolve
 * on worker threads, cache fills on download threads and the app invokes [verify] from an
 * IO dispatcher. Implementations never log secrets.
 */
interface ServiceBackend {
    val service: Service

    /**
     * Validates the given credentials and returns the non-secret account identity, or
     * null when the credentials are rejected. [secret] is read live so a sign-in screen can
     * verify a candidate value before it is stored.
     */
    fun verify(secret: SecretSource): AccountInfo? = null

    /** Returns 0..20 candidates; throws [ServiceException] on upstream failures. */
    fun search(query: String, quality: Quality): List<TrackCandidate>

    /** Returns null when the track id is unknown. Throws [ServiceException] on signed-out/upstream errors. */
    fun resolveStream(trackId: String, quality: Quality): ResolvedStream?

    /**
     * As [resolveStream] with the caller's `atmos` hint (BitChord sends `auto` when the
     * device can play Atmos and the user enabled it; Mochy sends `auto`/`on`). Backends
     * without immersive audio ignore it and return the plain stereo answer.
     */
    fun resolveStream(trackId: String, quality: Quality, atmosWanted: Boolean): ResolvedStream? =
        resolveStream(trackId, quality)

    /**
     * As [resolveStream] with the caller's delivery intent. [nativeFile] is true only when
     * the client explicitly asked for a downloadable native single file (LastWave
     * `X-LW-Intent: download`); false is a playback/stream request. Backends that serve the
     * same bytes either way ignore it. Apple uses it to fall back to the playable MP4/fMP4
     * wrapper for playback while keeping native `.alac`/`.eac3` for downloads.
     */
    fun resolveStream(
        trackId: String,
        quality: Quality,
        atmosWanted: Boolean,
        nativeFile: Boolean,
    ): ResolvedStream? = resolveStream(trackId, quality, atmosWanted)

    /** Bytes for [ResolvedStream.Cached] when the cache entry is missing (dummy/test backends). */
    fun cachedBytes(trackId: String, quality: Quality): ByteArray? = null

    /**
     * Detailed cache fill for backends that download and decrypt a whole file in the job
     * (Deezer). When non-null the returned metadata is what the cache stores; null falls
     * back to [cachedBytes].
     */
    fun cachedAudio(trackId: String, quality: Quality): CachedAudio? = null

    /**
     * Streaming cache fill for large files (Deezer, plan 08 Faz 9): writes the decrypted
     * audio to [target] (a `.part` path inside the cache directory) and returns its
     * metadata, so a 25–100 MB FLAC never has to sit in the Java heap as one array.
     * Returns null when the backend has no streaming fill and the server should use
     * [cachedAudio]/[cachedBytes] instead. [atmosWanted] mirrors the Atmos hint the grant
     * was resolved with (backends without immersive audio ignore it). On failure the
     * implementation deletes [target].
     */
    fun cachedAudioFile(
        trackId: String,
        quality: Quality,
        target: java.io.File,
        atmosWanted: Boolean = false,
    ): CachedAudioMeta? = null

    /**
     * As [cachedAudioFile] with the grant's delivery intent: [nativeFile] true asks for the
     * native single file (`.alac`/`.eac3`), false asks for the playback wrapper (MP4/fMP4).
     */
    fun cachedAudioFile(
        trackId: String,
        quality: Quality,
        target: java.io.File,
        atmosWanted: Boolean,
        nativeFile: Boolean,
    ): CachedAudioMeta? = cachedAudioFile(trackId, quality, target, atmosWanted)

    /**
     * Optional one-line note about the last cache fill (granted format, fallback reason or
     * timing) for the app's diagnostic log. Never contains secrets; null when nothing is known.
     */
    fun fillNote(): String? = null
}

/** Format metadata for a cache file written by [ServiceBackend.cachedAudioFile]. */
data class CachedAudioMeta(
    val mime: String,
    val codec: String? = null,
    val sampleRate: Int? = null,
    val bitDepth: Int? = null,
    val bitrate: Int? = null,
    val label: String? = null,
)

/** Decrypted audio bytes plus the format metadata discovered while downloading. */
data class CachedAudio(
    val bytes: ByteArray,
    val mime: String,
    val codec: String? = null,
    val sampleRate: Int? = null,
    val bitDepth: Int? = null,
    val bitrate: Int? = null,
    val label: String? = null,
)

/**
 * Error raised by backends that maps to a JSON error response (`{"error": code}`).
 * [httpStatus] is used as-is except `signed_out`, which always maps to 404 so BitChord
 * falls back to the next source instead of treating it as an auth failure.
 */
class ServiceException(
    val code: String,
    val httpStatus: Int,
    val retryAfterSeconds: Int? = null,
    cause: Throwable? = null,
) : Exception(code, cause)
