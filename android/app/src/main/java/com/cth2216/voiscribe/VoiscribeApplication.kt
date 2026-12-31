package com.cth2216.voiscribe

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.cth2216.voiscribe.audio.AudioSafetyRules
import com.cth2216.voiscribe.budget.CallRateGuard
import com.cth2216.voiscribe.providers.local.LocalModelManager
import com.cth2216.voiscribe.providers.local.LocalSttRuntime
import com.cth2216.voiscribe.security.DataStoreSecretVault
import com.cth2216.voiscribe.security.SecretVault
import com.cth2216.voiscribe.security.StoredPairingRecord
import com.cth2216.voiscribe.storage.DictionaryStore
import com.cth2216.voiscribe.storage.SettingsRepository
import com.cth2216.voiscribe.storage.UsageHistoryStore
import com.cth2216.voiscribe.sync.PairingUriParser
import com.cth2216.voiscribe.sync.SyncHealthResponse
import com.cth2216.voiscribe.sync.SyncRunSummary
import com.cth2216.voiscribe.sync.TailscaleSyncClient
import java.io.File
import javax.net.SocketFactory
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

/** Sync is opt-in: nothing touches the network or the peer while it is off. */
internal suspend fun runIfSyncEnabled(settings: SettingsRepository, sync: suspend () -> Unit) {
    if (settings.current().syncEnabled) sync()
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
    val syncClient: TailscaleSyncClient = TailscaleSyncClient(vpnSocketFactory = ::activeVpnSocketFactory)

    val callRateGuard = CallRateGuard(File(dataDir, "api_calls.json"))
    val localSttRuntime = LocalSttRuntime()
    val localModels = LocalModelManager(
        rootDir = File(appContext.filesDir, "models"),
        beforeSwap = { localSttRuntime.unloadNow() },
        onInstalled = { settingsRepository.updateLocalModelId(it) },
        isMetered = {
            appContext.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered != false
        },
    )

    private val _syncState = MutableStateFlow<SyncUiState>(SyncUiState.Idle)
    val syncState: StateFlow<SyncUiState> = _syncState.asStateFlow()

    private val _dataVersion = MutableStateFlow(0L)
    val dataVersion: StateFlow<Long> = _dataVersion.asStateFlow()

    /** Sockets bound to the VPN, preferring the one that holds a Tailscale address; null when no VPN is up. */
    private fun activeVpnSocketFactory(): SocketFactory? {
        val connectivity = appContext.getSystemService(ConnectivityManager::class.java) ?: return null
        @Suppress("DEPRECATION") // The replacement is callback-only, and this needs the state right now.
        val vpns = connectivity.allNetworks.filter {
            connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
        val tailscale = vpns.firstOrNull { network ->
            connectivity.getLinkProperties(network)?.linkAddresses.orEmpty()
                .any { PairingUriParser.isAllowedIpAddress(it.address) }
        }
        return (tailscale ?: vpns.firstOrNull())?.socketFactory
    }

    fun notifyDataChanged() {
        _dataVersion.value = _dataVersion.value + 1L
    }

    /** Offline-first background sync: silently succeeds or records status without blocking dictation. */
    fun triggerBackgroundSync() {
        appScope.launch {
            runIfSyncEnabled(settingsRepository) { runSyncNow(silentOffline = true) }
        }
    }

    /**
     * Verifies peer health FIRST, then writes the complete pairing record (host, port, token, peerDeviceId)
     * as ONE atomic encrypted JSON slot inside SecretVault (`tailscale_pairing_config`).
     * Mirroring display fields to SettingsRepository is strictly best-effort UI metadata; actual sync
     * reads host/port/token EXCLUSIVELY from SecretVault's single atomic slot so host and token can never diverge.
     */
    suspend fun pairAtomically(pairingUri: String): Result<SyncHealthResponse> = runCatching {
        val parsed = PairingUriParser.parse(pairingUri)
        val health = syncClient.checkHealth(parsed.host, parsed.port, parsed.token)
        val record = StoredPairingRecord(
            host = parsed.host,
            port = parsed.port,
            token = parsed.token,
            peerDeviceId = health.deviceId,
        )
        syncMutex.withLock {
            secretVault.savePairingRecord(record)
            // Pairing is an explicit opt-in to sync.
            settingsRepository.updateSyncEnabled(true)
            try {
                settingsRepository.savePairing(record.host, record.port, record.peerDeviceId)
            } catch (_: Exception) {
                // Best-effort UI mirror; authoritative pairing is already stored atomically in SecretVault
            }
        }
        notifyDataChanged()
        health
    }

    suspend fun unpairAtomically() {
        syncMutex.withLock {
            secretVault.clearPairingRecord()
            try {
                settingsRepository.clearPairing()
            } catch (_: Exception) {
                // Best-effort UI mirror clear
            }
            _syncState.value = SyncUiState.Idle
        }
        notifyDataChanged()
    }

    suspend fun runSyncNow(silentOffline: Boolean = false): Result<SyncRunSummary> = syncMutex.withLock {
        val pairing = secretVault.getPairingRecord()
        if (pairing == null || pairing.host.isBlank() || pairing.port !in 1..65535 || pairing.token.isBlank()) {
            val msg = "페어링된 Windows 호스트가 없습니다. 먼저 페어링해 주세요."
            if (!silentOffline) _syncState.value = SyncUiState.Error(msg)
            return Result.failure(IllegalStateException(msg))
        }
        val settings = settingsRepository.current()
        if (!settings.syncEnabled) {
            return Result.failure(IllegalStateException("동기화가 꺼져 있습니다."))
        }
        val deviceId = settingsRepository.ensureDeviceId()
        _syncState.value = SyncUiState.Syncing

        return runCatching {
            val summary = syncClient.syncWithPeer(
                host = pairing.host,
                port = pairing.port,
                bearerToken = pairing.token,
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

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // UI_HIDDEN fires every time the settings screen closes; it is not memory pressure.
        if (level != ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            VoiscribeAppContainer.get(this).localSttRuntime.unload()
        }
    }
}
