package com.qtide.core.sources.deezer

import com.qtide.core.model.Quality
import org.junit.Assert.assertEquals
import org.junit.Test

class DeezerLadderTest {

    @Test
    fun qualityChipsMapToFormatLadders() {
        assertEquals(listOf("FLAC", "MP3_320", "MP3_128"), DeezerClient.ladder(Quality.LOSSLESS))
        assertEquals(listOf("MP3_320", "MP3_128"), DeezerClient.ladder(Quality.HIGH))
        assertEquals(listOf("MP3_128"), DeezerClient.ladder(Quality.LOW))
    }

    @Test
    fun streamMetaFollowsTheGrantedFormat() {
        val flac = DeezerClient.metaFor("FLAC")
        assertEquals("flac", flac.format)
        assertEquals("flac", flac.codec)
        assertEquals("CD · FLAC", flac.quality)
        assertEquals(44100, flac.sampleRate)
        assertEquals(16, flac.bitDepth)
        assertEquals("audio/flac", flac.contentType)

        val mp3 = DeezerClient.metaFor("MP3_320")
        assertEquals("mp3", mp3.format)
        assertEquals(320000, mp3.bitrate)
        assertEquals("MP3 320", mp3.quality)

        assertEquals(128000, DeezerClient.metaFor("MP3_128").bitrate)
        assertEquals("Upload · MP3", DeezerClient.metaFor("MP3_MISC").quality)
    }
}
