package com.b2ss.b2.opendvrip

import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal object ProfileCrypto {
    fun encrypt(key: SecretKey, plaintext: ByteArray): ByteArray {
        require(plaintext.size <= 16_384) { "Saved connection is too large" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        check(cipher.iv.size == 12)
        return byteArrayOf(1) + cipher.iv + cipher.doFinal(plaintext)
    }

    fun decrypt(key: SecretKey, envelope: ByteArray): ByteArray {
        if (envelope.size !in 29..16_413 || envelope[0] != 1.toByte()) {
            throw GeneralSecurityException("Invalid saved connection")
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, envelope.copyOfRange(1, 13)))
        return cipher.doFinal(envelope, 13, envelope.size - 13)
    }
}
