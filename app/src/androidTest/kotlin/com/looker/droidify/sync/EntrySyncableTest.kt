package com.looker.droidify.sync

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.looker.droidify.data.model.Fingerprint
import com.looker.droidify.data.model.Repo
import com.looker.droidify.network.validation.invalid
import com.looker.droidify.sync.common.Izzy
import com.looker.droidify.sync.common.assets
import com.looker.droidify.sync.common.benchmark
import com.looker.droidify.sync.common.downloadIndex
import com.looker.droidify.sync.v2.EntrySyncable
import com.looker.droidify.sync.v2.v2IndexCacheFile
import com.looker.droidify.sync.v2.model.Entry
import com.looker.droidify.sync.v2.model.IndexV2
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.decodeFromStream
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.system.measureTimeMillis
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

@RunWith(AndroidJUnit4::class)
class EntrySyncableTest {

    private suspend fun syncAndGet(
        syncable: Syncable<Entry>,
        repo: Repo,
    ): Pair<Fingerprint, IndexV2?>? {
        var finger: Fingerprint? = null
        var index: IndexV2? = null
        syncable.sync(repo) { state ->
            if (state is SyncState.JsonParsing.Success) {
                finger = state.fingerprint
                index = state.index
            }
        }
        return finger?.let { it to index }
    }

    private lateinit var dispatcher: CoroutineDispatcher
    private lateinit var context: Context
    private lateinit var syncable: Syncable<Entry>
    private lateinit var repo: Repo
    private lateinit var newIndex: IndexV2

    /**
     * In this particular test 1 package is removed and 36 packages are updated
     */

    @OptIn(ExperimentalSerializationApi::class)
    @Before
    fun before() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        dispatcher = StandardTestDispatcher()
        syncable = EntrySyncable(context, FakeDownloader, dispatcher)
        newIndex = JsonParser.decodeFromStream<IndexV2>(assets("izzy_index_v2_updated.json"))
        repo = Izzy
    }

    @Test
    fun benchmark_sync_full() = runTest(dispatcher) {
        val output = benchmark(10) {
            measureTimeMillis { syncable.sync(repo) { /* no-op */ } }
        }
        println(output)
    }

    @Test
    fun benchmark_entry_parser() = runTest(dispatcher) {
        val output = benchmark(10) {
            val file = FakeDownloader.downloadIndex(
                context = context,
                repo = repo,
                fileName = "izzy",
                url = "entry.jar",
            )
            measureTimeMillis {
                file.toJarScope<Entry>().use { jar ->
                    val output = jar.json()
                    val jarFingerprint =
                        jar.fingerprint ?: invalid("Jar entry does not contain a fingerprint")

                    if (repo.fingerprint != null && !repo.fingerprint!!.assert(jarFingerprint)) {
                        invalid("Expected fingerprint: ${repo.fingerprint}, Actual fingerprint: $jarFingerprint")
                    }

                    (repo.fingerprint ?: jarFingerprint) to output
                }
            }
        }
        println(output)
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun check_if_patch_applies() = runTest(dispatcher) {
        val cachedFile = v2IndexCacheFile(context, repo, requireNotNull(repo.fingerprint))
        assets("izzy_index_v2.json").use { input ->
            cachedFile.outputStream().use { input.copyTo(it) }
        }
        val originalTimestamp = cachedFile.inputStream().use {
            JsonParser.decodeFromStream<IndexV2>(it).repo.timestamp
        }
        assertTrue(cachedFile.setLastModified(originalTimestamp))
        try {
            val (fingerprint, index) = syncAndGet(
                syncable,
                repo.copy(versionInfo = repo.versionInfo?.copy(timestamp = originalTimestamp)),
            ) ?: fail("Result should not be null")
            val patched = assertNotNull(index)
            assertEquals(newIndex.repo.timestamp, patched.repo.timestamp)
            assertContentEquals(newIndex.packages.keys.sorted(), patched.packages.keys.sorted())
            assertContentEquals(
                newIndex.packages.values.flatMap { it.versions.keys }.sorted(),
                patched.packages.values.flatMap { it.versions.keys }.sorted(),
            )
            assertEquals(newIndex.repo.antiFeatures.keys, patched.repo.antiFeatures.keys)
            assertEquals(newIndex.repo.categories.keys, patched.repo.categories.keys)

            val (fingerprintAfter, unchanged) = syncAndGet(
                syncable,
                repo.copy(versionInfo = repo.versionInfo?.copy(timestamp = patched.repo.timestamp)),
            ) ?: fail("Result should not be null")
            assertNull(unchanged)
            assertEquals(fingerprint, fingerprintAfter)
        } finally {
            cachedFile.delete()
        }
    }
}
