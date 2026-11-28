package com.looker.droidify.sync.v2

import android.content.Context
import com.looker.droidify.data.encryption.sha256
import com.looker.droidify.data.model.Fingerprint
import com.looker.droidify.data.model.Repo
import com.looker.droidify.data.model.hex
import com.looker.droidify.network.Downloader
import com.looker.droidify.network.ProgressListener
import com.looker.droidify.network.header.authentication
import com.looker.droidify.network.percentBy
import com.looker.droidify.sync.JsonParser
import com.looker.droidify.sync.SyncState
import com.looker.droidify.sync.Syncable
import com.looker.droidify.sync.common.INDEX_V2_NAME
import com.looker.droidify.sync.v2.model.Entry
import com.looker.droidify.sync.v2.model.IndexV2
import com.looker.droidify.sync.v2.model.IndexV2Merger
import com.looker.droidify.utility.common.cache.Cache
import java.io.File
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.decodeFromStream

class EntrySyncable(
    private val context: Context,
    private val downloader: Downloader,
    private val dispatcher: CoroutineDispatcher,
) : Syncable<Entry> {
    @OptIn(ExperimentalSerializationApi::class)
    override suspend fun sync(repo: Repo, block: (SyncState) -> Unit) = withContext(dispatcher) {
        val directory = Cache.getIndexFile(context, INDEX_V2_NAME).parentFile
        val payload = File.createTempFile("index_v2_", ".tmp", directory)
        val candidate = File.createTempFile("index_v2_", ".tmp", directory)
        val onProgress: ProgressListener = { bytes, total ->
            block(SyncState.IndexDownload.Progress(repo.id, bytes percentBy total))
        }
        val downloads = VerifiedV2Downloads(downloader, repo.address) {
            authentication(repo.authentication)
        }

        try {
            val signed = checkNotNull(downloads.entry(payload, repo.fingerprint, onProgress = onProgress))
            block(SyncState.IndexDownload.Success(repo.id))
            block(SyncState.JarParsing.Success(repo.id, signed.fingerprint))
            val entry = signed.entry
            val indexFile = v2IndexCacheFile(context, repo, signed.fingerprint)
            val timestamp = repo.versionInfo?.timestamp
            if (timestamp != null && timestamp > entry.timestamp) {
                throw IOException("Repository v2 index is older than the current version")
            }
            if (timestamp == entry.timestamp) {
                block(SyncState.JsonParsing.Success(repo.id, signed.fingerprint, null))
                return@withContext
            }

            val diff = timestamp?.let { entry.diffs[it] }?.takeIf {
                it.size < entry.index.size && indexFile.isFile && indexFile.lastModified() == timestamp
            }
            val patched = if (diff != null) {
                try {
                    downloads.download(diff, payload, onProgress)
                    indexFile.copyTo(candidate, overwrite = true)
                    IndexV2Merger(candidate).use { merger ->
                        payload.inputStream().buffered().use(merger::processDiff)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
            } else {
                false
            }
            if (!patched) downloads.download(entry.index, candidate, onProgress)
            val index = candidate.inputStream().buffered().use { JsonParser.decodeFromStream<IndexV2>(it) }
            if (index.repo.timestamp != entry.timestamp) {
                throw IOException("Repository index timestamp does not match the signed entry")
            }
            ensureActive()
            if (!candidate.setLastModified(entry.timestamp) || !candidate.renameTo(indexFile)) {
                throw IOException("Could not publish the verified repository index")
            }
            block(SyncState.JsonParsing.Success(repo.id, signed.fingerprint, index))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            block(SyncState.IndexDownload.Failure(repo.id, e))
        } finally {
            payload.delete()
            candidate.delete()
        }
    }
}

internal fun v2IndexCacheFile(context: Context, repo: Repo, signer: Fingerprint): File {
    val key = sha256("${repo.address}\n${signer.value.lowercase()}").hex()
    return Cache.getIndexFile(context, "repo_${repo.id}_${key}_$INDEX_V2_NAME")
}
