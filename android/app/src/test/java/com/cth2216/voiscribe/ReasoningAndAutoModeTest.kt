package com.cth2216.voiscribe

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.cth2216.voiscribe.providers.AnthropicPolisherProvider
import com.cth2216.voiscribe.providers.ApiHttp
import com.cth2216.voiscribe.providers.DictationPipeline
import com.cth2216.voiscribe.providers.GeminiPolisherProvider
import com.cth2216.voiscribe.providers.GeminiProtocolHelpers
import com.cth2216.voiscribe.providers.OpenAiCompatiblePolisherProvider
import com.cth2216.voiscribe.providers.PolishRequest
import com.cth2216.voiscribe.providers.PolisherProvider
import com.cth2216.voiscribe.providers.SttProvider
import com.cth2216.voiscribe.providers.SttRequest
import com.cth2216.voiscribe.providers.SttResult
import com.cth2216.voiscribe.providers.TokenUsage
import com.cth2216.voiscribe.storage.AppSettings
import com.cth2216.voiscribe.storage.DictionaryStore
import com.cth2216.voiscribe.storage.OpenAiSttModel
import com.cth2216.voiscribe.storage.PolishMode
import com.cth2216.voiscribe.storage.PolisherModel
import com.cth2216.voiscribe.storage.ReasoningLevel
import com.cth2216.voiscribe.storage.SettingsRepository
import com.cth2216.voiscribe.storage.UsageHistoryStore
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReasoningAndAutoModeTest {
    private val dir = Files.createTempDirectory("reasoning").toFile()
    private val bodies = CopyOnWriteArrayList<String>()
    private var status = 200
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            bodies.add(String(exchange.requestBody.readBytes()))
            // One reply shape that every polisher can read.
            val bytes = (
                """{"candidates":[{"content":{"parts":[{"text":"ok"}]}}],""" +
                    """"choices":[{"message":{"content":"ok"}}],"content":[{"type":"text","text":"ok"}]}"""
                ).toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }
    private val base get() = "http://127.0.0.1:${server.address.port}"
    private val storeScope = CoroutineScope(Dispatchers.IO + Job())

    @After
    fun tearDown() {
        server.stop(0)
        storeScope.coroutineContext[Job]!!.cancel()
        dir.deleteRecursively()
    }

    private fun sent(
        provider: PolisherProvider,
        level: ReasoningLevel,
        model: PolisherModel = PolisherModel.GEMINI_3_5_FLASH_LITE,
    ): JsonObject = runBlocking {
        provider.polish(PolishRequest("원문", PolishMode.LIGHT, model, reasoningLevel = level))
        Json.parseToJsonElement(bodies.last()).jsonObject
    }

    private fun JsonElement?.at(vararg path: String): String? =
        path.fold(this) { node, key -> (node as? JsonObject)?.get(key) }?.jsonPrimitive?.content

    @Test
    fun geminiSendsThinkingLevelOnlyWhenChosen() {
        val gemini = GeminiPolisherProvider("key", base)
        assertNull(sent(gemini, ReasoningLevel.DEFAULT)["generationConfig"])
        for (level in ReasoningLevel.entries - ReasoningLevel.DEFAULT) {
            val body = sent(gemini, level)
            assertEquals(level.name, body.at("generationConfig", "thinkingConfig", "thinkingLevel"))
        }
    }

    @Test
    fun legacyModelsSendTheirLowestSupportedLevelForMinimal() {
        val flash = sent(GeminiPolisherProvider("key", base), ReasoningLevel.MINIMAL, PolisherModel.GEMINI_3_8_FLASH)
        assertEquals("LOW", flash.at("generationConfig", "thinkingConfig", "thinkingLevel"))
        val sonnet = sent(AnthropicPolisherProvider("sk-ant", "claude-sonnet-5-6", base), ReasoningLevel.MINIMAL)
        assertNull(sonnet["thinking"])
        assertEquals("low", sonnet.at("output_config", "effort"))
    }

    @Test
    fun openAiAndCustomSendReasoningEffort() {
        val providers = listOf(
            OpenAiCompatiblePolisherProvider("sk", "gpt-6-luna", "openai/gpt-6-luna", base),
            OpenAiCompatiblePolisherProvider("", "llama3", "custom/llama3", base, true, "custom"),
        )
        val expected = listOf(null, "none", "low", "medium", "high")
        for (provider in providers) {
            assertEquals(expected, ReasoningLevel.entries.map { sent(provider, it).at("reasoning_effort") })
        }
    }

    @Test
    fun anthropicSendsThinkingOrEffort() {
        val claude = AnthropicPolisherProvider("sk-ant", "claude-haiku-5-5", base)
        val bodies = ReasoningLevel.entries.associateWith { sent(claude, it) }
        assertEquals(listOf(null, "disabled", null, null, null), bodies.values.map { it.at("thinking", "type") })
        assertEquals(listOf(null, null, "low", "medium", "high"), bodies.values.map { it.at("output_config", "effort") })
    }

    @Test
    fun onlyMediumAndHighExtendTheTimeout() {
        val client = ApiHttp.client(15)
        val timeouts = ReasoningLevel.entries.map { ApiHttp.forReasoning(client, it).callTimeoutMillis }
        assertEquals(listOf(15_000, 15_000, 15_000, 30_000, 30_000), timeouts)
        val local: OkHttpClient = ApiHttp.client(30)
        assertEquals(30_000, ApiHttp.forReasoning(local, ReasoningLevel.LOW).callTimeoutMillis)
    }

    @Test
    fun badRequestFallsBackToRawOnceAndSuggestsDefault() = runBlocking {
        status = 400
        val stt = object : SttProvider {
            override val isFree = true
            override val pricingModelId = "local/tinyasr-ko"
            override suspend fun transcribe(request: SttRequest) = SttResult("원문", TokenUsage(), 1)
        }
        val pipeline = DictationPipeline(
            stt,
            OpenAiCompatiblePolisherProvider("", "llama3", "custom/llama3", base, true, "custom"),
            DictionaryStore(File(dir, "dictionary.json")),
            UsageHistoryStore(dir),
        )
        suspend fun run(level: ReasoningLevel) = pipeline.execute(
            byteArrayOf(1),
            audioDurationSec = 1.0,
            settings = AppSettings(polishMode = PolishMode.LIGHT, polishReasoningLevel = level),
        )
        val high = run(ReasoningLevel.HIGH)
        assertEquals("원문", high.finalText)
        assertTrue(high.usedRawFallback)
        assertTrue(high.warningMessage!!.contains("'기본'"))
        assertEquals(1, bodies.size)
        status = 422
        val rejected = run(ReasoningLevel.MEDIUM)
        assertEquals("원문", rejected.finalText)
        assertTrue(rejected.warningMessage!!.contains("'기본'"))
        assertEquals(2, bodies.size)
        assertEquals("교정 실패 — 원문으로 입력됨", run(ReasoningLevel.DEFAULT).warningMessage)
    }

    @Test
    fun autoUsesItsOwnPromptOrLight() {
        val prompts = mapOf("light" to "L")
        assertEquals("L", GeminiProtocolHelpers.modePrompt(PolishMode.AUTO, prompts::get))
        assertEquals("A", GeminiProtocolHelpers.modePrompt(PolishMode.AUTO, (prompts + ("auto" to "A"))::get))
        assertEquals("", GeminiProtocolHelpers.modePrompt(PolishMode.RAW, prompts::get))
        assertTrue(GeminiProtocolHelpers.loadModePrompt(PolishMode.AUTO).isNotBlank())
        assertEquals(PolishMode.AUTO, PolishMode.fromId("auto"))
    }

    @Test
    fun v20SettingsLoadWithDefaultReasoningAndKeepStoredModels() = runBlocking {
        val store = PreferenceDataStoreFactory.create(
            scope = storeScope,
            produceFile = { File(dir, "v20.preferences_pb") },
        )
        store.edit {
            it[stringPreferencesKey("selected_model")] = "gemini-3.8-flash"
            it[stringPreferencesKey("openai_stt_model")] = "whisper-1"
        }
        val repository = SettingsRepository(store)
        val old = repository.current()
        assertEquals(ReasoningLevel.DEFAULT, old.polishReasoningLevel)
        assertEquals(PolisherModel.GEMINI_3_8_FLASH, old.selectedModel)
        assertEquals(OpenAiSttModel.WHISPER_1, old.openAiSttModel)

        store.edit { it[stringPreferencesKey("selected_model")] = "claude-sonnet-5-6" }
        repository.updatePolishReasoningLevel(ReasoningLevel.MEDIUM)
        assertEquals(PolisherModel.CLAUDE_SONNET, repository.current().selectedModel)
        assertEquals(ReasoningLevel.MEDIUM, repository.current().polishReasoningLevel)
        assertEquals(PolisherModel.GEMINI_3_5_FLASH_LITE, AppSettings().selectedModel)
    }

    @Test
    fun geminiThinkingTokensCountAsOutput() {
        val withTotal = Json.parseToJsonElement(
            """{"usageMetadata":{"promptTokenCount":100,"candidatesTokenCount":10,"thoughtsTokenCount":400,"totalTokenCount":510}}""",
        ).jsonObject
        assertEquals(TokenUsage(100L, 410L, 510L), GeminiProtocolHelpers.extractUsageMetadata(withTotal))

        val oversized = Json.parseToJsonElement(
            """{"usage_metadata":{"input_tokens":1,"output_tokens":10,"thoughts_token_count":9223372036854775807}}""",
        ).jsonObject
        assertEquals(TokenUsage(1L, Long.MAX_VALUE, Long.MAX_VALUE), GeminiProtocolHelpers.extractUsageMetadata(oversized))

        val withoutTotal = Json.parseToJsonElement(
            """{"usageMetadata":{"promptTokenCount":100,"candidatesTokenCount":10,"thoughtsTokenCount":400}}""",
        ).jsonObject
        assertEquals(TokenUsage(100L, 410L, 510L), GeminiProtocolHelpers.extractUsageMetadata(withoutTotal))
    }
}
