package com.cth2216.voiscribe.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.cth2216.voiscribe.SyncUiState
import com.cth2216.voiscribe.VoiscribeAppContainer
import com.cth2216.voiscribe.budget.BudgetGuard
import com.cth2216.voiscribe.budget.PricingTable
import com.cth2216.voiscribe.budget.UsageDashboardStats
import com.cth2216.voiscribe.overlay.OverlayCoordinator
import com.cth2216.voiscribe.providers.CustomEndpoint
import com.cth2216.voiscribe.providers.ProviderException
import com.cth2216.voiscribe.providers.fetchCustomModels
import com.cth2216.voiscribe.providers.local.LocalModel
import com.cth2216.voiscribe.providers.local.ModelDownloadState
import com.cth2216.voiscribe.security.ApiKeySlot
import com.cth2216.voiscribe.security.SecretRedactor
import com.cth2216.voiscribe.storage.AppSettings
import com.cth2216.voiscribe.storage.DictionaryEntry
import com.cth2216.voiscribe.storage.DictionaryImportMode
import com.cth2216.voiscribe.storage.HistoryItem
import com.cth2216.voiscribe.storage.OpenAiSttModel
import com.cth2216.voiscribe.storage.OverlayDisplayMode
import com.cth2216.voiscribe.storage.PolishMode
import com.cth2216.voiscribe.storage.PolisherModel
import com.cth2216.voiscribe.storage.SttBackend
import com.cth2216.voiscribe.storage.UsageHistoryStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class MainUiSnapshot(
    val settings: AppSettings = AppSettings(),
    val maskedApiKey: String = "미설정",
    val hasApiKey: Boolean = false,
    val dashboard: UsageDashboardStats? = null,
    val storageCorruptMessage: String? = null,
    val historyItems: List<HistoryItem> = emptyList(),
    val dictionaryEntries: List<DictionaryEntry> = emptyList(),
    val syncState: SyncUiState = SyncUiState.Idle,
    val bannerMessage: String? = null,
    /** Masked value per provider; a slot with no stored key is absent. */
    val maskedApiKeys: Map<ApiKeySlot, String> = emptyMap(),
    val localModels: List<LocalModel> = emptyList(),
    val installedModelIds: Set<String> = emptySet(),
    val modelDownload: ModelDownloadState = ModelDownloadState.Idle,
)

/** Result of the last custom server connection test. [models] belongs to [baseUrl] only. */
data class CustomConnectionState(
    val busy: Boolean = false,
    val baseUrl: String = "",
    val models: List<String> = emptyList(),
    val message: String? = null,
    val isError: Boolean = false,
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val container = VoiscribeAppContainer.get(application)

    private val _bannerMessage = MutableStateFlow<String?>(null)
    private val _maskedKey = MutableStateFlow("미설정")
    private val _hasApiKey = MutableStateFlow(false)

    private val _maskedKeys = MutableStateFlow<Map<ApiKeySlot, String>>(emptyMap())

    private val _customConnection = MutableStateFlow(CustomConnectionState())
    val customConnection: StateFlow<CustomConnectionState> = _customConnection.asStateFlow()

    private val baseState = combine(
        container.settingsRepository.settingsFlow,
        container.dataVersion,
        container.syncState,
        _maskedKey,
        _bannerMessage,
    ) { settings, _, syncState, maskedKey, banner ->
        var corruptMsg: String? = null
        val monthKey = UsageHistoryStore.currentMonthKey()
        val dashboard = runCatching {
            val visibleEvents = container.usageHistoryStore.listVisibleUsageEvents()
            val authSpent = container.usageHistoryStore.monthlyBudgetSpentUsd(monthKey)
            BudgetGuard.aggregateUsageDashboard(
                events = visibleEvents,
                authoritativeMonthlySpentUsd = authSpent,
                monthKey = monthKey,
                monthlyLimitUsd = settings.monthlyBudgetLimitUsd,
                warnPercent = settings.budgetWarnPercent,
                krwPerUsd = PricingTable.defaultKrwPerUsd,
            )
        }.onFailure { err ->
            corruptMsg = err.message ?: "사용량/예산 데이터가 손상되어 API 호출이 차단되었습니다."
        }.getOrNull()

        val history = runCatching { container.usageHistoryStore.listHistoryItems() }.getOrDefault(emptyList())
        val dict = runCatching { container.dictionaryStore.listActive() }.getOrDefault(emptyList())

        MainUiSnapshot(
            settings = settings,
            maskedApiKey = maskedKey,
            hasApiKey = _hasApiKey.value,
            dashboard = dashboard,
            storageCorruptMessage = corruptMsg,
            historyItems = history,
            dictionaryEntries = dict,
            syncState = syncState,
            bannerMessage = banner,
        )
    }

    // Kept apart from baseState so download progress does not re-read the usage and history files.
    val uiState: StateFlow<MainUiSnapshot> = combine(
        baseState,
        _maskedKeys,
        container.localModels.installedIds,
        container.localModels.downloadState,
    ) { base, keys, installed, download ->
        base.copy(
            maskedApiKeys = keys,
            localModels = container.localModels.manifest.models,
            installedModelIds = installed,
            modelDownload = download,
        )
    }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), MainUiSnapshot())

    init {
        refreshApiKeyState()
    }

    fun clearBanner() {
        _bannerMessage.value = null
    }

    fun showBanner(msg: String) {
        _bannerMessage.value = msg
    }

    private fun refreshApiKeyState() {
        viewModelScope.launch(Dispatchers.IO) {
            val key = container.secretVault.getGeminiApiKey()
            _hasApiKey.value = !key.isNullOrBlank()
            _maskedKey.value = SecretRedactor.maskForDisplay(key)
            _maskedKeys.value = ApiKeySlot.entries.mapNotNull { slot ->
                container.secretVault.getApiKey(slot)?.takeIf { it.isNotBlank() }
                    ?.let { slot to SecretRedactor.maskForDisplay(it) }
            }.toMap()
            container.notifyDataChanged()
        }
    }

    fun saveApiKey(rawKey: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val trimmed = rawKey.trim()
                if (trimmed.isEmpty()) {
                    container.secretVault.clearGeminiApiKey()
                    showBanner("Gemini API 키를 삭제했습니다.")
                } else {
                    container.secretVault.saveGeminiApiKey(trimmed)
                    showBanner("Gemini API 키를 Android Keystore에 안전하게 저장했습니다.")
                }
                refreshApiKeyState()
            }.onFailure { err ->
                showBanner(err.message ?: "API 키 저장 중 오류가 발생했습니다.")
            }
        }
    }

    /** Blank [rawKey] deletes the slot. */
    fun saveProviderApiKey(slot: ApiKeySlot, rawKey: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                container.secretVault.saveApiKey(slot, rawKey)
                showBanner(if (rawKey.isBlank()) "API 키를 삭제했습니다." else "API 키를 안전하게 저장했습니다.")
                refreshApiKeyState()
            }.onFailure {
                showBanner("API 키 저장 중 오류가 발생했습니다.")
            }
        }
    }

    fun updateSttBackend(backend: SttBackend) {
        viewModelScope.launch {
            container.settingsRepository.updateSttBackend(backend)
            if (backend != SttBackend.Local) container.localSttRuntime.unload()
        }
    }

    fun updateOpenAiSttModel(model: OpenAiSttModel) {
        viewModelScope.launch { container.settingsRepository.updateOpenAiSttModel(model) }
    }

    /**
     * Saves the custom server address and, when [apiKeyInput] is not blank, its key. The model may still be unset.
     * With [loadModels] it then asks the server for its models and picks the first one if none was chosen.
     * A URL that breaks the policy saves nothing.
     */
    fun saveCustomConnection(baseUrl: String, apiKeyInput: String, loadModels: Boolean, manualModel: String? = null) {
        if (_customConnection.value.busy) return
        val url = baseUrl.trim()
        _customConnection.value = CustomConnectionState(busy = true, baseUrl = url)
        viewModelScope.launch(Dispatchers.IO) {
            _customConnection.value = runCatching {
                if (loadModels || url.isNotEmpty()) CustomEndpoint.parse(url)
                val repository = container.settingsRepository
                val saved = repository.settingsFlow.first()
                val previousUrl = saved.customPolisherBaseUrl
                if (url.isEmpty() && apiKeyInput.isNotBlank()) {
                    throw ProviderException.Invalid("API 키를 저장하려면 서버 주소를 입력해 주세요.")
                }
                if (previousUrl != url && !container.secretVault.getApiKey(ApiKeySlot.CUSTOM_POLISHER).isNullOrBlank() &&
                    (url.isEmpty() || previousUrl.isBlank() || CustomEndpoint.apiRoot(previousUrl) != CustomEndpoint.apiRoot(url))
                ) {
                    throw ProviderException.Invalid("서버 주소를 변경하려면 먼저 기존 커스텀 API 키를 삭제해 주세요.")
                }
                val savedModel = manualModel?.trim() ?: saved.customPolisherModel
                repository.updateCustomPolisher(url, savedModel)
                if (apiKeyInput.isNotBlank()) {
                    container.secretVault.saveApiKey(ApiKeySlot.CUSTOM_POLISHER, apiKeyInput)
                    refreshApiKeyState()
                }
                if (!loadModels) {
                    CustomConnectionState(baseUrl = url, message = "커스텀 서버 설정을 저장했습니다.")
                } else {
                    val key = container.secretVault.getApiKey(ApiKeySlot.CUSTOM_POLISHER).orEmpty()
                    val models = fetchCustomModels(url, key)
                    val autoPick = models.firstOrNull()?.takeIf { savedModel.isBlank() }
                    if (autoPick != null) repository.updateCustomPolisher(url, autoPick)
                    CustomConnectionState(
                        baseUrl = url,
                        models = models,
                        message = when {
                            models.isEmpty() -> "연결됐지만 사용할 수 있는 모델이 없습니다. 서버에 모델을 설치하거나 모델명을 직접 입력해 주세요."
                            autoPick != null -> "연결 성공 · 모델 ${models.size}개. 첫 번째 모델($autoPick)을 선택했습니다."
                            savedModel in models -> "연결 성공 · 모델 ${models.size}개를 불러왔습니다."
                            else -> "연결 성공 · 모델 ${models.size}개. 저장된 모델이 목록에 없으니 다시 선택해 주세요."
                        },
                    )
                }
            }.getOrElse { err ->
                CustomConnectionState(
                    baseUrl = url,
                    // Other exceptions could quote the key or the address.
                    message = (err as? ProviderException)?.message ?: "커스텀 서버 설정을 처리하지 못했습니다. 주소와 API 키를 확인해 주세요.",
                    isError = true,
                )
            }
        }
    }

    fun selectCustomModel(model: String) {
        viewModelScope.launch {
            val repository = container.settingsRepository
            repository.updateCustomPolisher(repository.settingsFlow.first().customPolisherBaseUrl, model)
            showBanner("교정 모델을 저장했습니다: ${model.trim()}")
        }
    }

    /** Downloads, verifies and selects a model, replacing the installed one. */
    fun downloadModel(modelId: String, allowMetered: Boolean = false) {
        container.localModels.download(modelId, allowMetered)
    }

    fun cancelModelDownload() {
        container.localModels.cancelDownload()
    }

    fun deleteModel(modelId: String) {
        viewModelScope.launch(Dispatchers.IO) { container.localModels.delete(modelId) }
    }

    fun updateSyncEnabled(enabled: Boolean) {
        viewModelScope.launch {
            container.settingsRepository.updateSyncEnabled(enabled)
            if (enabled) container.triggerBackgroundSync()
        }
    }

    fun updateCallLimits(perMinute: Int, perDay: Int) {
        viewModelScope.launch { container.settingsRepository.updateCallLimits(perMinute, perDay) }
    }

    fun updateModel(model: PolisherModel) {
        viewModelScope.launch { container.settingsRepository.updateSelectedModel(model) }
    }

    fun updatePolishMode(mode: PolishMode) {
        viewModelScope.launch { container.settingsRepository.updatePolishMode(mode) }
    }

    fun updateOverlayDisplayMode(mode: OverlayDisplayMode) {
        viewModelScope.launch {
            container.settingsRepository.updateOverlayDisplayMode(mode)
            OverlayCoordinator.syncOverlayWithSettings(getApplication())
        }
    }

    fun updateClipboardOnlyMode(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.updateClipboardOnlyMode(enabled) }
    }

    fun updateMaxRecordingSec(sec: Int) {
        viewModelScope.launch { container.settingsRepository.updateMaxRecordingSec(sec) }
    }

    fun updateVadSettings(enabled: Boolean, silenceSecs: Float) {
        viewModelScope.launch { container.settingsRepository.updateVadSettings(enabled, silenceSecs) }
    }

    fun updateMonthlyBudgetLimitUsd(limitUsd: Double) {
        viewModelScope.launch { container.settingsRepository.updateMonthlyBudgetLimitUsd(limitUsd) }
    }

    fun updateSaveHistory(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.updateSaveHistory(enabled) }
    }

    fun updateSyncHistory(enabled: Boolean) {
        viewModelScope.launch { container.settingsRepository.updateSyncHistory(enabled) }
    }

    fun updateBlockedPackages(packages: Set<String>) {
        viewModelScope.launch { container.settingsRepository.updateBlockedPackages(packages) }
    }

    fun completeOnboarding() {
        viewModelScope.launch { container.settingsRepository.setOnboardingCompleted(true) }
    }

    fun upsertDictionaryEntry(
        id: String?,
        term: String,
        aliasesCsv: String,
        category: String?,
        note: String?,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val aliases = aliasesCsv.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }
                container.dictionaryStore.upsertEntry(
                    id = id,
                    term = term,
                    aliases = aliases,
                    category = category?.takeIf { it.isNotBlank() },
                    note = note?.takeIf { it.isNotBlank() },
                )
                container.notifyDataChanged()
                container.triggerBackgroundSync()
                showBanner("사전 항목을 저장했습니다.")
            }.onFailure { err ->
                showBanner(err.message ?: "사전 저장 실패")
            }
        }
    }

    fun deleteDictionaryEntry(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                container.dictionaryStore.deleteEntry(id)
                container.notifyDataChanged()
                container.triggerBackgroundSync()
                showBanner("사전 항목을 삭제했습니다.")
            }.onFailure { err ->
                showBanner(err.message ?: "사전 삭제 실패")
            }
        }
    }

    fun exportDictionaryJson(): String = container.dictionaryStore.exportV1Json()

    fun importDictionaryJson(rawJson: String, mode: DictionaryImportMode) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val rep = container.dictionaryStore.importV1Json(rawJson, mode)
                container.notifyDataChanged()
                container.triggerBackgroundSync()
                showBanner("사전 가져오기 완료 (추가 ${rep.inserted} / 갱신 ${rep.updated} / 활성 ${rep.totalActive})")
            }.onFailure { err ->
                showBanner(err.message ?: "사전 JSON 가져오기 실패")
            }
        }
    }

    fun deleteHistoryItem(eventId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                container.usageHistoryStore.deleteHistoryItem(eventId)
                container.notifyDataChanged()
            }.onFailure { err ->
                showBanner(err.message ?: "기록 삭제 중 오류가 발생했습니다.")
            }
        }
    }

    fun clearAllHistory() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                container.usageHistoryStore.clearHistory()
                container.notifyDataChanged()
                showBanner("입력 기록을 모두 삭제했습니다.")
            }.onFailure { err ->
                showBanner(err.message ?: "기록 전체 삭제 중 오류가 발생했습니다.")
            }
        }
    }

    fun resetUsageStats() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                container.usageHistoryStore.resetUsageStats()
                container.notifyDataChanged()
                showBanner("대시보드 통계를 초기화했습니다 (미전송 기록과 월간 예산 원장은 보존됩니다).")
            }.onFailure { err ->
                showBanner(err.message ?: "통계 초기화 중 오류가 발생했습니다.")
            }
        }
    }

    fun recoverCorruptUsageFiles() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val backups = container.usageHistoryStore.recoverCorruptUsageFiles()
                container.notifyDataChanged()
                showBanner("손상 파일 복구 완료 (${backups.size}건 백업됨)")
            }.onFailure { err ->
                showBanner(err.message ?: "복구 중 오류가 발생했습니다.")
            }
        }
    }

    fun pairWithCode(pairingUri: String) {
        viewModelScope.launch(Dispatchers.IO) {
            container.pairAtomically(pairingUri)
                .onSuccess { health ->
                    showBanner("페어링 성공 (${health.deviceId}) — 초기 동기화를 시작합니다.")
                    container.runSyncNow(silentOffline = false)
                }
                .onFailure { err ->
                    showBanner(err.message ?: "페어링에 실패했습니다. 기존 페어링 설정이 유지됩니다.")
                }
        }
    }

    fun unpair() {
        viewModelScope.launch(Dispatchers.IO) {
            container.unpairAtomically()
            showBanner("Tailscale 페어링을 해제했습니다.")
        }
    }

    fun syncNow() {
        viewModelScope.launch(Dispatchers.IO) {
            val res = container.runSyncNow(silentOffline = false)
            res.onSuccess { s ->
                showBanner("동기화 완료 (${s.pagesFetched}페이지 · 사전 +${s.dictionaryInserted}/${s.dictionaryUpdated}, 사용량 +${s.usageInserted})")
            }.onFailure { err ->
                showBanner(err.message ?: "동기화 실패")
            }
        }
    }
}
