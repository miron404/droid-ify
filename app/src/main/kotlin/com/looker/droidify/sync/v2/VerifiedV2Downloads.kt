package com.looker.droidify.sync.v2

import com.looker.droidify.data.encryption.sha256
import com.looker.droidify.data.model.Fingerprint
import com.looker.droidify.data.model.hex
import com.looker.droidify.network.Downloader
import com.looker.droidify.network.NetworkResponse
import com.looker.droidify.network.ProgressListener
import com.looker.droidify.network.header.ifNoneMatch
import com.looker.droidify.sync.common.ENTRY_V2_NAME
import com.looker.droidify.sync.toJarScope
import com.looker.droidify.sync.v2.model.Entry
import com.looker.droidify.sync.v2.model.EntryFile
import java.io.File
import java.io.IOException
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl

internal class VerifiedV2Downloads(
    private val downloader: Downloader,
    private val address: String,
    private val authentication: Headers.Builder.() -> Unit,
) {
    data class SignedEntry(val entry: Entry, val fingerprint: Fingerprint, val etag: String?)

    suspend fun entry(
        target: File,
        fingerprint: Fingerprint?,
        cachedEtag: String? = null,
        onProgress: ProgressListener? = null,
    ): SignedEntry? {
        val response = downloader.downloadToFile(
            url = url(ENTRY_V2_NAME),
            target = target,
            headers = {
                authentication()
                ifNoneMatch(cachedEtag.orEmpty())
            },
            block = onProgress,
        )
        if (response is NetworkResponse.Success && response.statusCode == 304 && cachedEtag != null) {
            return null
        }
        val success = response.requireFullResponse()
        return target.toJarScope<Entry>().use { jar ->
            val entry = jar.json()
            val signer = jar.fingerprint ?: throw IOException("Repository entry has no valid signer")
            if (fingerprint != null && !fingerprint.assert(signer)) {
                throw IOException("Repository entry signer does not match the repository fingerprint")
            }
            SignedEntry(entry, signer, success.etag)
        }
    }

    suspend fun download(file: EntryFile, target: File, onProgress: ProgressListener? = null) {
        downloader.downloadToFile(
            url = url(file.name),
            target = target,
            headers = authentication,
            block = onProgress,
        ).requireFullResponse()
        if (target.length() != file.size || !sha256(target).hex().equals(file.sha256, ignoreCase = true)) {
            throw IOException("Repository index size or SHA-256 does not match the signed entry")
        }
    }

    private fun url(path: String): String {
        val segments = path.removePrefix("/").split('/')
        require(segments.all { it.isNotEmpty() && it != "." && it != ".." }) {
            "Invalid index path"
        }
        return address.toHttpUrl().newBuilder().apply {
            segments.forEach { addPathSegment(it) }
        }.build().toString()
    }
}

internal class IndexHttpException(val statusCode: Int) : IOException("Index download HTTP $statusCode")

internal fun NetworkResponse.requireFullResponse(): NetworkResponse.Success = when (this) {
    is NetworkResponse.Success -> if (statusCode == 200) this else throw IndexHttpException(statusCode)
    is NetworkResponse.Error.Http -> throw IndexHttpException(statusCode)
    is NetworkResponse.Error.ConnectionTimeout -> throw exception
    is NetworkResponse.Error.IO -> throw exception
    is NetworkResponse.Error.SocketTimeout -> throw exception
    is NetworkResponse.Error.Unknown -> throw exception
}
