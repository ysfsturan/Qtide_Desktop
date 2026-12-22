package com.qtide.core.model

/**
 * Codec → file extension / MIME mapping shared by the media routes, the audio cache and
 * the source clients so the URL suffix, cache filename, `Content-Type` and
 * `Content-Disposition` filename always agree.
 *
 * Native single-file formats:
 *  - FLAC → `.flac` / `audio/flac`
 *  - ALAC (MP4-based `.alac` container with an `alac` sample entry) → `.alac` / `audio/mp4`
 *  - E-AC-3 (incl. JOC / Dolby Atmos, raw elementary stream) → `.eac3` / `audio/eac3`
 *  - AC-3 → `.ac3` / `audio/ac3`
 *  - AAC in MP4 → `.m4a` / `audio/mp4`
 *  - MP3 → `.mp3` / `audio/mpeg`
 */
object AudioFormat {
    const val OCTET_STREAM: String = "application/octet-stream"

    /** Lower-case codec key: `ec-3`/`eac3-joc` → `eac3`, `mp4a`/`m4a` → `aac`, `ac-3` → `ac3`. */
    fun codecKey(raw: String?): String? {
        val c = raw?.trim()?.lowercase().orEmpty()
        if (c.isEmpty()) return null
        return when {
            c == "flac" || c.contains("flac") -> "flac"
            c == "alac" || c.contains("alac") -> "alac"
            c == "opus" || c.contains("opus") -> "opus"
            c == "ac-4" || c == "ac4" || c.contains("ac-4") || c.contains("ac4") -> "ac4"
            c == "ec-3" || c == "ec3" || c == "eac3" || c == "eac3-joc" || c.contains("ec-3") ||
                c.contains("eac3") || c.contains("e-ac-3") -> "eac3"
            c == "ac-3" || c == "ac3" -> "ac3"
            c == "mp3" || c == "mpeg" -> "mp3"
            c == "aac" || c == "mp4a" || c == "mp4" || c == "m4a" -> "aac"
            // MPEG-H (Amazon's 360 Reality Audio / spatial codec) is delivered in MP4.
            c.startsWith("mha") || c.startsWith("mhm") -> "aac"
            else -> c
        }
    }

    fun extensionFor(codec: String?, mime: String? = null, format: String? = null): String {
        val key = codecKey(codec) ?: codecKey(format)
        return when (key) {
            "flac" -> "flac"
            "alac" -> "alac"
            "eac3" -> "eac3"
            "ac3" -> "ac3"
            "aac" -> "m4a"
            "mp3" -> "mp3"
            "opus" -> "opus"
            "ac4" -> "ac4"
            else -> when {
                mime?.contains("flac", ignoreCase = true) == true -> "flac"
                mime?.contains("mpeg", ignoreCase = true) == true -> "mp3"
                mime?.contains("eac3", ignoreCase = true) == true -> "eac3"
                mime?.contains("ac3", ignoreCase = true) == true -> "ac3"
                mime?.contains("ogg", ignoreCase = true) == true ||
                    mime?.contains("opus", ignoreCase = true) == true -> "opus"
                mime?.contains("ac4", ignoreCase = true) == true ||
                    mime?.contains("ac-4", ignoreCase = true) == true -> "ac4"
                mime?.contains("mp4", ignoreCase = true) == true -> "m4a"
                else -> "bin"
            }
        }
    }

    fun mimeFor(codec: String?, fallback: String? = null): String {
        return when (codecKey(codec)) {
            "flac" -> "audio/flac"
            "alac" -> "audio/mp4"
            "eac3" -> "audio/eac3"
            "ac3" -> "audio/ac3"
            "aac" -> "audio/mp4"
            "mp3" -> "audio/mpeg"
            "opus" -> "audio/ogg"
            "ac4" -> "audio/ac4"
            else -> fallback?.takeIf { it.isNotBlank() } ?: OCTET_STREAM
        }
    }

    /** Native container name: `flac`, `eac3`, `ac3` are elementary streams; ALAC/AAC live in MP4. */
    fun containerFor(codec: String?): String = when (codecKey(codec)) {
        "flac" -> "flac"
        "alac" -> "mp4"
        "eac3" -> "eac3"
        "ac3" -> "ac3"
        "aac" -> "mp4"
        "mp3" -> "mp3"
        "opus" -> "ogg"
        "ac4" -> "ac4"
        else -> "bin"
    }
}
