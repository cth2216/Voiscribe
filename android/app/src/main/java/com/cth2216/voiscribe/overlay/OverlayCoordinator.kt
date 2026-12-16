package com.cth2216.voiscribe.overlay

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import com.cth2216.voiscribe.VoiscribeAppContainer
import com.cth2216.voiscribe.audio.AudioRecorderManager
import com.cth2216.voiscribe.audio.RecordingOutcome
import com.cth2216.voiscribe.budget.BudgetExceededException
import com.cth2216.voiscribe.injector.AccessibilityNodeInfoAdapter
import com.cth2216.voiscribe.injector.AccessibilityTextInjector
import com.cth2216.voiscribe.injector.AndroidClipboardAdapter
import com.cth2216.voiscribe.providers.DictationPipeline
import com.cth2216.voiscribe.providers.GeminiPolisherProvider
import com.cth2216.voiscribe.providers.GeminiSttProvider
import com.cth2216.voiscribe.providers.ProviderException
import com.cth2216.voiscribe.storage.OverlayDisplayMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed class DictationPhase {
    data object Idle : DictationPhase()
    data class Recording(val elapsedSec: Int = 0, val countdownSec: Int? = null) : DictationPhase()
    data class Processing(val stage: String = "음성 인식 중...") : DictationPhase()
    data class Done(val summary: String = "입력 완료") : DictationPhase()
    data class Error(val message: String) : DictationPhase()
}

/**
 * Coordinates Accessibility focus detection, FloatingOverlayService, RecordingForegroundService,
 * Quick Settings Tile, AudioRecorderManager, DictationPipeline, and TextInjector.
 */
object OverlayCoordinator {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _phase = MutableStateFlow<DictationPhase>(DictationPhase.Idle)
    val phase: StateFlow<DictationPhase> = _phase.asStateFlow()

    private val _overlayVisible = MutableStateFlow(false)
    val overlayVisible: StateFlow<Boolean> = _overlayVisible.asStateFlow()

    private val _manualOverlayOverride = MutableStateFlow(false)
    val manualOverlayOverride: StateFlow<Boolean> = _manualOverlayOverride.asStateFlow()

    private val _lastFocusedPackage = MutableStateFlow<String?>(null)
    val lastFocusedPackage: StateFlow<String?> = _lastFocusedPackage.asStateFlow()

    private var hideDebounceJob: Job? = null
    private var resetStatusJob: Job? = null
    private var recorder: AudioRecorderManager? = null

    val isBusy: Boolean
        get() = _phase.value is DictationPhase.Recording || _phase.value is DictationPhase.Processing

    fun onEditableFocusGained(context: Context, packageName: String?) {
        hideDebounceJob?.cancel()
        _lastFocusedPackage.value = packageName
        showOverlay(context)
    }

    /**
     * Hides overlay after 0.5s debounce on blur, NEVER hiding while recording or processing.
     */
    fun onEditableFocusLost(context: Context, immediateForSensitive: Boolean = false) {
        if (isBusy) return
        hideDebounceJob?.cancel()
        scope.launch {
            val container = VoiscribeAppContainer.get(context)
            val settings = container.settingsRepository.current()
            if (!immediateForSensitive &&
                (settings.overlayDisplayMode == OverlayDisplayMode.ALWAYS_VISIBLE || _manualOverlayOverride.value)
            ) {
                return@launch
            }
            if (immediateForSensitive) {
                hideOverlay(context)
            } else {
                hideDebounceJob = scope.launch {
                    delay(500L)
                    if (!isBusy) {
                        hideOverlay(context)
                    }
                }
            }
        }
    }

    fun toggleManualOverlay(context: Context): Boolean {
        val next = !_overlayVisible.value
        _manualOverlayOverride.value = next
        if (next) {
            showOverlay(context)
        } else if (!isBusy) {
            hideOverlay(context)
        }
        return _overlayVisible.value
    }

    fun syncOverlayWithSettings(context: Context) {
        scope.launch {
            val settings = VoiscribeAppContainer.get(context).settingsRepository.current()
            if (settings.overlayDisplayMode == OverlayDisplayMode.ALWAYS_VISIBLE) {
                showOverlay(context)
            } else if (!isBusy && !_manualOverlayOverride.value) {
                hideOverlay(context)
            }
        }
    }

    fun showOverlay(context: Context) {
        if (!Settings.canDrawOverlays(context)) return
        _overlayVisible.value = true
        val intent = Intent(context, FloatingOverlayService::class.java).apply {
            action = FloatingOverlayService.ACTION_SHOW
        }
        context.startService(intent)
    }

    fun hideOverlay(context: Context) {
        if (isBusy) return
        _overlayVisible.value = false
        val intent = Intent(context, FloatingOverlayService::class.java).apply {
            action = FloatingOverlayService.ACTION_HIDE
        }
        context.startService(intent)
    }

    fun onOverlayTap(context: Context) {
        when (_phase.value) {
            is DictationPhase.Recording -> stopAndProcessRecording(context)
            is DictationPhase.Processing -> Unit
            else -> startRecording(context)
        }
    }

    fun onOverlayLongPress(context: Context) {
        if (_phase.value is DictationPhase.Recording) {
            cancelRecording(context)
        }
    }

    fun startRecording(context: Context) {
        if (isBusy) return
        val appContext = context.applicationContext
        val container = VoiscribeAppContainer.get(appContext)

        scope.launch {
            val apiKey = container.secretVault.getGeminiApiKey()
            if (apiKey.isNullOrBlank()) {
                showTemporaryError(appContext, "설정에서 Gemini API 키를 먼저 입력해 주세요.")
                return@launch
            }
            val settings = container.settingsRepository.current()
            val mgr = recorder ?: AudioRecorderManager(appContext).also { recorder = it }

            startMicForegroundService(appContext)
            _phase.value = DictationPhase.Recording(elapsedSec = 0, countdownSec = null)

            val started = mgr.start(
                scope = scope,
                maxRecordingSec = settings.maxRecordingSec,
                onTick = { elapsed, countdown ->
                    _phase.value = DictationPhase.Recording(elapsedSec = elapsed, countdownSec = countdown)
                },
                onMaxDurationReached = {
                    scope.launch { stopAndProcessRecording(appContext) }
                },
            )
            if (started.isFailure) {
                stopMicForegroundService(appContext)
                showTemporaryError(appContext, "마이크 녹음을 시작할 수 없습니다. 마이크 권한을 확인해 주세요.")
            }
        }
    }

    fun cancelRecording(context: Context) {
        val appContext = context.applicationContext
        recorder?.cancel()
        stopMicForegroundService(appContext)
        _phase.value = DictationPhase.Idle
        showToast(appContext, "녹음이 취소되었습니다.")
    }

    fun stopAndProcessRecording(context: Context) {
        if (_phase.value !is DictationPhase.Recording) return
        val appContext = context.applicationContext
        val mgr = recorder ?: return

        val outcome = mgr.stopAndRead()
        stopMicForegroundService(appContext)

        when (outcome) {
            is RecordingOutcome.SkippedSilent -> {
                showTemporaryError(appContext, outcome.reason)
            }
            is RecordingOutcome.Error -> {
                showTemporaryError(appContext, outcome.message)
            }
            is RecordingOutcome.Recorded -> {
                processAudio(appContext, outcome.audioBytes, outcome.durationSec, outcome.mimeType)
            }
        }
    }

    private fun processAudio(
        appContext: Context,
        audioBytes: ByteArray,
        durationSec: Double,
        mimeType: String,
    ) {
        val container = VoiscribeAppContainer.get(appContext)
        _phase.value = DictationPhase.Processing("음성 인식 및 교정 중...")

        scope.launch(Dispatchers.IO) {
            try {
                val apiKey = container.secretVault.getGeminiApiKey()
                    ?: throw ProviderException.MissingApiKey()
                val settings = container.settingsRepository.current()
                val pipeline = DictationPipeline(
                    sttProvider = GeminiSttProvider(apiKey),
                    polisherProvider = GeminiPolisherProvider(apiKey),
                    dictionaryStore = container.dictionaryStore,
                    usageHistoryStore = container.usageHistoryStore,
                )

                val result = pipeline.execute(
                    audioBytes = audioBytes,
                    mimeType = mimeType,
                    audioDurationSec = durationSec,
                    settings = settings,
                    targetApp = _lastFocusedPackage.value,
                )

                val injector = AccessibilityTextInjector(AndroidClipboardAdapter(appContext))
                val targetNode = VoiscribeAccessibilityService.currentEditableNode()
                val injectionResult = injector.inject(
                    text = result.finalText,
                    targetNode = targetNode?.let { AccessibilityNodeInfoAdapter(it) },
                    clipboardOnlyMode = settings.clipboardOnlyMode,
                    blockedPackages = settings.blockedPackages,
                )

                val toastMsg = injectionResult.userMessage ?: result.warningMessage
                if (!toastMsg.isNullOrBlank()) {
                    showToast(appContext, toastMsg)
                }

                // Trigger offline-first background Tailscale sync without delaying user input
                container.triggerBackgroundSync()

                resetStatusJob?.cancel()
                _phase.value = DictationPhase.Done(if (injectionResult.injectedIntoField) "입력 완료" else "복사 완료")
                resetStatusJob = scope.launch {
                    delay(900L)
                    _phase.value = DictationPhase.Idle
                }
            } catch (e: BudgetExceededException) {
                showTemporaryError(appContext, e.message ?: "월간 예산 한도에 도달했습니다.")
            } catch (e: ProviderException) {
                showTemporaryError(appContext, e.message)
            } catch (_: Exception) {
                showTemporaryError(appContext, "음성 변환 중 오류가 발생했습니다.")
            }
        }
    }

    private fun showTemporaryError(context: Context, message: String) {
        resetStatusJob?.cancel()
        _phase.value = DictationPhase.Error(message)
        showToast(context, message)
        resetStatusJob = scope.launch {
            delay(3500L)
            if (_phase.value is DictationPhase.Error) {
                _phase.value = DictationPhase.Idle
            }
        }
    }

    private fun showToast(context: Context, message: String) {
        mainHandler.post {
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun startMicForegroundService(context: Context) {
        val intent = Intent(context, RecordingForegroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }

    private fun stopMicForegroundService(context: Context) {
        context.stopService(Intent(context, RecordingForegroundService::class.java))
    }
}
