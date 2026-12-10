package dev.pocketagent.free

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ModelDownloaderTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val content = ByteArray(200_000) { (it % 251).toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }
    private val model = ModelFile("http://models.test/m.gguf", "m.gguf", content.size.toLong(), sha)
    private val octets = "application/octet-stream".toMediaType()

    /** A client whose server answers with [respond]; it gets the Range header's start offset. */
    private fun client(respond: (Long) -> Pair<Int, okhttp3.ResponseBody>) = OkHttpClient.Builder().addInterceptor { chain ->
        val from = chain.request().header("Range")?.removePrefix("bytes=")?.removeSuffix("-")?.toLong() ?: 0L
        val (code, body) = respond(from)
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("OK").body(body).build()
    }.build()

    private fun download(http: OkHttpClient, dir: File = folder.root) =
        runBlocking { ModelDownloader(http, dir).download(model) {} }

    @Test
    fun downloadsVerifiesAndRenames() {
        val file = download(client { 200 to content.toResponseBody(octets) })
        assertArrayEquals(content, file.readBytes())
        assertFalse(File(folder.root, "m.gguf.part").exists())
    }

    @Test
    fun resumesFromThePartFile() {
        File(folder.root, "m.gguf.part").writeBytes(content.copyOf(50_000))
        var asked = -1L
        val file = download(client { from ->
            asked = from
            206 to content.copyOfRange(from.toInt(), content.size).toResponseBody(octets)
        })
        assertEquals(50_000L, asked)
        assertArrayEquals(content, file.readBytes())
    }

    @Test
    fun stopsWritingAtTheDeclaredSize() {
        val tooMuch = content + ByteArray(5_000_000)
        val error = assertThrows(IOException::class.java) { download(client { 200 to tooMuch.toResponseBody(octets) }) }
        assertTrue(error.message, error.message!!.contains("more than the expected"))
        val part = File(folder.root, "m.gguf.part")
        assertTrue("the part file must not outgrow the model: ${part.length()}", part.length() <= model.sizeBytes)
        assertFalse(File(folder.root, "m.gguf").exists())
    }

    @Test
    fun cancellingStopsABlockedReadAndReleasesTheFile() {
        // A body that sends a little and then blocks until the call is cancelled, as a stalled server would: a real
        // connection fails its blocked read when the call is cancelled, so the stand-in watches the call.
        val reading = CountDownLatch(1)
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val call = chain.call()
            val stalled = object : Source {
                var sent = false
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (!sent) {
                        sent = true
                        sink.write(content, 0, 1000)
                        return 1000
                    }
                    reading.countDown()
                    while (!call.isCanceled()) Thread.sleep(5)
                    throw IOException("Canceled")
                }
                override fun timeout() = Timeout.NONE
                override fun close() = Unit
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(stalled.buffer().asResponseBody(octets, model.sizeBytes)).build()
        }.build()
        val downloader = ModelDownloader(http, folder.root)
        runBlocking {
            val job = CoroutineScope(Dispatchers.IO).launch { downloader.download(model) {} }
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            withTimeout(5_000) { job.cancelAndJoin() }
            assertTrue(job.isCancelled)
        }
        // Nothing holds the part file any more: it is still there for a resume and can be removed.
        val part = File(folder.root, "m.gguf.part")
        assertEquals(1000L, part.length())
        downloader.delete(model)
        assertFalse(part.exists())
    }
}
