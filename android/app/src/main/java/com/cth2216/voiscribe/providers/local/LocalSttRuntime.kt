package com.cth2216.voiscribe.providers.local

import com.cth2216.voiscribe.providers.ProviderException
import com.cth2216.voiscribe.providers.SttProvider
import com.cth2216.voiscribe.providers.SttRequest
import com.cth2216.voiscribe.providers.SttResult
import com.cth2216.voiscribe.providers.TokenUsage
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A loaded native model. [cancel] and [close] may be called from any thread. */
interface LocalSttEngine : AutoCloseable {
    fun resetCancel()
    fun cancel()
    fun transcribe(pcm: FloatArray, prompt: String): String
}

/**
 * Owns the single loaded model: loads on first use, unloads after [idleMillis] or on [unload].
 * Native calls run on one dedicated thread, which the engines may pin to the big cores.
 */
class LocalSttRuntime(
    private val load: (LocalModel, File) -> LocalSttEngine = ::loadNativeEngine,
    private val idleMillis: Long = 5 * 60_000L,
    dispatcher: CoroutineDispatcher = Executors.newSingleThreadExecutor { Thread(it, "voiscribe-stt") }
        .asCoroutineDispatcher(),
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val mutex = Mutex()
    private var engine: LocalSttEngine? = null
    private var engineModelId: String? = null
    private var idleJob: Job? = null

    suspend fun transcribe(model: LocalModel, dir: File, pcm: FloatArray, prompt: String): String {
        val running = AtomicReference<LocalSttEngine?>()
        val work = scope.async {
            mutex.withLock {
                idleJob?.cancel()
                if (engineModelId != model.id) {
                    release()
                    engine = load(model, dir)
                    engineModelId = model.id
                }
                val current = engine!!
                current.resetCancel()
                running.set(current)
                try {
                    ensureActive()
                    current.transcribe(pcm, prompt)
                } finally {
                    running.set(null)
                    idleJob = scope.launch {
                        delay(idleMillis)
                        unloadNow()
                    }
                }
            }
        }
        try {
            return work.await()
        } catch (e: CancellationException) {
            work.cancel()
            running.get()?.cancel()
            throw e
        }
    }

    /** Frees the model now, or right after the running transcription. */
    fun unload() {
        scope.launch { unloadNow() }
    }

    suspend fun unloadNow() {
        mutex.withLock { release() }
    }

    private fun release() {
        engine?.close()
        engine = null
        engineModelId = null
    }
}

class LocalSttProvider(
    private val runtime: LocalSttRuntime,
    private val models: LocalModelManager,
    private val modelId: String,
) : SttProvider {
    override val pricingModelId: String = "local/$modelId"
    override val isFree: Boolean = true

    override suspend fun transcribe(request: SttRequest): SttResult {
        if (request.mimeType != "audio/pcm") {
            throw ProviderException.Invalid("로컬 인식은 PCM 녹음만 지원합니다. 다시 녹음해 주세요.")
        }
        if (!models.isInstalled(modelId)) {
            throw ProviderException.Invalid("음성 인식 모델이 설치되지 않았습니다. 앱에서 모델을 설치해 주세요.")
        }
        val startedNs = System.nanoTime()
        val pcm = pcm16ToFloat(request.audioBytes)
        val text = try {
            runtime.transcribe(
                models.model(modelId),
                models.modelDir(modelId),
                pcm,
                request.customVocabulary.joinToString(", ").take(600),
            ).trim()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // UnsatisfiedLinkError and OutOfMemoryError are Errors; both must surface as a message, not a crash.
            throw ProviderException.Invalid("로컬 음성 인식에 실패했습니다: ${e.message ?: e.javaClass.simpleName}")
        }
        if (text.isEmpty()) throw ProviderException.EmptyResponse()
        return SttResult(text, TokenUsage(), (System.nanoTime() - startedNs) / 1_000_000L)
    }

    companion object {
        /** Little-endian PCM16 to [-1, 1] floats, padded to the 1.1 s whisper.cpp needs to decode anything. */
        fun pcm16ToFloat(bytes: ByteArray): FloatArray {
            val samples = bytes.size / 2
            val out = FloatArray(maxOf(samples, 17_600))
            for (i in 0 until samples) {
                val value = (bytes[2 * i].toInt() and 0xFF) or (bytes[2 * i + 1].toInt() shl 8)
                out[i] = value / 32768f
            }
            return out
        }
    }
}
