package com.qtide.core.sources.deezer

import com.qtide.core.audio.Blowfish
import com.qtide.core.model.Quality
import com.qtide.core.model.ResolvedStream
import com.qtide.core.model.SecretSource
import com.qtide.core.model.Service
import com.qtide.core.model.ServiceException
import com.qtide.core.server.AudioCache
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DeezerResolveTest {

    private val secrets = SecretSource.of(mapOf(SecretSource.DEEZER_ARL to TEST_ARL))

    private fun client(http: FakeDeezerHttp) = DeezerClient(secrets, http)

    private fun word(data: ByteArray, at: Int): Int =
        ((data[at].toInt() and 0xff) shl 24) or ((data[at + 1].toInt() and 0xff) shl 16) or
            ((data[at + 2].toInt() and 0xff) shl 8) or (data[at + 3].toInt() and 0xff)

    private fun put(data: ByteArray, at: Int, value: Int) {
        data[at] = (value ushr 24).toByte()
        data[at + 1] = (value ushr 16).toByte()
        data[at + 2] = (value ushr 8).toByte()
        data[at + 3] = value.toByte()
    }

    private fun encryptStripe(plain: ByteArray, key: ByteArray): ByteArray {
        val out = plain.copyOf()
        val schedule = Blowfish.Schedule(key)
        var off = 0
        while (off + 2048 <= out.size) {
            var l = 0x00010203
            var r = 0x04050607
            var block = off
            while (block < off + 2048) {
                val enc = schedule.encrypt(word(out, block) xor l, word(out, block + 4) xor r)
                put(out, block, enc[0])
                put(out, block + 4, enc[1])
                l = enc[0]
                r = enc[1]
                block += 8
            }
            off += 6144
        }
        return out
    }

    private fun flacBytes(rate: Int = 96000): ByteArray {
        val bytes = ByteArray(2048) { (it * 3 + 1).toByte() }
        "fLaC".toByteArray(Charsets.US_ASCII).copyInto(bytes, 0)
        bytes[18] = (rate shr 12).toByte()
        bytes[19] = ((rate shr 4) and 0xff).toByte()
        bytes[20] = ((rate and 0x0f) shl 4).toByte()
        return bytes
    }

    @Test
    fun losslessWalksFlacThenMp3AndReturnsCachedStream() {
        val http = FakeDeezerHttp()
        http.enqueueJson(200, userDataJson())
        http.enqueueJson(200, songDataJson())
        http.enqueueJson(200, licenceErrorJson("License token has no sufficient rights"))
        http.enqueueJson(200, licenceUrlJson("https://f-cdnt-stream.dzcdn.net/media/a/file.mp3"))

        val resolved = client(http).resolveStream("3135556", Quality.LOSSLESS) as ResolvedStream.Cached

        assertEquals(AudioCache.keyFor(Service.DEEZER, "3135556", Quality.LOSSLESS), resolved.cacheKey)
        assertEquals("mp3", resolved.meta.format)
        assertEquals("MP3 320", resolved.meta.quality)
        assertEquals(320000, resolved.meta.bitrate)

        assertEquals(4, http.requests.size)
        assertTrue(http.requests[0].url.contains("method=deezer.getUserData"))
        assertTrue(http.requests[1].url.contains("method=song.getData"))
        assertEquals("""{"SNG_ID":"3135556"}""", http.requests[1].body)
        assertTrue(http.requests[1].url.contains("api_token=csrf-1"))
        assertEquals("arl=$TEST_ARL; sid=sid-1", http.requests[1].headers["Cookie"])
        assertTrue(http.requests[2].body.contains("\"format\":\"FLAC\""))
        assertTrue(http.requests[3].body.contains("\"format\":\"MP3_320\""))
        assertTrue(http.requests[2].body.contains("\"license_token\":\"license-token\""))
        assertTrue(http.requests[2].body.contains("\"track_tokens\":[\"track-token\"]"))
        for (r in http.requests) {
            assertFalse(r.body.contains(TEST_ARL))
            assertFalse(r.url.contains(TEST_ARL))
        }
    }

    @Test
    fun flacIsRequestedFirstWhenAccountCanLossless() {
        val http = FakeDeezerHttp()
        http.enqueueJson(200, userDataJson())
        http.enqueueJson(200, songDataJson())
        http.enqueueJson(200, licenceUrlJson("https://f-cdnt-stream.dzcdn.net/media/a/file.flac"))

        val resolved = client(http).resolveStream("3135556", Quality.LOSSLESS) as ResolvedStream.Cached
        assertEquals("flac", resolved.meta.format)
        assertEquals("CD · FLAC", resolved.meta.quality)
        assertEquals(16, resolved.meta.bitDepth)
        assertEquals("audio/flac", resolved.meta.contentType)
        assertEquals(3, http.requests.size)
        assertTrue(http.requests.last().body.contains("\"format\":\"FLAC\""))
    }

    @Test
    fun nonHifiAccountSkipsFlacWithoutAskingForIt() {
        val http = FakeDeezerHttp()
        http.enqueueJson(200, userDataJson(lossless = false))
        http.enqueueJson(200, songDataJson())
        http.enqueueJson(200, licenceUrlJson("https://f-cdnt-stream.dzcdn.net/media/a/file.mp3"))

        val resolved = client(http).resolveStream("3135556", Quality.LOSSLESS) as ResolvedStream.Cached
        assertEquals("MP3 320", resolved.meta.quality)
        val media = http.requests.filter { it.url == "https://media.deezer.com/v1/get_url" }
        assertEquals(1, media.size)
        assertTrue(media.single().body.contains("\"format\":\"MP3_320\""))
        assertFalse(media.single().body.contains("\"format\":\"FLAC\""))
    }

    @Test
    fun personalUploadRequestsOnlyMp3Misc() {
        val http = FakeDeezerHttp()
        http.enqueueJson(200, userDataJson())
        http.enqueueJson(200, songDataJson())
        http.enqueueJson(200, licenceUrlJson("https://f-cdnt-stream.dzcdn.net/media/a/upload.mp3"))

        val resolved = client(http).resolveStream("-12345", Quality.LOSSLESS) as ResolvedStream.Cached
        assertEquals("Upload · MP3", resolved.meta.quality)
        assertEquals("MP3_MISC", http.requests.last().body.substringAfter("\"format\":\"").substringBefore("\""))
    }

    @Test
    fun fallbackCopyReplacesTrackInfo() {
        val http = FakeDeezerHttp()
        http.enqueueJson(200, userDataJson())
        http.enqueueJson(200, songDataJson(trackToken = "old-token", fallbackToken = "new-token"))
        http.enqueueJson(200, licenceUrlJson("https://f-cdnt-stream.dzcdn.net/media/a/file.flac"))

        client(http).resolveStream("3135556", Quality.LOSSLESS)
        assertTrue(http.requests.last().body.contains("\"track_tokens\":[\"new-token\"]"))
    }

    @Test
    fun previewUrlIsNeverAcceptedAndFallsToNextRung() {
        val http = FakeDeezerHttp()
        http.enqueueJson(200, userDataJson())
        http.enqueueJson(200, songDataJson())
        http.enqueueJson(200, licenceUrlJson("https://cdns-preview-a.dzcdn.net/stream/c-abc-128.mp3"))
        http.enqueueJson(200, licenceUrlJson("https://f-cdnt-stream.dzcdn.net/media/a/file.mp3"))

        val resolved = client(http).resolveStream("3135556", Quality.LOSSLESS) as ResolvedStream.Cached
        assertEquals("MP3 320", resolved.meta.quality)
        val media = http.requests.filter { it.url == "https://media.deezer.com/v1/get_url" }
        assertEquals(2, media.size)
    }

    @Test
    fun missingTrackTokenIsNotFoundAndAllRefusalsFailStreamUnavailable() {
        val missing = FakeDeezerHttp()
        missing.enqueueJson(200, userDataJson())
        missing.enqueueJson(200, """{"results":{}}""")
        assertNull(client(missing).resolveStream("nope", Quality.LOSSLESS))

        val refused = FakeDeezerHttp()
        refused.enqueueJson(200, userDataJson())
        refused.enqueueJson(200, songDataJson())
        refused.enqueueJson(200, licenceErrorJson("License token has no sufficient rights"))
        refused.enqueueJson(200, licenceErrorJson("License token has no sufficient rights"))
        refused.enqueueJson(200, licenceErrorJson("License token has no sufficient rights"))
        try {
            client(refused).resolveStream("3135556", Quality.LOSSLESS)
            fail("expected stream_unavailable")
        } catch (e: ServiceException) {
            assertEquals("stream_unavailable", e.code)
            assertFalse(e.message.orEmpty().contains(TEST_ARL))
        }
        val media = refused.requests.filter { it.url == "https://media.deezer.com/v1/get_url" }
        assertEquals(listOf("FLAC", "MP3_320", "MP3_128"), media.map { r ->
            r.body.substringAfter("\"format\":\"").substringBefore("\"")
        })
    }

    @Test
    fun mediaApiHttpFailureAbortsTheLadderImmediately() {
        val http = FakeDeezerHttp()
        http.enqueueJson(200, userDataJson())
        http.enqueueJson(200, songDataJson())
        http.enqueue(503, "down")
        assertServiceException("upstream_error") { client(http).resolveStream("3135556", Quality.LOSSLESS) }
        assertEquals(1, http.requests.count { it.url == "https://media.deezer.com/v1/get_url" })
    }

    @Test
    fun missingArlIsSignedOutWithoutRequestsAndGuestReauthIsSignedOut() {
        val untouched = FakeDeezerHttp()
        val signedOut = DeezerClient(SecretSource.EMPTY, untouched)
        assertServiceException("signed_out") { signedOut.resolveStream("1", Quality.LOSSLESS) }
        assertTrue(untouched.requests.isEmpty())

        val guest = FakeDeezerHttp()
        guest.enqueueJson(200, userDataJson(userId = 0))
        assertServiceException("signed_out") { client(guest).resolveStream("1", Quality.LOSSLESS) }

        val free = FakeDeezerHttp()
        free.enqueueJson(200, userDataJson(streaming = false))
        assertServiceException("not_streamable") { client(free).resolveStream("1", Quality.LOSSLESS) }
    }

    @Test
    fun csrfRefusalReopensSessionOnceAndRetries() {
        val http = FakeDeezerHttp()
        http.enqueueJson(200, userDataJson())
        http.enqueueJson(200, """{"error":{"CSRF":"Invalid CSRF token"},"results":null}""")
        http.enqueueJson(200, userDataJson())
        http.enqueueJson(200, songDataJson())
        http.enqueueJson(200, licenceUrlJson("https://f-cdnt-stream.dzcdn.net/media/a/file.flac"))

        val resolved = client(http).resolveStream("3135556", Quality.LOSSLESS) as ResolvedStream.Cached
        assertEquals("flac", resolved.meta.format)
        assertEquals(2, http.requests.count { it.url.contains("method=deezer.getUserData") })
        assertEquals(2, http.requests.count { it.url.contains("method=song.getData") })
        assertTrue(http.requests[0].url.contains("api_token=null"))
        assertTrue(http.requests[1].url.contains("api_token=csrf-1"))
    }

    @Test
    fun ioFailureBecomesUpstreamError() {
        val http = FakeDeezerHttp()
        http.enqueueFailure(java.io.IOException("boom"))
        assertServiceException("upstream_error") { client(http).resolveStream("1", Quality.LOSSLESS) }
    }

    @Test
    fun cachedAudioDownloadsDecryptsAndDescribesFlac() {
        val plain = flacBytes(96000)
        val raw = encryptStripe(plain, DeezerDownloader.blowfishKey("3135556"))
        assertFalse(plain.contentEquals(raw))
        val http = FakeDeezerHttp()
        http.enqueueJson(200, userDataJson())
        http.enqueueJson(200, songDataJson())
        http.enqueueJson(200, licenceUrlJson("https://f-cdnt-stream.dzcdn.net/media/abc/file.flac"))
        http.enqueueStream(
            206,
            raw,
            mapOf("Content-Range" to "bytes 0-${raw.size - 1}/${raw.size}", "Content-Type" to "audio/flac"),
        )

        val c = client(http)
        val audio = c.cachedAudio("3135556", Quality.LOSSLESS)

        assertNotNull(audio)
        assertArrayEquals(plain, audio!!.bytes)
        assertEquals("audio/flac", audio.mime)
        assertEquals("flac", audio.codec)
        assertEquals(96000, audio.sampleRate)
        assertEquals(16, audio.bitDepth)
        assertNull(audio.bitrate)
        assertEquals("CD · FLAC", audio.label)
        assertTrue(c.lastTiming.contains("FLAC"))
        val download = http.requests.last()
        assertEquals("https://f-cdnt-stream.dzcdn.net/media/abc/file.flac", download.url)
        assertEquals("bytes=0-8388607", download.headers["Range"])
        assertTrue(download.headers["User-Agent"].orEmpty().contains("Chrome/124"))
    }

    @Test
    fun cachedAudioDoesNotDecryptPlainPathsAndReportsMp3() {
        val bytes = ByteArray(128) { 0x55 }
        val http = FakeDeezerHttp()
        http.enqueueJson(200, userDataJson(lossless = false))
        http.enqueueJson(200, songDataJson())
        http.enqueueJson(200, licenceUrlJson("https://cdn.example/plain/file.mp3"))
        http.enqueueStream(200, bytes)

        val audio = client(http).cachedAudio("3135556", Quality.HIGH)!!
        assertArrayEquals(bytes, audio.bytes)
        assertEquals("audio/mpeg", audio.mime)
        assertEquals("mp3", audio.codec)
        assertEquals(44100, audio.sampleRate)
        assertEquals(320000, audio.bitrate)
        assertEquals("MP3 320", audio.label)
    }

    @Test
    fun cachedAudioFailureBecomesServiceException() {
        val http = FakeDeezerHttp()
        http.enqueueJson(200, userDataJson())
        http.enqueueJson(200, songDataJson())
        http.enqueueJson(200, licenceUrlJson("https://f-cdnt-stream.dzcdn.net/media/a/file.flac"))
        http.enqueueStream(500, ByteArray(0))
        assertServiceException("upstream_error") { client(http).cachedAudio("3135556", Quality.LOSSLESS) }
    }

    private fun assertServiceException(code: String, block: () -> Unit) {
        try {
            block()
            fail("expected ServiceException($code)")
        } catch (e: ServiceException) {
            assertEquals(code, e.code)
        }
    }
}
