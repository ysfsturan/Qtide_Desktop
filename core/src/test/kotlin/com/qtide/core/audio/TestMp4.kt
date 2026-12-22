package com.qtide.core.audio

/** Test media builders shared by the native audio tests. */

internal fun testMp4Box(type: String, payload: ByteArray): ByteArray {
    val size = 8 + payload.size
    val out = ByteArray(size)
    out[0] = (size ushr 24).toByte()
    out[1] = (size ushr 16).toByte()
    out[2] = (size ushr 8).toByte()
    out[3] = size.toByte()
    type.toByteArray(Charsets.ISO_8859_1).copyInto(out, 4)
    payload.copyInto(out, 8)
    return out
}

/** 34-byte FLAC STREAMINFO payload with the given rate / bit depth / channels. */
internal fun testFlacStreamInfo(rate: Int = 96000, bitDepth: Int = 24, channels: Int = 2): ByteArray {
    val info = ByteArray(34)
    // STREAMINFO: bytes 0-9 block/frame sizes; offset 10 starts the 20-bit rate,
    // 3-bit channels-1, 5-bit bit depth-1 and 36-bit total samples.
    info[10] = (rate ushr 12).toByte()
    info[11] = ((rate ushr 4) and 0xff).toByte()
    info[12] = (((rate and 0x0f) shl 4) or
        (((channels - 1) and 0x07) shl 1) or
        (((bitDepth - 1) ushr 4) and 0x01)).toByte()
    info[13] = (((bitDepth - 1) and 0x0f) shl 4).toByte()
    return info
}

/** Minimal faststart MP4: ftyp + moov/stbl/stsd(sample entry) + mdat. */
internal fun testMp4Faststart(
    fourcc: String,
    mdat: ByteArray,
    alacDepth: Int? = null,
    alacRate: Int? = null,
): ByteArray {
    val config = if (alacDepth != null && alacRate != null) {
        val cfg = ByteArray(36)
        cfg[3] = 36
        "alac".toByteArray(Charsets.ISO_8859_1).copyInto(cfg, 4)
        cfg[17] = alacDepth.toByte()
        cfg[32] = (alacRate ushr 24).toByte()
        cfg[33] = (alacRate ushr 16).toByte()
        cfg[34] = (alacRate ushr 8).toByte()
        cfg[35] = alacRate.toByte()
        cfg
    } else {
        ByteArray(0)
    }
    val entry = testMp4Box(fourcc, ByteArray(28) + config)
    val stsdPayload = ByteArray(8) + entry
    stsdPayload[7] = 1
    val moov = testMp4Box("moov", testMp4Box("stbl", testMp4Box("stsd", stsdPayload)))
    val ftyp = testMp4Box("ftyp", "M4A ".toByteArray(Charsets.ISO_8859_1) + ByteArray(4))
    return ftyp + moov + testMp4Box("mdat", mdat)
}

/** Minimal fMP4 init segment carrying `dfLa` (FLAC STREAMINFO) in an `fLaC` sample entry. */
internal fun testFlacInit(streamInfo: ByteArray): ByteArray {
    val dfLaPayload = byteArrayOf(0, 0, 0, 0, 0x80.toByte(), 0, 0, 34) + streamInfo
    val dfLa = testMp4Box("dfLa", dfLaPayload)
    val entry = testMp4Box("fLaC", ByteArray(28) + dfLa)
    val stsdPayload = ByteArray(8) + entry
    stsdPayload[7] = 1
    val moov = testMp4Box("moov", testMp4Box("trak", testMp4Box("mdia", testMp4Box("minf", testMp4Box("stbl", testMp4Box("stsd", stsdPayload))))))
    val ftyp = testMp4Box("ftyp", "iso6".toByteArray(Charsets.ISO_8859_1) + ByteArray(4))
    return ftyp + moov
}
