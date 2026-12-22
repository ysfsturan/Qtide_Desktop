package com.qtide.core.server

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class GrowingFileResponderTest {

    private fun writeBody(response: HttpResponse): ByteArray {
        val body = response.body
        assertTrue(body is HttpResponse.Body.Stream)
        val out = ByteArrayOutputStream()
        val written = (body as HttpResponse.Body.Stream).write(out)
        assertEquals(out.size().toLong(), written)
        return out.toByteArray()
    }

    @Test
    fun completeFileServesFullAndRangeResponses() {
        val dir = Files.createTempDirectory("qtide-growing").toFile()
        try {
            val file = File(dir, "key.part")
            val data = ByteArray(256) { it.toByte() }
            file.writeBytes(data)
            val job = DownloadJobs.Job("key").apply { complete(DownloadJobs.State.DONE, null) }
            RandomAccessFile(file, "r").use { reader ->
                val full = GrowingFileResponder.respond(
                    HttpRequest.of("GET", "/audio/t"),
                    reader,
                    job,
                    data.size.toLong(),
                    "audio/mp4",
                    mapOf("Content-Disposition" to "attachment; filename=\"x.m4a\""),
                )
                assertEquals(200, full.status)
                assertEquals("audio/mp4", full.headers["Content-Type"])
                assertEquals("bytes", full.headers["Accept-Ranges"])
                assertEquals("256", full.headers["Content-Length"])
                assertEquals("attachment; filename=\"x.m4a\"", full.headers["Content-Disposition"])
                assertArrayEquals(data, writeBody(full))
            }
            RandomAccessFile(file, "r").use { reader ->
                val part = GrowingFileResponder.respond(
                    HttpRequest.of("GET", "/audio/t", headers = mapOf("Range" to "bytes=10-19")),
                    reader,
                    job,
                    data.size.toLong(),
                    "audio/mp4",
                )
                assertEquals(206, part.status)
                assertEquals("bytes 10-19/256", part.headers["Content-Range"])
                assertEquals("10", part.headers["Content-Length"])
                assertArrayEquals(data.copyOfRange(10, 20), writeBody(part))
            }
            RandomAccessFile(file, "r").use { reader ->
                val bad = GrowingFileResponder.respond(
                    HttpRequest.of("GET", "/audio/t", headers = mapOf("Range" to "bytes=999-")),
                    reader,
                    job,
                    data.size.toLong(),
                    "audio/mp4",
                )
                assertEquals(416, bad.status)
                assertEquals("bytes */256", bad.headers["Content-Range"])
            }
            RandomAccessFile(file, "r").use { reader ->
                val head = GrowingFileResponder.respond(
                    HttpRequest.of("HEAD", "/audio/t"),
                    reader,
                    job,
                    data.size.toLong(),
                    "audio/mp4",
                )
                assertEquals(200, head.status)
                assertEquals("256", head.headers["Content-Length"])
                assertTrue(head.body is HttpResponse.Body.Empty)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun waitsForProducerAndServesRangesWhileFileIsStillGrowing() {
        val dir = Files.createTempDirectory("qtide-growing-live").toFile()
        try {
            val file = File(dir, "key.part")
            val data = ByteArray(128) { (it + 1).toByte() }
            val job = DownloadJobs.Job("live")
            val firstHalf = CountDownLatch(1)
            val producer = thread(name = "growing-producer") {
                file.appendBytes(data.copyOfRange(0, 64))
                firstHalf.countDown()
                Thread.sleep(120)
                file.appendBytes(data.copyOfRange(64, data.size))
                job.complete(DownloadJobs.State.DONE, null)
            }
            assertTrue(firstHalf.await(5, TimeUnit.SECONDS))
            val reader = RandomAccessFile(file, "r")
            // Range starting past the bytes already written must block until the producer catches up.
            val response = GrowingFileResponder.respond(
                HttpRequest.of("GET", "/audio/t", headers = mapOf("Range" to "bytes=80-99")),
                reader,
                job,
                data.size.toLong(),
                "audio/mp4",
            )
            assertEquals(206, response.status)
            assertEquals("bytes 80-99/128", response.headers["Content-Range"])
            assertEquals("20", response.headers["Content-Length"])
            val started = System.currentTimeMillis()
            val body = writeBody(response)
            assertTrue("expected to wait for producer", System.currentTimeMillis() - started >= 60)
            assertArrayEquals(data.copyOfRange(80, 100), body)
            producer.join(5_000)
            assertNull(job.error)
        } finally {
            dir.deleteRecursively()
        }
    }
}
