package com.qtide.core.model

/**
 * Canonical words of the account quality line. Every service reports only these tiers
 * ("Hi-Res", "Lossless", "Dolby Atmos") joined by [SEPARATOR]; a lossy-only plan keeps its
 * plain fallback ("MP3", "MP3 320"). The app draws the matching glyph left of each word.
 */
object QualitySummary {
    const val HI_RES: String = "Hi-Res"
    const val LOSSLESS: String = "Lossless"
    const val DOLBY_ATMOS: String = "Dolby Atmos"
    const val MP3_320: String = "MP3 320"
    const val MP3: String = "MP3"
    const val SEPARATOR: String = " · "

    /** The three words a full-quality service shows: "Hi-Res · Lossless · Dolby Atmos". */
    const val HI_RES_LOSSLESS_ATMOS: String = "$HI_RES$SEPARATOR$LOSSLESS$SEPARATOR$DOLBY_ATMOS"

    /** Joins non-blank [parts] with [SEPARATOR]. */
    fun join(parts: List<String>): String =
        parts.filter { it.isNotBlank() }.joinToString(SEPARATOR)
}
