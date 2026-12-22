package com.qtide.core.server

import com.qtide.core.sources.tidal.TidalDash
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

class DashProxyTest {
    private val localBase = "http://127.0.0.1:8765/key/audio/TOKEN"

    /** Tidal's real "Starboy" manifest shape (timeline + $Number$ + escaped &amp; in query). */
    private val starboy = """<?xml version='1.0' encoding='UTF-8'?><MPD xmlns="urn:mpeg:dash:schema:mpd:2011" """ +
        """profiles="urn:mpeg:dash:profile:isoff-main:2011" type="static" minBufferTime="PT3.993S" """ +
        """mediaPresentationDuration="PT3M50.461S"><Period id="0"><AdaptationSet id="0" contentType="audio" """ +
        """mimeType="audio/mp4" lang="und" group="main" segmentAlignment="true">""" +
        """<Representation id="FLAC,44100,16" codecs="flac" bandwidth="928340" audioSamplingRate="44100">""" +
        """<SegmentTemplate timescale="44100" """ +
        """initialization="https://sp-ad-cf.audio.tidal.com/mediatracks/BLOB/0.mp4?Policy=P&amp;Signature=S" """ +
        """media="https://sp-ad-cf.audio.tidal.com/mediatracks/BLOB/${'$'}Number${'$'}.mp4?Policy=P&amp;Signature=S" """ +
        """startNumber="1"><SegmentTimeline><S d="176128" r="56"/><S d="124050"/></SegmentTimeline>""" +
        """</SegmentTemplate></Representation></AdaptationSet></Period></MPD>"""

    private fun parse(xml: String): Element {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = false
        return factory.newDocumentBuilder().parse(InputSource(StringReader(xml))).documentElement
    }

    private fun children(parent: Element, name: String): List<Element> {
        val out = ArrayList<Element>()
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val child = nodes.item(i) as? Element ?: continue
            if (child.tagName == name) out += child
        }
        return out
    }

    private fun descendants(root: Element, name: String): List<Element> {
        val out = ArrayList<Element>()
        fun walk(el: Element) {
            val nodes = el.childNodes
            for (i in 0 until nodes.length) {
                val child = nodes.item(i) as? Element ?: continue
                if (child.tagName == name) out += child
                walk(child)
            }
        }
        walk(root)
        return out
    }

    @Test
    fun starboyTemplateBecomesLocalSegmentList() {
        val result = DashProxy.rewrite(starboy.toByteArray(), "$localBase/")
        assertNotNull(result)
        val segments = result!!.segments
        assertEquals(59, segments.size)
        assertEquals("https://sp-ad-cf.audio.tidal.com/mediatracks/BLOB/0.mp4?Policy=P&Signature=S", segments[0])
        assertEquals("https://sp-ad-cf.audio.tidal.com/mediatracks/BLOB/1.mp4?Policy=P&Signature=S", segments[1])
        assertEquals("https://sp-ad-cf.audio.tidal.com/mediatracks/BLOB/58.mp4?Policy=P&Signature=S", segments[58])

        val xml = result.xml.toString(Charsets.UTF_8)
        assertFalse(xml.contains("sp-ad-cf"))
        assertFalse(xml.contains("Signature"))
        assertFalse(xml.contains("SegmentTemplate"))

        val root = parse(xml)
        val reps = descendants(root, "Representation")
        assertEquals(1, reps.size)
        assertEquals("FLAC,44100,16", reps[0].getAttribute("id"))
        assertEquals("flac", reps[0].getAttribute("codecs"))
        assertEquals("44100", reps[0].getAttribute("audioSamplingRate"))
        assertEquals("928340", reps[0].getAttribute("bandwidth"))

        val list = children(reps[0], "SegmentList").single()
        assertEquals("44100", list.getAttribute("timescale"))
        assertEquals("1", list.getAttribute("startNumber"))
        val init = children(list, "Initialization").single()
        assertEquals("$localBase/d/0", init.getAttribute("sourceURL"))

        val s = children(children(list, "SegmentTimeline").single(), "S")
        assertEquals(58, s.size)
        assertEquals("176128", s.first().getAttribute("d"))
        assertEquals("0", s.first().getAttribute("t"))
        assertEquals("124050", s.last().getAttribute("d"))
        assertEquals((57L * 176128L).toString(), s.last().getAttribute("t"))

        val urls = children(list, "SegmentURL")
        assertEquals(58, urls.size)
        assertEquals("$localBase/d/1", urls.first().getAttribute("media"))
        assertEquals("$localBase/d/58", urls.last().getAttribute("media"))

        // Metadata extraction still works on the rewritten manifest.
        val analysis = TidalDash.analyze(xml)
        assertNotNull(analysis)
        assertFalse(analysis!!.protected)
        val rep = TidalDash.best(analysis)!!
        assertEquals("flac", rep.codec)
        assertEquals(44100, rep.sampleRate)
        assertEquals(44100, TidalDash.sampleRate(xml))
    }

    @Test
    fun timelineTemplateExpandsTimeBandwidthRepresentationIdAndEscapesDollar() {
        val xml = """<MPD mediaPresentationDuration="PT10S"><Period><AdaptationSet contentType="audio" mimeType="audio/mp4">""" +
            """<Representation id="FLAC,48000,24" codecs="flac" bandwidth="1000000" audioSamplingRate="48000">""" +
            """<SegmentTemplate timescale="48000" startNumber="5" """ +
            """initialization="https://cdn.example/${'$'}RepresentationID${'$'}/init-${'$'}Bandwidth${'$'}.mp4" """ +
            """media="https://cdn.example/s/${'$'}Time${'$'}-${'$'}Number${'$'}.m4s?x=${'$'}${'$'}">""" +
            """<SegmentTimeline><S t="0" d="48000" r="-1"/><S t="96000" d="24000"/></SegmentTimeline>""" +
            """</SegmentTemplate></Representation></AdaptationSet></Period></MPD>"""

        val result = DashProxy.rewrite(xml.toByteArray(), localBase)!!
        assertEquals(4, result.segments.size)
        assertEquals("https://cdn.example/FLAC,48000,24/init-1000000.mp4", result.segments[0])
        assertEquals("https://cdn.example/s/0-5.m4s?x=$", result.segments[1])
        assertEquals("https://cdn.example/s/48000-6.m4s?x=$", result.segments[2])
        assertEquals("https://cdn.example/s/96000-7.m4s?x=$", result.segments[3])

        val served = result.xml.toString(Charsets.UTF_8)
        assertFalse(served.contains("cdn.example"))
        val list = descendants(parse(served), "SegmentList").single()
        val s = children(children(list, "SegmentTimeline").single(), "S")
        assertEquals(3, s.size)
        assertEquals(listOf("0", "48000", "96000"), s.map { it.getAttribute("t") })
        assertEquals(listOf("48000", "48000", "24000"), s.map { it.getAttribute("d") })
        assertEquals(3, children(list, "SegmentURL").size)
    }

    @Test
    fun durationOnlyTemplateExpandsByPeriodDuration() {
        val xml = """<MPD mediaPresentationDuration="PT0H0M10S"><Period><AdaptationSet contentType="audio" mimeType="audio/mp4">""" +
            """<Representation id="a" codecs="flac" bandwidth="500000" audioSamplingRate="44100">""" +
            """<SegmentTemplate timescale="1000" duration="2000" startNumber="1" """ +
            """initialization="https://cdn.example/init-${'$'}RepresentationID${'$'}.mp4" """ +
            """media="https://cdn.example/${'$'}RepresentationID${'$'}/${'$'}Bandwidth${'$'}/${'$'}Time${'$'}-${'$'}Number${'$'}.m4s"/>""" +
            """</Representation></AdaptationSet></Period></MPD>"""

        val result = DashProxy.rewrite(xml.toByteArray(), localBase)!!
        assertEquals(6, result.segments.size)
        assertEquals("https://cdn.example/init-a.mp4", result.segments[0])
        assertEquals("https://cdn.example/a/500000/0-1.m4s", result.segments[1])
        assertEquals("https://cdn.example/a/500000/8000-5.m4s", result.segments[5])

        val served = result.xml.toString(Charsets.UTF_8)
        assertFalse(served.contains("cdn.example"))
        val list = descendants(parse(served), "SegmentList").single()
        val s = children(children(list, "SegmentTimeline").single(), "S")
        assertEquals(5, s.size)
        assertEquals(0L, s[0].getAttribute("t").toLong())
        assertEquals(8000L, s[4].getAttribute("t").toLong())
        assertEquals(5, children(list, "SegmentURL").size)
    }

    @Test
    fun segmentListIsRewrittenWithInitializationAndRanges() {
        val xml = """<MPD mediaPresentationDuration="PT8S"><Period><AdaptationSet contentType="audio" mimeType="audio/mp4">""" +
            """<Representation id="x" codecs="flac" bandwidth="500000">""" +
            """<SegmentList timescale="1000" duration="4000">""" +
            """<Initialization sourceURL="https://cdn.example/init.mp4" range="0-99"/>""" +
            """<SegmentURL media="https://cdn.example/seg.mp4" mediaRange="100-199"/>""" +
            """<SegmentURL media="https://cdn.example/seg.mp4" mediaRange="200-299"/>""" +
            """</SegmentList></Representation></AdaptationSet></Period></MPD>"""

        val result = DashProxy.rewrite(xml.toByteArray(), localBase)!!
        assertEquals(
            listOf("https://cdn.example/init.mp4", "https://cdn.example/seg.mp4", "https://cdn.example/seg.mp4"),
            result.segments,
        )
        val served = result.xml.toString(Charsets.UTF_8)
        assertFalse(served.contains("cdn.example"))
        val list = descendants(parse(served), "SegmentList").single()
        val init = children(list, "Initialization").single()
        assertEquals("$localBase/d/0", init.getAttribute("sourceURL"))
        assertEquals("0-99", init.getAttribute("range"))
        val urls = children(list, "SegmentURL")
        assertEquals(listOf("$localBase/d/1", "$localBase/d/2"), urls.map { it.getAttribute("media") })
        assertEquals(listOf("100-199", "200-299"), urls.map { it.getAttribute("mediaRange") })
    }

    @Test
    fun segmentBaseRewritesBaseUrlAndKeepsInitRange() {
        val xml = """<MPD><Period><AdaptationSet contentType="audio"><Representation id="r" codecs="flac" bandwidth="1">""" +
            """<BaseURL>https://cdn.example/track.m4a</BaseURL>""" +
            """<SegmentBase indexRange="800-999" timescale="44100"><Initialization range="0-799"/></SegmentBase>""" +
            """</Representation></AdaptationSet></Period></MPD>"""

        val result = DashProxy.rewrite(xml.toByteArray(), localBase)!!
        assertEquals(listOf("https://cdn.example/track.m4a"), result.segments)
        val served = result.xml.toString(Charsets.UTF_8)
        assertFalse(served.contains("cdn.example"))
        val rep = descendants(parse(served), "Representation").single()
        assertEquals("$localBase/d/0", children(rep, "BaseURL").single().textContent.trim())
        val base = children(rep, "SegmentBase").single()
        assertEquals("800-999", base.getAttribute("indexRange"))
        assertEquals("44100", base.getAttribute("timescale"))
        val init = children(base, "Initialization").single()
        assertEquals("0-799", init.getAttribute("range"))
        assertFalse(init.hasAttribute("sourceURL"))
    }

    @Test
    fun relativeUrlsResolveAgainstTheBaseUrlHierarchyAndInheritedTemplate() {
        val xml = """<MPD mediaPresentationDuration="PT2S"><Period><BaseURL>https://cdn.example/root/</BaseURL>""" +
            """<AdaptationSet contentType="audio" mimeType="audio/mp4">""" +
            """<SegmentTemplate timescale="1000" duration="1000" initialization="init.mp4"/>""" +
            """<Representation id="FLAC" codecs="flac" bandwidth="9"><BaseURL>track/</BaseURL>""" +
            """<SegmentTemplate media="seg-${'$'}Number${'$'}.m4s"/>""" +
            """</Representation></AdaptationSet></Period></MPD>"""

        val result = DashProxy.rewrite(xml.toByteArray(), localBase)!!
        assertEquals(
            listOf(
                "https://cdn.example/root/track/init.mp4",
                "https://cdn.example/root/track/seg-1.m4s",
                "https://cdn.example/root/track/seg-2.m4s",
            ),
            result.segments,
        )
        val served = result.xml.toString(Charsets.UTF_8)
        assertFalse(served.contains("cdn.example"))
        assertFalse(served.contains("BaseURL"))
    }

    @Test
    fun unrewritableManifestsReturnNull() {
        assertNull(DashProxy.rewrite("not xml".toByteArray(), localBase))
        assertNull(DashProxy.rewrite("<MPD></MPD>".toByteArray(), localBase))
        assertNull(DashProxy.rewrite("<MPD><Period><AdaptationSet/></Period></MPD>".toByteArray(), localBase))
        val noMedia = """<MPD mediaPresentationDuration="PT4S"><Period><AdaptationSet><Representation id="a">""" +
            """<SegmentTemplate timescale="1000" duration="1000"/></Representation></AdaptationSet></Period></MPD>"""
        assertNull(DashProxy.rewrite(noMedia.toByteArray(), localBase))
        val unknownToken = """<MPD mediaPresentationDuration="PT4S"><Period><AdaptationSet><Representation id="a">""" +
            """<SegmentTemplate timescale="1000" duration="1000" media="https://cdn.example/${'$'}Bogus${'$'}.m4s"/>""" +
            """</Representation></AdaptationSet></Period></MPD>"""
        assertNull(DashProxy.rewrite(unknownToken.toByteArray(), localBase))
        val noPeriodDuration = """<MPD><Period><AdaptationSet><Representation id="a">""" +
            """<SegmentTemplate timescale="1000" duration="1000" media="https://cdn.example/${'$'}Number${'$'}.m4s"/>""" +
            """</Representation></AdaptationSet></Period></MPD>"""
        assertNull(DashProxy.rewrite(noPeriodDuration.toByteArray(), localBase))
        val mismatchedList = """<MPD><Period><AdaptationSet><Representation id="a">""" +
            """<SegmentList timescale="1000" duration="1000"><SegmentTimeline><S d="1000" r="2"/></SegmentTimeline>""" +
            """<SegmentURL media="https://cdn.example/1.m4s"/><SegmentURL media="https://cdn.example/2.m4s"/>""" +
            """</SegmentList></Representation></AdaptationSet></Period></MPD>"""
        assertNull(DashProxy.rewrite(mismatchedList.toByteArray(), localBase))
    }
}
