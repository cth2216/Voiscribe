package com.cth2216.voiscribe.audio

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import kotlin.math.max
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

sealed class RecordingOutcome {
    data class Recorded(
        val audioBytes: ByteArray,
        val durationSec: Double,
        val mimeType: String = "audio/m4a",
    ) : RecordingOutcome()

    data class SkippedSilent(
        val reason: String = "음성이 감지되지 않았습니다",
    ) : RecordingOutcome()

    data class Error(val message: String) : RecordingOutcome()
}

object AudioSafetyRules {
    const val MIN_DURATION_SEC = 0.4
    const val SILENCE_PEAK_AMPLITUDE_THRESHOLD = 450
    const val COUNTDOWN_WINDOW_SEC = 10
    const val CACHE_FILE_PREFIX = "voiscribe_rec_"
    const val CACHE_FILE_SUFFIX = ".m4a"

    fun shouldSkipAsSilent(durationSec: Double, maxAmplitude: Int): Boolean =
        durationSec < MIN_DURATION_SEC || maxAmplitude < SILENCE_PEAK_AMPLITUDE_THRESHOLD

    fun computeCountdownRemaining(elapsedSec: Int, maxRecordingSec: Int): Int? {
        val remaining = maxRecordingSec - elapsedSec
        return if (remaining in 1..COUNTDOWN_WINDOW_SEC) remaining else null
    }

    /** Securely overwrites audio bytes with zeros and deletes the file immediately. */
    fun secureDeleteFile(file: File?): Boolean {
        if (file == null || !file.exists()) return true
        return runCatching {
            val len = file.length()
            if (len > 0) {
                RandomAccessFile(file, "rw").use { raf ->
                    val zeros = ByteArray(4096)
                    var remaining = len
                    raf.seek(0)
                    while (remaining > 0) {
                        val toWrite = minOf(remaining, zeros.size.toLong()).toInt()
                        raf.write(zeros, 0, toWrite)
                        remaining -= toWrite
                    }
                    raf.fd.sync()
                }
            }
            file.delete()
        }.getOrElse {
            file.delete()
        }
    }

    /** Purges any orphaned recording cache files on app startup so zero audio files ever remain. */
    fun purgeOrphanedRecordings(cacheDir: File): Int {
        val files = cacheDir.listFiles { f ->
            f.isFile && f.name.startsWith(CACHE_FILE_PREFIX) && f.name.endsWith(CACHE_FILE_SUFFIX)
        } ?: return 0
        var removed = 0
        for (f in files) {
            if (secureDeleteFile(f)) removed++
        }
        return removed
    }
}

/**
 * Records 16kHz mono AAC 32kbps (.m4a) into app cache, monitors amplitude + max duration
 * (with 10-second countdown), and immediately overwrites/deletes the temp file on stop/cancel/error.
 */
/**
 * Pure VAD silence tracker requiring minimum cumulative speech (250ms)
 * before arming silence auto-stop, preventing single-tick noise false triggers.
 */
class VadSilenceTracker(silenceSecs: Float) {
    private val silenceThresholdMs: Long = (silenceSecs.coerceIn(0.8f, 5.0f) * 1000f).toLong()
    private var cumulativeSpeechMs: Long = 0L
    private var silenceMs: Long = 0L

    fun update(amplitude: Int, dtMs: Long): Boolean {
        if (amplitude >= SPEECH_THRESHOLD) {
            cumulativeSpeechMs += dtMs.coerceAtLeast(0L)
            silenceMs = 0L
            return false
        }
        if (cumulativeSpeechMs >= MIN_CUMULATIVE_SPEECH_MS) {
            silenceMs += dtMs.coerceAtLeast(0L)
            return silenceMs >= silenceThresholdMs
        }
        cumulativeSpeechMs = 0L
        silenceMs = 0L
        return false
    }

    companion object {
        const val SPEECH_THRESHOLD = 700
        const val MIN_CUMULATIVE_SPEECH_MS = 250L
    }
}

class AudioRecorderManager(private val context: Context) {
    private var recorder: MediaRecorder? = null
    private var outputFile: File? = null
    private var startedAtMs: Long = 0L
    private var peakAmplitude: Int = 0
    private var monitorJob: Job? = null

    @Volatile
    var isRecording: Boolean = false
        private set

    fun start(
        scope: CoroutineScope,
        sessionId: Long,
        maxRecordingSec: Int,
        vadAutoStopEnabled: Boolean = false,
        vadSilenceSecs: Float = 1.8f,
        onTick: (elapsedSec: Int, countdownSec: Int?) -> Unit,
        onMaxDurationReached: (Long) -> Unit,
    ): Result<Unit> {
        if (isRecording) return Result.failure(IllegalStateException("이미 녹음 중입니다."))
        val safeMaxSec = maxRecordingSec.coerceIn(30, 600)
        val file = File(
            context.cacheDir,
            "${AudioSafetyRules.CACHE_FILE_PREFIX}${UUID.randomUUID()}${AudioSafetyRules.CACHE_FILE_SUFFIX}",
        )

        return runCatching {
            val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            // Register recorder and temp file BEFORE prepare()/start() so any failure cleans up both.
            recorder = mr
            outputFile = file

            mr.setAudioSource(MediaRecorder.AudioSource.MIC)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            mr.setAudioSamplingRate(16_000)
            mr.setAudioChannels(1)
            mr.setAudioEncodingBitRate(32_000)
            mr.setOutputFile(file.absolutePath)
            mr.prepare()
            mr.start()

            startedAtMs = System.currentTimeMillis()
            peakAmplitude = 0
            isRecording = true

            monitorJob?.cancel()
            monitorJob = scope.launch(Dispatchers.Default) {
                val vadTracker = if (vadAutoStopEnabled) VadSilenceTracker(vadSilenceSecs) else null
                var lastTickMs = System.currentTimeMillis()

                while (isActive && isRecording) {
                    val amp = runCatching { recorder?.maxAmplitude ?: 0 }.getOrDefault(0)
                    peakAmplitude = max(peakAmplitude, amp)
                    val now = System.currentTimeMillis()
                    val dtMs = (now - lastTickMs).coerceAtLeast(0L)
                    lastTickMs = now
                    val elapsedSec = ((now - startedAtMs) / 1000L).toInt()
                    val countdown = AudioSafetyRules.computeCountdownRemaining(elapsedSec, safeMaxSec)
                    onTick(elapsedSec, countdown)
                    if (vadTracker != null && vadTracker.update(amp, dtMs)) {
                        onMaxDurationReached(sessionId)
                        break
                    }
                    if (elapsedSec >= safeMaxSec) {
                        onMaxDurationReached(sessionId)
                        break
                    }
                    delay(120L)
                }
            }
        }.onFailure {
            cleanupRecorderAndFile()
        }
    }

    fun stopAndRead(): RecordingOutcome {
        if (!isRecording) return RecordingOutcome.Error("녹음 중이 아닙니다.")
        monitorJob?.cancel()
        monitorJob = null

        val durationSec = ((System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L)) / 1000.0
        val file = outputFile
        val maxAmp = peakAmplitude

        val stopErr = runCatching {
            recorder?.stop()
        }.exceptionOrNull()

        try {
            recorder?.release()
        } catch (_: Exception) {
            // Ignore release errors
        }
        recorder = null
        isRecording = false

        try {
            if (stopErr != null || file == null || !file.exists()) {
                return if (durationSec < AudioSafetyRules.MIN_DURATION_SEC) {
                    RecordingOutcome.SkippedSilent()
                } else {
                    RecordingOutcome.Error("녹음 저장 중 오류가 발생했습니다.")
                }
            }

            if (AudioSafetyRules.shouldSkipAsSilent(durationSec, maxAmp)) {
                return RecordingOutcome.SkippedSilent()
            }

            val bytes = file.readBytes()
            if (bytes.isEmpty()) {
                return RecordingOutcome.SkippedSilent()
            }
            return RecordingOutcome.Recorded(
                audioBytes = bytes,
                durationSec = durationSec,
                mimeType = "audio/m4a",
            )
        } finally {
            AudioSafetyRules.secureDeleteFile(file)
            outputFile = null
        }
    }

    fun cancel() {
        cleanupRecorderAndFile()
    }

    private fun cleanupRecorderAndFile() {
        monitorJob?.cancel()
        monitorJob = null
        val wasRecording = isRecording
        isRecording = false
        if (wasRecording) {
            try {
                recorder?.stop()
            } catch (_: Exception) {
                // Ignore stop failure during cleanup
            }
        }
        try {
            recorder?.release()
        } catch (_: Exception) {
            // Ignore release failure during cleanup
        }
        recorder = null
        AudioSafetyRules.secureDeleteFile(outputFile)
        outputFile = null
    }
}
