package com.cth2216.voiscribe.storage

import com.cth2216.voiscribe.security.SensitiveFieldGuard
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class PolishMode(
    val id: String,
    val label: String,
    val description: String,
    val skipPolisher: Boolean,
) {
    @SerialName("raw")
    RAW("raw", "원문 그대로", "2단계 교정을 생략하고 전사 원문을 즉시 입력합니다.", true),

    @SerialName("light")
    LIGHT("light", "가볍게 다듬기", "추임새·반복·중간 정정을 깔끔하게 정리하고 말투는 유지합니다.", false),

    @SerialName("coding")
    CODING("coding", "코딩 지시문", "AI 코딩 에이전트에 전달하기 좋은 간결한 지시문으로 정리합니다.", false),

    @SerialName("formal")
    FORMAL("formal", "이메일·문서체", "정중한 문어체와 문단·목록 구조로 정리합니다.", false);

    companion object {
        fun fromId(id: String?): PolishMode = entries.firstOrNull { it.id == id } ?: LIGHT
    }
}

@Serializable
enum class PolisherModel(
    val modelId: String,
    val label: String,
    val description: String,
) {
    @SerialName("gemini-3.8-flash")
    GEMINI_3_8_FLASH(
        "gemini-3.8-flash",
        "Gemini 3.8 Flash (기본 · LOW 추론)",
        "정확한 한국어·개발용어 교정 (thinkingLevel: LOW 고정)",
    ),

    @SerialName("gemini-3.5-flash-lite")
    GEMINI_3_5_FLASH_LITE(
        "gemini-3.5-flash-lite",
        "Gemini 3.5 Flash-Lite (초저지연 · 저비용)",
        "빠른 응답과 최소 비용으로 가볍게 교정",
    );

    companion object {
        fun fromId(id: String?): PolisherModel =
            entries.firstOrNull { it.modelId == id } ?: GEMINI_3_8_FLASH
    }
}

@Serializable
enum class OverlayDisplayMode(val id: String, val label: String) {
    @SerialName("auto_focus")
    AUTO_FOCUS("auto_focus", "입력창 자동 감지 (기본)"),

    @SerialName("always_visible")
    ALWAYS_VISIBLE("always_visible", "항상 표시");

    companion object {
        fun fromId(id: String?): OverlayDisplayMode =
            entries.firstOrNull { it.id == id } ?: AUTO_FOCUS
    }
}

@Serializable
data class DictionaryEntry(
    val id: String,
    val term: String,
    val aliases: List<String> = emptyList(),
    val category: String? = null,
    val note: String? = null,
    val updatedAt: String,
    val deletedAt: String? = null,
)

@Serializable
data class DictionaryDocument(
    val schemaVersion: Int = 1,
    val updatedAt: String,
    val entries: List<DictionaryEntry> = emptyList(),
)

enum class DictionaryImportMode {
    MERGE,
    OVERWRITE,
}

data class DictionaryMergeReport(
    val inserted: Int = 0,
    val updated: Int = 0,
    val skipped: Int = 0,
    val totalActive: Int = 0,
)

@Serializable
data class UsageEvent(
    val eventId: String,
    val deviceId: String,
    val createdAt: String,
    val monthKey: String,
    val platform: String,
    val targetApp: String? = null,
    val mode: String,
    val model: String,
    val wordCount: Int,
    val charCount: Int,
    val audioDurationSec: Double,
    val sttLatencyMs: Long,
    val polishLatencyMs: Long,
    val sttInputTokens: Long,
    val sttOutputTokens: Long,
    val polishInputTokens: Long,
    val polishOutputTokens: Long,
    val estimatedCostUsd: Double,
    val status: String,
)

@Serializable
data class HistoryItem(
    val eventId: String,
    val deviceId: String,
    val createdAt: String,
    val platform: String,
    val targetApp: String? = null,
    val mode: String,
    val model: String,
    val rawText: String,
    val polishedText: String,
    val wordCount: Int,
    val charCount: Int,
    val sttInputTokens: Long,
    val sttOutputTokens: Long,
    val polishInputTokens: Long,
    val polishOutputTokens: Long,
    val estimatedCostUsd: Double,
    val estimatedCostKrw: Double,
    val totalLatencyMs: Long,
    val status: String,
)

@Serializable
data class BudgetLedgerEntry(
    val monthKey: String,
    val costUsd: Double,
)

@Serializable
data class BudgetLedger(
    val entries: MutableMap<String, BudgetLedgerEntry> = mutableMapOf(),
    val statsResetAt: String? = null,
) {
    fun monthlySpentUsd(monthKey: String): Double =
        entries.values.filter { it.monthKey == monthKey }.sumOf { it.costUsd }

    fun monthlyTotalsMap(): Map<String, Double> {
        val totals = mutableMapOf<String, Double>()
        for (entry in entries.values) {
            totals[entry.monthKey] = (totals[entry.monthKey] ?: 0.0) + entry.costUsd
        }
        return totals
    }
}

data class AppSettings(
    val deviceId: String = "",
    val selectedModel: PolisherModel = PolisherModel.GEMINI_3_8_FLASH,
    val polishMode: PolishMode = PolishMode.LIGHT,
    val overlayDisplayMode: OverlayDisplayMode = OverlayDisplayMode.AUTO_FOCUS,
    val clipboardOnlyMode: Boolean = false,
    val maxRecordingSec: Int = 180,
    val vadAutoStopEnabled: Boolean = true,
    val vadSilenceSecs: Float = 1.8f,
    val monthlyBudgetLimitUsd: Double = 10.0,
    val budgetWarnPercent: Int = 80,
    val saveHistory: Boolean = true,
    val syncHistory: Boolean = true,
    val syncHost: String = "",
    val syncPort: Int = 0,
    val syncPeerDeviceId: String = "",
    val lastSyncedAt: String = "",
    val blockedPackages: Set<String> = SensitiveFieldGuard.DEFAULT_BLOCKED_PACKAGES,
    val onboardingCompleted: Boolean = false,
    val overlayX: Int = 40,
    val overlayY: Int = 480,
) {
    val isPaired: Boolean
        get() = syncHost.isNotBlank() && syncPort in 1..65535
}

class StorageValidationException(message: String) : IllegalArgumentException(message)

class StorageCorruptException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)
