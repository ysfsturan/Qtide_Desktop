package com.qtide.core.model

/** The music services Qtide can serve. Slugs are the URL path segments. */
enum class Service(
    val slug: String,
    val manifestId: String,
    /** Plugin/manifest name ("Qtide Deeza") used in exported manifests and account labels. */
    val displayName: String,
    /** Brand name shown in the UI ("Deeza", "Kobuz", "Tydal", "Appel Music"); never translated. */
    val brandName: String,
    val description: String,
) {
    DEEZER(
        slug = "deezer",
        manifestId = "qtide-deezer",
        displayName = "Qtide Deeza",
        brandName = "Deeza",
        description = "Deeza: your own account, FLAC on a HiFi plan",
    ),
    QOBUZ(
        slug = "qobuz",
        manifestId = "qtide-qobuz",
        displayName = "Qtide Kobuz",
        brandName = "Kobuz",
        description = "Kobuz: your own account, Hi-Res and CD FLAC",
    ),
    TIDAL(
        slug = "tidal",
        manifestId = "qtide-tidal",
        displayName = "Qtide Tydal",
        brandName = "Tydal",
        description = "Tydal: your own account, Hi-Res, CD and Dolby Atmos",
    ),
    APPLE(
        slug = "apple",
        manifestId = "qtide-apple",
        displayName = "Qtide Appel Music",
        brandName = "Appel Music",
        description = "Appel Music: your own account, Hi-Res ALAC, Lossless and Dolby Atmos",
    ),
    AMAZON(
        slug = "amazon",
        manifestId = "qtide-amazon",
        displayName = "Qtide Amazin Music",
        brandName = "Amazin Music",
        description = "Amazin Music: your own account, HD/UHD FLAC, SD/LD and Dolby Atmos",
    );

    companion object {
        fun fromSlug(raw: String): Service? = entries.firstOrNull { it.slug.equals(raw, ignoreCase = true) }
    }
}

enum class MediaKind { CACHE_FILE, PROXY, DASH_MANIFEST }
