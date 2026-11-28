package com.looker.droidify.sync.v2

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.looker.droidify.model.Repository
import com.looker.droidify.network.OkHttpDownloader
import com.looker.droidify.sync.v2.model.localizedAntiFeatureReason
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class AntiFeatureCacheTest {
    @Test
    fun `a flagged APK can load verified details with a cold cache and a newer v1 catalog`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val packageName = "ac.mdiq.podcini.R"
        val apkHash = "d9b76ccbf96a879c82b5b7d7f02c7e08b302e6220dd6cadd623311982fd7a992"

        MockWebServer().use { server ->
            server.start()
            for (name in listOf("izzy_entry.jar", "izzy_index_v2_updated.json")) {
                val bytes = requireNotNull(javaClass.getResourceAsStream("/$name")).use { it.readBytes() }
                server.enqueue(MockResponse.Builder().body(Buffer().write(bytes)).build())
            }
            val repo = Repository.newRepository(
                address = server.url("/repo").toString(),
                fingerprint = "3BF0D6ABFEAE2F401707B6D966BE743BF0EEE49C2561B9BA39073711F628937A",
                authentication = "",
            ).copy(id = 42L, timestamp = 1_726_000_000_000L)
            val downloader = OkHttpDownloader(OkHttpClient(), Dispatchers.IO)
            assertTrue(AntiFeatureIndex.forPackage(context, repo, packageName).isEmpty())

            AntiFeatureIndex.ensureForRelease(context, downloader, repo, packageName, apkHash)
            val reasons = AntiFeatureIndex.forPackage(context, repo, packageName)
            assertEquals(
                "The app reaches out to Fyydlin.",
                reasons.getValue(apkHash).getValue("NonFreeNet").localizedAntiFeatureReason("en-US"),
            )

            AntiFeatureIndex.ensureForRelease(context, downloader, repo, packageName, apkHash)
            assertEquals(2, server.requestCount)
            assertEquals("/repo/entry.jar", server.takeRequest().url.encodedPath)
            assertEquals("/repo/index-v2.json", server.takeRequest().url.encodedPath)
        }
    }
}
