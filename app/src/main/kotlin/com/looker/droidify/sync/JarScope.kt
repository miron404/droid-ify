package com.looker.droidify.sync

import com.looker.droidify.data.model.Fingerprint
import com.looker.droidify.data.model.fingerprint
import com.looker.droidify.sync.v1.model.IndexV1
import com.looker.droidify.sync.v2.model.Entry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.decodeFromStream
import java.io.File
import java.util.jar.JarEntry
import java.util.jar.JarFile

interface JarScope<out T> : AutoCloseable {
    val fingerprint: Fingerprint?
    suspend fun json(): T
}

@OptIn(ExperimentalSerializationApi::class)
inline fun <reified T> File.toJarScope(): JarScope<T> = object : JarScope<T> {
    private val jarFile = JarFile(this@toJarScope, true)
    private var isFingerprintSet = false
    private var internalFingerprint: Fingerprint? = null

    private val entry: JarEntry by lazy {
        jarFile.getJarEntry(
            when (T::class) {
                Entry::class -> "entry.json"
                IndexV1::class -> "index-v1.json"
                else -> error("Unsupported type for parsing")
            },
        )
    }

    override val fingerprint: Fingerprint?
        get() {
            require(isFingerprintSet) { "Read the entry before reading fingerprint" }
            return internalFingerprint
        }

    override fun close() = jarFile.close()

    override suspend fun json(): T = withContext(Dispatchers.IO) {
        try {
            jarFile.getInputStream(entry).use { stream ->
                val result = JsonParser.decodeFromStream<T>(stream)
                // The JAR verifier publishes the signer after the whole member is read.
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (stream.read(buffer) != -1) {
                    ensureActive()
                }
                result
            }
        } finally {
            if (!isFingerprintSet) {
                internalFingerprint = entry.fingerprint()
                isFingerprintSet = true
            }
        }
    }
}
