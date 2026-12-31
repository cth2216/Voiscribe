package com.cth2216.voiscribe.providers

import com.cth2216.voiscribe.providers.local.LocalModelManager
import com.cth2216.voiscribe.providers.local.LocalSttProvider
import com.cth2216.voiscribe.providers.local.LocalSttRuntime
import com.cth2216.voiscribe.security.ApiKeySlot
import com.cth2216.voiscribe.security.SecretVault
import com.cth2216.voiscribe.storage.AppSettings
import com.cth2216.voiscribe.storage.PolisherProviderKind
import com.cth2216.voiscribe.storage.SttApiProvider
import com.cth2216.voiscribe.storage.SttBackend

/** Maps settings + stored keys to the providers one dictation uses. */
object ProviderFactory {
    fun keySlot(provider: SttApiProvider): ApiKeySlot = when (provider) {
        SttApiProvider.GEMINI -> ApiKeySlot.GEMINI
        SttApiProvider.GROQ -> ApiKeySlot.GROQ
        SttApiProvider.OPENAI -> ApiKeySlot.OPENAI
    }

    /** Null when recording may start. On-device STT needs an installed model, never an API key. */
    suspend fun sttNotReadyReason(settings: AppSettings, vault: SecretVault, models: LocalModelManager): String? =
        when (val backend = settings.sttBackend) {
            SttBackend.Local ->
                if (models.isInstalled(settings.localModelId)) {
                    null
                } else {
                    "음성 인식 모델이 설치되지 않았습니다. 앱에서 모델을 설치해 주세요."
                }
            is SttBackend.Api ->
                if (vault.getApiKey(keySlot(backend.provider)).isNullOrBlank()) {
                    "설정에서 ${backend.provider.label} API 키를 먼저 입력해 주세요."
                } else {
                    null
                }
        }

    suspend fun stt(
        settings: AppSettings,
        vault: SecretVault,
        models: LocalModelManager,
        runtime: LocalSttRuntime,
    ): SttProvider = when (val backend = settings.sttBackend) {
        SttBackend.Local -> LocalSttProvider(runtime, models, settings.localModelId)
        is SttBackend.Api -> {
            val key = vault.getApiKey(keySlot(backend.provider))
                ?: throw ProviderException.MissingApiKey(backend.provider.label)
            when (backend.provider) {
                SttApiProvider.GEMINI -> GeminiSttProvider(key)
                SttApiProvider.GROQ -> OpenAiCompatibleSttProvider(SttApiProvider.GROQ, key)
                SttApiProvider.OPENAI ->
                    OpenAiCompatibleSttProvider(SttApiProvider.OPENAI, key, settings.openAiSttModel.modelId)
            }
        }
    }

    /** Null for raw mode or an unusable polisher configuration; the pipeline then keeps the raw text. */
    suspend fun polisher(settings: AppSettings, vault: SecretVault, endpoints: CustomEndpointManager): PolisherProvider? {
        if (settings.polishMode.skipPolisher) return null
        val model = settings.selectedModel
        return runCatching {
            when (model.provider) {
                PolisherProviderKind.GEMINI ->
                    GeminiPolisherProvider(vault.getApiKey(ApiKeySlot.GEMINI).orEmpty())
                PolisherProviderKind.OPENAI -> {
                    val key = vault.getApiKey(ApiKeySlot.OPENAI)
                        ?: throw ProviderException.MissingApiKey("OpenAI")
                    OpenAiCompatiblePolisherProvider(key, model.modelId, "openai/${model.modelId}")
                }
                PolisherProviderKind.ANTHROPIC ->
                    AnthropicPolisherProvider(vault.getApiKey(ApiKeySlot.ANTHROPIC).orEmpty(), model.modelId)
                PolisherProviderKind.CUSTOM -> {
                    val endpoint = requireNotNull(settings.selectedCustomEndpoint)
                    val name = endpoint.model.trim()
                    require(name.isNotEmpty())
                    val root = CustomServerUrl.apiRoot(endpoint.baseUrl)
                    OpenAiCompatiblePolisherProvider(
                        apiKey = endpoints.polisherKey(endpoint),
                        modelName = name,
                        pricingModelId = "custom/$name",
                        baseUrl = root,
                        isFree = CustomServerUrl.isPrivateHost(CustomServerUrl.parse(root).host),
                        providerName = "커스텀 서버",
                    )
                }
            }
        }.getOrNull()
    }
}
