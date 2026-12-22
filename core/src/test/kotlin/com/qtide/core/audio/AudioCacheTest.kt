package com.qtide.core.audio

import com.qtide.core.model.Quality
import com.qtide.core.model.Service
import com.qtide.core.server.AudioCache
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong

class AudioCacheTest {

    private fun tempDir(): File = Files.createTempDirectory("qtide-cache-test").toFile()

    private fun store(cache: AudioCache, key: String, bytes: ByteArray) =
        cache.store(key, Service.DEEZER, "t-$key", Quality.LOSSLESS, bytes, "audio/flac", "flac", 44100, 16, null, "FLAC")

    @Test
    fun storeIsAtomicAndReadable() {
        val dir = tempDir()
        val cache = AudioCache(dir, maxBytes = 1_000_000, maxFiles = 10, protectRecentMs = 0)
        val bytes = ByteArray(4096) { (it % 127).toByte() }
        val meta = store(cache, "k1", bytes)
        assertEquals("k1.flac", meta.filename)
        assertEquals(4096L, meta.sizeBytes)
        assertTrue(File(dir, "k1.flac").isFile)
        assertTrue(File(dir, "k1.json").isFile)
        assertFalse(File(dir, "k1.part").exists())
        assertFalse(File(dir, "k1.json.part").exists())
        val got = cache.get("k1")
        assertNotNull(got)
        assertArrayEquals(bytes, File(dir, got!!.filename).readBytes())
    }

    @Test
    fun storeFromPartAdoptsTheStreamedFileAndRejectsEmptyParts() {
        val dir = tempDir()
        val cache = AudioCache(dir, maxBytes = 1_000_000, maxFiles = 10, protectRecentMs = 0)
        val bytes = ByteArray(9000) { (it % 113).toByte() }
        val part = cache.partFile("streamed")
        assertEquals("streamed.part", part.name)
        part.writeBytes(bytes)
        val meta = cache.storeFromPart(
            key = "streamed",
            service = Service.DEEZER,
            trackId = "t1",
            quality = Quality.LOSSLESS,
            mime = "audio/flac",
            codec = "flac",
            sampleRate = 96000,
            bitDepth = 24,
            bitrate = null,
            label = "Hi-Res",
        )
        assertEquals("streamed.flac", meta.filename)
        assertEquals(9000L, meta.sizeBytes)
        assertEquals(96000, meta.sampleRate)
        assertFalse("part file must be moved, not left behind", part.exists())
        assertArrayEquals(bytes, File(dir, meta.filename).readBytes())
        assertNotNull(cache.get("streamed"))

        // An empty (or missing) part is a failed job, never an empty cache entry.
        var failed = false
        try {
            cache.storeFromPart("missing", Service.DEEZER, "t2", Quality.LOSSLESS, "audio/mpeg", "mp3", null, null, null, null)
        } catch (e: java.io.IOException) {
            failed = true
        }
        assertTrue(failed)
        assertNull(cache.get("missing"))

        // A second fill for an existing key just drops the new part.
        val dupe = cache.partFile("streamed")
        dupe.writeBytes(ByteArray(10))
        val again = cache.storeFromPart("streamed", Service.DEEZER, "t1", Quality.LOSSLESS, "audio/flac", "flac", 96000, 24, null, "Hi-Res")
        assertEquals(9000L, again.sizeBytes)
        assertFalse(dupe.exists())
    }

    @Test
    fun secondStoreDoesNotOverwriteExistingEntry() {
        val dir = tempDir()
        val cache = AudioCache(dir, protectRecentMs = 0)
        val first = ByteArray(100) { 1 }
        val second = ByteArray(200) { 2 }
        store(cache, "same", first)
        val again = store(cache, "same", second)
        assertEquals(100L, again.sizeBytes)
        assertArrayEquals(first, File(dir, again.filename).readBytes())
    }

    @Test
    fun lruEvictsOldestAccessedWhenFileLimitExceeded() {
        val now = AtomicLong(1000)
        val dir = tempDir()
        val cache = AudioCache(dir, maxBytes = 1_000_000, maxFiles = 2, protectRecentMs = 0, clock = { now.get() })
        now.set(1); store(cache, "a", ByteArray(10))
        now.set(2); store(cache, "b", ByteArray(10))
        now.set(3); assertNotNull(cache.get("a")) // touches a -> lastAccess 3
        now.set(4); store(cache, "c", ByteArray(10))
        assertEquals(2, cache.count())
        assertNotNull(cache.get("a"))
        assertNull(cache.get("b"))
        assertNotNull(cache.get("c"))
        assertFalse(File(dir, "b.flac").exists())
        assertFalse(File(dir, "b.json").exists())
        // get() slides lastAccessAt
        now.set(5)
        assertEquals(5L, cache.get("a")!!.lastAccessAt)
    }

    @Test
    fun lruEvictsOldestWhenByteLimitExceeded() {
        val now = AtomicLong(1)
        val dir = tempDir()
        val cache = AudioCache(dir, maxBytes = 10, maxFiles = 100, protectRecentMs = 0, clock = { now.get() })
        store(cache, "a", ByteArray(6))
        now.set(2); store(cache, "b", ByteArray(6))
        assertEquals(1, cache.count())
        assertNull(cache.get("a"))
        assertNotNull(cache.get("b"))
        assertTrue(cache.totalBytes() <= 10)
    }

    @Test
    fun recentFilesAreProtectedFromEviction() {
        val now = AtomicLong(1000)
        val dir = tempDir()
        val cache = AudioCache(dir, maxBytes = 1_000_000, maxFiles = 1, protectRecentMs = 120_000, clock = { now.get() })
        store(cache, "a", ByteArray(10))
        now.set(2000)
        store(cache, "b", ByteArray(10))
        // "a" was touched 1000 ms ago (< protectRecentMs) so it is kept; both remain until later cleanup.
        assertEquals(2, cache.count())
        now.set(1000 + 130_000)
        store(cache, "c", ByteArray(10))
        assertNull(cache.get("a"))
        assertNotNull(cache.get("c"))
    }

    @Test
    fun purgeRemovesPartFilesCorruptMetaAndOrphans() {
        val dir = tempDir()
        File(dir, "junk.part").writeBytes(ByteArray(3))
        File(dir, "broken.json").writeText("{not json")
        File(dir, "orphan.flac").writeBytes(ByteArray(5))
        val cache = AudioCache(dir, protectRecentMs = 0)
        store(cache, "good", ByteArray(20) { 7 })
        // New instance (re-open) purges leftovers.
        File(dir, "another.part").writeBytes(ByteArray(2))
        File(dir, "bad.json").writeText("{\"key\":\"bad\",\"service\":\"deezer\",\"trackId\":\"x\",\"quality\":\"lossless\",\"sizeBytes\":5,\"mime\":\"audio/flac\",\"createdAt\":1,\"lastAccessAt\":1,\"filename\":\"bad.flac\"}")
        File(dir, "unrelated.flac").writeBytes(ByteArray(4))
        val reopened = AudioCache(dir, protectRecentMs = 0)
        assertFalse(File(dir, "junk.part").exists())
        assertFalse(File(dir, "another.part").exists())
        assertFalse(File(dir, "broken.json").exists())
        assertFalse(File(dir, "bad.json").exists())
        assertFalse(File(dir, "orphan.flac").exists())
        assertFalse(File(dir, "unrelated.flac").exists())
        assertNotNull(reopened.get("good"))
    }

    @Test
    fun keyForIsStableSha256() {
        val k1 = AudioCache.keyFor(Service.DEEZER, "3135556", Quality.LOSSLESS)
        val k2 = AudioCache.keyFor(Service.DEEZER, "3135556", Quality.LOSSLESS)
        val k3 = AudioCache.keyFor(Service.DEEZER, "3135556", Quality.HIGH)
        assertEquals(k1, k2)
        assertEquals(64, k1.length)
        assertTrue(k1.matches(Regex("[0-9a-f]{64}")))
        assertFalse(k1 == k3)
        assertEquals(com.qtide.core.util.Hash.sha256Hex("deezer|3135556|lossless"), k1)
    }

    @Test
    fun variantKeysWithColonSuffixUseWindowsSafeFileNames() {
        val dir = tempDir()
        val cache = AudioCache(dir, maxBytes = 1_000_000, maxFiles = 10, protectRecentMs = 0)
        val base = AudioCache.keyFor(Service.APPLE, "1440857781", Quality.HIRES)
        val key = "$base:atmos-play"
        assertEquals("${base}_atmos-play", AudioCache.fileName(key))
        assertEquals("${base}_atmos-play.part", cache.partFile(key).name)
        assertEquals("${base}_atmos-play.part.ready", cache.readyFile(key).name)
        val bytes = ByteArray(2048) { (it % 91).toByte() }
        cache.partFile(key).writeBytes(bytes)
        val meta = cache.storeFromPart(
            key = key,
            service = Service.APPLE,
            trackId = "1440857781",
            quality = Quality.HIRES,
            mime = "audio/mp4",
            codec = "eac3",
            sampleRate = 48000,
            bitDepth = null,
            bitrate = null,
            label = "Dolby Atmos",
        )
        // The logical key keeps its suffix; only the on-disk names are sanitised.
        assertEquals(key, meta.key)
        assertFalse(meta.filename.contains(':'))
        assertTrue(meta.filename.startsWith("${base}_atmos-play."))
        assertTrue(File(dir, meta.filename).isFile)
        // A fresh cache instance (purge on open) keeps the variant entry and serves it by logical key.
        val reopened = AudioCache(dir, maxBytes = 1_000_000, maxFiles = 10, protectRecentMs = 0)
        val got = reopened.get(key)
        assertNotNull(got)
        assertArrayEquals(bytes, File(dir, got!!.filename).readBytes())
        assertNull(reopened.get(base))
    }

    @Test
    fun updateLimitsTrimsLiveCache() {
        val dir = tempDir()
        val cache = AudioCache(dir, maxBytes = 1_000_000, maxFiles = 10, protectRecentMs = 0)
        store(cache, "a", ByteArray(1000))
        store(cache, "b", ByteArray(1000))
        store(cache, "c", ByteArray(1000))
        cache.updateLimits(maxBytes = 100_000, maxFiles = 1)
        val remaining = listOf("a", "b", "c").count { cache.get(it) != null }
        assertEquals(1, remaining)
    }
}
