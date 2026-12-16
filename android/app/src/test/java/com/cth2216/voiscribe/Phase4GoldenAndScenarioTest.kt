package com.cth2216.voiscribe

import android.text.InputType
import com.cth2216.voiscribe.audio.AudioSafetyRules
import com.cth2216.voiscribe.injector.AccessibilityTextInjector
import com.cth2216.voiscribe.injector.ClipboardAdapter
import com.cth2216.voiscribe.injector.EditableNodeAdapter
import com.cth2216.voiscribe.injector.InjectionMethod
import com.cth2216.voiscribe.providers.DictationPipeline
import com.cth2216.voiscribe.providers.GeminiPolisherProvider
import com.cth2216.voiscribe.providers.GeminiSttProvider
import com.cth2216.voiscribe.providers.PolishRequest
import com.cth2216.voiscribe.providers.PolishResult
import com.cth2216.voiscribe.providers.PolisherProvider
import com.cth2216.voiscribe.providers.ProviderException
import com.cth2216.voiscribe.providers.SttProvider
import com.cth2216.voiscribe.providers.SttRequest
import com.cth2216.voiscribe.providers.SttResult
import com.cth2216.voiscribe.providers.TokenUsage
import com.cth2216.voiscribe.storage.AppSettings
import com.cth2216.voiscribe.storage.DictionaryDocument
import com.cth2216.voiscribe.storage.DictionaryEntry
import com.cth2216.voiscribe.storage.DictionaryImportMode
import com.cth2216.voiscribe.storage.DictionaryStore
import com.cth2216.voiscribe.storage.PolishMode
import com.cth2216.voiscribe.storage.PolisherModel
import com.cth2216.voiscribe.storage.StorageValidationException
import com.cth2216.voiscribe.storage.UsageHistoryStore
import com.cth2216.voiscribe.sync.SyncPageCursor
import com.cth2216.voiscribe.sync.SyncPayload
import com.cth2216.voiscribe.sync.TailscaleSyncClient
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class Phase4GoldenAndScenarioTest {

    private val strictJson = Json {
        ignoreUnknownKeys = false
        encodeDefaults = true
        explicitNulls = false
    }

    private fun resolveSharedFile(relativePath: String): File {
        var current: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            val candidate = File(current, relativePath)
            if (candidate.exists()) return candidate
            current = current?.parentFile
        }
        error("Could not locate shared file '$relativePath' from ${System.getProperty("user.dir")}")
    }

    @Test
    fun goldenDictionaryFixtureCompatibilityLwwAndStrictValidation() {
        val raw = resolveSharedFile("shared/fixtures/dictionary_sample.v1.json").readText(Charsets.UTF_8)
        val doc = strictJson.decodeFromString<DictionaryDocument>(raw)

        assertEquals(1, doc.schemaVersion)
        assertEquals(7, doc.entries.size)
        assertTrue(doc.entries.any { it.category == "app" && it.term == "voiscribe" })
        assertTrue(doc.entries.any { it.category == "dev" && it.term == "gemini-3.8-flash" })
        assertTrue(doc.entries.any { it.category == "person" && it.term == "김태훈" })
        assertTrue(doc.entries.any { it.category == "school" && it.term == "연세대학교" })
        assertTrue(doc.entries.any { it.category == "research" && it.term == "Securitization" })
        assertTrue(doc.entries.any { it.id == "dict-tombstone-legacy" && it.deletedAt != null })

        // Round-trip serialization
        val encoded = strictJson.encodeToString(doc)
        val reparsed = strictJson.decodeFromString<DictionaryDocument>(encoded)
        assertEquals(doc, reparsed)

        val dir = Files.createTempDirectory("voiscribe_golden_dict").toFile()
        try {
            val store = DictionaryStore(File(dir, "dictionary.json"))
            val report = store.importV1Json(raw, DictionaryImportMode.MERGE)
            assertEquals(7, report.inserted)
            assertEquals(6, report.totalActive)

            val sttVocab = store.sttCustomVocabulary()
            assertEquals(6, sttVocab.size)
            assertTrue(sttVocab.contains("voiscribe"))
            assertFalse(sttVocab.contains("LegacyVoiceTool"))

            val polisherVocab = store.polisherVocabulary()
            assertEquals(6, polisherVocab.size)
            assertTrue(polisherVocab.any { it.contains("김태훈") && it.contains("김태운") })

            // LWW: older update skipped, equal-timestamp active entry must NOT resurrect tombstone
            val lwwReport = store.mergeEntries(
                listOf(
                    DictionaryEntry(
                        id = "dict-app-voiscribe",
                        term = "OLD",
                        aliases = emptyList(),
                        category = "app",
                        updatedAt = "2026-12-17T00:00:00Z",
                    ),
                    DictionaryEntry(
                        id = "dict-tombstone-legacy",
                        term = "LegacyVoiceTool",
                        aliases = emptyList(),
                        category = "other",
                        updatedAt = "2026-12-17T02:00:00Z",
                        deletedAt = null,
                    ),
                ),
            )
            assertEquals(2, lwwReport.skipped)
            assertEquals(6, lwwReport.totalActive)

            // Unknown fields must be rejected
            val badJson = raw.replace("\"schemaVersion\": 1,", "\"schemaVersion\": 1, \"unknownField\": true,")
            try {
                store.importV1Json(badJson, DictionaryImportMode.MERGE)
                fail("Unknown field in dictionary JSON must fail")
            } catch (_: StorageValidationException) {
                // expected
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun goldenSyncPayloadFixtureCompatibilityDeduplicationAndLiveSyncRoundTrip() = runTest {
        val raw = resolveSharedFile("shared/fixtures/sync_payload_sample.v1.json").readText(Charsets.UTF_8)

        // Security invariant: zero API keys and zero audio fields
        assertFalse(raw.contains("AIza"))
        assertFalse(raw.contains("apiKey"))
        assertFalse(raw.contains("audioBytes"))
        assertFalse(raw.contains("audioWav"))

        val payload = strictJson.decodeFromString<SyncPayload>(raw)
        assertEquals(1, payload.schemaVersion)
        assertEquals("win-vivo-golden", payload.deviceId)
        assertTrue(payload.includeUsage)
        assertTrue(payload.includeHistory)
        assertTrue(payload.truncated)
        assertEquals(SyncPageCursor("2026-12-17T02:30:00Z", "ev-cursor-usage-001"), payload.usageBeforeCursor)
        assertEquals(SyncPageCursor("2026-12-17T01:15:00Z", "ev-and-002"), payload.nextUsageCursor)
        assertEquals(4.25, payload.monthlyBudgetTotals["2026-12"]!!, 1e-6)
        assertEquals(2, payload.dictionary.size)
        assertEquals(2, payload.usageEvents.size)
        assertEquals(2, payload.historyItems.size)
        payload.usageEvents.zip(payload.historyItems).forEach { (ev, item) ->
            val expectedChars = item.polishedText.length
            val expectedWords = item.polishedText.trim().split(Regex("\\s+")).size
            assertEquals(expectedChars, ev.charCount)
            assertEquals(expectedChars, item.charCount)
            assertEquals(expectedWords, ev.wordCount)
            assertEquals(expectedWords, item.wordCount)
        }

        // Round-trip serialization
        val reparsed = strictJson.decodeFromString<SyncPayload>(strictJson.encodeToString(payload))
        assertEquals(payload, reparsed)

        // Strict unknown-key rejection
        val badPayload = raw.replace("\"schemaVersion\": 1,", "\"schemaVersion\": 1, \"apiKey\": \"AIzaFake\",")
        try {
            strictJson.decodeFromString<SyncPayload>(badPayload)
            fail("Unknown field in SyncPayload must be rejected")
        } catch (_: SerializationException) {
            // expected
        }

        // Live TailscaleSyncClient sync serving truncated golden page 1, then non-truncated page 2
        val bearerToken = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789"
        val receivedRequests = CopyOnWriteArrayList<SyncPayload>()
        val finalEmptyPage = SyncPayload(
            schemaVersion = 1,
            deviceId = payload.deviceId,
            sentAt = "2026-12-17T03:00:01Z",
            includeUsage = true,
            includeHistory = true,
            truncated = false,
            monthlyBudgetTotals = payload.monthlyBudgetTotals,
        )
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/sync") { ex ->
            val rawReq = String(ex.requestBody.readBytes(), Charsets.UTF_8)
            assertTrue(rawReq.isNotEmpty())
            val req = strictJson.decodeFromString<SyncPayload>(rawReq)
            receivedRequests.add(req)
            val resp = if (req.usageBeforeCursor == null && req.historyBeforeCursor == null) {
                payload // truncated = true with nextUsageCursor & nextHistoryCursor
            } else {
                finalEmptyPage
            }
            val outBytes = strictJson.encodeToString(resp).toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, outBytes.size.toLong())
            ex.responseBody.use { it.write(outBytes) }
        }
        server.start()

        val dir = Files.createTempDirectory("voiscribe_golden_sync").toFile()
        try {
            val dictStore = DictionaryStore(File(dir, "dictionary.json"))
            val usageStore = UsageHistoryStore(dir)
            val client = TailscaleSyncClient()

            val firstRun = client.syncWithPeer(
                host = "127.0.0.1",
                port = server.address.port,
                bearerToken = bearerToken,
                localDeviceId = "android-s24-golden",
                syncHistory = true,
                dictionaryStore = dictStore,
                usageHistoryStore = usageStore,
            )
            assertEquals(2, firstRun.pagesFetched)
            assertEquals(2, receivedRequests.size)
            assertEquals(payload.nextUsageCursor, receivedRequests[1].usageBeforeCursor)
            assertEquals(payload.nextHistoryCursor, receivedRequests[1].historyBeforeCursor)
            assertTrue(receivedRequests[1].includeUsage)
            assertTrue(receivedRequests[1].includeHistory)
            assertEquals(2, firstRun.dictionaryInserted)
            assertEquals(2, firstRun.usageInserted)
            assertEquals(2, firstRun.historyInserted)
            assertEquals(1, dictStore.listActive().size)
            assertEquals(4.25, usageStore.monthlyBudgetSpentUsd("2026-12"), 1e-6)

            // Re-syncing identical golden payload must deduplicate with 0 new insertions
            val secondRun = client.syncWithPeer(
                host = "127.0.0.1",
                port = server.address.port,
                bearerToken = bearerToken,
                localDeviceId = "android-s24-golden",
                syncHistory = true,
                dictionaryStore = dictStore,
                usageHistoryStore = usageStore,
            )
            assertEquals(2, secondRun.pagesFetched)
            assertEquals(0, secondRun.dictionaryInserted)
            assertEquals(0, secondRun.usageInserted)
            assertEquals(0, secondRun.historyInserted)
            assertEquals(4.25, usageStore.monthlyBudgetSpentUsd("2026-12"), 1e-6)
        } finally {
            server.stop(0)
            dir.deleteRecursively()
        }
    }

    @Test
    fun scenarioMixedSelfCorrectionNonExpansionLongFormAndErrors() = runTest {
        // Verify polisher prompt includes non-expansion, question-preservation, self-correction, and dev-term rules
        val lightPayload = GeminiPolisherProvider.buildGenerateContentPayload(
            PolishRequest(
                rawText = "김태훈 님 voiscribe Tailscale 배포를 목요일 아니 금요일 12월 18일 오후 3시에 할까요?",
                mode = PolishMode.LIGHT,
                model = PolisherModel.GEMINI_3_8_FLASH,
                customVocabulary = listOf("voiscribe", "Tailscale", "김태훈"),
            ),
        )
        val sysText = lightPayload["systemInstruction"]!!.jsonObject["parts"]!!
            .jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(sysText.contains("비확장"))
        assertTrue(sysText.contains("질문"))
        assertTrue(sysText.contains("목요일 아니 금요일"))
        assertTrue(sysText.contains("voiscribe"))

        // Pipeline scenarios: capture real GeminiPolisherProvider HTTP request body (transcript + mode + dictionary)
        val dir = Files.createTempDirectory("voiscribe_scenarios").toFile()
        val capturedPolisherBodies = CopyOnWriteArrayList<String>()
        val polisherServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        polisherServer.createContext("/") { ex ->
            capturedPolisherBodies.add(String(ex.requestBody.readBytes(), Charsets.UTF_8))
            val respBody = """
                {
                  "candidates": [{"content": {"parts": [{"text": "김태훈 님, voiscribe Tailscale 동기화를 금요일 12월 18일 오후 3시에 테스트해요."}]}}],
                  "usageMetadata": {"promptTokenCount": 350, "candidatesTokenCount": 290, "totalTokenCount": 640}
                }
            """.trimIndent().toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, respBody.size.toLong())
            ex.responseBody.use { it.write(respBody) }
        }
        polisherServer.start()
        try {
            val dictStore = DictionaryStore(File(dir, "dictionary.json"))
            dictStore.upsertEntry(term = "voiscribe", aliases = listOf("보이스크라이브"), category = "app")
            dictStore.upsertEntry(term = "Tailscale", aliases = listOf("테일스케일"), category = "dev")
            dictStore.upsertEntry(term = "김태훈", aliases = listOf("김태운"), category = "person")
            val usageStore = UsageHistoryStore(dir)

            val mixedRaw = "음 김태훈 님 voiscribe Tailscale 동기화를 목요일 아니 금요일 12월 18일 오후 3시에 테스트해요"
            val stt = object : SttProvider {
                override suspend fun transcribe(request: SttRequest): SttResult =
                    SttResult(mixedRaw, TokenUsage(4500, 310, 4810), 620)
            }
            val realPolisher = GeminiPolisherProvider(
                apiKey = "AIzaSyPhase4PolisherCaptureTest1234",
                baseUrl = "http://127.0.0.1:${polisherServer.address.port}",
            )

            val pipeline = DictationPipeline(stt, realPolisher, dictStore, usageStore)
            val res = pipeline.execute(
                audioBytes = ByteArray(128) { 1 },
                audioDurationSec = 68.5,
                settings = AppSettings(
                    deviceId = "android-s24",
                    polishMode = PolishMode.CODING,
                    selectedModel = PolisherModel.GEMINI_3_8_FLASH,
                ),
                monthKey = "2026-12",
            )
            assertEquals(1, capturedPolisherBodies.size)
            val sentJson = Json.parseToJsonElement(capturedPolisherBodies[0]).jsonObject
            val sentUserText = sentJson["contents"]!!.jsonArray[0].jsonObject["parts"]!!
                .jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
            val sentSysText = sentJson["systemInstruction"]!!.jsonObject["parts"]!!
                .jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
            val sentThinking = sentJson["generationConfig"]!!.jsonObject["thinkingConfig"]!!
                .jsonObject["thinkingLevel"]!!.jsonPrimitive.content
            assertTrue(sentUserText.contains("<transcript>"))
            assertTrue(sentUserText.contains(mixedRaw))
            assertTrue(sentSysText.contains("AI 코딩"))
            assertTrue(sentSysText.contains("<dictionary>"))
            assertTrue(sentSysText.contains("voiscribe"))
            assertTrue(sentSysText.contains("Tailscale"))
            assertTrue(sentSysText.contains("김태훈"))
            assertEquals("LOW", sentThinking)

            val totalTokens = res.usageEvent.sttInputTokens +
                res.usageEvent.sttOutputTokens +
                res.usageEvent.polishInputTokens +
                res.usageEvent.polishOutputTokens
            assertEquals(4810L + 640L, totalTokens)
            assertTrue(res.usageEvent.estimatedCostUsd > 0.0)

            // Long-form 75-word (60s+) dictation scenario
            val longText = (1..75).joinToString(" ") { "문장$it" }
            val longStt = object : SttProvider {
                override suspend fun transcribe(request: SttRequest): SttResult =
                    SttResult(longText, TokenUsage(4500, 310, 4810), 620)
            }
            val longPolisher = object : PolisherProvider {
                override suspend fun polish(request: PolishRequest): PolishResult =
                    PolishResult(request.rawText, TokenUsage(350, 290, 640), 240)
            }
            val longPipeline = DictationPipeline(longStt, longPolisher, dictStore, usageStore)
            val longRes = longPipeline.execute(
                audioBytes = ByteArray(128) { 1 },
                audioDurationSec = 68.5,
                settings = AppSettings(deviceId = "android-s24", polishMode = PolishMode.FORMAL),
                monthKey = "2026-12",
            )
            assertEquals(75, longRes.usageEvent.wordCount)
            assertEquals(longText.length, longRes.usageEvent.charCount)
            val longTotalTokens = longRes.usageEvent.sttInputTokens +
                longRes.usageEvent.sttOutputTokens +
                longRes.usageEvent.polishInputTokens +
                longRes.usageEvent.polishOutputTokens
            assertEquals(4810L + 640L, longTotalTokens)
            assertTrue(longRes.usageEvent.estimatedCostUsd > 0.0)
        } finally {
            polisherServer.stop(0)
            dir.deleteRecursively()
        }

        // HTTP 401 & 429 & offline network errors return friendly messages without leaking API key
        val fakeKey = "AIzaSyPhase4AndroidSecretKey999999"
        fun startStatusServer(code: Int): HttpServer {
            val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            s.createContext("/") { ex ->
                val ignored = ex.requestBody.readBytes()
                assertTrue(ignored.size >= 0)
                val body = "{}".toByteArray()
                ex.sendResponseHeaders(code, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            s.start()
            return s
        }

        val s401 = startStatusServer(401)
        try {
            val stt = GeminiSttProvider(apiKey = fakeKey, baseUrl = "http://127.0.0.1:${s401.address.port}")
            try {
                stt.transcribe(SttRequest(audioBytes = ByteArray(16) { 1 }))
                fail("401 must throw")
            } catch (e: ProviderException.Http) {
                assertEquals(401, e.status)
                assertTrue(e.message.contains("API 키"))
                assertFalse(e.message.contains(fakeKey))
            }
        } finally {
            s401.stop(0)
        }

        val s429 = startStatusServer(429)
        try {
            val polisher = GeminiPolisherProvider(apiKey = fakeKey, baseUrl = "http://127.0.0.1:${s429.address.port}")
            try {
                polisher.polish(PolishRequest("테스트", PolishMode.LIGHT, PolisherModel.GEMINI_3_8_FLASH))
                fail("429 must throw")
            } catch (e: ProviderException.Http) {
                assertEquals(429, e.status)
                assertTrue(e.message.contains("한도"))
                assertFalse(e.message.contains(fakeKey))
            }
        } finally {
            s429.stop(0)
        }

        // Offline / closed port -> ProviderException.Network without key leak
        val unusedPort = ServerSocket(0).use { it.localPort }
        val offlineStt = GeminiSttProvider(apiKey = fakeKey, baseUrl = "http://127.0.0.1:$unusedPort")
        try {
            offlineStt.transcribe(SttRequest(audioBytes = ByteArray(16) { 1 }))
            fail("Offline port must throw Network")
        } catch (e: ProviderException.Network) {
            assertFalse(e.message.contains(fakeKey))
        }

        // Silence skip + password/permission-denied fallback
        assertTrue(AudioSafetyRules.shouldSkipAsSilent(durationSec = 0.2, maxAmplitude = 4000))
        assertTrue(AudioSafetyRules.shouldSkipAsSilent(durationSec = 3.0, maxAmplitude = 50))

        var copied: String? = null
        val clipboard = object : ClipboardAdapter {
            override fun copyText(label: String, text: String): Boolean {
                copied = text
                return true
            }
        }
        val injector = AccessibilityTextInjector(clipboard)
        // Null node (e.g. Accessibility service disabled / permission denied) falls back safely to clipboard
        val noPermRes = injector.inject("접근성 미허용 폴백", targetNode = null, clipboardOnlyMode = false)
        assertEquals(InjectionMethod.FALLBACK_CLIPBOARD, noPermRes.method)
        assertEquals("접근성 미허용 폴백", copied)

        // Password field is blocked completely
        val pwNode = object : EditableNodeAdapter {
            override val packageName = "com.android.chrome"
            override val isEditable = true
            override val isPassword = true
            override val inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            override val currentText = ""
            override val selectionStart = 0
            override val selectionEnd = 0
            override fun performPaste() = true
            override fun performSetText(newText: String) = true
        }
        val pwRes = injector.inject("secret-text", targetNode = pwNode, clipboardOnlyMode = false)
        assertEquals(InjectionMethod.BLOCKED_SENSITIVE, pwRes.method)
    }
}
