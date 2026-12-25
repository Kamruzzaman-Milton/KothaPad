package com.example.engine.voicejournal

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Dedicated encrypted credential store backed by the Android Keystore (AES-256/GCM/NoPadding).
 *
 * Security invariants:
 * - Secrets are encrypted with a hardware-backed (where available) non-exportable Keystore key.
 * - Ciphertext and IV are stored in a dedicated private SharedPreferences file
 *   ([PREFS_NAME]) that is explicitly excluded from Android Auto Backup and device-to-device
 *   transfers via `backup_rules.xml` and `data_extraction_rules.xml`.
 * - API keys are NEVER written to Jetpack DataStore or exported in BackupManager ZIP archives.
 */
class SecureKeyStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    fun saveGeminiApiKey(key: String) {
        val trimmed = key.trim()
        if (trimmed.isEmpty()) {
            clearGeminiApiKey()
            return
        }
        synchronized(lock) {
            try {
                val secretKey = getOrCreateSecretKey(forceRecreate = false)
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.ENCRYPT_MODE, secretKey)
                val iv = cipher.iv
                val ciphertext = cipher.doFinal(trimmed.toByteArray(StandardCharsets.UTF_8))

                prefs.edit()
                    .putString(KEY_GEMINI_CIPHERTEXT, Base64.encodeToString(ciphertext, Base64.NO_WRAP))
                    .putString(KEY_GEMINI_IV, Base64.encodeToString(iv, Base64.NO_WRAP))
                    .apply()
            } catch (e: KeyPermanentlyInvalidatedException) {
                Log.w(TAG, "Keystore key invalidated; regenerating key and retrying save", e)
                val regeneratedKey = getOrCreateSecretKey(forceRecreate = true)
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.ENCRYPT_MODE, regeneratedKey)
                val iv = cipher.iv
                val ciphertext = cipher.doFinal(trimmed.toByteArray(StandardCharsets.UTF_8))

                prefs.edit()
                    .putString(KEY_GEMINI_CIPHERTEXT, Base64.encodeToString(ciphertext, Base64.NO_WRAP))
                    .putString(KEY_GEMINI_IV, Base64.encodeToString(iv, Base64.NO_WRAP))
                    .apply()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to encrypt and save Gemini API key", e)
                throw IllegalStateException("Unable to securely store API key: ${e.message}", e)
            }
        }
    }

    fun getGeminiApiKey(): String? {
        synchronized(lock) {
            val encodedCiphertext = prefs.getString(KEY_GEMINI_CIPHERTEXT, null) ?: return null
            val encodedIv = prefs.getString(KEY_GEMINI_IV, null) ?: return null

            return try {
                val secretKey = loadExistingSecretKey() ?: return null
                val iv = Base64.decode(encodedIv, Base64.NO_WRAP)
                val ciphertext = Base64.decode(encodedCiphertext, Base64.NO_WRAP)

                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
                val plaintextBytes = cipher.doFinal(ciphertext)
                val key = String(plaintextBytes, StandardCharsets.UTF_8).trim()
                key.ifEmpty { null }
            } catch (e: KeyPermanentlyInvalidatedException) {
                Log.w(TAG, "Keystore key permanently invalidated; clearing stored Gemini API key", e)
                clearLocked()
                null
            } catch (e: Exception) {
                Log.e(TAG, "Failed to decrypt Gemini API key; clearing corrupt entry", e)
                clearLocked()
                null
            }
        }
    }

    fun hasGeminiApiKey(): Boolean {
        synchronized(lock) {
            return !prefs.getString(KEY_GEMINI_CIPHERTEXT, null).isNullOrBlank() &&
                !prefs.getString(KEY_GEMINI_IV, null).isNullOrBlank() &&
                loadExistingSecretKey() != null
        }
    }

    fun clearGeminiApiKey() {
        synchronized(lock) {
            clearLocked()
        }
    }

    private fun clearLocked() {
        prefs.edit()
            .remove(KEY_GEMINI_CIPHERTEXT)
            .remove(KEY_GEMINI_IV)
            .apply()
    }

    private fun loadExistingSecretKey(): SecretKey? {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return if (keyStore.containsAlias(KEY_ALIAS)) {
            keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        } else {
            null
        }
    }

    private fun getOrCreateSecretKey(forceRecreate: Boolean): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (forceRecreate && keyStore.containsAlias(KEY_ALIAS)) {
            keyStore.deleteEntry(KEY_ALIAS)
        } else if (keyStore.containsAlias(KEY_ALIAS)) {
            val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return existing
        }

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(AES_KEY_SIZE_BITS)
            .setRandomizedEncryptionRequired(true)
            .build()

        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    companion object {
        private const val TAG = "SecureKeyStore"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val AES_KEY_SIZE_BITS = 256
        private const val GCM_TAG_LENGTH_BITS = 128
        private const val KEY_ALIAS = "kothapad_voice_journal_gemini_key_v1"

        const val PREFS_NAME = "voice_journal_secrets"
        private const val KEY_GEMINI_CIPHERTEXT = "gemini_api_key_ciphertext"
        private const val KEY_GEMINI_IV = "gemini_api_key_iv"
    }
}
