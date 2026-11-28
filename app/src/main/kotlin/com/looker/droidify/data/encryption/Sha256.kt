package com.looker.droidify.data.encryption

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

private fun sha256Digest() = MessageDigest.getInstance("SHA-256")

fun sha256(data: String): ByteArray = sha256Digest().digest(data.toByteArray())

fun sha256(data: ByteArray): ByteArray = sha256Digest().digest(data)

fun sha256(data: File): ByteArray = data.inputStream().use(::sha256)

fun sha256(data: InputStream): ByteArray {
    val digest = sha256Digest()
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var bytesRead = data.read(buffer)
    while (bytesRead != -1) {
        digest.update(buffer, 0, bytesRead)
        bytesRead = data.read(buffer)
    }
    return digest.digest()
}
