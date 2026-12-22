package com.qtide.core.sources.deezer

import com.qtide.core.net.OkHttpHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ChunkDownloadTest {

    @Test
    fun totalBytesParsesContentRange() {
        assertEquals(25_275_843L, DeezerDownloader.totalBytes("bytes 0-8388607/25275843"))
        assertEquals(10L, DeezerDownloader.totalBytes("  bytes 0-9/10 "))
        assertNull(DeezerDownloader.totalBytes(null))
        assertNull(DeezerDownloader.totalBytes(""))
        assertNull(DeezerDownloader.totalBytes("bytes 0-9/*"))
        assertNull(DeezerDownloader.totalBytes("items 0-9/10"))
        assertNull(DeezerDownloader.totalBytes("bytes 0-9/0"))
    }

    @Test
    fun chunkedRangesJoinIntoTheWholeFile() {
        val full = ByteArray(100) { (it + 1).toByte() }
        val server = MockWebServer()
        val ranges = ArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range") ?: ""
                ranges += range
                val spec = range.removePrefix("bytes=")
                val start = spec.substringBefore('-').toInt()
                val end = minOf(spec.substringAfter('-').toInt(), full.size - 1)
                val slice = full.copyOfRange(start, end + 1)
                val resp = MockResponse().setResponseCode(206).setBody(okio.Buffer().write(slice))
                resp.setHeader("Content-Range", "bytes $start-$end/${full.size}")
                return resp
            }
        }
        server.start()
        try {
            val url = server.url("/media/x/file.flac").toString()
            val result = DeezerDownloader.download(OkHttpHttpClient(), url, chunkBytes = 16)
            assertArrayEquals(full, result)
            assertEquals(listOf("bytes=0-15", "bytes=16-31", "bytes=32-47", "bytes=48-63", "bytes=64-79", "bytes=80-95", "bytes=96-99"), ranges)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun serverIgnoringRangeWith200ReturnsWholeBody() {
        val full = ByteArray(200) { (it * 7).toByte() }
        val server = MockWebServer()
        val calls = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                calls.incrementAndGet()
                // Ignores Range and answers 200 with the complete file.
                return MockResponse().setResponseCode(200).setBody(okio.Buffer().write(full))
            }
        }
        server.start()
        try {
            val result = DeezerDownloader.download(OkHttpHttpClient(), server.url("/media/x/file.flac").toString(), chunkBytes = 16)
            assertArrayEquals(full, result)
            assertEquals(1, calls.get())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun missingChunkFailsTheDownload() {
        val full = ByteArray(64) { it.toByte() }
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range").orEmpty()
                val spec = range.removePrefix("bytes=")
                val start = spec.substringBefore('-').toInt()
                val end = minOf(spec.substringAfter('-').toInt(), full.size - 1)
                if (start > 0) {
                    // Second chunk claims 206 but returns too few bytes.
                    val resp = MockResponse().setResponseCode(206).setBody(okio.Buffer().write(full.copyOfRange(start, start + 4)))
                    resp.setHeader("Content-Range", "bytes $start-$end/${full.size}")
                    return resp
                }
                val slice = full.copyOfRange(start, end + 1)
                val resp = MockResponse().setResponseCode(206).setBody(okio.Buffer().write(slice))
                resp.setHeader("Content-Range", "bytes $start-$end/${full.size}")
                return resp
            }
        }
        server.start()
        try {
            val result = DeezerDownloader.download(OkHttpHttpClient(), server.url("/media/x/file.mp3").toString(), chunkBytes = 16)
            assertNull(result)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun non206FollowUpChunkFailsTheDownload() {
        val full = ByteArray(48) { it.toByte() }
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range").orEmpty()
                if (!range.startsWith("bytes=0-")) {
                    return MockResponse().setResponseCode(200).setBody(okio.Buffer().write(full))
                }
                val resp = MockResponse().setResponseCode(206).setBody(okio.Buffer().write(full.copyOfRange(0, 16)))
                resp.setHeader("Content-Range", "bytes 0-15/${full.size}")
                return resp
            }
        }
        server.start()
        try {
            val result = DeezerDownloader.download(OkHttpHttpClient(), server.url("/media/x/file.mp3").toString(), chunkBytes = 16)
            assertNull(result)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun previewUrlsAreDetectedAndRefused() {
        assertTrue(DeezerDownloader.isPreviewUrl("https://cdns-preview-a.dzcdn.net/stream/c-abc-128.mp3"))
        assertTrue(!DeezerDownloader.isPreviewUrl("https://f-cdnt-stream.dzcdn.net/media/abc/file.flac"))
        val failed = runCatching {
            DeezerDownloader.decode("123", "MP3_128", "https://cdns-preview-a.dzcdn.net/stream/x.mp3", ByteArray(10))
        }.exceptionOrNull()
        assertEquals("preview", (failed as com.qtide.core.model.ServiceException).code)
    }
}
