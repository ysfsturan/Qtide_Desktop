package com.qtide.core.server

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IdleAutoStopTest {
    private var now = 1_000_000L
    private val policy = IdleAutoStop(nowMs = { now })

    @Test
    fun stopsAfterDefaultTimeoutWhenIdle() {
        assertFalse(policy.shouldStop(30, 0, false, false))
        now += 30 * 60_000L - 1
        assertFalse(policy.shouldStop(30, 0, false, false))
        now += 1
        assertTrue(policy.shouldStop(30, 0, false, false))
    }

    @Test
    fun supportsShortTestTimeoutAndNever() {
        now += 5 * 60_000L
        assertTrue(policy.shouldStop(5, 0, false, false))
        now += 10 * 60 * 60_000L
        assertFalse(policy.shouldStop(0, 0, false, false))
        assertFalse(policy.shouldStop(-1, 0, false, false))
    }

    @Test
    fun neverStopsDuringRequestDownloadOrWakeLock() {
        now += 60 * 60_000L
        assertFalse(policy.shouldStop(30, activeRequests = 1, activeDownloads = false, wakeLockHeld = false))
        assertFalse(policy.shouldStop(30, activeRequests = 0, activeDownloads = true, wakeLockHeld = false))
        assertFalse(policy.shouldStop(30, activeRequests = 0, activeDownloads = false, wakeLockHeld = true))
    }

    @Test
    fun activityResetsTheTimer() {
        now += 20 * 60_000L
        policy.noteActivity()
        now += 20 * 60_000L
        assertFalse(policy.shouldStop(30, 0, false, false))
        now += 10 * 60_000L
        assertTrue(policy.shouldStop(30, 0, false, false))
    }
}
