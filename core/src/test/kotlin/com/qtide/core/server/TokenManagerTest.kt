package com.qtide.core.server

import com.qtide.core.model.MediaKind
import com.qtide.core.model.Quality
import com.qtide.core.model.Service
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class TokenManagerTest {
    private val now = AtomicLong(0L)
    private val manager = TokenManager(clock = { now.get() })

    private fun issue(track: String = "t1"): MediaGrant =
        manager.issue(Service.DEEZER, track, Quality.LOSSLESS, MediaKind.CACHE_FILE, cacheKey = "k-$track")

    @Test
    fun issueReturns32CharTokenAndLookupFindsIt() {
        val g = issue()
        assertEquals(32, g.token.length)
        assertTrue(TokenManager.isValidTokenFormat(g.token))
        val found = manager.lookup(g.token)
        assertTrue(found is TokenLookup.Found)
        assertEquals(g.trackId, (found as TokenLookup.Found).grant.trackId)
        assertEquals(Service.DEEZER, found.grant.service)
        assertEquals(MediaKind.CACHE_FILE, found.grant.kind)
        assertEquals(TokenLookup.NotFound, manager.lookup("A".repeat(32)))
    }

    @Test
    fun slidingTtlExtendsOnAccessAndAbsoluteCapExpires() {
        val g = issue()
        assertEquals(30 * 60_000L, g.expiresAtMs)
        assertEquals(2 * 3600_000L, g.absoluteExpiresAtMs)

        now.set(10 * 60_000L)
        val found = manager.lookup(g.token) as TokenLookup.Found
        assertEquals(40 * 60_000L, found.grant.expiresAtMs)

        now.set(10 * 60_000L + 30 * 60_000L - 1)
        assertTrue(manager.lookup(g.token) is TokenLookup.Found)

        // Keep using it: sliding extends the expiry each time, but the 2h absolute cap wins.
        now.set(65 * 60_000L)
        assertEquals(95 * 60_000L, (manager.lookup(g.token) as TokenLookup.Found).grant.expiresAtMs)
        now.set(90 * 60_000L)
        val at90 = manager.lookup(g.token) as TokenLookup.Found
        assertEquals(120 * 60_000L, at90.grant.expiresAtMs)

        now.set(120 * 60_000L)
        assertEquals(TokenLookup.Expired, manager.lookup(g.token))
    }

    @Test
    fun idleTokenExpiresAfterTtl() {
        val g = issue()
        now.set(30 * 60_000L)
        assertEquals(TokenLookup.Expired, manager.lookup(g.token))
    }

    @Test
    fun cleanupRemovesExpiredTokens() {
        val a = issue("a")
        now.set(15 * 60_000L)
        val b = issue("b")
        now.set(20 * 60_000L)
        manager.cleanup(now.get())
        assertEquals(2, manager.size())
        now.set(31 * 60_000L)
        manager.cleanup(now.get())
        assertEquals(1, manager.size())
        assertEquals(TokenLookup.NotFound, manager.lookup(a.token))
        assertTrue(manager.lookup(b.token) is TokenLookup.Found)
    }

    @Test
    fun maxTokensEvictsOldest() {
        val m = TokenManager(clock = { now.get() }, maxTokens = 3)
        val grants = (1..5).map {
            now.addAndGet(1)
            m.issue(Service.DEEZER, "t$it", Quality.LOSSLESS, MediaKind.CACHE_FILE, cacheKey = "k$it")
        }
        assertEquals(3, m.size())
        // The oldest two were evicted; the newest three remain.
        assertEquals(TokenLookup.NotFound, m.lookup(grants[0].token))
        assertEquals(TokenLookup.NotFound, m.lookup(grants[1].token))
        assertTrue(m.lookup(grants[2].token) is TokenLookup.Found)
        assertTrue(m.lookup(grants[4].token) is TokenLookup.Found)
    }

    @Test
    fun eachIssueCreatesANewGrantCopyAndTouchSlidesExpiry() {
        val a = issue("x")
        val b = issue("x")
        assertNotEquals(a.token, b.token)

        val touched = manager.touch(a.token)
        assertNotNull(touched)
        now.set(5 * 60_000L)
        val t2 = manager.touch(a.token)!!
        assertEquals(35 * 60_000L, t2.expiresAtMs)
        assertEquals(t2.token, a.token)

        val looked = (manager.lookup(b.token) as TokenLookup.Found).grant
        assertNotSame(looked, b)
        assertTrue(touched!!.expiresAtMs >= 30 * 60_000L)
    }

    @Test
    fun touchReturnsNullForExpiredOrUnknown() {
        val g = issue()
        now.set(3 * 3600_000L)
        assertEquals(null, manager.touch(g.token))
        assertEquals(null, manager.touch("nope"))
    }

    @Test
    fun defaultLimitIs500Tokens() {
        val m = TokenManager(clock = { now.get() })
        var oldest: MediaGrant? = null
        for (i in 1..501) {
            now.addAndGet(1)
            val g = m.issue(Service.TIDAL, "t$i", Quality.LOSSLESS, MediaKind.PROXY, upstreamUrl = "https://u/$i")
            if (i == 1) oldest = g
        }
        assertEquals(500, m.size())
        assertEquals(TokenLookup.NotFound, m.lookup(oldest!!.token))
    }

    @Test
    fun updateProxyReplacesTargetOnlyForLiveProxyGrants() {
        val proxy = manager.issue(
            Service.TIDAL,
            "t1",
            Quality.LOSSLESS,
            MediaKind.PROXY,
            upstreamUrl = "https://old.invalid/a",
            upstreamHeaders = mapOf("X-Old" to "1"),
            contentType = "audio/flac",
        )
        now.set(60_000L)
        val updated = manager.updateProxy(proxy.token, "https://new.invalid/b", mapOf("X-New" to "2"), "audio/mp4")
        assertNotNull(updated)
        assertEquals(proxy.token, updated!!.token)
        assertEquals("https://new.invalid/b", updated.upstreamUrl)
        assertEquals(mapOf("X-New" to "2"), updated.upstreamHeaders)
        assertEquals("audio/mp4", updated.contentType)
        assertEquals(proxy.expiresAtMs, updated.expiresAtMs)
        assertEquals(proxy.absoluteExpiresAtMs, updated.absoluteExpiresAtMs)

        val looked = (manager.lookup(proxy.token) as TokenLookup.Found).grant
        assertEquals("https://new.invalid/b", looked.upstreamUrl)
        assertEquals(mapOf("X-New" to "2"), looked.upstreamHeaders)

        // Content type is kept when the fresh resolve has none.
        val kept = manager.updateProxy(proxy.token, "https://third.invalid/c", emptyMap())
        assertEquals("audio/mp4", kept!!.contentType)

        // Cached grants are not proxy targets.
        val cached = issue("c1")
        assertEquals(null, manager.updateProxy(cached.token, "https://x.invalid", emptyMap()))
        assertEquals(null, manager.updateProxy("A".repeat(32), "https://x.invalid", emptyMap()))

        // Expired tokens cannot be updated.
        now.set(3 * 3600_000L)
        assertEquals(null, manager.updateProxy(proxy.token, "https://y.invalid", emptyMap()))
    }

    @Test
    fun attachDashReplacesManifestAndSegmentsOnlyForLiveDashGrants() {
        val dash = manager.issue(
            Service.TIDAL,
            "t1",
            Quality.HIRES,
            MediaKind.DASH_MANIFEST,
            dashXml = byteArrayOf(1),
        )
        now.set(60_000L)
        val updated = manager.attachDash(dash.token, byteArrayOf(2, 3), listOf("https://cdn.example/0", "https://cdn.example/1"))
        assertNotNull(updated)
        assertEquals(dash.token, updated!!.token)
        assertEquals(listOf(2.toByte(), 3.toByte()), updated.dashXml!!.toList())
        assertEquals(listOf("https://cdn.example/0", "https://cdn.example/1"), updated.dashSegments)
        assertEquals(dash.expiresAtMs, updated.expiresAtMs)
        assertEquals(dash.absoluteExpiresAtMs, updated.absoluteExpiresAtMs)

        val looked = (manager.lookup(dash.token) as TokenLookup.Found).grant
        assertEquals(listOf("https://cdn.example/0", "https://cdn.example/1"), looked.dashSegments)

        val cached = issue("c1")
        assertEquals(null, manager.attachDash(cached.token, byteArrayOf(1), emptyList()))
        assertEquals(null, manager.attachDash("A".repeat(32), byteArrayOf(1), emptyList()))

        now.set(3 * 3600_000L)
        assertEquals(null, manager.attachDash(dash.token, byteArrayOf(1), emptyList()))
    }
}
