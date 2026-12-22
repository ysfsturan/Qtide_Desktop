package com.qtide.core.dummy

import com.qtide.core.model.Quality
import com.qtide.core.model.ResolvedStream
import com.qtide.core.model.Service
import com.qtide.core.model.ServiceBackend
import com.qtide.core.model.StreamMeta
import com.qtide.core.model.TrackCandidate
import com.qtide.core.server.AudioCache
import com.qtide.core.util.Hash

/** Embedded 12-second MP3 test tone (205 KB) served in Phase 1 to prove the whole pipeline. */
object DummyAssets {
    val TONE_BYTES: ByteArray by lazy {
        val stream = DummyAssets::class.java.getResourceAsStream("/dummy/tone.mp3")
            ?: error("missing /dummy/tone.mp3 resource")
        stream.use { it.readBytes() }
    }
}

/**
 * Phase 1 stand-in backend for all three services.
 *
 * Search echoes the query back: Mochy sends `<artist> <title>` and only plays a result whose
 * title AND artist match the song it asked for (`TrackMatcher.ranked`: title >= 0.52,
 * artist >= 0.45, total >= 0.68). Returning a fixed demo title would never match, so every
 * prefix of the query becomes a candidate `artist = tokens[0..i)`, `title = tokens[i..n)`.
 * The exact split scores ~0.8 even with the 12-second dummy duration and wins the ranking.
 * The three fixed rows are kept as friendly entries for BitChord's own search and diagnostics.
 *
 * Every candidate resolves to the same embedded MP3 test tone through [AudioCache].
 */
class DummyBackend(
    override val service: Service,
    private val toneProvider: () -> ByteArray = { DummyAssets.TONE_BYTES },
) : ServiceBackend {

    override fun search(query: String, quality: Quality): List<TrackCandidate> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val tokens = q.split(WHITESPACE).filter { it.isNotEmpty() }
        val out = ArrayList<TrackCandidate>()
        if (tokens.size == 1) {
            out += echo(tokens[0], tokens[0], 0)
        } else {
            for (i in 1 until tokens.size) {
                val artist = tokens.subList(0, i).joinToString(" ")
                val title = tokens.subList(i, tokens.size).joinToString(" ")
                out += echo(artist, title, i)
            }
        }
        out += TRACKS
        return out
    }

    override fun resolveStream(trackId: String, quality: Quality): ResolvedStream? {
        if (!isKnownId(trackId)) return null
        return ResolvedStream.Cached(
            cacheKey = AudioCache.keyFor(service, trackId, quality),
            meta = META,
        )
    }

    override fun cachedBytes(trackId: String, quality: Quality): ByteArray? =
        if (isKnownId(trackId)) toneProvider() else null

    private fun echo(artist: String, title: String, split: Int): TrackCandidate {
        val digest = Hash.sha256Hex("$artist|$title").take(16)
        return TrackCandidate(
            id = "echo-$split-$digest",
            title = title,
            artist = artist,
            album = ALBUM,
            durationSec = DURATION_SEC,
            format = "mp3",
            audioQuality = "HIGH",
        )
    }

    companion object {
        private const val ALBUM = "Local Server Self-Test"
        private const val DURATION_SEC = 12.0
        private val ECHO_ID = Regex("echo-\\d+-[0-9a-f]{16}")
        private val WHITESPACE = Regex("\\s+")

        const val TRACK_ID = "dummy-1"
        val TRACK_IDS: Set<String> = setOf("dummy-1", "dummy-2", "dummy-3")

        fun isKnownId(trackId: String): Boolean = trackId in TRACK_IDS || ECHO_ID.matches(trackId)

        val META = StreamMeta(
            format = "mp3",
            codec = "mp3",
            container = "mp3",
            manifest = "none",
            quality = "MP3 128 · 44.1 kHz · Dummy test tone",
            sampleRate = 44100,
            bitrate = 128000,
            contentType = "audio/mpeg",
        )

        val TRACKS: List<TrackCandidate> = listOf(
            TrackCandidate(
                id = "dummy-1",
                title = "Qtide Test Tone",
                artist = "Qtide",
                album = ALBUM,
                durationSec = DURATION_SEC,
                format = "mp3",
                audioQuality = "HIGH",
            ),
            TrackCandidate(
                id = "dummy-2",
                title = "Qtide Test Tone (2)",
                artist = "Qtide",
                album = ALBUM,
                durationSec = DURATION_SEC,
                format = "mp3",
                audioQuality = "HIGH",
            ),
            TrackCandidate(
                id = "dummy-3",
                title = "Qtide Test Tone (3)",
                artist = "Qtide",
                album = ALBUM,
                durationSec = DURATION_SEC,
                format = "mp3",
                audioQuality = "HIGH",
            ),
        )
    }
}
