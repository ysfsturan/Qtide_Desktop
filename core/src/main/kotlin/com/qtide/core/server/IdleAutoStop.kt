package com.qtide.core.server

/**
 * Pure idle auto-stop policy for the local server (independent of LAN sharing):
 *  - [timeoutMinutes] `0` (or negative) means "Never";
 *  - never stops while a request is in flight, a download job is running or the wake lock is held;
 *  - every request start/finish counts as activity and resets the timer.
 */
class IdleAutoStop(
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    @Volatile
    private var lastActivityMs: Long = nowMs()

    fun noteActivity() {
        lastActivityMs = nowMs()
    }

    fun lastActivityMs(): Long = lastActivityMs

    fun elapsedMs(): Long = (nowMs() - lastActivityMs).coerceAtLeast(0L)

    fun shouldStop(
        timeoutMinutes: Int,
        activeRequests: Int,
        activeDownloads: Boolean,
        wakeLockHeld: Boolean,
    ): Boolean {
        if (timeoutMinutes <= 0) return false
        if (activeRequests > 0 || activeDownloads || wakeLockHeld) return false
        return elapsedMs() >= timeoutMinutes.toLong() * 60_000L
    }
}
