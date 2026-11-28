package com.looker.droidify.sync.v2

import android.content.Context
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.looker.droidify.data.model.Fingerprint
import com.looker.droidify.model.Repository
import com.looker.droidify.network.Downloader
import com.looker.droidify.network.ProgressListener
import com.looker.droidify.network.header.authentication
import com.looker.droidify.sync.JsonParser as IndexJson
import com.looker.droidify.sync.v2.model.AntiFeatureReason
import com.looker.droidify.sync.v2.model.EntryFile
import com.looker.droidify.utility.common.cache.Cache
import com.looker.droidify.utility.common.extension.Json
import com.looker.droidify.utility.common.extension.forEachKey
import com.looker.droidify.utility.common.extension.parseDictionary
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream

internal typealias VersionAntiFeatures = Map<String, AntiFeatureReason>
internal typealias PackageAntiFeatures = Map<String, VersionAntiFeatures>

@Serializable
internal data class AntiFeatureSnapshot(
    val timestamp: Long,
    val packages: Map<String, PackageAntiFeatures>,
    val etag: String? = null,
    val address: String = "",
    val fingerprint: String = "",
)

@OptIn(ExperimentalSerializationApi::class)
internal object AntiFeatureIndex {
    private val mutex = Mutex()
    private val mutableRevision = MutableStateFlow(0L)
    val revision = mutableRevision.asStateFlow()

    suspend fun sync(
        context: Context,
        downloader: Downloader,
        repository: Repository,
        onProgress: ProgressListener,
    ) = mutex.withLock {
        val fingerprint = Fingerprint(repository.fingerprint)
        if (!fingerprint.isValid) return@withLock

        val saved = snapshotFile(context, repository)
        val previous = readSnapshot(saved, repository)
        val downloads = VerifiedV2Downloads(downloader, repository.address) {
            authentication(repository.authentication)
        }
        val temporary = File.createTempFile("antifeatures_", ".tmp", saved.parentFile)
        try {
            val signed = try {
                downloads.entry(temporary, fingerprint, previous?.etag)
            } catch (e: IndexHttpException) {
                if (e.statusCode == 404 || e.statusCode == 410) return@withLock
                throw e
            } ?: return@withLock
            val entry = signed.entry
            if (entry.timestamp < maxOf(repository.timestamp, previous?.timestamp ?: 0)) {
                throw IOException("Repository anti-feature index is older than the cached index")
            }
            val coroutineContext = currentCoroutineContext()
            suspend fun read(ref: EntryFile, base: AntiFeatureSnapshot?): AntiFeatureSnapshot {
                downloads.download(ref, temporary, onProgress)
                val snapshot = temporary.inputStream().buffered().use { input ->
                    readAntiFeatureIndex(input, base, coroutineContext::ensureActive)
                }
                if (snapshot.timestamp != entry.timestamp) {
                    throw IOException("Anti-feature index timestamp does not match the signed entry")
                }
                return snapshot
            }

            val diff = previous?.let { entry.diffs[it.timestamp] }
            val snapshot = when {
                previous?.timestamp == entry.timestamp -> previous
                diff != null && diff.size < entry.index.size -> {
                    try {
                        read(diff, previous)
                    } catch (e: IOException) {
                        coroutineContext.ensureActive()
                        read(entry.index, null)
                    }
                }
                else -> read(entry.index, null)
            }
            coroutineContext.ensureActive()
            temporary.outputStream().buffered().use { output ->
                IndexJson.encodeToStream(
                    snapshot.copy(
                        etag = signed.etag,
                        address = repository.address,
                        fingerprint = fingerprint.value,
                    ),
                    output,
                )
            }
            if (!temporary.renameTo(saved)) throw IOException("Could not publish the anti-feature index")
            mutableRevision.update { it + 1 }
        } finally {
            temporary.delete()
        }
    }

    suspend fun forPackage(
        context: Context,
        repository: Repository,
        packageName: String,
    ): PackageAntiFeatures = withContext(Dispatchers.IO) {
        readSnapshot(snapshotFile(context, repository), repository)?.packages?.get(packageName).orEmpty()
    }

    private fun readSnapshot(saved: File, repository: Repository): AntiFeatureSnapshot? =
        runCatching {
            saved.inputStream().buffered().use { IndexJson.decodeFromStream<AntiFeatureSnapshot>(it) }
        }.getOrNull()?.takeIf {
            it.address == repository.address && it.fingerprint.equals(repository.fingerprint, ignoreCase = true)
        }

    private fun snapshotFile(context: Context, repository: Repository): File =
        Cache.getIndexFile(context, "legacy_${repository.id}_antifeatures.json")
}

/** Project the signed full index or merge patch onto only the fields used on the app screen. */
internal fun readAntiFeatureIndex(
    input: InputStream,
    previous: AntiFeatureSnapshot? = null,
    checkCancellation: () -> Unit = {},
): AntiFeatureSnapshot = Json.factory.createParser(input).use { parser ->
    val packages = previous?.packages.orEmpty().toMutableMap()
    var timestamp: Long? = null
    parser.parseDictionary {
        forEachKey { key ->
            when {
                key.dictionary("repo") -> forEachKey { property ->
                    if (property.number("timestamp")) timestamp = longValue else skipChildren()
                }
                key.dictionary("packages") -> forEachKey { app ->
                    checkCancellation()
                    val packageName = app.key
                    if (app.token == JsonToken.VALUE_NULL) {
                        packages.remove(packageName)
                    } else if (app.token == JsonToken.START_OBJECT) {
                        val versions = readVersionChanges(packages[packageName].orEmpty())
                        if (versions.isEmpty()) packages.remove(packageName)
                        else packages[packageName] = versions
                    } else {
                        skipChildren()
                    }
                }
                key.key == "packages" && key.token == JsonToken.VALUE_NULL -> packages.clear()
                else -> skipChildren()
            }
        }
    }
    AntiFeatureSnapshot(
        timestamp ?: throw IOException("Anti-feature index is missing its timestamp"),
        packages,
    )
}

private fun JsonParser.readVersionChanges(previous: PackageAntiFeatures): PackageAntiFeatures {
    val versions = previous.toMutableMap()
    forEachKey { property ->
        when {
            property.dictionary("versions") -> forEachKey { version ->
                val hash = version.key.lowercase()
                if (version.token == JsonToken.VALUE_NULL) {
                    versions.remove(hash)
                } else if (version.token == JsonToken.START_OBJECT) {
                    val reasons = readReasonChanges(versions[hash].orEmpty())
                    if (reasons.isEmpty()) versions.remove(hash) else versions[hash] = reasons
                } else {
                    skipChildren()
                }
            }
            property.key == "versions" && property.token == JsonToken.VALUE_NULL -> versions.clear()
            else -> skipChildren()
        }
    }
    return versions
}

private fun JsonParser.readReasonChanges(previous: VersionAntiFeatures): VersionAntiFeatures {
    val reasons = previous.toMutableMap()
    forEachKey { property ->
        when {
            property.dictionary("antiFeatures") -> forEachKey { feature ->
                val tag = feature.key
                if (feature.token == JsonToken.VALUE_NULL) {
                    reasons.remove(tag)
                } else if (feature.token == JsonToken.START_OBJECT) {
                    val localized = reasons[tag].orEmpty().toMutableMap()
                    forEachKey { translation ->
                        when (translation.token) {
                            JsonToken.VALUE_STRING -> localized[translation.key] = text
                            JsonToken.VALUE_NULL -> localized.remove(translation.key)
                            else -> skipChildren()
                        }
                    }
                    reasons[tag] = localized
                } else {
                    skipChildren()
                }
            }
            property.key == "antiFeatures" && property.token == JsonToken.VALUE_NULL -> reasons.clear()
            else -> skipChildren()
        }
    }
    return reasons
}
