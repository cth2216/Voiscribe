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

    @SerialName("auto")
    AUTO("auto", "자동 (스마트 교정)", "활성 앱과 말한 내용에 맞춰 알맞은 형식으로 자동 교정합니다.", false),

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

/** How much the polisher model may reason. [DEFAULT] sends no reasoning option at all. */
enum class ReasoningLevel(val id: String, val label: String) {
    DEFAULT("default", "기본"),
    MINIMAL("minimal", "최소/없음"),
    LOW("low", "낮음"),
    MEDIUM("medium", "보통"),
    HIGH("high", "높음");

    companion object {
        fun fromId(id: String?): ReasoningLevel = entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}

enum class PolisherProviderKind { GEMINI, OPENAI, ANTHROPIC, CUSTOM }

enum class SttApiProvider(val id: String, val label: String) {
    GEMINI("gemini", "Google Gemini"),
    GROQ("groq", "Groq"),
    OPENAI("openai", "OpenAI");

    companion object {
        fun fromId(id: String?): SttApiProvider? = entries.firstOrNull { it.id == id }
    }
}

enum class OpenAiSttModel(val modelId: String) {
    GPT_TRANSCRIBE("gpt-transcribe"),
    GPT_4O_MINI_TRANSCRIBE("gpt-4o-mini-transcribe"),
    WHISPER_1("whisper-1");

    companion object {
        fun fromId(id: String?): OpenAiSttModel = entries.firstOrNull { it.modelId == id } ?: GPT_TRANSCRIBE
    }
}

sealed class SttBackend {
    data object Local : SttBackend()
    data class Api(val provider: SttApiProvider) : SttBackend()

    val id: String
        get() = when (this) {
            Local -> "local"
            is Api -> "api:${provider.id}"
        }

    companion object {
        fun fromId(id: String?): SttBackend =
            SttApiProvider.fromId(id?.removePrefix("api:"))?.let { Api(it) } ?: Local
    }
}

@Serializable
enum class PolisherModel(
    val modelId: String,
    val label: String,
    val description: String,
    val provider: PolisherProviderKind = PolisherProviderKind.GEMINI,
) {
    @SerialName("gemini-3.8-flash")
    GEMINI_3_8_FLASH(
        "gemini-3.8-flash",
        "Gemini 3.8 Flash (정확도 우선)",
        "정확한 한국어·개발용어 교정",
    ),

    @SerialName("gemini-3.5-flash-lite")
    GEMINI_3_5_FLASH_LITE(
        "gemini-3.5-flash-lite",
        "Gemini 3.5 Flash-Lite (기본 · 초저지연 · 저비용)",
        "빠른 응답과 최소 비용으로 가볍게 교정",
    ),

    @SerialName("gpt-6-luna")
    GPT_6_LUNA("gpt-6-luna", "OpenAI GPT-6 Luna", "OpenAI 기본 교정 모델", PolisherProviderKind.OPENAI),

    @SerialName("gpt-4o-mini")
    GPT_4O_MINI("gpt-4o-mini", "OpenAI GPT-4o mini", "호환용 (2027-01-14 종료 예정)", PolisherProviderKind.OPENAI),

    @SerialName("claude-haiku-5-5")
    CLAUDE_HAIKU("claude-haiku-5-5", "Claude Haiku", "빠르고 저렴한 Anthropic 교정", PolisherProviderKind.ANTHROPIC),

    @SerialName("claude-sonnet-5-6")
    CLAUDE_SONNET("claude-sonnet-5-6", "Claude Sonnet", "정확도 높은 Anthropic 교정", PolisherProviderKind.ANTHROPIC),

    @SerialName("custom")
    CUSTOM("custom", "커스텀 (OpenAI 호환)", "직접 지정한 Base URL·모델 (Ollama 등)", PolisherProviderKind.CUSTOM);

    companion object {
        fun fromId(id: String?): PolisherModel =
            entries.firstOrNull { it.modelId == id } ?: GEMINI_3_5_FLASH_LITE
    }
}

/** One user-named OpenAI-compatible server. Its API key lives in the secret vault under [id]. */
@Serializable
data class CustomEndpoint(
    val id: String,
    val name: String,
    val baseUrl: String,
    val model: String,
) {
    companion object {
        /** Profile made from the single custom server that earlier v2 builds stored. */
        const val LEGACY_ID = "legacy-custom"

        private val SAFE_ID = Regex("[a-z0-9_-]{1,64}")

        /** IDs become vault key names and AAD, so only `[a-z0-9_-]` is accepted. */
        fun isSafeId(id: String): Boolean = SAFE_ID.matches(id)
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
    val selectedModel: PolisherModel = PolisherModel.GEMINI_3_5_FLASH_LITE,
    val polishMode: PolishMode = PolishMode.RAW,
    val polishReasoningLevel: ReasoningLevel = ReasoningLevel.DEFAULT,
    val sttBackend: SttBackend = SttBackend.Local,
    val localModelId: String = "tinyasr-ko",
    val openAiSttModel: OpenAiSttModel = OpenAiSttModel.GPT_TRANSCRIBE,
    val customEndpoints: List<CustomEndpoint> = emptyList(),
    val selectedCustomEndpointId: String? = null,
    val syncEnabled: Boolean = false,
    val maxCallsPerMinute: Int = 10,
    val maxCallsPerDay: Int = 200,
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
    /** Null when nothing valid is selected; never another profile, so text only goes to a server the user picked. */
    val selectedCustomEndpoint: CustomEndpoint?
        get() = customEndpoints.firstOrNull { it.id == selectedCustomEndpointId }

    val isPaired: Boolean
        get() = syncHost.isNotBlank() && syncPort in 1..65535
}

class StorageValidationException(message: String) : IllegalArgumentException(message)

class StorageCorruptException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)
