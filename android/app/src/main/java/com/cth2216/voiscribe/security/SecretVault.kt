package com.cth2216.voiscribe.security

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.cth2216.voiscribe.storage.CustomEndpoint
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal val Context.secretVaultDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "voiscribe_secret_vault",
)

@Serializable
data class StoredPairingRecord(
    val host: String,
    val port: Int,
    val token: String,
    val peerDeviceId: String,
)

/** One encrypted slot per provider; each has its own AAD so ciphertexts cannot be swapped between slots. */
enum class ApiKeySlot(val id: String) {
    GEMINI("gemini"),
    OPENAI("openai"),
    GROQ("groq"),
    ANTHROPIC("anthropic"),

    /** Key of the migrated `legacy-custom` profile; other profiles have slots of their own. */
    CUSTOM_POLISHER("custom_polisher");

    val prefKey get() = stringPreferencesKey("enc_${id}_api_key")
    val aad: ByteArray get() = "${id}_api_key".toByteArray(Charsets.UTF_8)
}

interface SecretVault {
    suspend fun saveApiKey(slot: ApiKeySlot, apiKey: String)
    suspend fun getApiKey(slot: ApiKeySlot): String?
    suspend fun clearApiKey(slot: ApiKeySlot)

    /** One slot and AAD per custom endpoint. A blank [apiKey] deletes the key. */
    suspend fun saveCustomEndpointKey(endpointId: String, apiKey: String)
    suspend fun getCustomEndpointKey(endpointId: String): String?
    suspend fun hasCustomEndpointKey(endpointId: String): Boolean = getCustomEndpointKey(endpointId) != null

    suspend fun saveGeminiApiKey(apiKey: String)
    suspend fun getGeminiApiKey(): String?
    suspend fun clearGeminiApiKey()

    suspend fun saveSyncBearerToken(token: String)
    suspend fun getSyncBearerToken(): String?
    suspend fun clearSyncBearerToken()

    suspend fun savePairingRecord(record: StoredPairingRecord)
    suspend fun getPairingRecord(): StoredPairingRecord?
    suspend fun clearPairingRecord()
}

/** Slot name of a custom endpoint's key, or null for the migrated profile, which keeps [ApiKeySlot.CUSTOM_POLISHER]. */
private fun customEndpointSlot(endpointId: String): String? {
    require(CustomEndpoint.isSafeId(endpointId)) { "커스텀 엔드포인트 ID가 올바르지 않습니다." }
    return if (endpointId == CustomEndpoint.LEGACY_ID) null else "api_key_custom_endpoint_$endpointId"
}

/**
 * Stores Gemini API key and Tailscale pairing record (host, port, token, peerDeviceId)
 * separately in Jetpack DataStore, encrypted with Android Keystore AES-256-GCM bound to
 * per-slot AAD to prevent cross-slot substitution.
 * Transparently migrates legacy no-AAD ciphertexts on first read.
 */
class DataStoreSecretVault(
    private val dataStore: DataStore<Preferences>,
    private val crypto: CryptoEngine,
) : SecretVault {

    private val json = Json { ignoreUnknownKeys = false; encodeDefaults = true }

    constructor(context: Context, crypto: CryptoEngine = AndroidKeystoreCrypto()) : this(
        dataStore = context.applicationContext.secretVaultDataStore,
        crypto = crypto,
    )

    override suspend fun saveApiKey(slot: ApiKeySlot, apiKey: String) {
        if (slot == ApiKeySlot.GEMINI) return saveGeminiApiKey(apiKey)
        val trimmed = apiKey.trim()
        if (trimmed.isEmpty()) return clearApiKey(slot)
        val encrypted = crypto.encrypt(trimmed, slot.aad)
        dataStore.edit { it[slot.prefKey] = encrypted }
    }

    override suspend fun getApiKey(slot: ApiKeySlot): String? {
        if (slot == ApiKeySlot.GEMINI) return getGeminiApiKey()
        val encrypted = dataStore.data.first()[slot.prefKey] ?: return null
        return runCatching { crypto.decrypt(encrypted, slot.aad) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    override suspend fun clearApiKey(slot: ApiKeySlot) {
        dataStore.edit { it.remove(slot.prefKey) }
    }

    // A temporarily unreadable ciphertext still belongs to its original server.
    override suspend fun hasCustomEndpointKey(endpointId: String): Boolean {
        val key = customEndpointSlot(endpointId)?.let { stringPreferencesKey("enc_$it") }
            ?: ApiKeySlot.CUSTOM_POLISHER.prefKey
        return key in dataStore.data.first()
    }

    override suspend fun saveCustomEndpointKey(endpointId: String, apiKey: String) {
        val slot = customEndpointSlot(endpointId) ?: return saveApiKey(ApiKeySlot.CUSTOM_POLISHER, apiKey)
        val trimmed = apiKey.trim()
        val prefKey = stringPreferencesKey("enc_$slot")
        if (trimmed.isEmpty()) {
            dataStore.edit { it.remove(prefKey) }
            return
        }
        val encrypted = crypto.encrypt(trimmed, slot.toByteArray(Charsets.UTF_8))
        dataStore.edit { it[prefKey] = encrypted }
    }

    override suspend fun getCustomEndpointKey(endpointId: String): String? {
        val slot = customEndpointSlot(endpointId) ?: return getApiKey(ApiKeySlot.CUSTOM_POLISHER)
        val encrypted = dataStore.data.first()[stringPreferencesKey("enc_$slot")] ?: return null
        return runCatching { crypto.decrypt(encrypted, slot.toByteArray(Charsets.UTF_8)) }
            .getOrNull()?.takeIf { it.isNotBlank() }
    }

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
        return decryptWithLegacyMigration(
            encrypted = encrypted,
            aad = AAD_GEMINI_API_KEY,
            persistReencrypted = { reenc -> dataStore.edit { it[KEY_GEMINI_API_KEY] = reenc } },
        )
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
        return decryptWithLegacyMigration(
            encrypted = encrypted,
            aad = AAD_SYNC_BEARER_TOKEN,
            persistReencrypted = { reenc -> dataStore.edit { it[KEY_SYNC_BEARER_TOKEN] = reenc } },
        )
    }

    override suspend fun clearSyncBearerToken() {
        dataStore.edit { prefs -> prefs.remove(KEY_SYNC_BEARER_TOKEN) }
    }

    override suspend fun savePairingRecord(record: StoredPairingRecord) {
        val payload = json.encodeToString(record)
        val encrypted = crypto.encrypt(payload, AAD_PAIRING_CONFIG)
        dataStore.edit { prefs ->
            prefs[KEY_TAILSCALE_PAIRING_CONFIG] = encrypted
        }
    }

    override suspend fun getPairingRecord(): StoredPairingRecord? {
        val encrypted = dataStore.data.first()[KEY_TAILSCALE_PAIRING_CONFIG] ?: return null
        val decrypted = runCatching { crypto.decrypt(encrypted, AAD_PAIRING_CONFIG) }.getOrNull()
            ?: return null
        return runCatching { json.decodeFromString<StoredPairingRecord>(decrypted) }.getOrNull()
    }

    override suspend fun clearPairingRecord() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_TAILSCALE_PAIRING_CONFIG)
            prefs.remove(KEY_SYNC_BEARER_TOKEN)
        }
    }

    private suspend fun decryptWithLegacyMigration(
        encrypted: String,
        aad: ByteArray,
        persistReencrypted: suspend (String) -> Unit,
    ): String? {
        return try {
            crypto.decrypt(encrypted, aad).takeIf { it.isNotBlank() }
        } catch (_: AEADBadTagException) {
            val legacyPlain = runCatching { crypto.decrypt(encrypted, ByteArray(0)) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: return null
            try {
                val upgraded = crypto.encrypt(legacyPlain, aad)
                persistReencrypted(upgraded)
            } catch (_: Exception) {
                // Best-effort re-encryption
            }
            legacyPlain
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        val KEY_GEMINI_API_KEY = stringPreferencesKey("enc_gemini_api_key")
        val KEY_SYNC_BEARER_TOKEN = stringPreferencesKey("enc_sync_bearer_token")
        val KEY_TAILSCALE_PAIRING_CONFIG = stringPreferencesKey("enc_tailscale_pairing_config")
        val AAD_GEMINI_API_KEY: ByteArray = "gemini_api_key".toByteArray(Charsets.UTF_8)
        val AAD_SYNC_BEARER_TOKEN: ByteArray = "tailscale_sync_token".toByteArray(Charsets.UTF_8)
        val AAD_PAIRING_CONFIG: ByteArray = "tailscale_pairing_config".toByteArray(Charsets.UTF_8)
    }
}

/**
 * In-memory encrypted vault for JVM unit tests with per-slot AAD enforcement and legacy migration.
 */
class InMemoryEncryptedSecretVault(
    private val crypto: CryptoEngine = JvmAesGcmCrypto(),
) : SecretVault {
    private val json = Json { ignoreUnknownKeys = false; encodeDefaults = true }
    private val store = mutableMapOf<String, String>()

    override suspend fun saveApiKey(slot: ApiKeySlot, apiKey: String) {
        val trimmed = apiKey.trim()
        if (trimmed.isEmpty()) store.remove(slot.id) else store[slot.id] = crypto.encrypt(trimmed, slot.aad)
    }

    override suspend fun getApiKey(slot: ApiKeySlot): String? {
        if (slot == ApiKeySlot.GEMINI) return getGeminiApiKey()
        val enc = store[slot.id] ?: return null
        return runCatching { crypto.decrypt(enc, slot.aad) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    override suspend fun clearApiKey(slot: ApiKeySlot) {
        store.remove(slot.id)
    }

    override suspend fun saveCustomEndpointKey(endpointId: String, apiKey: String) {
        val slot = customEndpointSlot(endpointId) ?: return saveApiKey(ApiKeySlot.CUSTOM_POLISHER, apiKey)
        val trimmed = apiKey.trim()
        if (trimmed.isEmpty()) {
            store.remove(slot)
        } else {
            store[slot] = crypto.encrypt(trimmed, slot.toByteArray(Charsets.UTF_8))
        }
    }

    override suspend fun getCustomEndpointKey(endpointId: String): String? {
        val slot = customEndpointSlot(endpointId) ?: return getApiKey(ApiKeySlot.CUSTOM_POLISHER)
        val enc = store[slot] ?: return null
        return runCatching { crypto.decrypt(enc, slot.toByteArray(Charsets.UTF_8)) }
            .getOrNull()?.takeIf { it.isNotBlank() }
    }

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
        return decryptWithMigration(enc, DataStoreSecretVault.AAD_GEMINI_API_KEY, "gemini")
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
        return decryptWithMigration(enc, DataStoreSecretVault.AAD_SYNC_BEARER_TOKEN, "sync")
    }

    override suspend fun clearSyncBearerToken() {
        store.remove("sync")
    }

    override suspend fun savePairingRecord(record: StoredPairingRecord) {
        val payload = json.encodeToString(record)
        store["pairing"] = crypto.encrypt(payload, DataStoreSecretVault.AAD_PAIRING_CONFIG)
    }

    override suspend fun getPairingRecord(): StoredPairingRecord? {
        val enc = store["pairing"] ?: return null
        val decrypted = runCatching {
            crypto.decrypt(enc, DataStoreSecretVault.AAD_PAIRING_CONFIG)
        }.getOrNull() ?: return null
        return runCatching { json.decodeFromString<StoredPairingRecord>(decrypted) }.getOrNull()
    }

    override suspend fun clearPairingRecord() {
        store.remove("pairing")
        store.remove("sync")
    }

    private fun decryptWithMigration(enc: String, aad: ByteArray, slot: String): String? =
        try {
            crypto.decrypt(enc, aad).takeIf { it.isNotBlank() }
        } catch (_: AEADBadTagException) {
            val legacyPlain = runCatching { crypto.decrypt(enc, ByteArray(0)) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: return null
            store[slot] = crypto.encrypt(legacyPlain, aad)
            legacyPlain
        } catch (_: Exception) {
            null
        }

    fun rawCiphertextForTest(slot: String): String? = store[slot]

    fun overwriteRawCiphertextForTest(slot: String, rawCiphertext: String) {
        store[slot] = rawCiphertext
    }
}
