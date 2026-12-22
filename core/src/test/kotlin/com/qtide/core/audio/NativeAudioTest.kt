package com.qtide.core.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

class NativeAudioTest {

    private fun tempFile(name: String): File {
        val dir = Files.createTempDirectory("qtide-native-audio").toFile()
        dir.deleteOnExit()
        return File(dir, name)
    }

    @Test
    fun sniffRecognisesNativeAndContainerHeaders() {
        assertEquals("flac", NativeAudio.sniff("fLaC".toByteArray(Charsets.ISO_8859_1) + ByteArray(8)))
        assertEquals("mp4", NativeAudio.sniff("ftypM4A ".toByteArray(Charsets.ISO_8859_1)))
        assertEquals("mp3", NativeAudio.sniff("ID3".toByteArray(Charsets.ISO_8859_1) + ByteArray(4)))
        assertEquals("mp3", NativeAudio.sniff(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00)))
        assertEquals("eac3", NativeAudio.sniff(byteArrayOf(0x0B, 0x77, 0x11, 0x22)))
        assertNull(NativeAudio.sniff(byteArrayOf(0x00, 0x01, 0x02, 0x03)))
        assertNull(NativeAudio.sniff(ByteArray(0)))
    }

    @Test
    fun flacHeaderExposesRateAndBitDepth() {
        val info = testFlacStreamInfo(rate = 96000, bitDepth = 24)
        val header = NativeAudio.flacHeader(info)
        assertEquals(42, header.size)
        assertEquals("flac", NativeAudio.sniff(header))
        assertEquals(0x80, header[4].toInt() and 0xff)
        assertEquals(34, header[7].toInt() and 0xff)
        assertEquals(96000, NativeAudio.flacSampleRate(header))
        assertEquals(24, NativeAudio.flacBitDepth(header))

        val cd = NativeAudio.flacHeader(testFlacStreamInfo(rate = 44100, bitDepth = 16))
        assertEquals(44100, NativeAudio.flacSampleRate(cd))
        assertEquals(16, NativeAudio.flacBitDepth(cd))

        assertNull(NativeAudio.flacSampleRate(ByteArray(42)))
        assertNull(NativeAudio.flacBitDepth(ByteArray(42)))
    }

    @Test
    fun flacTotalSamplesRoundTripsThroughStreamInfoAndHeader() {
        val info = testFlacStreamInfo(rate = 96000, bitDepth = 24)
        assertEquals(0L, NativeAudio.flacTotalSamples(info))
        val filled = NativeAudio.withFlacTotalSamples(info, 96_000L * 215)
        assertEquals(20_640_000L, NativeAudio.flacTotalSamples(filled))
        // Rate / bit depth bits are left untouched by the 36-bit sample count.
        val header = NativeAudio.flacHeader(filled)
        assertEquals(96000, NativeAudio.flacSampleRate(header))
        assertEquals(24, NativeAudio.flacBitDepth(header))
        // 36-bit max stays inside the mask.
        val max = NativeAudio.withFlacTotalSamples(info, 0xFFFFFFFFFL)
        assertEquals(0xFFFFFFFFFL, NativeAudio.flacTotalSamples(max))
    }

    @Test
    fun streamInfoComesFromDflaBoxInFmp4Init() {
        val info = testFlacStreamInfo(rate = 44100, bitDepth = 16)
        val init = testFlacInit(info)
        val found = NativeAudio.streamInfoFromInit(init)
        assertNotNull(found)
        assertArrayEquals(info, found)
        assertNull(NativeAudio.streamInfoFromInit(byteArrayOf(1, 2, 3)))
        assertNull(NativeAudio.streamInfoFromInit(testMp4Box("ftyp", ByteArray(8))))
    }

    @Test
    fun layoutAndPayloadsOfFmp4SegmentAreExtracted() {
        val payload1 = ByteArray(10) { (0x10 + it).toByte() }
        val payload2 = ByteArray(6) { (0x40 + it).toByte() }
        val segment = testMp4Box("moof", ByteArray(12)) +
            testMp4Box("mdat", payload1) +
            testMp4Box("free", ByteArray(4)) +
            testMp4Box("mdat", payload2)

        val layout = NativeAudio.layoutFromPrefix(segment, segment.size.toLong())
        assertNotNull(layout)
        assertEquals(segment.size.toLong(), layout!!.totalBytes)
        assertEquals(16L, layout.outputBytes)
        assertEquals(2, layout.payloads.size)

        val out = ByteArrayOutputStream()
        assertEquals(16L, NativeAudio.writePayloads(segment, layout, out))
        assertArrayEquals(payload1 + payload2, out.toByteArray())

        // A prefix too short to cover the second box header cannot yield a layout.
        assertNull(NativeAudio.layoutFromPrefix(segment.copyOfRange(0, 24), segment.size.toLong()))

        val single = testMp4Box("moof", ByteArray(4)) + testMp4Box("mdat", payload1)
        assertEquals(payload1.size.toLong(), NativeAudio.mdatPayloadSize(single))
        val ranges = NativeAudio.payloadRanges(single)
        assertEquals(1, ranges.size)
        assertArrayEquals(payload1, single.copyOfRange(ranges[0].first, ranges[0].last + 1))

        val direct = ByteArrayOutputStream()
        assertEquals(payload1.size.toLong(), NativeAudio.writeMdatPayloads(single, direct))
        assertArrayEquals(payload1, direct.toByteArray())
    }

    @Test
    fun inspectMp4ReadsAlacConfigAndOtherSampleEntries() {
        val alac = testMp4Faststart("alac", ByteArray(8) { 0x5A }, alacDepth = 24, alacRate = 96000)
        val info = NativeAudio.inspectMp4(alac)
        assertNotNull(info)
        assertEquals("alac", info!!.codec)
        assertEquals(24, info.bitDepth)
        assertEquals(96000, info.sampleRate)

        val cd = NativeAudio.inspectMp4(testMp4Faststart("alac", ByteArray(4), alacDepth = 16, alacRate = 44100))!!
        assertEquals(16, cd.bitDepth)
        assertEquals(44100, cd.sampleRate)

        // An `alac` entry without the ALACSpecificConfig still reports the codec.
        val bare = NativeAudio.inspectMp4(testMp4Faststart("alac", ByteArray(4)))!!
        assertEquals("alac", bare.codec)
        assertNull(bare.bitDepth)
        assertNull(bare.sampleRate)

        assertEquals("eac3", NativeAudio.inspectMp4(testMp4Faststart("ec-3", ByteArray(4)))!!.codec)
        assertEquals("aac", NativeAudio.inspectMp4(testMp4Faststart("mp4a", ByteArray(4)))!!.codec)
        assertNull(NativeAudio.inspectMp4(byteArrayOf(1, 2, 3, 4)))
    }

    @Test
    fun inspectMp4ReadsFromDisk() {
        val file = tempFile("track.m4a")
        try {
            file.writeBytes(testMp4Faststart("alac", ByteArray(8), alacDepth = 24, alacRate = 48000))
            val info = NativeAudio.inspectMp4(file)!!
            assertEquals("alac", info.codec)
            assertEquals(24, info.bitDepth)
            assertEquals(48000, info.sampleRate)
        } finally {
            file.parentFile?.deleteRecursively()
        }
    }

    @Test
    fun extractMdatRewritesMp4ToRawElementaryStream() {
        val eac3 = byteArrayOf(0x0B, 0x77, 0x11, 0x22, 0x33, 0x44, 0x55)
        val file = tempFile("atmos.part")
        try {
            file.writeBytes(testMp4Faststart("ec-3", eac3))
            val written = NativeAudio.extractMdatToFile(file)
            assertEquals(eac3.size.toLong(), written)
            assertArrayEquals(eac3, file.readBytes())
            assertEquals("eac3", NativeAudio.sniff(file.readBytes()))

            // A non-MP4 file is left untouched and reports 0.
            val untouched = tempFile("raw.part")
            untouched.writeBytes(eac3)
            assertEquals(0L, NativeAudio.extractMdatToFile(untouched))
            assertArrayEquals(eac3, untouched.readBytes())
            untouched.parentFile?.deleteRecursively()
        } finally {
            file.parentFile?.deleteRecursively()
        }
    }
}
