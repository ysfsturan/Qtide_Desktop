package com.qtide.core.model

/**
 * Normalised quality tiers. The wire values are lowercase and match the manifest
 * option values so Mochy's regex chips and BitChord's picker/download mapping agree.
 */
enum class Quality(val value: String) {
    HIRES("hires"),
    LOSSLESS("lossless"),
    HIGH("high"),
    LOW("low");

    override fun toString(): String = value

    companion object {
        fun defaultFor(service: Service): Quality = when (service) {
            Service.DEEZER -> LOSSLESS
            Service.QOBUZ -> HIRES
            Service.TIDAL -> HIRES
            Service.APPLE -> HIRES
            Service.AMAZON -> LOSSLESS
        }

        /** Options offered in the manifest, best first. */
        fun optionsFor(service: Service): List<Quality> = when (service) {
            Service.DEEZER -> listOf(LOSSLESS, HIGH, LOW)
            Service.QOBUZ -> listOf(HIRES, LOSSLESS)
            Service.TIDAL -> listOf(HIRES, LOSSLESS, HIGH, LOW)
            Service.APPLE -> listOf(HIRES, LOSSLESS, HIGH)
            Service.AMAZON -> listOf(LOSSLESS, HIGH, LOW)
        }

        /**
         * Parses a `quality` query value (Mochy chip value, BitChord picker value, LastWave
         * tier or download tier such as `HIGH`/`LOW`). `atmos` is accepted as "best tier,
         * immersive when the caller also asks for Atmos". Unknown values fall back safely:
         * Qobuz -> lossless, the others -> service default.
         */
        fun parse(service: Service, raw: String?): Quality {
            val key = normalise(raw) ?: return defaultFor(service)
            return when (service) {
                Service.DEEZER -> when (key) {
                    "lossless", "flac", "hi-fi", "hifi", "cd", "atmos" -> LOSSLESS
                    "high", "mp3_320", "mp3-320", "320", "normal", "standard" -> HIGH
                    "low", "mp3_128", "mp3-128", "128", "min", "data-saver", "datasaver", "saver" -> LOW
                    else -> defaultFor(service)
                }
                Service.QOBUZ -> when (key) {
                    "hires", "hi-res", "hi_res", "24", "24bit", "24-bit", "atmos" -> HIRES
                    "lossless", "cd", "flac", "16", "16bit", "16-bit" -> LOSSLESS
                    // No lossy Qobuz tiers in v1: anything else (high/low/...) falls back to lossless.
                    else -> LOSSLESS
                }
                Service.TIDAL -> when (key) {
                    "hires", "hi-res", "hi_res", "hi_res_lossless", "hireslossless", "24", "atmos" -> HIRES
                    "lossless", "cd", "flac" -> LOSSLESS
                    "high", "aac320", "aac_320", "320", "normal", "standard" -> HIGH
                    "low", "aac96", "aac_96", "96", "min", "data-saver", "datasaver", "saver" -> LOW
                    else -> defaultFor(service)
                }
                Service.APPLE -> when (key) {
                    "hires", "hi-res", "hi_res", "hi_res_lossless", "hireslossless", "hi-res-lossless",
                    "24", "24bit", "24-bit", "atmos", "alac" -> HIRES
                    "lossless", "cd", "flac", "16", "16bit", "16-bit" -> LOSSLESS
                    "high", "aac", "aac256", "aac_256", "256", "normal", "standard" -> HIGH
                    // No lossy data-saver tier for Apple Music: anything else falls back to the default (Hi-Res).
                    else -> defaultFor(service)
                }
                Service.AMAZON -> when (key) {
                    // Amazon's mobile tiers: lossless -> UHD/HD FLAC, high -> SD, low -> LD.
                    "lossless", "lossless-hd", "hd", "uhd", "flac", "atmos", "best", "max", "hires", "hi-res" -> LOSSLESS
                    "high", "sd" -> HIGH
                    "low", "ld", "min", "data-saver", "datasaver", "saver" -> LOW
                    else -> defaultFor(service)
                }
            }
        }

        private fun normalise(raw: String?): String? {
            val s = raw?.trim()?.lowercase() ?: return null
            if (s.isEmpty()) return null
            return s.replace(' ', '-')
        }
    }
}
