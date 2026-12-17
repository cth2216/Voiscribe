package com.cth2216.voiscribe.storage

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.cth2216.voiscribe.security.SensitiveFieldGuard
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "voiscribe_settings",
)

class SettingsRepository(private val dataStore: DataStore<Preferences>) {

    constructor(context: Context) : this(context.applicationContext.settingsDataStore)

    val settingsFlow: Flow<AppSettings> = dataStore.data.map { prefs ->
        val blocked = prefs[KEY_BLOCKED_PACKAGES] ?: SensitiveFieldGuard.DEFAULT_BLOCKED_PACKAGES
        AppSettings(
            deviceId = prefs[KEY_DEVICE_ID].orEmpty(),
            selectedModel = PolisherModel.fromId(prefs[KEY_SELECTED_MODEL]),
            polishMode = PolishMode.fromId(prefs[KEY_POLISH_MODE]),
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

    suspend fun updateSelectedModel(model: PolisherModel) {
        dataStore.edit { it[KEY_SELECTED_MODEL] = model.modelId }
    }

    suspend fun updatePolishMode(mode: PolishMode) {
        dataStore.edit { it[KEY_POLISH_MODE] = mode.id }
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
        private val KEY_DEVICE_ID = stringPreferencesKey("device_id")
        private val KEY_SELECTED_MODEL = stringPreferencesKey("selected_model")
        private val KEY_POLISH_MODE = stringPreferencesKey("polish_mode")
        private val KEY_OVERLAY_DISPLAY_MODE = stringPreferencesKey("overlay_display_mode")
        private val KEY_CLIPBOARD_ONLY_MODE = booleanPreferencesKey("clipboard_only_mode")
        private val KEY_MAX_RECORDING_SEC = intPreferencesKey("max_recording_sec")
        private val KEY_VAD_AUTO_STOP_ENABLED = booleanPreferencesKey("vad_auto_stop_enabled")
        private val KEY_VAD_SILENCE_SECS = doublePreferencesKey("vad_silence_secs")
        private val KEY_MONTHLY_BUDGET_LIMIT_USD = doublePreferencesKey("monthly_budget_limit_usd")
        private val KEY_BUDGET_WARN_PERCENT = intPreferencesKey("budget_warn_percent")
        private val KEY_SAVE_HISTORY = booleanPreferencesKey("save_history")
        private val KEY_SYNC_HISTORY = booleanPreferencesKey("sync_history")
        private val KEY_SYNC_HOST = stringPreferencesKey("sync_host")
        private val KEY_SYNC_PORT = intPreferencesKey("sync_port")
        private val KEY_SYNC_PEER_DEVICE_ID = stringPreferencesKey("sync_peer_device_id")
        private val KEY_LAST_SYNCED_AT = stringPreferencesKey("last_synced_at")
        private val KEY_BLOCKED_PACKAGES = stringSetPreferencesKey("blocked_packages")
        private val KEY_ONBOARDING_COMPLETED = booleanPreferencesKey("onboarding_completed")
        private val KEY_OVERLAY_X = intPreferencesKey("overlay_x")
        private val KEY_OVERLAY_Y = intPreferencesKey("overlay_y")
    }
}
