package com.cth2216.voiscribe.providers

import com.cth2216.voiscribe.storage.PolishMode
import com.cth2216.voiscribe.storage.PolisherModel
import com.cth2216.voiscribe.storage.ReasoningLevel

data class TokenUsage(
    val inputTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val totalTokens: Long = 0L,
) {
    companion object {
        fun normalized(input: Long, output: Long, total: Long?): TokenUsage {
            val safeIn = input.coerceAtLeast(0L)
            val safeOut = output.coerceAtLeast(0L)
            val sum = safeIn + safeOut.coerceAtMost(Long.MAX_VALUE - safeIn)
            val safeTotal = maxOf(total ?: 0L, sum)
            return TokenUsage(safeIn, safeOut, safeTotal)
        }
    }
}

data class SttRequest(
    val audioBytes: ByteArray,
    val mimeType: String = "audio/m4a",
    val customVocabulary: List<String> = emptyList(),
)

data class SttResult(
    val rawText: String,
    val usage: TokenUsage,
    val latencyMs: Long,
)

data class PolishRequest(
    val rawText: String,
    val mode: PolishMode,
    val model: PolisherModel,
    val customVocabulary: List<String> = emptyList(),
    val appContext: String? = null,
    val reasoningLevel: ReasoningLevel = ReasoningLevel.DEFAULT,
)

data class PolishResult(
    val polishedText: String,
    val usage: TokenUsage,
    val latencyMs: Long,
)

sealed class ProviderException(override val message: String) : Exception(message) {
    class MissingApiKey(provider: String = "Gemini") :
        ProviderException("$provider API 키가 설정되지 않았습니다. 설정에서 API 키를 입력해 주세요.")
    class Http(val status: Int, message: String) : ProviderException(message)
    class Network(message: String) : ProviderException(message)
    class Timeout(message: String) : ProviderException(message)
    class ResponseTooLarge : ProviderException("서버 응답 크기가 안전 상한(10MiB)을 초과했습니다.")
    class ParseError : ProviderException("서버 응답을 해석할 수 없습니다.")
    class Invalid(message: String) : ProviderException(message)
    class EmptyResponse : ProviderException("음성 인식 결과가 비어 있습니다.")
    class Cancelled : ProviderException("요청이 취소되었습니다.")
}

interface SttProvider {
    /** Key in pricing.v1.json; `local/...` marks a free on-device engine. */
    val pricingModelId: String get() = GeminiConstants.STT_MODEL_ID

    /** True when audio never leaves the device: no budget check and no call-limit slot. */
    val isFree: Boolean get() = false

    suspend fun transcribe(request: SttRequest): SttResult
}

interface PolisherProvider {
    /** Null means "the Gemini model selected in settings". */
    val pricingModelId: String? get() = null

    /** True for a user-hosted model on localhost / Tailscale. */
    val isFree: Boolean get() = false

    suspend fun polish(request: PolishRequest): PolishResult
}
