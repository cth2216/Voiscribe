package com.cth2216.voiscribe.providers

import com.cth2216.voiscribe.budget.BudgetExceededException
import com.cth2216.voiscribe.budget.BudgetGuard
import com.cth2216.voiscribe.budget.BudgetStatus
import com.cth2216.voiscribe.budget.PricingTable
import com.cth2216.voiscribe.storage.AppSettings
import com.cth2216.voiscribe.storage.DictionaryStore
import com.cth2216.voiscribe.storage.HistoryItem
import com.cth2216.voiscribe.storage.UsageEvent
import com.cth2216.voiscribe.storage.UsageHistoryStore
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CancellationException

data class DictationPipelineResult(
    val eventId: String,
    val rawText: String,
    val finalText: String,
    val usedRawFallback: Boolean,
    val warningMessage: String? = null,
    val budgetStatus: BudgetStatus? = null,
    val usageEvent: UsageEvent,
    val historyItem: HistoryItem,
)

/**
 * 2-stage dictation pipeline (STT -> Polisher) with fail-closed budget enforcement
 * before STT AND between STT and Polisher, plus automatic raw-text fallback if Polisher fails.
 */
class DictationPipeline(
    private val sttProvider: SttProvider,
    private val polisherProvider: PolisherProvider,
    private val dictionaryStore: DictionaryStore,
    private val usageHistoryStore: UsageHistoryStore,
) {
    suspend fun execute(
        audioBytes: ByteArray,
        mimeType: String = "audio/m4a",
        audioDurationSec: Double,
        settings: AppSettings,
        targetApp: String? = null,
        monthKey: String = UsageHistoryStore.currentMonthKey(),
        pricingDate: LocalDate = LocalDate.now(),
    ): DictationPipelineResult {
        // 1. Pre-STT fail-closed budget check (zero network calls if exceeded or corrupt)
        val preBudget = BudgetGuard.checkStoreBudgetFailClosed(
            store = usageHistoryStore,
            monthKey = monthKey,
            monthlyLimitUsd = settings.monthlyBudgetLimitUsd,
            warnPercent = settings.budgetWarnPercent,
        )

        val eventId = UUID.randomUUID().toString()
        val provisionalKey = "$eventId:stt"
        val createdAt = Instant.now().toString()

        val sttVocab = dictionaryStore.sttCustomVocabulary()
        val sttResult = sttProvider.transcribe(
            SttRequest(
                audioBytes = audioBytes,
                mimeType = mimeType,
                customVocabulary = sttVocab,
            ),
        )

        val sttCostUsd = PricingTable.estimateCostUsd(
            modelId = GeminiConstants.STT_MODEL_ID,
            inputTokens = sttResult.usage.inputTokens,
            outputTokens = sttResult.usage.outputTokens,
            date = pricingDate,
        )

        // Record provisional STT cost in persistent ledger immediately
        usageHistoryStore.upsertLedgerCost(provisionalKey, monthKey, sttCostUsd)

        var polishText = sttResult.rawText
        var polishUsage = TokenUsage()
        var polishLatencyMs = 0L
        var polishCostUsd = 0.0
        var usedFallback = false
        var warningMsg: String? = preBudget.message
        var statusStr = "ok"

        if (!settings.polishMode.skipPolisher) {
            // 2. Post-STT / Pre-Polisher fail-closed budget check
            val postSttBudget = runCatching {
                BudgetGuard.checkStoreBudgetFailClosed(
                    store = usageHistoryStore,
                    monthKey = monthKey,
                    monthlyLimitUsd = settings.monthlyBudgetLimitUsd,
                    warnPercent = settings.budgetWarnPercent,
                )
            }
            if (postSttBudget.isFailure) {
                usedFallback = true
                statusStr = "polish_budget_fallback"
                warningMsg = (postSttBudget.exceptionOrNull()?.message
                    ?: "월간 예산 한도에 도달하여 원문으로 입력했습니다.")
            } else {
                val polisherVocab = dictionaryStore.polisherVocabulary()
                try {
                    val polishResult = polisherProvider.polish(
                        PolishRequest(
                            rawText = sttResult.rawText,
                            mode = settings.polishMode,
                            model = settings.selectedModel,
                            customVocabulary = polisherVocab,
                            appContext = targetApp,
                        ),
                    )
                    polishText = polishResult.polishedText
                    polishUsage = polishResult.usage
                    polishLatencyMs = polishResult.latencyMs
                    polishCostUsd = PricingTable.estimateCostUsd(
                        modelId = settings.selectedModel.modelId,
                        inputTokens = polishResult.usage.inputTokens,
                        outputTokens = polishResult.usage.outputTokens,
                        date = pricingDate,
                    )
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    // Automatic raw-text fallback on Polisher error
                    usedFallback = true
                    statusStr = "polish_fallback"
                    warningMsg = "교정 실패 — 원문으로 입력됨"
                }
            }
        }

        val totalCostUsd = sttCostUsd + polishCostUsd
        val totalCostKrw = PricingTable.estimateKrw(totalCostUsd)
        val (wordCount, charCount) = BudgetGuard.countWordsAndChars(polishText)

        usageHistoryStore.finalizeLedgerCost(
            provisionalKey = provisionalKey,
            finalEventId = eventId,
            monthKey = monthKey,
            totalCostUsd = totalCostUsd,
        )

        val deviceId = settings.deviceId.ifBlank { "android-local" }
        val usageEvent = UsageEvent(
            eventId = eventId,
            deviceId = deviceId,
            createdAt = createdAt,
            monthKey = monthKey,
            platform = "android",
            targetApp = targetApp,
            mode = settings.polishMode.id,
            model = settings.selectedModel.modelId,
            wordCount = wordCount,
            charCount = charCount,
            audioDurationSec = audioDurationSec.coerceAtLeast(0.0),
            sttLatencyMs = sttResult.latencyMs,
            polishLatencyMs = polishLatencyMs,
            sttInputTokens = sttResult.usage.inputTokens,
            sttOutputTokens = sttResult.usage.outputTokens,
            polishInputTokens = polishUsage.inputTokens,
            polishOutputTokens = polishUsage.outputTokens,
            estimatedCostUsd = totalCostUsd,
            status = statusStr,
        )

        val historyItem = HistoryItem(
            eventId = eventId,
            deviceId = deviceId,
            createdAt = createdAt,
            platform = "android",
            targetApp = targetApp,
            mode = settings.polishMode.id,
            model = settings.selectedModel.modelId,
            rawText = sttResult.rawText,
            polishedText = polishText,
            wordCount = wordCount,
            charCount = charCount,
            sttInputTokens = sttResult.usage.inputTokens,
            sttOutputTokens = sttResult.usage.outputTokens,
            polishInputTokens = polishUsage.inputTokens,
            polishOutputTokens = polishUsage.outputTokens,
            estimatedCostUsd = totalCostUsd,
            estimatedCostKrw = totalCostKrw,
            totalLatencyMs = sttResult.latencyMs + polishLatencyMs,
            status = statusStr,
        )

        usageHistoryStore.recordDictation(
            event = usageEvent,
            historyItem = historyItem,
            saveHistory = settings.saveHistory,
        )

        val postBudget = runCatching {
            val spent = usageHistoryStore.monthlyBudgetSpentUsd(monthKey)
            BudgetGuard.evaluateBudget(
                monthlySpentUsd = spent,
                monthlyLimitUsd = settings.monthlyBudgetLimitUsd,
                warnPercent = settings.budgetWarnPercent,
                krwPerUsd = PricingTable.defaultKrwPerUsd,
                monthKey = monthKey,
            )
        }.getOrNull()

        return DictationPipelineResult(
            eventId = eventId,
            rawText = sttResult.rawText,
            finalText = polishText,
            usedRawFallback = usedFallback,
            warningMessage = warningMsg ?: postBudget?.message,
            budgetStatus = postBudget,
            usageEvent = usageEvent,
            historyItem = historyItem,
        )
    }
}
