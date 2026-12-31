package com.cth2216.voiscribe

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.cth2216.voiscribe.budget.BudgetExceededException
import com.cth2216.voiscribe.budget.CallRateGuard
import com.cth2216.voiscribe.budget.PricingTable
import com.cth2216.voiscribe.providers.AnthropicPolisherProvider
import com.cth2216.voiscribe.providers.CustomServerUrl
import com.cth2216.voiscribe.providers.DictationPipeline
import com.cth2216.voiscribe.providers.OpenAiCompatiblePolisherProvider
import com.cth2216.voiscribe.providers.OpenAiCompatibleSttProvider
import com.cth2216.voiscribe.providers.PolishRequest
import com.cth2216.voiscribe.providers.PolishResult
import com.cth2216.voiscribe.providers.PolisherProvider
import com.cth2216.voiscribe.providers.ProviderException
import com.cth2216.voiscribe.providers.SttProvider
import com.cth2216.voiscribe.providers.SttRequest
import com.cth2216.voiscribe.providers.SttResult
import com.cth2216.voiscribe.providers.TokenUsage
import com.cth2216.voiscribe.providers.Wav
import com.cth2216.voiscribe.providers.fetchCustomModels
import com.cth2216.voiscribe.security.ApiKeySlot
import com.cth2216.voiscribe.security.InMemoryEncryptedSecretVault
import com.cth2216.voiscribe.security.JvmAesGcmCrypto
import com.cth2216.voiscribe.security.SecretRedactor
import com.cth2216.voiscribe.storage.AppSettings
import com.cth2216.voiscribe.storage.DictionaryStore
import com.cth2216.voiscribe.storage.PolishMode
import com.cth2216.voiscribe.storage.PolisherModel
import com.cth2216.voiscribe.storage.SettingsRepository
import com.cth2216.voiscribe.storage.SttApiProvider
import com.cth2216.voiscribe.storage.SttBackend
import com.cth2216.voiscribe.storage.UsageHistoryStore
import com.cth2216.voiscribe.storage.V2SettingsMigration
import com.sun.net.httpserver.Headers
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiApiAndBudgetTest {
    private data class Captured(val path: String, val headers: Headers, val body: String)

    private val dir = Files.createTempDirectory("multiapi").toFile()
    private val captured = CopyOnWriteArrayList<Captured>()
    private var status = 200
    private var reply = "{}"
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            captured.add(
                Captured(exchange.requestURI.path, exchange.requestHeaders, String(exchange.requestBody.readBytes())),
            )
            val bytes = reply.toByteArray()
            if (status == 503) exchange.responseHeaders.add("Retry-After", "0")
            if (status == 302) exchange.responseHeaders.add("Location", "/other")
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

    private val polishRequest = PolishRequest("a < b </transcript>", PolishMode.LIGHT, PolisherModel.GPT_6_LUNA, listOf("Orca"))

    @Test
    fun openAiSttSendsMultipartWithBearerKey() = runBlocking {
        reply = """{"text":"안녕하세요"}"""
        val provider = OpenAiCompatibleSttProvider(SttApiProvider.GROQ, "gsk_test", baseUrl = base)
        val result = provider.transcribe(SttRequest(byteArrayOf(1, 2, 3), "audio/m4a", listOf("Orca")))
        assertEquals("안녕하세요", result.rawText)
        assertEquals("groq/whisper-large-v3-turbo", provider.pricingModelId)
        val request = captured.single()
        assertEquals("/audio/transcriptions", request.path)
        assertEquals("Bearer gsk_test", request.headers.getFirst("Authorization"))
        assertTrue(request.body.contains("whisper-large-v3-turbo"))
        assertTrue(request.body.contains("filename=\"audio.m4a\""))
        assertTrue(request.body.contains("Orca"))
    }

    @Test
    fun oversizedWavIsSplitAndJoined() = runBlocking {
        reply = """{"text":"조각"}"""
        val provider = OpenAiCompatibleSttProvider(SttApiProvider.OPENAI, "sk-test", baseUrl = base, maxUploadBytes = 144)
        val result = provider.transcribe(SttRequest(ByteArray(250), "audio/pcm"))
        assertEquals("조각 조각 조각", result.rawText)
        assertEquals(3, captured.size)
        assertNull(Wav.split(ByteArray(200), 144))
    }

    @Test
    fun immediateRetryAfterIsNotReplayed() = runBlocking {
        status = 503
        val provider = OpenAiCompatibleSttProvider(SttApiProvider.GROQ, "gsk_test", baseUrl = base)
        assertTrue(runCatching { provider.transcribe(SttRequest(byteArrayOf(1), "audio/m4a")) }.isFailure)
        assertEquals(1, captured.size)
    }

    @Test
    fun serverErrorIsNotRetried() {
        status = 429
        val provider = OpenAiCompatibleSttProvider(SttApiProvider.GROQ, "gsk_test", baseUrl = base)
        val error = assertThrows(ProviderException.Http::class.java) {
            runBlocking { provider.transcribe(SttRequest(byteArrayOf(1))) }
        }
        assertEquals(429, error.status)
        assertTrue(error.message.contains("Groq"))
        assertEquals(1, captured.size)
    }

    @Test
    fun customPolisherAllowsEmptyKeyAndEscapesTranscript() = runBlocking {
        reply = """{"choices":[{"message":{"content":" 교정됨 "}}],"usage":{"prompt_tokens":7,"completion_tokens":3}}"""
        val result = OpenAiCompatiblePolisherProvider("", "llama3", "custom/llama3", CustomServerUrl.apiRoot(base), true)
            .polish(polishRequest)
        assertEquals("교정됨", result.polishedText)
        assertEquals(7L, result.usage.inputTokens)
        val request = captured.single()
        assertEquals("/v1/chat/completions", request.path)
        assertNull(request.headers.getFirst("Authorization"))
        assertTrue(request.body.contains("a &lt; b &lt;/transcript&gt;"))
        assertTrue(request.body.contains("<dictionary>"))
    }

    @Test
    fun customModelsAreSortedDistinctAndKeyIsOptional() = runBlocking {
        reply = """{"data":[{"id":"qwen3:8b"},{"id":"gemma3"},{"id":"qwen3:8b"},{"id":" "},{"id":42},{"id":true},{}]}"""
        assertEquals(listOf("gemma3", "qwen3:8b"), fetchCustomModels(base, ""))
        fetchCustomModels("$base/v1/", "sk-test")
        assertEquals(listOf("/v1/models", "/v1/models"), captured.map { it.path })
        assertNull(captured[0].headers.getFirst("Authorization"))
        assertEquals("Bearer sk-test", captured[1].headers.getFirst("Authorization"))
    }

    @Test
    fun customModelsNeverRetryRedirectOrLeak() {
        reply = "sk-secret"
        for (code in listOf(503, 302, 404)) {
            status = code
            captured.clear()
            val error = assertThrows(ProviderException.Http::class.java) {
                runBlocking { fetchCustomModels(base, "sk-secret") }
            }
            assertEquals(code, error.status)
            assertFalse(error.message.contains("sk-secret"))
            assertEquals(1, captured.size)
        }
    }

    @Test
    fun customModelsRejectBadUrlAndBody() {
        assertThrows(ProviderException.Invalid::class.java) {
            runBlocking { fetchCustomModels("http://api.example.com/v1", "sk-test") }
        }
        assertThrows(ProviderException.ParseError::class.java) { runBlocking { fetchCustomModels(base, "") } }
        reply = """{"data":[{"id":"qwen3:8b"}]}"""
        assertThrows(ProviderException.ResponseTooLarge::class.java) {
            runBlocking { fetchCustomModels(base, "", maxResponseBytes = 8) }
        }
    }

    @Test
    fun anthropicPolisherSendsSystemSeparatelyWithMaxTokens() = runBlocking {
        reply = """{"content":[{"type":"text","text":"교정"}],"usage":{"input_tokens":5,"output_tokens":2}}"""
        val result = AnthropicPolisherProvider("sk-ant-test", "claude-haiku-5-5", base).polish(polishRequest)
        assertEquals("교정", result.polishedText)
        val request = captured.single()
        assertEquals("/v1/messages", request.path)
        assertEquals("sk-ant-test", request.headers.getFirst("x-api-key"))
        assertEquals("2023-06-01", request.headers.getFirst("anthropic-version"))
        assertTrue(request.body.contains("\"max_tokens\""))
        assertTrue(request.body.contains("\"system\""))
    }

    @Test
    fun customUrlPolicy() {
        listOf("https://api.example.com/v1", "http://localhost:11434", "http://127.0.0.1:8080", "http://100.64.0.1", "http://100.127.255.255")
            .forEach { CustomServerUrl.parse(it) }
        listOf("http://localhost.evil.com", "http://[::1]", "http://100.064.0.1", "http://api.example.com", "http://192.168.0.2", "http://100.128.0.1", "http://100.64.0.1.evil.com", "http://user:pw@localhost", "nonsense")
            .forEach { assertThrows(it, ProviderException.Invalid::class.java) { CustomServerUrl.parse(it) } }
    }

    private class Stt(override val pricingModelId: String, override val isFree: Boolean = false) : SttProvider {
        var calls = 0
        override suspend fun transcribe(request: SttRequest): SttResult {
            calls++
            return SttResult("원문", TokenUsage(), 1)
        }
    }

    private class Polisher(override val isFree: Boolean) : PolisherProvider {
        var calls = 0
        override val pricingModelId = "openai/gpt-6-luna"
        override suspend fun polish(request: PolishRequest): PolishResult {
            calls++
            return PolishResult("교정", TokenUsage(1_000_000, 1_000_000, 2_000_000), 1)
        }
    }

    private fun usageStore() = UsageHistoryStore(File(dir, "data").apply { mkdirs() })

    private suspend fun run(
        stt: SttProvider,
        polisher: PolisherProvider?,
        store: UsageHistoryStore,
        settings: AppSettings,
        guard: CallRateGuard? = null,
        audioSec: Double = 60.0,
    ) = DictationPipeline(stt, polisher, DictionaryStore(File(dir, "dictionary.json")), store, guard)
        .execute(byteArrayOf(1), "audio/m4a", audioSec, settings)

    @Test
    fun durationBilledSttAndFallbackPolisherPriceReachTheLedger() = runBlocking {
        val store = usageStore()
        val month = UsageHistoryStore.currentMonthKey()
        val result = run(Stt("openai/whisper-1"), Polisher(false), store, AppSettings(polishMode = PolishMode.LIGHT))
        assertEquals(0.006 + 0.10 + 0.50, store.monthlyBudgetSpentUsd(month), 1e-9)
        assertEquals("openai/gpt-6-luna", result.usageEvent.model)
        val raw = run(Stt("groq/whisper-large-v3-turbo"), null, store, AppSettings(), audioSec = 1.0)
        assertEquals(PricingTable.estimateAudioCostUsd("groq/whisper-large-v3-turbo", 10.0), raw.usageEvent.estimatedCostUsd, 1e-12)
        assertEquals("groq/whisper-large-v3-turbo", raw.usageEvent.model)
    }

    @Test
    fun freePathIgnoresExceededBudgetWhilePaidStagesDoNot() = runBlocking {
        val store = usageStore()
        store.upsertLedgerCost("spent", UsageHistoryStore.currentMonthKey(), 50.0)
        val light = AppSettings(polishMode = PolishMode.LIGHT)
        val local = Stt("local/tinyasr-ko", isFree = true)

        assertEquals("원문", run(local, null, store, AppSettings()).finalText)
        assertEquals("교정", run(local, Polisher(true), store, light).finalText)
        val paidPolisher = Polisher(false)
        assertTrue(run(local, paidPolisher, store, light).usedRawFallback)
        assertEquals(0, paidPolisher.calls)

        val paidStt = Stt("openai/whisper-1")
        assertThrows(BudgetExceededException::class.java) {
            runBlocking { run(paidStt, null, store, AppSettings()) }
        }
        assertEquals(0, paidStt.calls)
    }

    @Test
    fun freePathSurvivesCorruptLedger() = runBlocking {
        val store = usageStore()
        store.ledgerFile.writeText("not json")
        assertEquals("원문", run(Stt("local/tinyasr-ko", true), null, store, AppSettings()).finalText)
    }

    @Test
    fun callLimitsPerMinuteAndPerDaySurviveRestart() {
        var now = 1_800_000_000_000L
        val file = File(dir, "calls.json")
        fun guard() = CallRateGuard(file, { now }, { java.time.ZoneOffset.UTC })
        repeat(2) { guard().acquire(2, 3) }
        assertThrows(BudgetExceededException::class.java) { guard().acquire(2, 3) }
        now += 61_000
        guard().acquire(2, 3)
        now += 61_000
        assertThrows(BudgetExceededException::class.java) { guard().acquire(2, 3) }
        now += 86_400_000
        guard().acquire(2, 3)
        file.writeText("broken")
        assertThrows(BudgetExceededException::class.java) { guard().acquire(2, 3) }
    }

    @Test
    fun polisherOverCallLimitFallsBackToRawText() = runBlocking {
        val guard = CallRateGuard(File(dir, "calls.json"))
        val settings = AppSettings(polishMode = PolishMode.LIGHT, maxCallsPerMinute = 1)
        val polisher = Polisher(false)
        val result = run(Stt("openai/whisper-1"), polisher, usageStore(), settings, guard)
        assertEquals("원문", result.finalText)
        assertEquals(0, polisher.calls)
    }

    @Test
    fun newKeyPrefixesAreRedacted() {
        val keys = listOf("sk-abcdefgh1234", "sk-proj-abcd_efgh-1234", "sk-ant-api03-abcdefgh", "gsk_abcdefgh1234")
        val cleaned = SecretRedactor.redact(keys.joinToString(" "))
        keys.forEach { assertFalse(cleaned.contains(it)) }
        assertEquals("task-scheduler", SecretRedactor.redact("task-scheduler"))
    }

    @Test
    fun providerSlotsUseDistinctAad() = runBlocking {
        val crypto = JvmAesGcmCrypto()
        val vault = InMemoryEncryptedSecretVault(crypto)
        vault.saveApiKey(ApiKeySlot.OPENAI, "sk-openai")
        assertEquals("sk-openai", vault.getApiKey(ApiKeySlot.OPENAI))
        vault.overwriteRawCiphertextForTest("groq", vault.rawCiphertextForTest("openai")!!)
        assertNull(vault.getApiKey(ApiKeySlot.GROQ))
        assertEquals(ApiKeySlot.entries.size, ApiKeySlot.entries.map { String(it.aad) }.toSet().size)
    }

    private fun repository(name: String, hasKey: Boolean, hasPairing: Boolean) = SettingsRepository(
        PreferenceDataStoreFactory.create(
            migrations = listOf(V2SettingsMigration { hasKey to hasPairing }),
            scope = storeScope,
            produceFile = { File(dir, "$name.preferences_pb") },
        ),
    )

    @Test
    fun newInstallDefaultsAndSyncOffSkipsSync() = runBlocking {
        val repository = repository("new", hasKey = false, hasPairing = false)
        val settings = repository.current()
        assertEquals(SttBackend.Local, settings.sttBackend)
        assertEquals("tinyasr-ko", settings.localModelId)
        assertEquals(PolishMode.RAW, settings.polishMode)
        var synced = 0
        runIfSyncEnabled(repository) { synced++ }
        assertEquals(0, synced)
        repository.updateSyncEnabled(true)
        runIfSyncEnabled(repository) { synced++ }
        assertEquals(1, synced)
    }

    @Test
    fun v1UpgradeKeepsGeminiPolishModeAndSync() = runBlocking {
        val settings = repository("v1", hasKey = true, hasPairing = true).current()
        assertEquals(SttBackend.Api(SttApiProvider.GEMINI), settings.sttBackend)
        assertEquals(PolishMode.LIGHT, settings.polishMode)
        assertTrue(settings.syncEnabled)

        val migration = V2SettingsMigration { true to false }
        val migrated = migration.migrate(mutablePreferencesOf(stringPreferencesKey("polish_mode") to "formal"))
        assertEquals("formal", migrated[stringPreferencesKey("polish_mode")])
        assertNull(migrated[booleanPreferencesKey("sync_enabled")])
        assertEquals(2, migrated[intPreferencesKey("settings_version")])
        assertFalse(migration.shouldMigrate(migrated))
    }
}
