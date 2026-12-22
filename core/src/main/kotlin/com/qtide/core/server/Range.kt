package com.qtide.core.server

/** Outcome of parsing a `Range` header against a known resource size. */
sealed interface RangeResult {
    /** No usable range header: serve the whole resource with 200. */
    data object None : RangeResult

    /** Inclusive byte range, already clamped to the resource size. */
    data class Partial(val start: Long, val end: Long) : RangeResult {
        val length: Long get() = end - start + 1
    }

    /** Valid range syntax but unsatisfiable for this size: 416. */
    data object NotSatisfiable : RangeResult
}

/**
 * Parses a single-range `Range: bytes=...` header.
 * Rules (see plan 07 §1.4): non-bytes units and malformed specs are ignored (200);
 * multiple ranges use the first one; unsatisfiable specs yield 416.
 */
object RangeParser {
    fun parse(header: String?, size: Long): RangeResult {
        if (header == null) return RangeResult.None
        val trimmed = header.trim()
        if (!trimmed.startsWith("bytes=", ignoreCase = true)) return RangeResult.None
        val spec = trimmed.substring("bytes=".length).trim()
        if (spec.isEmpty()) return RangeResult.None
        val first = spec.split(',').first().trim()
        if (first.isEmpty()) return RangeResult.None

        val dash = first.indexOf('-')
        if (dash < 0) return RangeResult.None
        val left = first.substring(0, dash).trim()
        val right = first.substring(dash + 1).trim()

        if (left.isEmpty()) {
            // Suffix range: bytes=-N
            val suffix = right.toLongOrNull() ?: return RangeResult.None
            if (right.startsWith("-") || right.startsWith("+")) return RangeResult.None
            if (size <= 0) return RangeResult.NotSatisfiable
            if (suffix <= 0) return RangeResult.NotSatisfiable
            val start = if (suffix >= size) 0L else size - suffix
            return RangeResult.Partial(start, size - 1)
        }

        val start = left.toLongOrNull() ?: return RangeResult.None
        if (start < 0 || left.startsWith("+")) return RangeResult.None
        if (size <= 0) return RangeResult.NotSatisfiable
        if (start >= size) return RangeResult.NotSatisfiable

        if (right.isEmpty()) {
            return RangeResult.Partial(start, size - 1)
        }
        val endRaw = right.toLongOrNull() ?: return RangeResult.None
        if (endRaw < 0 || right.startsWith("+")) return RangeResult.None
        if (endRaw < start) return RangeResult.NotSatisfiable
        val end = minOf(endRaw, size - 1)
        return RangeResult.Partial(start, end)
    }
}
