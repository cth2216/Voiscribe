package com.cth2216.voiscribe.providers.local

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal fun loadNativeEngine(model: LocalModel, dir: File): LocalSttEngine {
    verifyInstalledFiles(model, dir)
    fun path(role: String) = File(dir, model.files.first { it.role == role }.fileName).absolutePath
    return when (model.engine) {
        "tinyasr" -> TinyAsrBridge(path("model"), path("vad"))
        "whisper" -> WhisperBridge(path("model"))
        else -> error("Unknown engine: ${model.engine}")
    }
}

/** JNI bridge to tinyasr (`libvoiscribe_tinyasr.so`). */
class TinyAsrBridge(asrPath: String, vadPath: String) : LocalSttEngine {
    private var handle: Long

    init {
        System.loadLibrary("voiscribe_tinyasr")
        handle = nativeLoad(asrPath, vadPath)
    }

    @Synchronized
    override fun resetCancel() {
        if (handle != 0L) nativeSetCancel(handle, false)
    }

    @Synchronized
    override fun cancel() {
        if (handle != 0L) nativeSetCancel(handle, true)
    }

    // Not synchronized, so cancel() can interrupt; LocalSttRuntime never closes during a run.
    override fun transcribe(pcm: FloatArray, prompt: String): String =
        parseSegments(String(nativeTranscribe(handle, pcm), Charsets.UTF_8))

    @Synchronized
    override fun close() {
        if (handle != 0L) nativeFree(handle)
        handle = 0L
    }

    private external fun nativeLoad(asrPath: String, vadPath: String): Long
    private external fun nativeTranscribe(handle: Long, pcm: FloatArray): ByteArray
    private external fun nativeSetCancel(handle: Long, cancel: Boolean)
    private external fun nativeFree(handle: Long)

    companion object {
        /**
         * tinyasr emits one JSON array of `{text,start,end,join?}` per line. `join: true` marks a piece written
         * without a space before it, which is how Korean syllables of one word arrive.
         */
        fun parseSegments(lines: String): String = buildString {
            lines.lineSequence()
                .filter { it.isNotBlank() }
                .flatMap { Json.parseToJsonElement(it).jsonArray }
                .map { it.jsonObject }
                .forEach { word ->
                    val text = word["text"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                    if (text.isEmpty()) return@forEach
                    if (isNotEmpty() && word["join"]?.jsonPrimitive?.booleanOrNull != true) append(' ')
                    append(text)
                }
        }
    }
}
