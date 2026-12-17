package com.b2ss.b2.opendvrip.protocol

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest

class Credentials(val username: String, val password: String) {
    init {
        require(username.isNotEmpty() && '\u0000' !in username) { "A recorder username without NUL characters is required." }
        require(username.length <= 99 && encodeModifiedUtf8(username).size <= 99) { "Recorder username exceeds 99 encoded bytes." }
        DvrPassword.encode(password).fill(0)
    }

    override fun toString() = "Credentials(<redacted>)"
}

internal fun encodeModifiedUtf8(text: String): ByteArray {
    val output = ByteArrayOutputStream()
    DataOutputStream(output).use { it.writeUTF(text) }
    // DVRIP uses modified UTF-8 without the two-byte length prefix added by writeUTF.
    return output.toByteArray().copyOfRange(2, output.size())
}

object DvrPassword {
    fun transform(password: String): String {
        val encoded = encode(password)
        val digest = try { MessageDigest.getInstance("MD5").digest(encoded) } finally { encoded.fill(0) }
        val alphabet = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
        return buildString(8) {
            for (index in 0 until 16 step 2) {
                append(alphabet[((digest[index].toInt() and 255) + (digest[index + 1].toInt() and 255)) % 62])
            }
        }.also { digest.fill(0) }
    }

    internal fun encode(password: String): ByteArray {
        require('\u0000' !in password) { "Recorder password cannot contain NUL characters." }
        require(password.length <= 255) { "Recorder password exceeds 255 encoded bytes." }
        val encoded = encodeModifiedUtf8(password)
        if (encoded.size > 255) {
            encoded.fill(0)
            throw IllegalArgumentException("Recorder password exceeds 255 encoded bytes.")
        }
        return encoded
    }
}
