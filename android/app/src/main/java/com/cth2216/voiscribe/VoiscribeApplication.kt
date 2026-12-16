package com.cth2216.voiscribe

import android.app.Application
import android.content.Context
import com.cth2216.voiscribe.audio.AudioSafetyRules
import com.cth2216.voiscribe.security.DataStoreSecretVault
import com.cth2216.voiscribe.security.SecretVault
import com.cth2216.voiscribe.storage.DictionaryStore
import com.cth2216.voiscribe.storage.SettingsRepository
import com.cth2216.voiscribe.storage.UsageHistoryStore
import com.cth2216.voiscribe.sync.PairingUriParser
import com.cth2216.voiscribe.sync.SyncHealthResponse
import com.cth2216.voiscribe.sync.SyncRunSummary
import com.cth2216.voiscribe.sync.TailscaleSyncClient
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed class SyncUiState {
    data object Idle : SyncUiState()
    data object Syncing : SyncUiState()
    data class Success(val summary: SyncRunSummary) : SyncUiState()
    data class Error(val message: String) : SyncUiState()
}

class VoiscribeAppContainer(context: Context) {
    private val appContext = context.applicationContext
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()

    val dataDir: File = File(appContext.filesDir, "voiscribe_data").apply { mkdirs() }
    val secretVault: SecretVault = DataStoreSecretVault(appContext)
    val settingsRepository: SettingsRepository = SettingsRepository(appContext)
    val dictionaryStore: DictionaryStore = DictionaryStore(File(dataDir, "dictionary.json"))
    val usageHistoryStore: UsageHistoryStore = UsageHistoryStore(dataDir)
    val syncClient: TailscaleSyncClient = TailscaleSyncClient()

    private val _syncState = MutableStateFlow<SyncUiState>(SyncUiState.Idle)
    val syncState: StateFlow<SyncUiState> = _syncState.asStateFlow()

    private val _dataVersion = MutableStateFlow(0L)
    val dataVersion: StateFlow<Long> = _dataVersion.asStateFlow()

    fun notifyDataChanged() {
        _dataVersion.value = _dataVersion.value + 1L
    }

    /** Offline-first background sync: silently succeeds or records status without blocking dictation. */
    fun triggerBackgroundSync() {
        appScope.launch {
            runSyncNow(silentOffline = true)
        }
    }

    /**
     * Verifies peer health FIRST, and ONLY AFTER health succeeds atomically updates
     * SecretVault + SettingsRepository under [syncMutex]. Rolls back SecretVault if
     * SettingsRepository write fails so host/token can never diverge.
     */
    suspend fun pairAtomically(pairingUri: String): Result<SyncHealthResponse> = runCatching {
        val parsed = PairingUriParser.parse(pairingUri)
        val health = syncClient.checkHealth(parsed.host, parsed.port, parsed.token)
        syncMutex.withLock {
            val previousToken = secretVault.getSyncBearerToken()
            secretVault.saveSyncBearerToken(parsed.token)
            try {
                settingsRepository.savePairing(parsed.host, parsed.port, health.deviceId)
            } catch (e: Exception) {
                runCatching {
                    if (previousToken.isNullOrBlank()) {
                        secretVault.clearSyncBearerToken()
                    } else {
                        secretVault.saveSyncBearerToken(previousToken)
                    }
                }
                throw e
            }
        }
        notifyDataChanged()
        health
    }

    suspend fun unpairAtomically() {
        syncMutex.withLock {
            secretVault.clearSyncBearerToken()
            settingsRepository.clearPairing()
            _syncState.value = SyncUiState.Idle
        }
        notifyDataChanged()
    }

    suspend fun runSyncNow(silentOffline: Boolean = false): Result<SyncRunSummary> = syncMutex.withLock {
        val settings = settingsRepository.current()
        if (!settings.isPaired) {
            return Result.failure(IllegalStateException("페어링된 Windows 호스트가 없습니다."))
        }
        val token = secretVault.getSyncBearerToken()
        if (token.isNullOrBlank()) {
            val msg = "동기화 토큰이 없습니다. Windows와 다시 페어링해 주세요."
            if (!silentOffline) _syncState.value = SyncUiState.Error(msg)
            return Result.failure(IllegalStateException(msg))
        }
        val deviceId = settingsRepository.ensureDeviceId()
        _syncState.value = SyncUiState.Syncing

        return runCatching {
            val summary = syncClient.syncWithPeer(
                host = settings.syncHost,
                port = settings.syncPort,
                bearerToken = token,
                localDeviceId = deviceId,
                syncHistory = settings.syncHistory,
                dictionaryStore = dictionaryStore,
                usageHistoryStore = usageHistoryStore,
            )
            settingsRepository.updateLastSyncedAt(summary.syncedAt)
            notifyDataChanged()
            _syncState.value = SyncUiState.Success(summary)
            summary
        }.onFailure { err ->
            val msg = err.message ?: "동기화 중 오류가 발생했습니다."
            _syncState.value = if (silentOffline) SyncUiState.Idle else SyncUiState.Error(msg)
        }
    }

    companion object {
        @Volatile
        private var instance: VoiscribeAppContainer? = null

        fun get(context: Context): VoiscribeAppContainer =
            instance ?: synchronized(this) {
                instance ?: VoiscribeAppContainer(context).also { instance = it }
            }
    }
}

class VoiscribeApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Immediately purge any leftover temporary audio cache files on startup (0 residual audio)
        AudioSafetyRules.purgeOrphanedRecordings(cacheDir)
        val container = VoiscribeAppContainer.get(this)
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            container.settingsRepository.ensureDeviceId()
            container.triggerBackgroundSync()
        }
    }
}
