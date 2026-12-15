/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.data.security

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.util.UUID

/**
 * Utility class for encrypting and decrypting OPDS credentials using EncryptedSharedPreferences.
 *
 * Uses AES-256-GCM encryption with MasterKey and collision-free UUID storage keys.
 * Caches the EncryptedSharedPreferences instance and supports explicit key cleanup on source removal.
 */
object CredentialEncryptor {

    private const val TAG = "CredentialEncryptor"
    private const val PREFS_NAME = "opds_credentials_prefs"
    private val lock = Any()

    @Volatile
    private var masterKey: MasterKey? = null

    @Volatile
    private var cachedPrefs: SharedPreferences? = null

    // Test hook allowing Robolectric/unit tests to substitute in-memory SharedPreferences
    @Volatile
    internal var testPrefsOverride: SharedPreferences? = null

    /**
     * Initialize encryption with EncryptedSharedPreferences.
     * Safe to call multiple times; logs and returns false if Keystore is unavailable rather than
     * crashing Application.onCreate().
     */
    fun initialize(context: Context): Boolean {
        if (testPrefsOverride != null) return true
        return synchronized(lock) {
            try {
                val appContext = context.applicationContext ?: context
                if (masterKey == null) {
                    masterKey = MasterKey.Builder(appContext)
                        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                        .build()
                }
                if (cachedPrefs == null) {
                    cachedPrefs = EncryptedSharedPreferences.create(
                        appContext,
                        PREFS_NAME,
                        masterKey!!,
                        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                    )
                }
                true
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize CredentialEncryptor", e)
                false
            }
        }
    }

    private fun getOrCreatePrefs(context: Context): SharedPreferences {
        testPrefsOverride?.let { return it }
        cachedPrefs?.let { return it }
        if (!initialize(context)) {
            throw SecurityException("Credential encryption is unavailable on this device")
        }
        return cachedPrefs
            ?: throw SecurityException("Credential encryption is unavailable on this device")
    }

    /**
     * Encrypt a plaintext string using AES-256-GCM under a unique UUID key.
     */
    fun encrypt(context: Context, plaintext: String): String {
        val prefs = getOrCreatePrefs(context)
        val storageKey = "encrypted_${UUID.randomUUID()}"
        prefs.edit()
            .putString(storageKey, plaintext)
            .apply()
        return storageKey
    }

    /**
     * Decrypt an encrypted credential by its storage key.
     */
    fun decrypt(context: Context, encrypted: String): String {
        if (encrypted.isBlank()) return ""
        val prefs = getOrCreatePrefs(context)
        return prefs.getString(encrypted, null) ?: ""
    }

    /**
     * Delete a previously stored encrypted credential key from EncryptedSharedPreferences.
     */
    fun deleteCredential(context: Context, encryptedKey: String?) {
        if (encryptedKey.isNullOrBlank()) return
        runCatching {
            val prefs = getOrCreatePrefs(context)
            prefs.edit().remove(encryptedKey).apply()
        }.onFailure { e ->
            Log.w(TAG, "Failed to delete credential key", e)
        }
    }

    /**
     * Encrypt credentials only if they are not null or blank.
     */
    fun encryptCredential(context: Context, value: String?): String? {
        if (value.isNullOrBlank()) return null
        return encrypt(context, value)
    }

    /**
     * Decrypt credentials only if they are not null or blank.
     */
    fun decryptCredential(context: Context, value: String?): String? {
        if (value.isNullOrBlank()) return null
        return runCatching {
            decrypt(context, value).ifEmpty { null }
        }.onFailure { e ->
            Log.e(TAG, "Failed to decrypt credential", e)
        }.getOrNull()
    }

    /**
     * Check if encryption has been initialized.
     */
    fun isInitialized(): Boolean = cachedPrefs != null || testPrefsOverride != null
}
