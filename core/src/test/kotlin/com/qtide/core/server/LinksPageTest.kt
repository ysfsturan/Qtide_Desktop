package com.qtide.core.server

import com.qtide.core.model.Service
import com.qtide.core.util.UrlCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinksPageTest {
    private val key = "0123456789abcdef0123456789abcdef"
    private val base = "http://192.168.1.20:8765"

    @Test
    fun pageListsEveryTargetAndServiceFromTheRequestBase() {
        val html = LinksPage.render(base, key, "en", "1.4.6")
        assertTrue(html.startsWith("<!DOCTYPE html>"))
        assertTrue(html.contains("<html lang=\"en\">"))
        for (s in Service.entries) {
            val mochy = "$base/$key/${s.slug}"
            val bc = "$base/$key/bc/${s.slug}"
            val lw = "$base/$key/lw/${s.slug}"
            assertTrue("missing Mochy link $mochy", html.contains(">$mochy<"))
            assertTrue("missing BitChord link $bc", html.contains(">$bc<"))
            assertTrue("missing LastWave link $lw", html.contains(">$lw<"))
            assertTrue("missing share code for ${s.slug}", html.contains(">${UrlCodec.shareCode(bc)}<"))
            assertTrue("missing service name ${s.brandName}", html.contains(s.brandName))
        }
        assertTrue(html.contains(base))
        assertTrue(html.contains("1.4.6"))
        assertTrue(html.contains(">Copy</button>"))
    }

    @Test
    fun turkishLanguageAndHtmlEscaping() {
        val html = LinksPage.render("http://192.168.1.20:8765/\"<x>", key, "tr", "1.4.6")
        assertTrue(html.contains("<html lang=\"tr\">"))
        assertTrue(html.contains("Kopyala"))
        assertTrue(html.contains("1.4.6"))
        assertFalse(html.contains("<x>"))
        assertTrue(html.contains("&quot;&lt;x&gt;"))
    }

    @Test
    fun responseCarriesHtmlSecurityHeaders() {
        val r = LinksPage.response(base, key, "en", "1.4.6")
        assertEquals(200, r.status)
        assertEquals(LinksPage.CONTENT_TYPE, r.headers["Content-Type"])
        assertEquals("no-store", r.headers["Cache-Control"])
        assertEquals("no-referrer", r.headers["Referrer-Policy"])
        assertEquals("nosniff", r.headers["X-Content-Type-Options"])
        assertEquals("DENY", r.headers["X-Frame-Options"])
        assertTrue(r.headers["Content-Security-Policy"]!!.contains("default-src 'none'"))
        val body = String((r.body as HttpResponse.Body.Bytes).bytes, Charsets.UTF_8)
        assertTrue(body.contains(base))
    }
}
