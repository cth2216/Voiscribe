package com.cth2216.voiscribe.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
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
    private var pcm: PcmCapture? = null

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
        /** On-device STT: capture raw PCM in RAM, never touching disk. */
        rawPcm: Boolean = false,
    ): Result<Unit> {
        if (isRecording) return Result.failure(IllegalStateException("이미 녹음 중입니다."))
        val safeMaxSec = maxRecordingSec.coerceIn(30, 600)
        val file = File(
            context.cacheDir,
            "${AudioSafetyRules.CACHE_FILE_PREFIX}${UUID.randomUUID()}${AudioSafetyRules.CACHE_FILE_SUFFIX}",
        )

        fun startMonitor() {
            startedAtMs = System.currentTimeMillis()
            peakAmplitude = 0
            isRecording = true

            monitorJob?.cancel()
            monitorJob = scope.launch(Dispatchers.Default) {
                val vadTracker = if (vadAutoStopEnabled) VadSilenceTracker(vadSilenceSecs) else null
                var lastTickMs = System.currentTimeMillis()

                while (isActive && isRecording) {
                    val amp = runCatching {
                        pcm?.takeAmplitude() ?: recorder?.maxAmplitude ?: 0
                    }.getOrDefault(0)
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
        }

        if (rawPcm) {
            return runCatching {
                // A few seconds past the limit absorbs a late stop without unbounded growth.
                pcm = PcmCapture.start((safeMaxSec + 5) * PcmCapture.BYTES_PER_SEC)
                startMonitor()
            }.onFailure {
                cleanupRecorderAndFile()
            }
        }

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

            startMonitor()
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

        pcm?.let { capture ->
            pcm = null
            isRecording = false
            val tailAmp = capture.takeAmplitude()
            val bytes = capture.stop()
            return if (AudioSafetyRules.shouldSkipAsSilent(durationSec, max(maxAmp, tailAmp)) || bytes.isEmpty()) {
                bytes.fill(0)
                RecordingOutcome.SkippedSilent()
            } else {
                RecordingOutcome.Recorded(audioBytes = bytes, durationSec = durationSec, mimeType = PcmCapture.MIME_TYPE)
            }
        }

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
        pcm?.let { it.stop().fill(0) }
        pcm = null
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

/** 16 kHz mono PCM16 (little-endian) capture held only in memory. */
class PcmCapture private constructor(private val record: AudioRecord, private val maxBytes: Int) {
    private val chunks = mutableListOf<ByteArray>()
    private var size = 0
    private var amplitude = 0

    @Volatile
    private var running = true

    private val reader = Thread {
        val buffer = ByteArray(3200)
        while (running) {
            val read = record.read(buffer, 0, buffer.size)
            if (read <= 0) break
            var peak = 0
            var i = 0
            while (i + 1 < read) {
                val sample = (buffer[i].toInt() and 0xFF) or (buffer[i + 1].toInt() shl 8)
                peak = max(peak, kotlin.math.abs(sample))
                i += 2
            }
            synchronized(chunks) {
                amplitude = max(amplitude, peak)
                if (size + read <= maxBytes) {
                    chunks.add(buffer.copyOf(read))
                    size += read
                }
            }
        }
        buffer.fill(0)
    }

    /** Peak since the previous call, like MediaRecorder.getMaxAmplitude(). */
    fun takeAmplitude(): Int = synchronized(chunks) { amplitude.also { amplitude = 0 } }

    fun stop(): ByteArray {
        running = false
        runCatching { record.stop() }
        runCatching { reader.join(1_000) }
        record.release()
        return synchronized(chunks) {
            val out = ByteArray(size)
            var offset = 0
            for (chunk in chunks) {
                chunk.copyInto(out, offset)
                offset += chunk.size
                chunk.fill(0)
            }
            chunks.clear()
            size = 0
            out
        }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val BYTES_PER_SEC = SAMPLE_RATE * 2
        const val MIME_TYPE = "audio/pcm"

        @SuppressLint("MissingPermission") // OverlayCoordinator checks RECORD_AUDIO before recording.
        fun start(maxBytes: Int): PcmCapture {
            val minBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            check(minBuffer > 0) { "AudioRecord is unavailable" }
            val record = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                max(minBuffer * 2, BYTES_PER_SEC),
            )
            try {
                check(record.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord init failed" }
                record.startRecording()
                check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Microphone is busy" }
            } catch (e: Exception) {
                record.release()
                throw e
            }
            return PcmCapture(record, maxBytes).also { it.reader.start() }
        }
    }
}
