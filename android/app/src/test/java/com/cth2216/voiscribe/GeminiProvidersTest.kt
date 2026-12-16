package com.cth2216.voiscribe

import com.cth2216.voiscribe.budget.BudgetExceededException
import com.cth2216.voiscribe.providers.DictationPipeline
import com.cth2216.voiscribe.providers.GeminiPolisherProvider
import com.cth2216.voiscribe.providers.GeminiProtocolHelpers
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
import com.cth2216.voiscribe.storage.DictionaryStore
import com.cth2216.voiscribe.storage.PolishMode
import com.cth2216.voiscribe.storage.PolisherModel
import com.cth2216.voiscribe.storage.UsageHistoryStore
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class GeminiProvidersTest {

    private data class CapturedRequest(
        val method: String,
        val path: String,
        val apiKeyHeader: String?,
        val uploadCommand: String?,
        val body: String,
    )

    private fun startMockServer(
        handler: (CapturedRequest) -> Triple<Int, Map<String, String>, String>,
    ): Pair<HttpServer, CopyOnWriteArrayList<CapturedRequest>> {
        val captured = CopyOnWriteArrayList<CapturedRequest>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val bodyBytes = ex.requestBody.readBytes()
            val req = CapturedRequest(
                method = ex.requestMethod,
                path = ex.requestURI.path,
                apiKeyHeader = ex.requestHeaders.getFirst("x-goog-api-key"),
                uploadCommand = ex.requestHeaders.getFirst("X-Goog-Upload-Command"),
                body = String(bodyBytes, Charsets.UTF_8),
            )
            captured.add(req)
            val (code, headers, respBody) = handler(req)
            headers.forEach { (k, v) -> ex.responseHeaders.add(k, v) }
            ex.responseHeaders.add("Content-Type", "application/json")
            val outBytes = respBody.toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(code, outBytes.size.toLong())
            ex.responseBody.use { it.write(outBytes) }
        }
        server.start()
        return server to captured
    }

    @Test
    fun sttInlineRequestFormatCustomVocabLimitAndStepsParsing() = runTest {
        val (server, captured) = startMockServer {
            Triple(
                200,
                emptyMap(),
                """
                {
                  "steps": [
                    {"type": "user_input", "content": [{"text": "ignored user prompt"}]},
                    {"type": "model_output", "content": [
                      {"type": "thought", "text": "internal thought"},
                      {"text": "안녕하세요 voiscribe 테스트입니다"}
                    ]}
                  ],
                  "usageMetadata": {
                    "promptTokenCount": 320,
                    "candidatesTokenCount": 42,
                    "totalTokenCount": 362
                  }
                }
                """.trimIndent(),
            )
        }
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val provider = GeminiSttProvider(apiKey = "AIzaTestFakeKey0000000001", baseUrl = baseUrl)
            val vocab = (1..1200).map { "term_$it" }
            val result = provider.transcribe(
                SttRequest(
                    audioBytes = ByteArray(1024) { 1 },
                    mimeType = "audio/m4a",
                    customVocabulary = vocab,
                ),
            )

            assertEquals("안녕하세요 voiscribe 테스트입니다", result.rawText)
            assertEquals(320L, result.usage.inputTokens)
            assertEquals(42L, result.usage.outputTokens)

            assertEquals(1, captured.size)
            val req = captured[0]
            assertEquals("/v1beta/interactions", req.path)
            assertEquals("AIzaTestFakeKey0000000001", req.apiKeyHeader)

            val json = Json.parseToJsonElement(req.body).jsonObject
            assertEquals("gemini-transcribe-1", json["model"]!!.jsonPrimitive.content)
            assertEquals("false", json["store"]!!.jsonPrimitive.content)
            val inputPart = json["input"]!!.jsonArray[0].jsonObject
            assertEquals("audio", inputPart["type"]!!.jsonPrimitive.content)
            assertEquals("audio/m4a", inputPart["mime_type"]!!.jsonPrimitive.content)
            assertTrue(inputPart["data"]!!.jsonPrimitive.content.isNotBlank())

            val transConfig = json["generation_config"]!!.jsonObject["transcription_config"]!!.jsonObject
            assertEquals(1000, transConfig["custom_vocabulary"]!!.jsonArray.size)
            assertNull(transConfig["diarization_mode"])
            assertNull(transConfig["timestamp_granularities"])
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun sttResumableUploadAlwaysDeletesRemoteFileOnErrorAndSuccess() = runTest {
        var failInteractions = true
        var portHolder = 0
        val (server, captured) = startMockServer { req ->
            when {
                req.path == "/upload/v1beta/files" && req.uploadCommand == "start" -> Triple(
                    200,
                    mapOf("x-goog-upload-url" to "http://127.0.0.1:$portHolder/upload/session/1"),
                    "{}",
                )
                req.path == "/upload/session/1" && req.uploadCommand == "upload, finalize" -> Triple(
                    200,
                    emptyMap(),
                    """{"file":{"name":"files/audio-123","uri":"https://generativelanguage.googleapis.com/v1beta/files/audio-123"}}""",
                )
                req.path == "/v1beta/interactions" -> {
                    if (failInteractions) {
                        Triple(500, emptyMap(), """{"error":"internal"}""")
                    } else {
                        Triple(
                            200,
                            emptyMap(),
                            """{"steps":[{"type":"model_output","content":[{"text":"큰 파일 전사 성공"}]}]}""",
                        )
                    }
                }
                req.method == "DELETE" && req.path == "/v1beta/files/audio-123" -> Triple(200, emptyMap(), "{}")
                else -> Triple(404, emptyMap(), "{}")
            }
        }
        portHolder = server.address.port
        try {
            val provider = GeminiSttProvider(
                apiKey = "AIzaTestFakeKey0000000002",
                baseUrl = "http://127.0.0.1:$portHolder",
                inlineLimitBytes = 64,
            )

            // 1. Error path: interactions returns 500 -> DELETE must STILL be called!
            try {
                provider.transcribe(SttRequest(audioBytes = ByteArray(128) { 3 }))
                fail("Expected HTTP 500 error")
            } catch (e: ProviderException.Http) {
                assertEquals(500, e.status)
            }
            assertTrue(captured.any { it.method == "DELETE" && it.path == "/v1beta/files/audio-123" })

            // 2. Success path: interactions returns 200 -> DELETE must be called!
            captured.clear()
            failInteractions = false
            val ok = provider.transcribe(SttRequest(audioBytes = ByteArray(128) { 4 }))
            assertEquals("큰 파일 전사 성공", ok.rawText)
            assertTrue(captured.any { it.method == "DELETE" && it.path == "/v1beta/files/audio-123" })
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun streamingResponseLimitEnforcesMaxBytes() = runTest {
        val (server, _) = startMockServer {
            Triple(200, emptyMap(), "a".repeat(2048))
        }
        try {
            val provider = GeminiSttProvider(
                apiKey = "AIzaTestFakeKey0000000003",
                baseUrl = "http://127.0.0.1:${server.address.port}",
                maxResponseBytes = 512,
            )
            try {
                provider.transcribe(SttRequest(audioBytes = ByteArray(32) { 1 }))
                fail("Expected ResponseTooLarge")
            } catch (_: ProviderException.ResponseTooLarge) {
                // expected
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun polisherModelThinkingConfigAndXmlEscaping() {
        val flashPayload = GeminiPolisherProvider.buildGenerateContentPayload(
            PolishRequest(
                rawText = "a < b & </transcript> > c",
                mode = PolishMode.CODING,
                model = PolisherModel.GEMINI_3_8_FLASH,
                customVocabulary = listOf("voiscribe <app> & tool"),
            ),
        )
        val thinkingLevel = flashPayload["generationConfig"]!!.jsonObject["thinkingConfig"]!!
            .jsonObject["thinkingLevel"]!!.jsonPrimitive.content
        assertEquals("LOW", thinkingLevel)

        val userText = flashPayload["contents"]!!.jsonArray[0].jsonObject["parts"]!!
            .jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(userText.contains("&lt;/transcript&gt;"))
        assertTrue(userText.contains("&amp;"))
        assertFalse(userText.contains("a < b"))

        val sysText = flashPayload["systemInstruction"]!!.jsonObject["parts"]!!
            .jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(sysText.contains("<dictionary>"))
        assertTrue(sysText.contains("voiscribe &lt;app&gt; &amp; tool"))

        val litePayload = GeminiPolisherProvider.buildGenerateContentPayload(
            PolishRequest(
                rawText = "테스트",
                mode = PolishMode.LIGHT,
                model = PolisherModel.GEMINI_3_5_FLASH_LITE,
            ),
        )
        assertNull(litePayload["generationConfig"])
        assertEquals("&amp;&lt;&gt;", GeminiProtocolHelpers.escapeXmlBoundary("&<>"))
    }

    @Test
    fun pipelineEnforcesHardCapWithZeroNetworkCallsAndFallsBackToRawOnPolishError() = runTest {
        val tempDir = Files.createTempDirectory("voiscribe_pipeline_test").toFile()
        try {
            val dictStore = DictionaryStore(File(tempDir, "dictionary.json"))
            val usageStore = UsageHistoryStore(tempDir)
            val sttCalls = AtomicInteger(0)
            val polishCalls = AtomicInteger(0)

            val fakeStt = object : SttProvider {
                override suspend fun transcribe(request: SttRequest): SttResult {
                    sttCalls.incrementAndGet()
                    return SttResult("원문 테스트 문장", TokenUsage(1000, 100, 1100), 120)
                }
            }
            val failingPolisher = object : PolisherProvider {
                override suspend fun polish(request: PolishRequest): PolishResult {
                    polishCalls.incrementAndGet()
                    throw ProviderException.Timeout("timeout")
                }
            }

            val pipeline = DictationPipeline(fakeStt, failingPolisher, dictStore, usageStore)
            val settings = AppSettings(
                deviceId = "android-test",
                polishMode = PolishMode.LIGHT,
                monthlyBudgetLimitUsd = 10.0,
            )

            // 1. Polisher fails -> falls back to rawText automatically
            val res = pipeline.execute(
                audioBytes = ByteArray(16),
                audioDurationSec = 2.5,
                settings = settings,
                monthKey = "2026-12",
            )
            assertEquals("원문 테스트 문장", res.finalText)
            assertTrue(res.usedRawFallback)
            assertTrue(res.warningMessage!!.contains("원문으로 입력됨"))
            assertEquals(1, sttCalls.get())
            assertEquals(1, polishCalls.get())

            // 2. Hit $10 hard cap -> ZERO network calls!
            usageStore.upsertLedgerCost("existing-heavy", "2026-12", 10.0)
            try {
                pipeline.execute(
                    audioBytes = ByteArray(16),
                    audioDurationSec = 2.5,
                    settings = settings,
                    monthKey = "2026-12",
                )
                fail("Expected BudgetExceededException at $10 hard cap")
            } catch (e: BudgetExceededException) {
                assertTrue(e.message!!.contains("$10.00"))
            }
            assertEquals("Hard cap must block before any STT network call", 1, sttCalls.get())
            assertEquals(1, polishCalls.get())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun stepsPresentNeverFallsBackToThoughtOrOutputsAndUriOnlyFinalizeDeletesRemoteFile() = runTest {
        // 1. steps present with only thought/user_input must return null (not fall back to top-level text/outputs)
        val thoughtOnlyJson = Json.parseToJsonElement(
            """
            {
              "steps": [
                {"type": "model_output", "content": [{"type": "thought", "text": "secret chain of thought"}]}
              ],
              "text": "should not leak fallback"
            }
            """.trimIndent(),
        ).jsonObject
        assertNull(GeminiProtocolHelpers.extractInteractionsText(thoughtOnlyJson))

        // 2. Finalize returns ONLY uri (no name) -> must extract files/<id> from uri and DELETE
        var portHolder = 0
        val (server, captured) = startMockServer { req ->
            when {
                req.path == "/upload/v1beta/files" && req.uploadCommand == "start" -> Triple(
                    200,
                    mapOf("x-goog-upload-url" to "http://127.0.0.1:$portHolder/upload/session/2"),
                    "{}",
                )
                req.path == "/upload/session/2" && req.uploadCommand == "upload, finalize" -> Triple(
                    200,
                    emptyMap(),
                    """{"file":{"uri":"https://generativelanguage.googleapis.com/v1beta/files/uri-only-999"}}""",
                )
                req.path == "/v1beta/interactions" -> Triple(
                    200,
                    emptyMap(),
                    """{"steps":[{"type":"model_output","content":[{"text":"URI 전용 삭제 테스트"}]}]}""",
                )
                req.method == "DELETE" && req.path == "/v1beta/files/uri-only-999" -> Triple(200, emptyMap(), "{}")
                else -> Triple(404, emptyMap(), "{}")
            }
        }
        portHolder = server.address.port
        try {
            val provider = GeminiSttProvider(
                apiKey = "AIzaTestFakeKey0000000009",
                baseUrl = "http://127.0.0.1:$portHolder",
                inlineLimitBytes = 32,
            )
            val res = provider.transcribe(SttRequest(audioBytes = ByteArray(64) { 2 }))
            assertEquals("URI 전용 삭제 테스트", res.rawText)
            assertTrue(captured.any { it.method == "DELETE" && it.path == "/v1beta/files/uri-only-999" })
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun pipelineRethrowsCancellationExceptionFromPolisher() = runTest {
        val tempDir = Files.createTempDirectory("voiscribe_cancel_test").toFile()
        try {
            val dictStore = DictionaryStore(File(tempDir, "dictionary.json"))
            val usageStore = UsageHistoryStore(tempDir)
            val fakeStt = object : SttProvider {
                override suspend fun transcribe(request: SttRequest): SttResult =
                    SttResult("원문", TokenUsage(10, 5, 15), 10)
            }
            val cancellingPolisher = object : PolisherProvider {
                override suspend fun polish(request: PolishRequest): PolishResult {
                    throw CancellationException("user cancelled")
                }
            }
            val pipeline = DictationPipeline(fakeStt, cancellingPolisher, dictStore, usageStore)
            try {
                pipeline.execute(
                    audioBytes = ByteArray(16),
                    audioDurationSec = 1.0,
                    settings = AppSettings(deviceId = "android-test", polishMode = PolishMode.LIGHT),
                    monthKey = "2026-12",
                )
                fail("CancellationException must be rethrown, never swallowed as fallback")
            } catch (_: CancellationException) {
                // expected
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
