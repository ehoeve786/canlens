package com.ehoeve.canlens

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Secrets (the Anthropic and xAI API keys) kept in the preferences encrypted with an AES key in the Android Keystore, which
 * can't be read out of the phone: a copy of the preferences alone (a backup, another phone) doesn't give them away.
 * A value kept in plain text by an earlier version is encrypted the first time it is read.
 */
class SecretStore(private val preferences: SharedPreferences) {
    private val cache = HashMap<String, String>()

    @Synchronized
    fun get(name: String): String {
        cache[name]?.let { return it }
        val plain = preferences.getString(name, null)
        val value = when {
            // from before the secrets were encrypted: encrypted now, and the plain copy goes
            plain != null -> plain.also { put(name, it) }
            else -> preferences.getString(PREFIX + name, null)?.let { stored -> runCatching { decrypt(stored) }.getOrNull() }.orEmpty()
        }
        cache[name] = value
        return value
    }

    @Synchronized
    fun put(name: String, value: String) {
        cache[name] = value
        val encrypted = if (value.isEmpty()) null else runCatching { encrypt(value) }.getOrNull()
        preferences.edit {
            if (value.isEmpty()) { remove(PREFIX + name); remove(name) }
            // a phone whose keystore fails keeps it as before rather than losing it
            else if (encrypted != null) { putString(PREFIX + name, encrypted); remove(name) }
            else putString(name, value)
        }
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    /** `<iv>:<ciphertext>`, both Base64. */
    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        val sealed = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(sealed, Base64.NO_WRAP)
    }

    private fun decrypt(stored: String): String {
        val iv = Base64.decode(stored.substringBefore(':'), Base64.NO_WRAP)
        val sealed = Base64.decode(stored.substringAfter(':'), Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv)) }
        return cipher.doFinal(sealed).toString(Charsets.UTF_8)
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "canlens-secrets"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val PREFIX = "secret:"
    }
}
