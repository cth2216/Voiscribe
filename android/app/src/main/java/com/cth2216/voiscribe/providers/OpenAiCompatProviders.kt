package com.cth2216.voiscribe.providers

import com.cth2216.voiscribe.storage.ReasoningLevel
import com.cth2216.voiscribe.storage.SttApiProvider
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Minimal PCM16 mono WAV reader/writer. */
object Wav {
    private const val HEADER_BYTES = 44

    fun fromPcm16(pcm: ByteArray, sampleRate: Int = 16_000): ByteArray =
        ByteBuffer.allocate(HEADER_BYTES + pcm.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(36 + pcm.size)
            put("WAVEfmt ".toByteArray())
            putInt(16)
            putShort(1)
            putShort(1)
            putInt(sampleRate)
            putInt(sampleRate * 2)
            putShort(2)
            putShort(16)
            put("data".toByteArray())
            putInt(pcm.size)
            put(pcm)
        }.array()

    /** Splits a WAV written by [fromPcm16] into playable WAV files of at most [maxBytes] each. */
    fun split(wav: ByteArray, maxBytes: Int): List<ByteArray>? {
        if (wav.size < HEADER_BYTES || String(wav, 0, 4) != "RIFF" || String(wav, 36, 4) != "data") return null
        val sampleRate = ByteBuffer.wrap(wav, 24, 4).order(ByteOrder.LITTLE_ENDIAN).int
        val chunkPcm = (maxBytes - HEADER_BYTES) and 1.inv()
        require(chunkPcm > 0)
        return (HEADER_BYTES until wav.size step chunkPcm).map { start ->
            fromPcm16(wav.copyOfRange(start, minOf(start + chunkPcm, wav.size)), sampleRate)
        }
    }
}

/** Groq and OpenAI `/audio/transcriptions`. */
class OpenAiCompatibleSttProvider(
    private val provider: SttApiProvider,
    private val apiKey: String,
    private val modelId: String = if (provider == SttApiProvider.GROQ) GROQ_MODEL else "gpt-transcribe",
    baseUrl: String = if (provider == SttApiProvider.GROQ) GROQ_BASE_URL else OPENAI_BASE_URL,
    private val maxUploadBytes: Int = MAX_UPLOAD_BYTES,
    private val client: OkHttpClient = ApiHttp.client(ApiLimits.STT_TIMEOUT_SEC),
) : SttProvider {
    private val url = "${baseUrl.trimEnd('/')}/audio/transcriptions"

    override val pricingModelId: String = "${provider.id}/$modelId"

    init {
        if (apiKey.isBlank()) throw ProviderException.MissingApiKey(provider.label)
    }

    override suspend fun transcribe(request: SttRequest): SttResult {
        val startedNs = System.nanoTime()
        val pcm = request.mimeType == "audio/pcm"
        val audio = if (pcm) Wav.fromPcm16(request.audioBytes) else request.audioBytes
        val mime = if (pcm) "audio/wav" else request.mimeType
        val parts = if (audio.size <= maxUploadBytes) {
            listOf(audio)
        } else {
            // shortcut: only WAV can be split here; m4a stays under 3 MB at the 10 minute recording cap.
            Wav.split(audio, maxUploadBytes)
                ?: throw ProviderException.Invalid("녹음 파일이 업로드 상한(24MB)을 넘어 전송할 수 없습니다.")
        }

        val texts = mutableListOf<String>()
        var inputTokens = 0L
        var outputTokens = 0L
        for (part in parts) {
            val body = ApiHttp.json(client, buildRequest(part, mime, request.customVocabulary), provider.label)
            body["text"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { texts.add(it) }
            val usage = body["usage"] as? JsonObject
            inputTokens += usage?.get("input_tokens")?.jsonPrimitive?.longOrNull ?: 0L
            outputTokens += usage?.get("output_tokens")?.jsonPrimitive?.longOrNull ?: 0L
        }
        if (texts.isEmpty()) throw ProviderException.EmptyResponse()
        return SttResult(
            rawText = texts.joinToString(" "),
            usage = TokenUsage.normalized(inputTokens, outputTokens, null),
            latencyMs = (System.nanoTime() - startedNs) / 1_000_000L,
        )
    }

    private fun buildRequest(audio: ByteArray, mime: String, vocabulary: List<String>): Request {
        val extension = if (mime == "audio/wav") "wav" else "m4a"
        val form = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("model", modelId)
            .addFormDataPart("response_format", "json")
            .addFormDataPart("file", "audio.$extension", audio.toRequestBody(mime.toMediaType()))
        // Whisper reads at most ~224 prompt tokens.
        val prompt = GeminiProtocolHelpers.sanitizeCustomVocabulary(vocabulary).joinToString(", ").take(600)
        if (prompt.isNotEmpty()) form.addFormDataPart("prompt", prompt)
        return Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .post(form.build())
            .build()
    }

    companion object {
        const val GROQ_BASE_URL = "https://api.groq.com/openai/v1"
        const val OPENAI_BASE_URL = "https://api.openai.com/v1"
        const val GROQ_MODEL = "whisper-large-v3-turbo"
        const val MAX_UPLOAD_BYTES = 24 * 1024 * 1024
    }
}

/** URL policy for the user-supplied OpenAI-compatible server. */
object CustomServerUrl {
    private val IPV4 = Regex("""(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})""")

    /** localhost, 127.0.0.1 or a Tailscale CGNAT (100.64.0.0/10) address literal. */
    fun isPrivateHost(host: String): Boolean {
        if (host == "localhost" || host == "127.0.0.1") return true
        val parts = IPV4.matchEntire(host)?.groupValues?.drop(1) ?: return false
        if (parts.any { it.length > 1 && it.startsWith('0') }) return false
        val octets = parts.map { it.toInt() }
        return octets.all { it <= 255 } && octets[0] == 100 && octets[1] in 64..127
    }

    /** Returns the parsed base URL; `http` is accepted only for private hosts. */
    fun parse(baseUrl: String): HttpUrl {
        val url = baseUrl.trim().toHttpUrlOrNull()
            ?: throw ProviderException.Invalid("커스텀 서버 주소 형식이 올바르지 않습니다.")
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null) {
            throw ProviderException.Invalid("커스텀 서버 주소에 계정 정보나 쿼리를 넣을 수 없습니다.")
        }
        if (!url.isHttps && !isPrivateHost(url.host)) {
            throw ProviderException.Invalid("외부 서버는 https:// 주소만 사용할 수 있습니다.")
        }
        return url
    }

    /** `http://host:11434` and `.../v1` both resolve to `.../v1`. */
    fun apiRoot(baseUrl: String): String {
        val url = parse(baseUrl)
        val root = url.toString().trimEnd('/')
        return if (url.encodedPath.all { it == '/' }) "$root/v1" else root
    }
}

/** Sorted, distinct model IDs from `GET {baseUrl}/models`; a blank [apiKey] sends no Authorization header. */
suspend fun fetchCustomModels(
    baseUrl: String,
    apiKey: String,
    maxResponseBytes: Int = ApiLimits.MAX_RESPONSE_BYTES,
): List<String> {
    val root = CustomServerUrl.apiRoot(baseUrl)
    val client = ApiHttp.client(
        ApiLimits.MODEL_LIST_TIMEOUT_SEC,
        directHost = CustomServerUrl.parse(root).host.takeIf(CustomServerUrl::isPrivateHost),
    )
    val request = Request.Builder()
        .url("$root/models")
        .apply { if (apiKey.isNotBlank()) header("Authorization", "Bearer ${apiKey.trim()}") }
        .build()
    val body = try {
        ApiHttp.json(client, request, "커스텀 서버", maxResponseBytes)
    } catch (e: ProviderException.Http) {
        if (e.status != 404) throw e
        throw ProviderException.Http(
            404,
            "모델 목록 주소를 찾을 수 없습니다. Base URL이 /v1로 끝나는지 확인하거나 모델명을 직접 입력해 주세요.",
        )
    }
    val data = body["data"] as? JsonArray ?: throw ProviderException.ParseError()
    return data
        .mapNotNull { ((it as? JsonObject)?.get("id") as? JsonPrimitive)?.takeIf { id -> id.isString }?.contentOrNull?.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .sorted()
}

/** `/chat/completions` for OpenAI and self-hosted compatible servers (Ollama accepts an empty key). */
class OpenAiCompatiblePolisherProvider(
    private val apiKey: String,
    private val modelName: String,
    override val pricingModelId: String,
    baseUrl: String = OpenAiCompatibleSttProvider.OPENAI_BASE_URL,
    override val isFree: Boolean = false,
    private val providerName: String = "OpenAI",
    private val client: OkHttpClient = ApiHttp.client(
        if (isFree) ApiLimits.LOCAL_POLISHER_TIMEOUT_SEC else ApiLimits.POLISHER_TIMEOUT_SEC,
        directHost = if (isFree) CustomServerUrl.parse(baseUrl).host else null,
    ),
) : PolisherProvider {
    private val url = "${baseUrl.trimEnd('/')}/chat/completions"

    override suspend fun polish(request: PolishRequest): PolishResult {
        val startedNs = System.nanoTime()
        val payload = buildJsonObject {
            put("model", modelName)
            put("stream", false)
            // OpenAI and compatible servers call the lowest level "none".
            when (val level = request.reasoningLevel) {
                ReasoningLevel.DEFAULT -> Unit
                ReasoningLevel.MINIMAL -> put("reasoning_effort", "none")
                else -> put("reasoning_effort", level.id)
            }
            put(
                "messages",
                buildJsonArray {
                    add(message("system", PolisherPrompts.system(request)))
                    add(message("user", PolisherPrompts.user(request)))
                },
            )
        }
        val httpRequest = Request.Builder()
            .url(url)
            .apply { if (apiKey.isNotBlank()) header("Authorization", "Bearer $apiKey") }
            .post(payload.toString().toRequestBody(GeminiConstants.JSON_MEDIA_TYPE))
            .build()

        val body = ApiHttp.json(ApiHttp.forReasoning(client, request.reasoningLevel), httpRequest, providerName)
        val choice = (body["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
        val text = ((choice?.get("message") as? JsonObject)?.get("content") as? JsonPrimitive)
            ?.contentOrNull?.trim()
        if (text.isNullOrEmpty()) throw ProviderException.EmptyResponse()
        val usage = body["usage"] as? JsonObject
        return PolishResult(
            polishedText = text,
            usage = TokenUsage.normalized(
                usage?.get("prompt_tokens")?.jsonPrimitive?.longOrNull ?: 0L,
                usage?.get("completion_tokens")?.jsonPrimitive?.longOrNull ?: 0L,
                usage?.get("total_tokens")?.jsonPrimitive?.longOrNull,
            ),
            latencyMs = (System.nanoTime() - startedNs) / 1_000_000L,
        )
    }

    private fun message(role: String, content: String) = buildJsonObject {
        put("role", role)
        put("content", content)
    }
}
