package com.b2ss.b2.opendvrip

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.IOException
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class ProfileStore(context: Context) {
    private val preferences = context.getSharedPreferences("recorder_private", Context.MODE_PRIVATE)

    fun load(): RecorderProfile? {
        val stored = preferences.getString("connection", null) ?: return null
        try {
            val key = key(false) ?: throw IOException("Saved login key is unavailable")
            val plain = ProfileCrypto.decrypt(key, Base64.decode(stored, Base64.NO_WRAP))
            val value = try { JsonParser.parseString(plain.toString(Charsets.UTF_8)).asJsonObject }
                finally { plain.fill(0) }
            return RecorderProfile(value["host"].asString, value["port"].asInt,
                value["username"].asString, value["password"].asString).also { it.connection() }
        } catch (_: Exception) {
            throw IOException("The saved login could not be unlocked. Enter the recorder details again.")
        }
    }

    fun save(profile: RecorderProfile) {
        profile.connection()
        val value = JsonObject().apply {
            addProperty("host", profile.host)
            addProperty("port", profile.port)
            addProperty("username", profile.username)
            addProperty("password", profile.password)
        }.toString().toByteArray(Charsets.UTF_8)
        val encrypted = try { ProfileCrypto.encrypt(checkNotNull(key(true)), value) }
            finally { value.fill(0) }
        if (!preferences.edit().putString("connection", Base64.encodeToString(encrypted, Base64.NO_WRAP)).commit()) {
            throw IOException("The recorder login could not be saved")
        }
    }

    fun forget() {
        if (!preferences.edit().remove("connection").commit()) throw IOException("Could not forget saved login")
    }

    private fun key(create: Boolean): SecretKey? {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        if (!create) return null
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
            generateKey()
        }
    }

    private companion object { const val ALIAS = "recorder-profile-v1" }
}
