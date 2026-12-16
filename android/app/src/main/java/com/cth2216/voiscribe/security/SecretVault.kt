package com.cth2216.voiscribe.security

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first

private val Context.secretVaultDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "voiscribe_secret_vault",
)

interface SecretVault {
    suspend fun saveGeminiApiKey(apiKey: String)
    suspend fun getGeminiApiKey(): String?
    suspend fun clearGeminiApiKey()

    suspend fun saveSyncBearerToken(token: String)
    suspend fun getSyncBearerToken(): String?
    suspend fun clearSyncBearerToken()
}

/**
 * Stores Gemini API key and Tailscale Sync Bearer token separately in Jetpack DataStore,
 * encrypted with Android Keystore AES-256-GCM bound to per-slot AAD to prevent cross-slot substitution.
 */
class DataStoreSecretVault(
    private val dataStore: DataStore<Preferences>,
    private val crypto: CryptoEngine,
) : SecretVault {

    constructor(context: Context, crypto: CryptoEngine = AndroidKeystoreCrypto()) : this(
        dataStore = context.applicationContext.secretVaultDataStore,
        crypto = crypto,
    )

    override suspend fun saveGeminiApiKey(apiKey: String) {
        val trimmed = apiKey.trim()
        if (trimmed.isEmpty()) {
            clearGeminiApiKey()
            return
        }
        val encrypted = crypto.encrypt(trimmed, AAD_GEMINI_API_KEY)
        dataStore.edit { prefs ->
            prefs[KEY_GEMINI_API_KEY] = encrypted
        }
    }

    override suspend fun getGeminiApiKey(): String? {
        val encrypted = dataStore.data.first()[KEY_GEMINI_API_KEY] ?: return null
        return runCatching { crypto.decrypt(encrypted, AAD_GEMINI_API_KEY) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    override suspend fun clearGeminiApiKey() {
        dataStore.edit { prefs -> prefs.remove(KEY_GEMINI_API_KEY) }
    }

    override suspend fun saveSyncBearerToken(token: String) {
        val trimmed = token.trim()
        if (trimmed.isEmpty()) {
            clearSyncBearerToken()
            return
        }
        val encrypted = crypto.encrypt(trimmed, AAD_SYNC_BEARER_TOKEN)
        dataStore.edit { prefs ->
            prefs[KEY_SYNC_BEARER_TOKEN] = encrypted
        }
    }

    override suspend fun getSyncBearerToken(): String? {
        val encrypted = dataStore.data.first()[KEY_SYNC_BEARER_TOKEN] ?: return null
        return runCatching { crypto.decrypt(encrypted, AAD_SYNC_BEARER_TOKEN) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    override suspend fun clearSyncBearerToken() {
        dataStore.edit { prefs -> prefs.remove(KEY_SYNC_BEARER_TOKEN) }
    }

    companion object {
        val KEY_GEMINI_API_KEY = stringPreferencesKey("enc_gemini_api_key")
        val KEY_SYNC_BEARER_TOKEN = stringPreferencesKey("enc_sync_bearer_token")
        val AAD_GEMINI_API_KEY: ByteArray = "gemini_api_key".toByteArray(Charsets.UTF_8)
        val AAD_SYNC_BEARER_TOKEN: ByteArray = "tailscale_sync_token".toByteArray(Charsets.UTF_8)
    }
}

/**
 * In-memory encrypted vault for JVM unit tests with per-slot AAD enforcement.
 */
class InMemoryEncryptedSecretVault(
    private val crypto: CryptoEngine = JvmAesGcmCrypto(),
) : SecretVault {
    private val store = mutableMapOf<String, String>()

    override suspend fun saveGeminiApiKey(apiKey: String) {
        val trimmed = apiKey.trim()
        if (trimmed.isEmpty()) {
            store.remove("gemini")
        } else {
            store["gemini"] = crypto.encrypt(trimmed, DataStoreSecretVault.AAD_GEMINI_API_KEY)
        }
    }

    override suspend fun getGeminiApiKey(): String? {
        val enc = store["gemini"] ?: return null
        return runCatching { crypto.decrypt(enc, DataStoreSecretVault.AAD_GEMINI_API_KEY) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    override suspend fun clearGeminiApiKey() {
        store.remove("gemini")
    }

    override suspend fun saveSyncBearerToken(token: String) {
        val trimmed = token.trim()
        if (trimmed.isEmpty()) {
            store.remove("sync")
        } else {
            store["sync"] = crypto.encrypt(trimmed, DataStoreSecretVault.AAD_SYNC_BEARER_TOKEN)
        }
    }

    override suspend fun getSyncBearerToken(): String? {
        val enc = store["sync"] ?: return null
        return runCatching { crypto.decrypt(enc, DataStoreSecretVault.AAD_SYNC_BEARER_TOKEN) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    override suspend fun clearSyncBearerToken() {
        store.remove("sync")
    }

    fun rawCiphertextForTest(slot: String): String? = store[slot]

    fun overwriteRawCiphertextForTest(slot: String, rawCiphertext: String) {
        store[slot] = rawCiphertext
    }
}
