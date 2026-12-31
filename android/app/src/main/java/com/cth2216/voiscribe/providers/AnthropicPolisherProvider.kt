package com.cth2216.voiscribe.providers

import com.cth2216.voiscribe.storage.PolisherModel
import com.cth2216.voiscribe.storage.ReasoningLevel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

class AnthropicPolisherProvider(
    private val apiKey: String,
    private val modelName: String,
    baseUrl: String = "https://api.anthropic.com",
    private val client: OkHttpClient = ApiHttp.client(ApiLimits.POLISHER_TIMEOUT_SEC),
) : PolisherProvider {
    private val url = "${baseUrl.trimEnd('/')}/v1/messages"

    override val pricingModelId: String = "anthropic/$modelName"

    init {
        if (apiKey.isBlank()) throw ProviderException.MissingApiKey("Anthropic")
    }

    override suspend fun polish(request: PolishRequest): PolishResult {
        val startedNs = System.nanoTime()
        val payload = buildJsonObject {
            put("model", modelName)
            put("max_tokens", MAX_TOKENS)
            // claude-sonnet-5-6 rejects disabled thinking; low effort is its lowest level.
            val level = if (modelName == PolisherModel.CLAUDE_SONNET.modelId && request.reasoningLevel == ReasoningLevel.MINIMAL) {
                ReasoningLevel.LOW
            } else {
                request.reasoningLevel
            }
            when (level) {
                ReasoningLevel.DEFAULT -> Unit
                ReasoningLevel.MINIMAL -> put("thinking", buildJsonObject { put("type", "disabled") })
                else -> put("output_config", buildJsonObject { put("effort", level.id) })
            }
            put("system", PolisherPrompts.system(request))
            put(
                "messages",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put("content", PolisherPrompts.user(request))
                        },
                    )
                },
            )
        }
        val httpRequest = Request.Builder()
            .url(url)
            .header("x-api-key", apiKey)
            .header("anthropic-version", "2023-06-01")
            .post(payload.toString().toRequestBody(GeminiConstants.JSON_MEDIA_TYPE))
            .build()

        val body = ApiHttp.json(ApiHttp.forReasoning(client, request.reasoningLevel), httpRequest, "Anthropic")
        // A truncated answer would silently drop the end of the dictation; fall back to the raw text instead.
        if (body["stop_reason"]?.jsonPrimitive?.contentOrNull == "max_tokens") {
            throw ProviderException.Invalid("교정 결과가 잘렸습니다.")
        }
        val text = (body["content"] as? JsonArray).orEmpty()
            .filterIsInstance<JsonObject>()
            .filter { it["type"]?.jsonPrimitive?.contentOrNull == "text" }
            .mapNotNull { it["text"]?.jsonPrimitive?.contentOrNull }
            .joinToString("")
            .trim()
        if (text.isEmpty()) throw ProviderException.EmptyResponse()
        val usage = body["usage"] as? JsonObject
        return PolishResult(
            polishedText = text,
            usage = TokenUsage.normalized(
                usage?.get("input_tokens")?.jsonPrimitive?.longOrNull ?: 0L,
                usage?.get("output_tokens")?.jsonPrimitive?.longOrNull ?: 0L,
                null,
            ),
            latencyMs = (System.nanoTime() - startedNs) / 1_000_000L,
        )
    }

    private companion object {
        const val MAX_TOKENS = 4096
    }
}
