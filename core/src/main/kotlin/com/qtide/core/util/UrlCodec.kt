package com.qtide.core.util

import java.io.ByteArrayOutputStream
import java.util.Base64

object UrlCodec {
    private val HEX = "0123456789ABCDEF"

    /**
     * Single-pass percent decoding of UTF-8 bytes. With [plusAsSpace] a `+` becomes a
     * space (query strings); path segments keep `+` literal.
     * @throws IllegalArgumentException on malformed `%` escapes or invalid UTF-8.
     */
    fun percentDecode(raw: String, plusAsSpace: Boolean): String {
        if (raw.indexOf('%') < 0 && !(plusAsSpace && raw.indexOf('+') >= 0)) return raw
        val out = ByteArrayOutputStream(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            when {
                c == '%' -> {
                    if (i + 2 >= raw.length) throw IllegalArgumentException("bad escape")
                    val hi = hexVal(raw[i + 1])
                    val lo = hexVal(raw[i + 2])
                    if (hi < 0 || lo < 0) throw IllegalArgumentException("bad escape")
                    out.write((hi shl 4) or lo)
                    i += 3
                }
                c == '+' && plusAsSpace -> {
                    out.write(' '.code)
                    i++
                }
                c.code < 0x80 -> {
                    out.write(c.code)
                    i++
                }
                else -> {
                    // Copy the raw UTF-8 bytes of this char (handles surrogate pairs).
                    val end = if (Character.isHighSurrogate(c) && i + 1 < raw.length) i + 2 else i + 1
                    val chunk = raw.substring(i, end).toByteArray(Charsets.UTF_8)
                    out.write(chunk, 0, chunk.size)
                    i = end
                }
            }
        }
        return decodeUtf8Strict(out.toByteArray())
    }

    private fun decodeUtf8Strict(bytes: ByteArray): String {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        return try {
            decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        } catch (e: java.nio.charset.CharacterCodingException) {
            throw IllegalArgumentException("bad utf-8", e)
        }
    }

    fun percentEncode(text: String): String {
        val out = StringBuilder(text.length)
        for (b in text.toByteArray(Charsets.UTF_8)) {
            val v = b.toInt() and 0xFF
            val ch = v.toChar()
            if (ch.isLetterOrDigit() && v < 0x80 || ch in "-._~") {
                out.append(ch)
            } else {
                out.append('%').append(HEX[v ushr 4]).append(HEX[v and 0x0F])
            }
        }
        return out.toString()
    }

    private fun hexVal(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    fun base64UrlNoPad(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun base64UrlDecode(text: String): ByteArray = Base64.getUrlDecoder().decode(text)

    /** BitChord share code: base64url (no padding) of `{"url":"<url>"}`. */
    fun shareCode(url: String): String {
        val json = "{\"url\":\"$url\"}"
        return base64UrlNoPad(json.toByteArray(Charsets.UTF_8))
    }
}
