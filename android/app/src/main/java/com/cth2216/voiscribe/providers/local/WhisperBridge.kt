package com.cth2216.voiscribe.providers.local

/** JNI bridge to whisper.cpp (`libvoiscribe_whisper.so`). */
class WhisperBridge(modelPath: String) : LocalSttEngine {
    private var handle: Long

    init {
        System.loadLibrary("voiscribe_whisper")
        handle = nativeLoad(modelPath)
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
        String(nativeTranscribe(handle, pcm, prompt.toByteArray(Charsets.UTF_8)), Charsets.UTF_8)

    @Synchronized
    override fun close() {
        if (handle != 0L) nativeFree(handle)
        handle = 0L
    }

    private external fun nativeLoad(modelPath: String): Long
    private external fun nativeTranscribe(handle: Long, pcm: FloatArray, prompt: ByteArray): ByteArray
    private external fun nativeSetCancel(handle: Long, cancel: Boolean)
    private external fun nativeFree(handle: Long)
}
