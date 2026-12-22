package com.qtide.core.sources.tidal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TidalDashTest {

    @Test
    fun sampleRateAndBitDepthComeFromTheManifest() {
        val xml = """<MPD><Period><AdaptationSet><Representation audioSamplingRate="96000" id="1"></Representation></AdaptationSet></Period></MPD>"""
        assertEquals(96000, TidalDash.sampleRate(xml))
        assertEquals(24, TidalDash.bitDepth(xml, 96000))

        val cd = """<MPD><Representation audioSamplingRate="44100"></Representation></MPD>"""
        assertEquals(44100, TidalDash.sampleRate(cd))
        assertEquals(16, TidalDash.bitDepth(cd, 44100))

        val explicit = """<MPD><Representation audioSamplingRate="96000" bitDepth="16"></Representation></MPD>"""
        assertEquals(16, TidalDash.bitDepth(explicit, 96000))
        assertEquals(16, TidalDash.bitDepth(explicit, 192000))

        assertNull(TidalDash.sampleRate("<MPD/>"))
        assertNull(TidalDash.sampleRate("""<Representation audioSamplingRate="12"/>"""))
        assertNull(TidalDash.bitDepth("<MPD/>", null))
    }

    @Test
    fun relativeBaseUrlAndAttributesAreAbsolutizedAgainstTheManifestUrl() {
        val xml = """<MPD><Period><BaseURL>media/</BaseURL><AdaptationSet><Representation id="audio">
            <SegmentTemplate initialization="${'$'}RepresentationID$/init.mp4" media="${'$'}RepresentationID$/seg-${'$'}Number$.m4s" />
        </Representation></AdaptationSet></Period></MPD>"""

        val prepared = TidalDash.prepare(xml, "https://api.tidal.com/v1/tracks/123/playbackinfopostpaywall")

        assertTrue(prepared.contains("<BaseURL>https://api.tidal.com/v1/tracks/123/media/</BaseURL>"))
        assertTrue(prepared.contains("initialization=\"https://api.tidal.com/v1/tracks/123/media/\$RepresentationID\$/init.mp4\""))
        assertTrue(prepared.contains("media=\"https://api.tidal.com/v1/tracks/123/media/\$RepresentationID\$/seg-\$Number\$.m4s\""))
        assertTrue(prepared.contains("<Representation id=\"audio\">"))
    }

    @Test
    fun absoluteBaseUrlIsKeptAndRelativeAttributesResolveAgainstIt() {
        val xml = """<MPD><Period><BaseURL>https://cdn.tidal.example/music/</BaseURL><AdaptationSet><Representation>
            <SegmentTemplate initialization="init.mp4" media="seg-${'$'}Number$.m4s" />
        </Representation></AdaptationSet></Period></MPD>"""

        val prepared = TidalDash.prepare(xml, "https://api.tidal.com/whatever")

        assertTrue(prepared.contains("<BaseURL>https://cdn.tidal.example/music/</BaseURL>"))
        assertTrue(prepared.contains("initialization=\"https://cdn.tidal.example/music/init.mp4\""))
        assertTrue(prepared.contains("media=\"https://cdn.tidal.example/music/seg-\$Number\$.m4s\""))
    }

    @Test
    fun absoluteUrlsAndUnrelatedAttributesAreUntouched() {
        val xml = """<MPD><Period><AdaptationSet><Representation id="a" audioSamplingRate="96000">
            <BaseURL>https://cdn.example/a/b/</BaseURL>
            <SegmentTemplate timescale="96000" initialization="https://cdn.example/a/init.mp4" media="https://cdn.example/a/seg-${'$'}Number$.m4s" />
        </Representation></AdaptationSet></Period></MPD>"""

        assertEquals(xml, TidalDash.prepare(xml, "https://api.tidal.com/other"))
    }

    @Test
    fun relativeMediaWithoutBaseUrlUsesTheManifestUrlAndProtocolRelativeBecomesHttps() {
        val xml = """<MPD><Representation><SegmentTemplate media="chunks/seg-${'$'}Number$.m4s" initialization="//cdn.example/init.mp4" /></Representation></MPD>"""
        val prepared = TidalDash.prepare(xml, "https://cdn.example/dir/manifest.mpd")
        assertTrue(prepared.contains("media=\"https://cdn.example/dir/chunks/seg-\$Number\$.m4s\""))
        assertTrue(prepared.contains("initialization=\"https://cdn.example/init.mp4\""))

        // Without any base URL a bare relative path cannot be resolved, but //host still can.
        val noBase = TidalDash.prepare(xml, null)
        assertTrue(noBase.contains("media=\"chunks/seg-\$Number\$.m4s\""))
        assertTrue(noBase.contains("initialization=\"https://cdn.example/init.mp4\""))
    }

    @Test
    fun analysisReadsAtmosRepresentationAndRejectsProtectedManifests() {
        val xml = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011"><Period><AdaptationSet contentType="audio">""" +
            """<Representation id="atmos" codecs="ec-3" audioSamplingRate="48000" bandwidth="768000">""" +
            """<AudioChannelConfiguration schemeIdUri="urn:mpeg:dash:23003:3:audio_channel_configuration:2011" value="6"/>""" +
            """<SegmentTemplate initialization="https://audio.example/init.mp4" media="https://audio.example/${'$'}Number$.mp4" startNumber="1">""" +
            """<SegmentTimeline><S d="48000" r="1"/></SegmentTimeline></SegmentTemplate></Representation></AdaptationSet></Period></MPD>"""
        val analysis = TidalDash.analyze(xml)!!
        assertFalse(analysis.protected)
        val best = TidalDash.best(analysis, TidalDash.CodecKind.EC3)!!
        assertEquals(TidalDash.CodecKind.EC3, best.codecKind)
        assertEquals("atmos", best.id)
        assertEquals(48000, best.sampleRate)
        assertEquals(6, best.channels)
        assertEquals(768000L, best.bandwidth)

        val protected = """<MPD><Period><AdaptationSet contentType="audio"><ContentProtection value="cenc"/>""" +
            """<Representation id="a" codecs="flac" audioSamplingRate="96000"/></AdaptationSet></Period></MPD>"""
        val guarded = TidalDash.analyze(protected)!!
        assertTrue(guarded.protected)
        assertTrue(guarded.representations.isEmpty())
        assertNull(TidalDash.best(guarded))
    }

    @Test
    fun analysisPrefersLosslessAndReadsFactsFromAdaptationAndRepresentationId() {
        val xml = """<MPD><Period><AdaptationSet contentType="audio" codecs="flac" audioSamplingRate="96000" mimeType="audio/mp4">""" +
            """<Representation id="FLAC,96000,24" bandwidth="1000"><SegmentTemplate media="a.mp4"/></Representation>""" +
            """<Representation id="FLAC_HIRES,192000,24" codecs="flac" audioSamplingRate="192000" bandwidth="5000000"/>""" +
            """<Representation id="aac" codecs="mp4a.40.2" audioSamplingRate="44100" bandwidth="320000"/>""" +
            """</AdaptationSet></Period></MPD>"""
        val analysis = TidalDash.analyze(xml)!!
        assertEquals(3, analysis.representations.size)
        val best = TidalDash.best(analysis, TidalDash.CodecKind.FLAC)!!
        assertEquals("FLAC_HIRES,192000,24", best.id)
        assertEquals(24, best.bitDepth)
        assertEquals(192000, best.sampleRate)
        val plain = TidalDash.best(analysis)!!
        assertEquals(TidalDash.CodecKind.FLAC, plain.codecKind)
        // Representation without audioSamplingRate inherits the AdaptationSet value; bit depth from the id.
        val inherited = analysis.representations.first { it.id == "FLAC,96000,24" }
        assertEquals(96000, inherited.sampleRate)
        assertEquals(24, inherited.bitDepth)

        // A non-audio AdaptationSet is skipped.
        val video = """<MPD><Period><AdaptationSet contentType="video" mimeType="video/mp4"><Representation id="v" codecs="avc1"/></AdaptationSet></Period></MPD>"""
        assertTrue(TidalDash.analyze(video)!!.representations.isEmpty())
    }

    @Test
    fun namespacePrefixedBaseUrlAndNestedBaseChainAreAbsolutized() {
        val xml = """<mpd:MPD xmlns:mpd="urn:mpeg:dash:schema:mpd:2011"><mpd:BaseURL>https://cdn.example/root/</mpd:BaseURL>""" +
            """<mpd:Period><mpd:BaseURL>audio/</mpd:BaseURL><mpd:AdaptationSet><mpd:Representation id="a">""" +
            """<mpd:SegmentTemplate initialization="init.mp4" media="seg-${'$'}Number$.m4s" /></mpd:Representation></mpd:AdaptationSet></mpd:Period></mpd:MPD>"""
        val prepared = TidalDash.prepare(xml, "https://api.tidal.com/manifest")
        assertTrue(prepared.contains("https://cdn.example/root/audio/"))
        assertTrue(prepared.contains("initialization=\"https://cdn.example/root/audio/init.mp4\""))
        assertTrue(prepared.contains("media=\"https://cdn.example/root/audio/seg-\$Number\$.m4s\""))
    }

    @Test
    fun doctypeManifestsAreRejected() {
        val evil = """<!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]><MPD><Period><AdaptationSet contentType="audio"><Representation id="&xxe;" codecs="flac"/></AdaptationSet></Period></MPD>"""
        assertNull(TidalDash.analyze(evil))
    }

    @Test
    fun preparedDashXmlNeverContainsDataUriPrefix() {
        val xml = """<MPD><Period><Representation audioSamplingRate="96000"><SegmentTimeline><S d="100" r="3"/><S d="50"/></SegmentTimeline></Representation></Period></MPD>"""
        val prepared = TidalDash.prepare(xml, "https://api.tidal.com/playback")
        assertFalse(prepared.contains("data:application/dash+xml"))
        assertEquals(2, TidalDash.segmentHints(prepared))
    }
}
