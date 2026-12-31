package com.cth2216.voiscribe.providers

import com.cth2216.voiscribe.budget.BudgetExceededException
import com.cth2216.voiscribe.budget.BudgetGuard
import com.cth2216.voiscribe.budget.BudgetStatus
import com.cth2216.voiscribe.budget.CallRateGuard
import com.cth2216.voiscribe.budget.PricingTable
import com.cth2216.voiscribe.storage.AppSettings
import com.cth2216.voiscribe.storage.DictionaryStore
import com.cth2216.voiscribe.storage.HistoryItem
import com.cth2216.voiscribe.storage.ReasoningLevel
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
    private val polisherProvider: PolisherProvider?,
    private val dictionaryStore: DictionaryStore,
    private val usageHistoryStore: UsageHistoryStore,
    private val callRateGuard: CallRateGuard? = null,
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
        val polisher = polisherProvider.takeUnless { settings.polishMode.skipPolisher }
        // A run that cannot cost money (on-device STT, then no or self-hosted polisher) is never blocked
        // by the budget, not even by a corrupt ledger.
        val freeRun = sttProvider.isFree && (polisher == null || polisher.isFree)

        // 1. Pre-STT fail-closed budget check (zero network calls if exceeded or corrupt)
        val preBudget = if (sttProvider.isFree) {
            null
        } else {
            BudgetGuard.checkStoreBudgetFailClosed(
                store = usageHistoryStore,
                monthKey = monthKey,
                monthlyLimitUsd = settings.monthlyBudgetLimitUsd,
                warnPercent = settings.budgetWarnPercent,
            )
        }
        if (!sttProvider.isFree) {
            callRateGuard?.acquire(settings.maxCallsPerMinute, settings.maxCallsPerDay)
        }
        // Free runs must still deliver text when the bookkeeping files are damaged.
        fun book(block: () -> Unit) {
            if (freeRun) runCatching(block) else block()
        }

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

        // Token-billed models price the first term, duration-billed models the second; the other is 0.
        val sttCostUsd = PricingTable.estimateCostUsd(
            modelId = sttProvider.pricingModelId,
            inputTokens = sttResult.usage.inputTokens,
            outputTokens = sttResult.usage.outputTokens,
            date = pricingDate,
        ) + PricingTable.estimateAudioCostUsd(sttProvider.pricingModelId, audioDurationSec, pricingDate)

        // Record provisional STT cost in persistent ledger immediately
        book { usageHistoryStore.upsertLedgerCost(provisionalKey, monthKey, sttCostUsd) }

        var polishText = sttResult.rawText
        var polishUsage = TokenUsage()
        var polishLatencyMs = 0L
        var polishCostUsd = 0.0
        var usedFallback = false
        var warningMsg: String? = preBudget?.message
        var statusStr = "ok"
        var usedModel = sttProvider.pricingModelId

        if (!settings.polishMode.skipPolisher && polisher == null) {
            usedFallback = true
            statusStr = "polish_fallback"
            warningMsg = "교정 설정(API 키·주소)이 없어 원문으로 입력됨"
        } else if (polisher != null) {
            // 2. Post-STT / Pre-Polisher fail-closed budget and call-limit check
            val postSttBudget = runCatching {
                if (!polisher.isFree) {
                    BudgetGuard.checkStoreBudgetFailClosed(
                        store = usageHistoryStore,
                        monthKey = monthKey,
                        monthlyLimitUsd = settings.monthlyBudgetLimitUsd,
                        warnPercent = settings.budgetWarnPercent,
                    )
                    callRateGuard?.acquire(settings.maxCallsPerMinute, settings.maxCallsPerDay)
                }
            }
            if (postSttBudget.isFailure) {
                usedFallback = true
                statusStr = "polish_budget_fallback"
                warningMsg = (postSttBudget.exceptionOrNull()?.message
                    ?: "월간 예산 한도에 도달하여 원문으로 입력했습니다.")
            } else {
                val polisherVocab = dictionaryStore.polisherVocabulary()
                try {
                    val polishResult = polisher.polish(
                        PolishRequest(
                            rawText = sttResult.rawText,
                            mode = settings.polishMode,
                            model = settings.selectedModel,
                            customVocabulary = polisherVocab,
                            appContext = targetApp,
                            reasoningLevel = settings.polishReasoningLevel,
                        ),
                    )
                    polishText = polishResult.polishedText
                    polishUsage = polishResult.usage
                    polishLatencyMs = polishResult.latencyMs
                    usedModel = polisher.pricingModelId ?: settings.selectedModel.modelId
                    polishCostUsd = PricingTable.estimateCostUsd(
                        modelId = usedModel,
                        inputTokens = polishResult.usage.inputTokens,
                        outputTokens = polishResult.usage.outputTokens,
                        date = pricingDate,
                    )
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    // Automatic raw-text fallback on Polisher error
                    usedFallback = true
                    statusStr = "polish_fallback"
                    warningMsg = if (
                        e is ProviderException.Http && (e.status == 400 || e.status == 422) &&
                        settings.polishReasoningLevel != ReasoningLevel.DEFAULT
                    ) {
                        "교정 실패 — 원문으로 입력됨. 모델이 이 추론 수준을 지원하지 않을 수 있으니 설정에서 '기본'으로 바꿔 주세요."
                    } else {
                        "교정 실패 — 원문으로 입력됨"
                    }
                }
            }
        }

        val totalCostUsd = sttCostUsd + polishCostUsd
        val totalCostKrw = PricingTable.estimateKrw(totalCostUsd)
        val (wordCount, charCount) = BudgetGuard.countWordsAndChars(polishText)

        book {
            usageHistoryStore.finalizeLedgerCost(
                provisionalKey = provisionalKey,
                finalEventId = eventId,
                monthKey = monthKey,
                totalCostUsd = totalCostUsd,
            )
        }

        val deviceId = settings.deviceId.ifBlank { "android-local" }
        val usageEvent = UsageEvent(
            eventId = eventId,
            deviceId = deviceId,
            createdAt = createdAt,
            monthKey = monthKey,
            platform = "android",
            targetApp = targetApp,
            mode = settings.polishMode.id,
            model = usedModel,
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
            model = usedModel,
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

        book {
            usageHistoryStore.recordDictation(
                event = usageEvent,
                historyItem = historyItem,
                saveHistory = settings.saveHistory,
            )
        }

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
