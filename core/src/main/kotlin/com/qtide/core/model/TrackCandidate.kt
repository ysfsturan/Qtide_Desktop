package com.qtide.core.model

/** One search result row, shared by the Mochy and BitChord JSON shapes. */
data class TrackCandidate(
    val id: String,
    val title: String,
    val artist: String? = null,
    val album: String? = null,
    val durationSec: Double? = null,
    val isrc: String? = null,
    /** Cover art URL (absolute HTTPS) when the catalogue exposes one. */
    val artworkUrl: String? = null,
    val format: String? = null,
    val audioQuality: String? = null,
    /** Bits per sample (e.g. 24 from Qobuz's `maximum_bit_depth`) when known. */
    val bitDepth: Int? = null,
    /** Sample rate in Hz when known. */
    val sampleRate: Int? = null,
    /** True when the catalogue marks the row explicit; null otherwise. */
    val explicit: Boolean? = null,
    /** `STEREO` / `DOLBY_ATMOS` when the catalogue exposes the row's mix. */
    val audioMode: String? = null,
    /** Every audio mode the catalogue lists for the row (e.g. `DOLBY_ATMOS`). */
    val audioModes: List<String> = emptyList(),
    /** True when this row is an immersive (Dolby Atmos) catalogue entry. */
    val atmos: Boolean? = null,
)
