package com.qtide.core.server

import com.qtide.core.model.AudioFormat
import com.qtide.core.model.Quality
import com.qtide.core.model.Service
import com.qtide.core.util.Hash
import com.qtide.core.util.QtideJson
import kotlinx.serialization.Serializable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

@Serializable
data class AudioMeta(
    val key: String,
    val service: String,
    val trackId: String,
    val quality: String,
    val codec: String? = null,
    val sampleRate: Int? = null,
    val bitDepth: Int? = null,
    val bitrate: Int? = null,
    val sizeBytes: Long = 0,
    val mime: String = "application/octet-stream",
    val createdAt: Long = 0,
    val lastAccessAt: Long = 0,
    val filename: String = "",
    val label: String? = null,
)

/**
 * On-disk LRU cache for decrypted audio files (`<sha256>.flac`, `<sha256>.json`).
 * Writes are atomic (`.part` → rename). Files accessed within [protectRecentMs]
 * are never evicted (protects in-flight playback); eviction retries on later stores.
 *
 * Logical keys may carry a variant suffix such as `:play`, `:atmos` or `:atmos-play`
 * (Apple/Amazon separate Atmos and playback entries). `:` is a reserved character in
 * Windows file names, so every on-disk name is derived through [fileName], which maps
 * such keys to a safe stem while [AudioMeta.key] keeps the logical key unchanged.
 */
class AudioCache(
    val dir: File,
    maxBytes: Long = DEFAULT_MAX_BYTES,
    maxFiles: Int = DEFAULT_MAX_FILES,
    private val protectRecentMs: Long = 2 * 60 * 1000L,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private var maxBytes: Long = maxBytes
    private var maxFiles: Int = maxFiles

    init {
        if (!dir.exists()) dir.mkdirs()
        purge()
        trim()
    }

    /** Replaces the size/file limits and trims immediately (settings changed while running). */
    @Synchronized
    fun updateLimits(maxBytes: Long, maxFiles: Int) {
        this.maxBytes = maxBytes
        this.maxFiles = maxFiles
        trim()
    }

    /** Applies the current size/file limits (used on open and after a settings change). */
    @Synchronized
    fun trim() {
        evict(keepKey = null)
    }

    private fun metaFile(key: String) = File(dir, "${fileName(key)}.json")

    fun file(meta: AudioMeta): File = File(dir, meta.filename)

    /** Returns cache metadata (and slides `lastAccessAt`) or null when not cached. */
    @Synchronized
    fun get(key: String): AudioMeta? {
        val mf = metaFile(key)
        if (!mf.isFile) return null
        val parsed = readMeta(mf) ?: run {
            deleteEntry(key, null)
            return null
        }
        val data = file(parsed)
        if (!data.isFile || data.length() != parsed.sizeBytes) {
            deleteEntry(key, parsed.filename)
            return null
        }
        val now = clock()
        val updated = parsed.copy(lastAccessAt = now)
        runCatching { writeMetaAtomic(updated) }
        return updated
    }

    /**
     * Stores [bytes] under [key] atomically unless a valid entry already exists.
     * Returns the final metadata.
     */
    /** The `.part` path a streaming backend writes into before [storeFromPart] adopts it. */
    fun partFile(key: String): File = File(dir, "${fileName(key)}.part")

    /** Growing-playback marker written next to the `.part` file by streaming backends. */
    fun readyFile(key: String): File = File(dir, "${fileName(key)}.part.ready")

    @Synchronized
    @Throws(IOException::class)
    fun store(
        key: String,
        service: Service,
        trackId: String,
        quality: Quality,
        bytes: ByteArray,
        mime: String,
        codec: String?,
        sampleRate: Int?,
        bitDepth: Int?,
        bitrate: Int?,
        label: String?,
    ): AudioMeta {
        val existing = get(key)
        if (existing != null) return existing
        val partFile = partFile(key)
        try {
            FileOutputStream(partFile).use { out ->
                out.write(bytes)
                out.flush()
                runCatching { out.fd.sync() }
            }
        } catch (e: IOException) {
            runCatching { partFile.delete() }
            throw e
        }
        return try {
            finalizePart(key, service, trackId, quality, bytes.size.toLong(), mime, codec, sampleRate, bitDepth, bitrate, label)
        } catch (e: IOException) {
            runCatching { partFile.delete() }
            throw e
        }
    }

    /**
     * Adopts a `.part` file already written by a streaming backend (Deezer chunked download):
     * renames it to the final name and writes the JSON metadata atomically.
     */
    @Synchronized
    @Throws(IOException::class)
    fun storeFromPart(
        key: String,
        service: Service,
        trackId: String,
        quality: Quality,
        mime: String,
        codec: String?,
        sampleRate: Int?,
        bitDepth: Int?,
        bitrate: Int?,
        label: String?,
    ): AudioMeta {
        val existing = get(key)
        if (existing != null) {
            runCatching { partFile(key).delete() }
            return existing
        }
        val part = partFile(key)
        val size = if (part.isFile) part.length() else 0L
        if (size <= 0L) {
            runCatching { part.delete() }
            throw IOException("empty part file for $key")
        }
        return finalizePart(key, service, trackId, quality, size, mime, codec, sampleRate, bitDepth, bitrate, label)
    }

    private fun finalizePart(
        key: String,
        service: Service,
        trackId: String,
        quality: Quality,
        sizeBytes: Long,
        mime: String,
        codec: String?,
        sampleRate: Int?,
        bitDepth: Int?,
        bitrate: Int?,
        label: String?,
    ): AudioMeta {
        val now = clock()
        val ext = extensionFor(codec, mime)
        val filename = "${fileName(key)}.$ext"
        val dataFile = File(dir, filename)
        val partFile = partFile(key)
        try {
            replaceFile(partFile, dataFile)
        } catch (e: IOException) {
            runCatching { partFile.delete() }
            runCatching { dataFile.delete() }
            throw e
        }
        val meta = AudioMeta(
            key = key,
            service = service.slug,
            trackId = trackId,
            quality = quality.value,
            codec = codec,
            sampleRate = sampleRate,
            bitDepth = bitDepth,
            bitrate = bitrate,
            sizeBytes = sizeBytes,
            mime = mime,
            createdAt = now,
            lastAccessAt = now,
            filename = filename,
            label = label,
        )
        try {
            writeMetaAtomic(meta)
        } catch (e: IOException) {
            runCatching { dataFile.delete() }
            throw e
        }
        evict(keepKey = key)
        return meta
    }

    @Synchronized
    fun totalBytes(): Long = allMetas().sumOf { it.sizeBytes }

    @Synchronized
    fun count(): Int = allMetas().size

    /** Deletes leftover `.part` files and orphan/corrupt entries on open. */
    @Synchronized
    fun purge() {
        val files = dir.listFiles() ?: return
        for (f in files) {
            if (f.isFile && (f.name.endsWith(".part") || f.name.endsWith(".ready") || f.name.endsWith(".ready.tmp") || f.name.endsWith(".part.ready"))) {
                f.delete()
            }
        }
        val referenced = HashSet<String>()
        for (f in dir.listFiles() ?: return) {
            if (!f.isFile || !f.name.endsWith(".json")) continue
            val stem = f.name.removeSuffix(".json")
            val meta = readMeta(f)
            if (meta == null || fileName(meta.key) != stem || meta.filename.isBlank()) {
                f.delete()
                continue
            }
            val data = file(meta)
            if (!data.isFile || data.length() != meta.sizeBytes) {
                f.delete()
                data.delete()
                continue
            }
            referenced.add(meta.filename)
        }
        for (f in dir.listFiles() ?: return) {
            if (!f.isFile) continue
            if (f.name.endsWith(".json") || f.name.endsWith(".part")) continue
            if (f.name !in referenced) f.delete()
        }
    }

    private fun evict(keepKey: String?) {
        var metas = allMetas().toMutableList()
        var total = metas.sumOf { it.sizeBytes }
        fun over(): Boolean = total > maxBytes || metas.size > maxFiles
        if (!over()) return
        val now = clock()
        val candidates = metas
            .filter { (keepKey == null || it.key != keepKey) && (now - it.lastAccessAt) >= protectRecentMs }
            .sortedBy { it.lastAccessAt }
        for (c in candidates) {
            if (!over()) break
            deleteEntry(c.key, c.filename)
            metas = metas.filter { it.key != c.key }.toMutableList()
            total = metas.sumOf { it.sizeBytes }
        }
    }

    private fun allMetas(): List<AudioMeta> {
        val out = ArrayList<AudioMeta>()
        for (f in dir.listFiles() ?: return out) {
            if (!f.isFile || !f.name.endsWith(".json")) continue
            readMeta(f)?.let { out.add(it) }
        }
        return out
    }

    private fun readMeta(f: File): AudioMeta? = try {
        QtideJson.decodeFromString(AudioMeta.serializer(), f.readText(Charsets.UTF_8))
    } catch (e: Exception) {
        null
    }

    private fun writeMetaAtomic(meta: AudioMeta) {
        val target = metaFile(meta.key)
        val part = File(dir, "${fileName(meta.key)}.json.part")
        FileOutputStream(part).use { out ->
            out.write(QtideJson.encodeToString(AudioMeta.serializer(), meta).toByteArray(Charsets.UTF_8))
            out.flush()
        }
        replaceFile(part, target)
    }

    private fun replaceFile(src: File, dst: File) {
        if (dst.exists() && !dst.delete()) {
            // Fall back to copy if rename-over fails.
        }
        if (!src.renameTo(dst)) {
            src.copyTo(dst, overwrite = true)
            src.delete()
        }
    }

    private fun deleteEntry(key: String, filename: String?) {
        val name = filename ?: runCatching { readMeta(metaFile(key))?.filename }.getOrNull()
        metaFile(key).delete()
        if (!name.isNullOrBlank()) File(dir, name).delete()
    }

    private fun extensionFor(codec: String?, mime: String): String = AudioFormat.extensionFor(codec, mime)

    companion object {
        const val DEFAULT_MAX_BYTES: Long = 500L * 1024 * 1024
        const val DEFAULT_MAX_FILES: Int = 10

        fun keyFor(service: Service, trackId: String, quality: Quality): String =
            Hash.sha256Hex("${service.slug}|$trackId|${quality.value}")

        /**
         * File-name-safe stem for a logical cache key: ASCII letters, digits, `-`, `_` and `.`
         * are kept, everything else (notably the `:` variant separator, which Windows reserves
         * for drive letters and alternate data streams) becomes `_`. The mapping is deterministic
         * on every platform, so caches are portable and Windows never sees an illegal name.
         */
        fun fileName(key: String): String = buildString(key.length) {
            for (ch in key) {
                val safe = (ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') || ch == '-' || ch == '_' || ch == '.'
                append(if (safe) ch else '_')
            }
        }

        fun mimeFor(formatOrCodec: String?): String = AudioFormat.mimeFor(formatOrCodec)
    }
}
