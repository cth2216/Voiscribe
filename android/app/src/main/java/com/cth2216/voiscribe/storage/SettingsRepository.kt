package com.cth2216.voiscribe.storage

import android.content.Context
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.cth2216.voiscribe.security.DataStoreSecretVault
import com.cth2216.voiscribe.security.SensitiveFieldGuard
import com.cth2216.voiscribe.security.secretVaultDataStore
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "voiscribe_settings",
    produceMigrations = { context ->
        listOf(
            V2SettingsMigration {
                val vault = context.secretVaultDataStore.data.first()
                (DataStoreSecretVault.KEY_GEMINI_API_KEY in vault) to
                    (DataStoreSecretVault.KEY_TAILSCALE_PAIRING_CONFIG in vault)
            },
            CustomEndpointsMigration(),
        )
    },
)

/**
 * One-time v1 -> v2 upgrade, run by DataStore before the first read so no caller can observe v2 defaults
 * for a v1 user. [readV1Secrets] returns (hasGeminiKey, hasPairing).
 */
class V2SettingsMigration(
    private val readV1Secrets: suspend () -> Pair<Boolean, Boolean>,
) : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean =
        currentData[SettingsRepository.KEY_SETTINGS_VERSION] == null

    override suspend fun migrate(currentData: Preferences): Preferences {
        val (hasGeminiKey, hasPairing) = readV1Secrets()
        val prefs = currentData.toMutablePreferences()
        if (hasGeminiKey && prefs[SettingsRepository.KEY_STT_BACKEND] == null) {
            prefs[SettingsRepository.KEY_STT_BACKEND] = SttBackend.Api(SttApiProvider.GEMINI).id
            // v1's implicit default was LIGHT.
            if (prefs[SettingsRepository.KEY_POLISH_MODE] == null) {
                prefs[SettingsRepository.KEY_POLISH_MODE] = PolishMode.LIGHT.id
            }
        }
        if (hasPairing || !prefs[SettingsRepository.KEY_SYNC_HOST].isNullOrBlank()) {
            prefs[SettingsRepository.KEY_SYNC_ENABLED] = true
        }
        prefs[SettingsRepository.KEY_SETTINGS_VERSION] = 2
        return prefs.toPreferences()
    }

    override suspend fun cleanUp() = Unit
}

/** Turns the former single custom server into the first profile. Its API key stays in its original vault slot. */
class CustomEndpointsMigration : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean =
        SettingsRepository.KEY_CUSTOM_POLISHER_BASE_URL in currentData ||
            SettingsRepository.KEY_CUSTOM_POLISHER_MODEL in currentData

    override suspend fun migrate(currentData: Preferences): Preferences {
        val prefs = currentData.toMutablePreferences()
        val baseUrl = prefs.remove(SettingsRepository.KEY_CUSTOM_POLISHER_BASE_URL).orEmpty().trim()
        val model = prefs.remove(SettingsRepository.KEY_CUSTOM_POLISHER_MODEL).orEmpty().trim()
        if (baseUrl.isNotEmpty() && SettingsRepository.customEndpoints(prefs).isEmpty()) {
            val legacy = CustomEndpoint(CustomEndpoint.LEGACY_ID, "커스텀", baseUrl, model)
            prefs[SettingsRepository.KEY_CUSTOM_ENDPOINTS] = Json.encodeToString(listOf(legacy))
            prefs[SettingsRepository.KEY_SELECTED_CUSTOM_ENDPOINT_ID] = legacy.id
        }
        return prefs.toPreferences()
    }

    override suspend fun cleanUp() = Unit
}

class SettingsRepository(private val dataStore: DataStore<Preferences>) {

    constructor(context: Context) : this(context.applicationContext.settingsDataStore)

    val settingsFlow: Flow<AppSettings> = dataStore.data.map { prefs ->
        val blocked = prefs[KEY_BLOCKED_PACKAGES] ?: SensitiveFieldGuard.DEFAULT_BLOCKED_PACKAGES
        AppSettings(
            deviceId = prefs[KEY_DEVICE_ID].orEmpty(),
            selectedModel = PolisherModel.fromId(prefs[KEY_SELECTED_MODEL]),
            polishMode = prefs[KEY_POLISH_MODE]?.let(PolishMode::fromId) ?: PolishMode.RAW,
            polishReasoningLevel = ReasoningLevel.fromId(prefs[KEY_POLISH_REASONING_LEVEL]),
            sttBackend = SttBackend.fromId(prefs[KEY_STT_BACKEND]),
            localModelId = prefs[KEY_LOCAL_MODEL_ID] ?: "tinyasr-ko",
            openAiSttModel = OpenAiSttModel.fromId(prefs[KEY_OPENAI_STT_MODEL]),
            customEndpoints = customEndpoints(prefs),
            selectedCustomEndpointId = prefs[KEY_SELECTED_CUSTOM_ENDPOINT_ID],
            syncEnabled = prefs[KEY_SYNC_ENABLED] ?: false,
            maxCallsPerMinute = (prefs[KEY_MAX_CALLS_PER_MINUTE] ?: 10).coerceIn(1, 120),
            maxCallsPerDay = (prefs[KEY_MAX_CALLS_PER_DAY] ?: 200).coerceIn(1, 5000),
            overlayDisplayMode = OverlayDisplayMode.fromId(prefs[KEY_OVERLAY_DISPLAY_MODE]),
            clipboardOnlyMode = prefs[KEY_CLIPBOARD_ONLY_MODE] ?: false,
            maxRecordingSec = (prefs[KEY_MAX_RECORDING_SEC] ?: 180).coerceIn(30, 600),
            vadAutoStopEnabled = prefs[KEY_VAD_AUTO_STOP_ENABLED] ?: true,
            vadSilenceSecs = (prefs[KEY_VAD_SILENCE_SECS] ?: 1.8).toFloat().coerceIn(0.8f, 5.0f),
            monthlyBudgetLimitUsd = (prefs[KEY_MONTHLY_BUDGET_LIMIT_USD] ?: 10.0).coerceIn(0.5, 500.0),
            budgetWarnPercent = (prefs[KEY_BUDGET_WARN_PERCENT] ?: 80).coerceIn(10, 99),
            saveHistory = prefs[KEY_SAVE_HISTORY] ?: true,
            syncHistory = prefs[KEY_SYNC_HISTORY] ?: true,
            syncHost = prefs[KEY_SYNC_HOST].orEmpty(),
            syncPort = prefs[KEY_SYNC_PORT] ?: 0,
            syncPeerDeviceId = prefs[KEY_SYNC_PEER_DEVICE_ID].orEmpty(),
            lastSyncedAt = prefs[KEY_LAST_SYNCED_AT].orEmpty(),
            blockedPackages = blocked,
            onboardingCompleted = prefs[KEY_ONBOARDING_COMPLETED] ?: false,
            overlayX = prefs[KEY_OVERLAY_X] ?: 40,
            overlayY = prefs[KEY_OVERLAY_Y] ?: 480,
        )
    }

    suspend fun current(): AppSettings = settingsFlow.first()

    suspend fun ensureDeviceId(): String {
        val currentId = dataStore.data.first()[KEY_DEVICE_ID]
        if (!currentId.isNullOrBlank()) return currentId
        val generated = "android-${UUID.randomUUID().toString().take(8)}"
        dataStore.edit { it[KEY_DEVICE_ID] = generated }
        return generated
    }

    suspend fun updateSttBackend(backend: SttBackend) {
        dataStore.edit { it[KEY_STT_BACKEND] = backend.id }
    }

    suspend fun updateLocalModelId(modelId: String) {
        dataStore.edit { it[KEY_LOCAL_MODEL_ID] = modelId }
    }

    suspend fun updateOpenAiSttModel(model: OpenAiSttModel) {
        dataStore.edit { it[KEY_OPENAI_STT_MODEL] = model.modelId }
    }

    /** Replaces the endpoint with the same ID or appends it. The first one added becomes the selected one. */
    suspend fun saveCustomEndpoint(endpoint: CustomEndpoint) {
        require(CustomEndpoint.isSafeId(endpoint.id))
        dataStore.edit { prefs ->
            val saved = customEndpoints(prefs)
            val next = if (saved.any { it.id == endpoint.id }) {
                saved.map { if (it.id == endpoint.id) endpoint else it }
            } else {
                saved + endpoint
            }
            prefs[KEY_CUSTOM_ENDPOINTS] = Json.encodeToString(next)
            if (KEY_SELECTED_CUSTOM_ENDPOINT_ID !in prefs && prefs[KEY_SELECTED_MODEL] != PolisherModel.CUSTOM.modelId) {
                prefs[KEY_SELECTED_CUSTOM_ENDPOINT_ID] = endpoint.id
            }
        }
    }

    /** Use `CustomEndpointManager.delete`, which also deletes the API key. */
    suspend fun deleteCustomEndpoint(id: String) {
        dataStore.edit { prefs ->
            prefs[KEY_CUSTOM_ENDPOINTS] = Json.encodeToString(customEndpoints(prefs).filter { it.id != id })
            if (prefs[KEY_SELECTED_CUSTOM_ENDPOINT_ID] == id) prefs.remove(KEY_SELECTED_CUSTOM_ENDPOINT_ID)
        }
    }

    /** Makes the endpoint the active polisher. */
    suspend fun selectCustomEndpoint(id: String) {
        dataStore.edit {
            if (customEndpoints(it).none { endpoint -> endpoint.id == id }) return@edit
            it[KEY_SELECTED_CUSTOM_ENDPOINT_ID] = id
            it[KEY_SELECTED_MODEL] = PolisherModel.CUSTOM.modelId
        }
    }

    suspend fun updateSyncEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_SYNC_ENABLED] = enabled }
    }

    suspend fun updateCallLimits(perMinute: Int, perDay: Int) {
        dataStore.edit {
            it[KEY_MAX_CALLS_PER_MINUTE] = perMinute.coerceIn(1, 120)
            it[KEY_MAX_CALLS_PER_DAY] = perDay.coerceIn(1, 5000)
        }
    }

    suspend fun updateSelectedModel(model: PolisherModel) {
        dataStore.edit { it[KEY_SELECTED_MODEL] = model.modelId }
    }

    suspend fun updatePolishMode(mode: PolishMode) {
        dataStore.edit { it[KEY_POLISH_MODE] = mode.id }
    }

    suspend fun updatePolishReasoningLevel(level: ReasoningLevel) {
        dataStore.edit { it[KEY_POLISH_REASONING_LEVEL] = level.id }
    }

    suspend fun updateOverlayDisplayMode(mode: OverlayDisplayMode) {
        dataStore.edit { it[KEY_OVERLAY_DISPLAY_MODE] = mode.id }
    }

    suspend fun updateClipboardOnlyMode(enabled: Boolean) {
        dataStore.edit { it[KEY_CLIPBOARD_ONLY_MODE] = enabled }
    }

    suspend fun updateMaxRecordingSec(sec: Int) {
        dataStore.edit { it[KEY_MAX_RECORDING_SEC] = sec.coerceIn(30, 600) }
    }

    suspend fun updateVadSettings(enabled: Boolean, silenceSecs: Float) {
        dataStore.edit {
            it[KEY_VAD_AUTO_STOP_ENABLED] = enabled
            it[KEY_VAD_SILENCE_SECS] = silenceSecs.coerceIn(0.8f, 5.0f).toDouble()
        }
    }

    suspend fun updateMonthlyBudgetLimitUsd(limitUsd: Double) {
        dataStore.edit { it[KEY_MONTHLY_BUDGET_LIMIT_USD] = limitUsd.coerceIn(0.5, 500.0) }
    }

    suspend fun updateSaveHistory(enabled: Boolean) {
        dataStore.edit { it[KEY_SAVE_HISTORY] = enabled }
    }

    suspend fun updateSyncHistory(enabled: Boolean) {
        dataStore.edit { it[KEY_SYNC_HISTORY] = enabled }
    }

    suspend fun savePairing(host: String, port: Int, peerDeviceId: String) {
        dataStore.edit {
            it[KEY_SYNC_HOST] = host.trim()
            it[KEY_SYNC_PORT] = port
            it[KEY_SYNC_PEER_DEVICE_ID] = peerDeviceId.trim()
        }
    }

    suspend fun clearPairing() {
        dataStore.edit {
            it.remove(KEY_SYNC_HOST)
            it.remove(KEY_SYNC_PORT)
            it.remove(KEY_SYNC_PEER_DEVICE_ID)
            it.remove(KEY_LAST_SYNCED_AT)
        }
    }

    suspend fun updateLastSyncedAt(isoTimestamp: String) {
        dataStore.edit { it[KEY_LAST_SYNCED_AT] = isoTimestamp }
    }

    suspend fun updateBlockedPackages(packages: Set<String>) {
        val cleaned = packages.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        dataStore.edit { it[KEY_BLOCKED_PACKAGES] = cleaned }
    }

    suspend fun setOnboardingCompleted(completed: Boolean) {
        dataStore.edit { it[KEY_ONBOARDING_COMPLETED] = completed }
    }

    suspend fun saveOverlayPosition(x: Int, y: Int) {
        dataStore.edit {
            it[KEY_OVERLAY_X] = x
            it[KEY_OVERLAY_Y] = y
        }
    }

    companion object {
        internal val KEY_SETTINGS_VERSION = intPreferencesKey("settings_version")
        internal val KEY_STT_BACKEND = stringPreferencesKey("stt_backend")
        private val KEY_LOCAL_MODEL_ID = stringPreferencesKey("local_model_id")
        private val KEY_OPENAI_STT_MODEL = stringPreferencesKey("openai_stt_model")
        /** Written by earlier v2 builds; read only by [CustomEndpointsMigration]. */
        internal val KEY_CUSTOM_POLISHER_BASE_URL = stringPreferencesKey("custom_polisher_base_url")
        internal val KEY_CUSTOM_POLISHER_MODEL = stringPreferencesKey("custom_polisher_model")
        internal val KEY_CUSTOM_ENDPOINTS = stringPreferencesKey("custom_endpoints")
        internal val KEY_SELECTED_CUSTOM_ENDPOINT_ID = stringPreferencesKey("selected_custom_endpoint_id")
        internal val KEY_SYNC_ENABLED = booleanPreferencesKey("sync_enabled")
        private val KEY_MAX_CALLS_PER_MINUTE = intPreferencesKey("max_calls_per_minute")
        private val KEY_MAX_CALLS_PER_DAY = intPreferencesKey("max_calls_per_day")
        private val KEY_DEVICE_ID = stringPreferencesKey("device_id")
        private val KEY_SELECTED_MODEL = stringPreferencesKey("selected_model")
        internal val KEY_POLISH_MODE = stringPreferencesKey("polish_mode")
        private val KEY_POLISH_REASONING_LEVEL = stringPreferencesKey("polish_reasoning_level")
        private val KEY_OVERLAY_DISPLAY_MODE = stringPreferencesKey("overlay_display_mode")
        private val KEY_CLIPBOARD_ONLY_MODE = booleanPreferencesKey("clipboard_only_mode")
        private val KEY_MAX_RECORDING_SEC = intPreferencesKey("max_recording_sec")
        private val KEY_VAD_AUTO_STOP_ENABLED = booleanPreferencesKey("vad_auto_stop_enabled")
        private val KEY_VAD_SILENCE_SECS = doublePreferencesKey("vad_silence_secs")
        private val KEY_MONTHLY_BUDGET_LIMIT_USD = doublePreferencesKey("monthly_budget_limit_usd")
        private val KEY_BUDGET_WARN_PERCENT = intPreferencesKey("budget_warn_percent")
        private val KEY_SAVE_HISTORY = booleanPreferencesKey("save_history")
        private val KEY_SYNC_HISTORY = booleanPreferencesKey("sync_history")
        internal val KEY_SYNC_HOST = stringPreferencesKey("sync_host")
        private val KEY_SYNC_PORT = intPreferencesKey("sync_port")
        private val KEY_SYNC_PEER_DEVICE_ID = stringPreferencesKey("sync_peer_device_id")
        private val KEY_LAST_SYNCED_AT = stringPreferencesKey("last_synced_at")
        private val KEY_BLOCKED_PACKAGES = stringSetPreferencesKey("blocked_packages")
        private val KEY_ONBOARDING_COMPLETED = booleanPreferencesKey("onboarding_completed")
        private val KEY_OVERLAY_X = intPreferencesKey("overlay_x")
        private val KEY_OVERLAY_Y = intPreferencesKey("overlay_y")

        internal fun customEndpoints(prefs: Preferences): List<CustomEndpoint> =
            prefs[KEY_CUSTOM_ENDPOINTS]
                ?.let { runCatching { Json.decodeFromString<List<CustomEndpoint>>(it) }.getOrNull() }
                .orEmpty()
                .filter { CustomEndpoint.isSafeId(it.id) }
    }
}
