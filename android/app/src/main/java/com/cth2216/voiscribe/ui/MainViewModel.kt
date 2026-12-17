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
import com.cth2216.voiscribe.security.SecretRedactor
import com.cth2216.voiscribe.storage.AppSettings
import com.cth2216.voiscribe.storage.DictionaryEntry
import com.cth2216.voiscribe.storage.DictionaryImportMode
import com.cth2216.voiscribe.storage.HistoryItem
import com.cth2216.voiscribe.storage.OverlayDisplayMode
import com.cth2216.voiscribe.storage.PolishMode
import com.cth2216.voiscribe.storage.PolisherModel
import com.cth2216.voiscribe.storage.UsageHistoryStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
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
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val container = VoiscribeAppContainer.get(application)

    private val _bannerMessage = MutableStateFlow<String?>(null)
    private val _maskedKey = MutableStateFlow("미설정")
    private val _hasApiKey = MutableStateFlow(false)

    val uiState: StateFlow<MainUiSnapshot> = combine(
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
