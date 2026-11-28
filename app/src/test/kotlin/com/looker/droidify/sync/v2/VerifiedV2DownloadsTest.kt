package com.looker.droidify.sync.v2

import com.looker.droidify.data.model.Fingerprint
import com.looker.droidify.network.OkHttpDownloader
import com.looker.droidify.sync.v2.model.EntryFile
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class VerifiedV2DownloadsTest {
    @Test
    fun `signed entry must match the configured repository fingerprint`() = runTest {
        val jar = requireNotNull(javaClass.getResourceAsStream("/izzy_entry.jar")).use { it.readBytes() }
        val fingerprint = Fingerprint("3BF0D6ABFEAE2F401707B6D966BE743BF0EEE49C2561B9BA39073711F628937A")
        MockWebServer().use { server ->
            server.start()
            repeat(2) { server.enqueue(MockResponse.Builder().body(Buffer().write(jar)).build()) }
            val downloader = OkHttpDownloader(OkHttpClient(), Dispatchers.IO)
            val verified = VerifiedV2Downloads(downloader, server.url("/repo/").toString()) {}
            val target = File.createTempFile("entry", ".jar")
            try {
                val entry = requireNotNull(verified.entry(target, fingerprint))
                assertEquals(fingerprint, entry.fingerprint)
                assertEquals("/index-v2.json", entry.entry.index.name)
                assertFailsWith<IOException> { verified.entry(target, Fingerprint("0".repeat(64))) }
            } finally {
                target.delete()
            }
        }
    }

    @Test
    fun `trusts a complete response only when it matches the signed size and checksum`() = runTest {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse(code = 200, body = "hello"))
            server.enqueue(MockResponse(code = 200, body = "other"))
            server.enqueue(MockResponse(code = 404))
            val index = EntryFile(
                name = "/diff/10.json",
                sha256 = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824",
                size = 5,
                numPackages = 1,
            )
            val downloader = OkHttpDownloader(OkHttpClient(), Dispatchers.IO)
            val verified = VerifiedV2Downloads(downloader, server.url("/repo/").toString()) {}
            val target = File.createTempFile("index", ".json")
            try {
                verified.download(index, target)
                assertEquals("/repo/diff/10.json", server.takeRequest().url.encodedPath)
                assertEquals("hello", target.readText())
                assertFailsWith<IOException> { verified.download(index, target) }
                val failure = assertFailsWith<IndexHttpException> { verified.download(index, target) }
                assertEquals(404, failure.statusCode)
            } finally {
                target.delete()
            }
        }
    }
}
