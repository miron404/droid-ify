package com.looker.droidify.network

import com.looker.droidify.network.header.inRange
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection.HTTP_NOT_MODIFIED
import java.net.HttpURLConnection.HTTP_OK
import java.net.HttpURLConnection.HTTP_PARTIAL
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import okio.BufferedSink
import okio.BufferedSource
import okio.appendingSink
import okio.buffer
import okio.sink

internal class OkHttpDownloader(
    private val client: OkHttpClient,
    private val dispatcher: CoroutineDispatcher,
) : Downloader {

    override suspend fun headCall(
        url: String,
        headers: Headers.Builder.() -> Unit,
    ): NetworkResponse = withContext(dispatcher) {
        val request = Request.Builder().url(url).head()
            .headers(Headers.Builder().apply(headers).build())
            .build()
        client.newCall(request).readResponse { it.asNetworkResponse() }
    }

    override suspend fun downloadToFile(
        url: String,
        target: File,
        headers: Headers.Builder.() -> Unit,
        resume: Boolean,
        block: ProgressListener?,
    ): NetworkResponse = withContext(dispatcher) {
        try {
            val validator = if (resume) target.resumeValidator(url) else null
            val offset = if (validator != null) target.length() else 0L
            val response = download(url, target, headers, resume, offset, validator, block)
            if (response != null) return@withContext response

            // The server could not honor this range. Retry the whole representation once.
            download(url, target, headers, resume, 0L, null, block)
                ?: error("A full request cannot require a range restart")
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            when (e) {
                is SocketTimeoutException -> NetworkResponse.Error.SocketTimeout(e)
                is ConnectException -> NetworkResponse.Error.ConnectionTimeout(e)
                else -> NetworkResponse.Error.IO(e)
            }
        } catch (e: Exception) {
            NetworkResponse.Error.Unknown(e)
        }
    }

    private suspend fun download(
        url: String,
        target: File,
        headers: Headers.Builder.() -> Unit,
        resume: Boolean,
        offset: Long,
        validator: String?,
        block: ProgressListener?,
    ): NetworkResponse? {
        val requestHeaders = Headers.Builder().apply(headers)
        if (resume) requestHeaders.set("Accept-Encoding", "identity")
        if (offset > 0) {
            requestHeaders.inRange(offset)
            requestHeaders.set("If-Range", checkNotNull(validator))
        }
        val request = Request.Builder().url(url).headers(requestHeaders.build()).build()

        return client.newCall(request).readResponse { response ->
            if (offset > 0 && response.code == HTTP_RANGE_NOT_SATISFIABLE) {
                target.clearDownloadValidator()
                return@readResponse null
            }
            val result = response.asNetworkResponse()
            if (result is NetworkResponse.Error || response.code == HTTP_NOT_MODIFIED) {
                return@readResponse result
            }

            val length = response.body.contentLength().takeIf { it >= 0 }
            val remaining = when (response.code) {
                HTTP_OK -> length
                HTTP_PARTIAL -> {
                    if (offset == 0L) throw ProtocolException("Unexpected HTTP 206")
                    response.remainingBytes(offset, validator, length) ?: run {
                        target.clearDownloadValidator()
                        return@readResponse null
                    }
                }
                else -> throw ProtocolException("Unexpected HTTP ${response.code} for download")
            }

            val append = response.code == HTTP_PARTIAL
            if (resume && !append) target.clearDownloadValidator()
            val sink = if (append) target.appendingSink() else target.sink()
            sink.buffer().use {
                if (resume && !append && response.hasIdentityEncoding()) {
                    response.header("ETag")?.takeIf(String::isStrongEtag)?.let { etag ->
                        target.downloadValidatorFile().writeText("$url\n$etag")
                    }
                }
                response.body.source().copyTo(it, if (append) offset else 0L, remaining, block)
            }
            result
        }
    }

    private suspend fun BufferedSource.copyTo(
        sink: BufferedSink,
        offset: Long,
        expectedBytes: Long?,
        block: ProgressListener?,
    ) {
        val context = currentCoroutineContext()
        val buffer = Buffer()
        val total = expectedBytes?.let { DataSize(it + offset) }
        var received = 0L
        var reported = -1L
        var nextReport = 0L
        while (true) {
            context.ensureActive()
            val count = read(buffer, DEFAULT_BUFFER_SIZE.toLong())
            if (count == -1L) break
            received += count
            if (expectedBytes != null && received > expectedBytes) {
                throw ProtocolException("Response exceeds the expected length")
            }
            sink.write(buffer, count)
            if (block != null) {
                val now = System.nanoTime()
                if (reported == -1L || now - nextReport >= 0L) {
                    block(DataSize(offset + received), total)
                    reported = received
                    nextReport = now + PROGRESS_INTERVAL_NANOS
                }
            }
        }
        if (expectedBytes != null && received != expectedBytes) {
            throw EOFException("Response ended before the expected length")
        }
        if (reported != received) block?.invoke(DataSize(offset + received), total)
    }

    private companion object {
        const val PROGRESS_INTERVAL_NANOS = 200_000_000L
    }
}

private const val HTTP_RANGE_NOT_SATISFIABLE = 416
private val contentRange = Regex("bytes (\\d+)-(\\d+)/(\\d+)")

private fun Response.remainingBytes(offset: Long, validator: String?, length: Long?): Long? {
    if (!hasIdentityEncoding() || header("ETag")?.let { it != validator } == true) return null
    val range = contentRange.matchEntire(header("Content-Range").orEmpty()) ?: return null
    val start = range.groupValues[1].toLongOrNull() ?: return null
    val end = range.groupValues[2].toLongOrNull() ?: return null
    val total = range.groupValues[3].toLongOrNull() ?: return null
    if (start != offset || end < start || end != total - 1) return null
    val remaining = total - start
    return remaining.takeIf { length == null || length == it }
}

private fun Response.hasIdentityEncoding(): Boolean =
    header("Content-Encoding")?.equals("identity", ignoreCase = true) ?: true

private fun String.isStrongEtag(): Boolean =
    length >= 2 && first() == '"' && last() == '"' && none { it == '\r' || it == '\n' }

internal fun File.downloadValidatorFile(): File = File(parentFile, "$name.etag")

private fun File.clearDownloadValidator() {
    val file = downloadValidatorFile()
    if (!file.delete() && file.exists()) throw IOException("Could not remove the old download validator")
}

private fun File.resumeValidator(url: String): String? {
    if (length() == 0L) return null
    val file = downloadValidatorFile()
    if (!file.isFile || file.length() > 16_384) return null
    val lines = file.readLines()
    return lines.getOrNull(1)?.takeIf { lines.size == 2 && lines[0] == url && it.isStrongEtag() }
}

private suspend fun <T> Call.readResponse(block: suspend (Response) -> T): T = coroutineScope {
    val finished = AtomicBoolean(false)
    val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
        suspendCancellableCoroutine<Nothing> { continuation ->
            continuation.invokeOnCancellation { if (!finished.get()) this@readResponse.cancel() }
        }
    }
    try {
        execute().use { block(it) }
    } finally {
        finished.set(true)
        cancellation.cancel()
    }
}

private fun Response.asNetworkResponse(): NetworkResponse =
    if (isSuccessful || code == HTTP_NOT_MODIFIED) {
        NetworkResponse.Success(code, headers.getDate("Last-Modified"), header("ETag"))
    } else {
        val retryAfter = header("Retry-After")?.toLongOrNull()?.takeIf { it >= 0 }
            ?.coerceAtMost(Long.MAX_VALUE / 1000)?.times(1000)
            ?: headers.getDate("Retry-After")?.time?.minus(System.currentTimeMillis())?.coerceAtLeast(0)
        NetworkResponse.Error.Http(code, retryAfter)
    }
