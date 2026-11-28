package com.looker.droidify.network

import com.looker.droidify.network.header.authentication
import com.looker.droidify.network.header.ifModifiedSince
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Response
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class OkHttpDownloaderTest {

    private val server = MockWebServer()

    private val client = OkHttpClient.Builder()
        .connectTimeout(500, TimeUnit.MILLISECONDS)
        .readTimeout(500, TimeUnit.MILLISECONDS)
        .build()

    private val downloader = OkHttpDownloader(client, Dispatchers.IO)

    @BeforeEach
    fun setup() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.url.encodedPath) {
                    "/success" -> MockResponse(code = 200, body = "success")
                    "/notfound" -> MockResponse(code = 404)
                    "/notmodified" -> MockResponse(code = 304)
                    "/authenticate" -> MockResponse(code = 401)
                    "/stalled" -> MockResponse.Builder().body("stalled")
                        .bodyDelay(4, TimeUnit.SECONDS).build()
                    "/partial" -> MockResponse.Builder().code(206)
                        .addHeader("Content-Range", "bytes 3-6/7")
                        .addHeader("ETag", "\"release\"")
                        .body("cess").build()

                    "/unsatisfiable" -> if (request.headers["Range"] != null) {
                        MockResponse(code = 416)
                    } else {
                        MockResponse(code = 200, body = "fresh")
                    }

                    "/wrong-range" -> if (request.headers["Range"] != null) {
                        MockResponse.Builder().code(206)
                            .addHeader("Content-Range", "bytes 2-5/6")
                            .body("junk").build()
                    } else {
                        MockResponse(code = 200, body = "fresh")
                    }

                    else -> TODO("Not implemented for: ${request.url.encodedPath}")
                }
        }
        server.start()
    }

    @AfterEach
    fun teardown() {
        server.close()
    }

    private fun url(path: String): String = server.url(path).toString()

    @Test
    fun `head call success`() = runTest {
        val response = downloader.headCall(url("/success"))
        assertIs<NetworkResponse.Success>(response)
    }

    @Test
    fun `head call if path not found`() = runTest {
        val response = downloader.headCall(url("/notfound"))
        assertIs<NetworkResponse.Error.Http>(response)
    }

    @Test
    fun `save text to file success`() = runTest {
        val file = File.createTempFile("test", "success")
        val response = downloader.downloadToFile(
            url("/success"),
            target = file,
        )
        assertIs<NetworkResponse.Success>(response)
        assertEquals("success", file.readText())
    }

    @Test
    fun `save text to read-only file`() = runTest {
        val file = File.createTempFile("test", "success")
        file.setReadOnly()
        val response = downloader.downloadToFile(
            url("/success"),
            target = file,
        )
        assertIs<NetworkResponse.Error.IO>(response)
    }

    @Test
    fun `save text to file with refused connection`() = runTest {
        val port = server.port
        server.close()
        val file = File.createTempFile("test", "success")
        val response = downloader.downloadToFile(
            "http://localhost:$port/success",
            target = file,
        )
        assertIs<NetworkResponse.Error.ConnectionTimeout>(response)
    }

    @Test
    fun `save text to file if not modified`() = runTest {
        val file = File.createTempFile("test", "success")
        val response = downloader.downloadToFile(
            url("/notmodified"),
            target = file,
            headers = {
                ifModifiedSince("")
            },
        )
        assertIs<NetworkResponse.Success>(response)
        assertEquals("", file.readText())
    }

    @Test
    fun `save text to file with wrong authentication`() = runTest {
        val file = File.createTempFile("test", "success")
        val response = downloader.downloadToFile(
            url("/authenticate"),
            target = file,
            headers = {
                authentication(
                    "iamlooker",
                    "sneakypeaky",
                )
            },
        )
        assertIs<NetworkResponse.Error.Http>(response)
    }

    @Test
    fun `valid partial response appends the remaining bytes`() = runTest {
        partialFile("/partial") { file ->
            val response = downloader.downloadToFile(url("/partial"), file, resume = true)
            assertIs<NetworkResponse.Success>(response)
            assertEquals("success", file.readText())
            val request = server.takeRequest()
            assertEquals("bytes=3-", request.headers["Range"])
            assertEquals("\"release\"", request.headers["If-Range"])
            assertEquals("identity", request.headers["Accept-Encoding"])
        }
    }

    @Test
    fun `full response replaces partial content and resets progress`() = runTest {
        partialFile("/success") { file ->
            var received = 0L
            val response = downloader.downloadToFile(url("/success"), file, resume = true) { read, _ ->
                received = read.value
            }
            assertIs<NetworkResponse.Success>(response)
            assertEquals("success", file.readText())
            assertEquals(7L, received)
            assertEquals("bytes=3-", server.takeRequest().headers["Range"])
        }
    }

    @Test
    fun `unusable ranges restart with a full request`() = runTest {
        for (path in listOf("/unsatisfiable", "/wrong-range")) {
            partialFile(path) { file ->
                val response = downloader.downloadToFile(url(path), file, resume = true)
                assertIs<NetworkResponse.Success>(response)
                assertEquals("fresh", file.readText())
                assertEquals("bytes=3-", server.takeRequest().headers["Range"])
                assertNull(server.takeRequest().headers["Range"])
            }
        }
    }

    @Test
    fun `not modified leaves the target intact`() = runTest {
        partialFile("/notmodified") { file ->
            val response = downloader.downloadToFile(url("/notmodified"), file)
            assertEquals(304, assertIs<NetworkResponse.Success>(response).statusCode)
            assertEquals("suc", file.readText())
        }
    }

    @Test
    fun `cancellation closes a stalled body before the read timeout`() = runBlocking {
        val headersReceived = CompletableDeferred<Unit>()
        val stalledClient = client.newBuilder()
            .readTimeout(10, TimeUnit.SECONDS)
            .eventListener(object : EventListener() {
                override fun responseHeadersEnd(call: Call, response: Response) {
                    headersReceived.complete(Unit)
                }
            })
            .build()
        val file = File.createTempFile("download", ".apk")
        try {
            val job = launch {
                OkHttpDownloader(stalledClient, Dispatchers.IO).downloadToFile(url("/stalled"), file)
            }
            withTimeout(2_000) {
                headersReceived.await()
                job.cancelAndJoin()
            }
        } finally {
            file.delete()
        }
        Unit
    }

    private suspend fun partialFile(path: String, test: suspend (File) -> Unit) {
        val file = File.createTempFile("download", ".apk")
        val validator = file.downloadValidatorFile()
        try {
            file.writeText("suc")
            validator.writeText("${url(path)}\n\"release\"")
            test(file)
        } finally {
            validator.delete()
            file.delete()
        }
    }
}
