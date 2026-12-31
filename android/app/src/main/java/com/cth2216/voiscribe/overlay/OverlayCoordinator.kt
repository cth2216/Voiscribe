package com.cth2216.voiscribe.overlay

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.cth2216.voiscribe.VoiscribeAppContainer
import com.cth2216.voiscribe.audio.AudioRecorderManager
import com.cth2216.voiscribe.audio.PcmCapture
import com.cth2216.voiscribe.audio.RecordingOutcome
import com.cth2216.voiscribe.budget.BudgetExceededException
import com.cth2216.voiscribe.injector.AccessibilityNodeInfoAdapter
import com.cth2216.voiscribe.injector.AccessibilityTextInjector
import com.cth2216.voiscribe.injector.AndroidClipboardAdapter
import com.cth2216.voiscribe.injector.resolveVerifiedTargetNode
import com.cth2216.voiscribe.providers.DictationPipeline
import com.cth2216.voiscribe.providers.ProviderException
import com.cth2216.voiscribe.providers.CustomEndpointManager
import com.cth2216.voiscribe.providers.ProviderFactory
import com.cth2216.voiscribe.storage.SttBackend
import com.cth2216.voiscribe.security.SensitiveFieldGuard
import com.cth2216.voiscribe.storage.AppSettings
import com.cth2216.voiscribe.storage.OverlayDisplayMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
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

    private val _isSensitiveFocusActive = MutableStateFlow(false)
    val isSensitiveFocusActive: StateFlow<Boolean> = _isSensitiveFocusActive.asStateFlow()

    private var hideDebounceJob: Job? = null
    private var resetStatusJob: Job? = null
    private var clipboardClearJob: Job? = null
    private var recorder: AudioRecorderManager? = null
    private var processingJob: Job? = null
    private var recordingSettings: AppSettings? = null

    @Volatile
    private var recordingStartTarget: FocusTargetSnapshot? = null

    val isBusy: Boolean
        get() = _phase.value is DictationPhase.Recording || _phase.value is DictationPhase.Processing

    fun onSensitiveFocusEntered(context: Context, packageName: String?) {
        _isSensitiveFocusActive.value = true
        _lastFocusedPackage.value = packageName
        if (!isBusy) {
            hideDebounceJob?.cancel()
            hideOverlay(context)
        }
    }

    fun onSensitiveFocusExited(context: Context, packageName: String?) {
        val wasSensitive = _isSensitiveFocusActive.value
        _isSensitiveFocusActive.value = false
        _lastFocusedPackage.value = packageName
        if (wasSensitive) {
            scope.launch {
                val settings = VoiscribeAppContainer.get(context).settingsRepository.current()
                if (!SensitiveFieldGuard.isBlockedPackage(packageName, settings.blockedPackages) &&
                    (settings.overlayDisplayMode == OverlayDisplayMode.ALWAYS_VISIBLE || _manualOverlayOverride.value)
                ) {
                    showOverlayIfAllowed(context, settings.blockedPackages)
                }
            }
        }
    }

    fun onEditableFocusGained(context: Context, packageName: String?) {
        hideDebounceJob?.cancel()
        _lastFocusedPackage.value = packageName
        scope.launch {
            val settings = VoiscribeAppContainer.get(context).settingsRepository.current()
            showOverlayIfAllowed(context, settings.blockedPackages)
        }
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
            if (!immediateForSensitive && !_isSensitiveFocusActive.value &&
                (settings.overlayDisplayMode == OverlayDisplayMode.ALWAYS_VISIBLE || _manualOverlayOverride.value)
            ) {
                return@launch
            }
            if (immediateForSensitive || _isSensitiveFocusActive.value) {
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
            scope.launch {
                val settings = VoiscribeAppContainer.get(context).settingsRepository.current()
                if (!showOverlayIfAllowed(context, settings.blockedPackages)) {
                    showToast(context, "비밀번호·보안 앱에서는 플로팅 아이콘이 차단됩니다.")
                }
            }
        } else if (!isBusy) {
            hideOverlay(context)
        }
        return _overlayVisible.value
    }

    fun syncOverlayWithSettings(context: Context) {
        scope.launch {
            val settings = VoiscribeAppContainer.get(context).settingsRepository.current()
            if (settings.overlayDisplayMode == OverlayDisplayMode.ALWAYS_VISIBLE) {
                showOverlayIfAllowed(context, settings.blockedPackages)
            } else if (!isBusy && !_manualOverlayOverride.value) {
                hideOverlay(context)
            }
        }
    }

    private fun showOverlayIfAllowed(context: Context, blockedPackages: Set<String>): Boolean {
        if (_isSensitiveFocusActive.value ||
            SensitiveFieldGuard.isBlockedPackage(_lastFocusedPackage.value, blockedPackages)
        ) {
            if (!isBusy) hideOverlay(context)
            return false
        }
        if (!Settings.canDrawOverlays(context)) return false
        _overlayVisible.value = true
        val intent = Intent(context, FloatingOverlayService::class.java).apply {
            action = FloatingOverlayService.ACTION_SHOW
        }
        context.startService(intent)
        return true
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
        when (_phase.value) {
            is DictationPhase.Recording -> cancelRecording(context)
            is DictationPhase.Processing -> cancelProcessing(context)
            else -> Unit
        }
    }

    fun cancelProcessing(context: Context) {
        if (_phase.value !is DictationPhase.Processing) return
        val appContext = context.applicationContext
        processingJob?.cancel()
        processingJob = null
        stopMicForegroundService(appContext)
        _phase.value = DictationPhase.Idle
        showToast(appContext, "변환이 취소되었습니다.")
        recheckSensitiveHideAfterIdle(appContext)
    }

    fun onForegroundServiceFailed(context: Context, message: String, sessionId: Long? = null) {
        if (sessionId == null || sessionId <= 0L || sessionId != activeRecordingSessionId) {
            return
        }
        cancelActiveRecordingIfRunning(sessionId)
        showTemporaryError(context.applicationContext, message)
    }

    private var activeRecordingSessionId: Long = 0L

    fun cancelActiveRecordingIfRunning(sessionId: Long) {
        if (sessionId == activeRecordingSessionId && _phase.value is DictationPhase.Recording) {
            activeRecordingSessionId++
            recorder?.cancel()
            recordingStartTarget = null
            _phase.value = DictationPhase.Idle
        }
    }

    fun startRecording(context: Context) {
        if (isBusy) return
        val appContext = context.applicationContext
        val container = VoiscribeAppContainer.get(appContext)

        // Pre-check RECORD_AUDIO before starting Android 14+ microphone foreground service
        val hasMicPerm = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMicPerm) {
            showTemporaryError(appContext, "마이크 권한(RECORD_AUDIO)이 필요합니다. 앱 설정에서 허용해 주세요.")
            return
        }

        scope.launch {
            val settings = container.settingsRepository.current()
            val notReady = ProviderFactory.sttNotReadyReason(settings, container.secretVault, container.localModels)
            if (notReady != null) {
                showTemporaryError(appContext, notReady)
                return@launch
            }
            if (isBusy) return@launch
            if (_isSensitiveFocusActive.value ||
                SensitiveFieldGuard.isBlockedPackage(_lastFocusedPackage.value, settings.blockedPackages)
            ) {
                hideOverlay(appContext)
                showTemporaryError(appContext, "비밀번호·보안 앱에서는 녹음 및 자동 입력이 차단됩니다.")
                return@launch
            }

            recordingStartTarget = VoiscribeAccessibilityService.currentFocusTarget()
            recordingSettings = settings
            val mgr = recorder ?: AudioRecorderManager(appContext).also { recorder = it }

            val sessionId = ++activeRecordingSessionId
            if (!startMicForegroundService(appContext, sessionId)) {
                recordingStartTarget = null
                return@launch
            }
            _phase.value = DictationPhase.Recording(elapsedSec = 0, countdownSec = null)

            val started = mgr.start(
                scope = scope,
                sessionId = sessionId,
                rawPcm = settings.sttBackend == SttBackend.Local,
                maxRecordingSec = settings.maxRecordingSec,
                vadAutoStopEnabled = settings.vadAutoStopEnabled,
                vadSilenceSecs = settings.vadSilenceSecs,
                onTick = { elapsed, countdown ->
                    scope.launch(Dispatchers.Main) {
                        if (sessionId == activeRecordingSessionId && _phase.value is DictationPhase.Recording) {
                            _phase.value = DictationPhase.Recording(elapsedSec = elapsed, countdownSec = countdown)
                        }
                    }
                },
                onMaxDurationReached = { cbSessionId ->
                    scope.launch(Dispatchers.Main) {
                        if (cbSessionId == activeRecordingSessionId && _phase.value is DictationPhase.Recording) {
                            stopAndProcessRecording(appContext)
                        }
                    }
                },
            )
            if (started.isFailure) {
                recordingStartTarget = null
                stopMicForegroundService(appContext)
                showTemporaryError(appContext, "마이크 녹음을 시작할 수 없습니다. 마이크 권한을 확인해 주세요.")
            }
        }
    }

    fun cancelRecording(context: Context) {
        val appContext = context.applicationContext
        recorder?.cancel()
        recordingStartTarget = null
        stopMicForegroundService(appContext)
        _phase.value = DictationPhase.Idle
        showToast(appContext, "녹음이 취소되었습니다.")
        recheckSensitiveHideAfterIdle(appContext)
    }

    fun stopAndProcessRecording(context: Context) {
        if (_phase.value !is DictationPhase.Recording) return
        val appContext = context.applicationContext
        val mgr = recorder ?: return

        val outcome = mgr.stopAndRead()
        // On-device inference keeps the foreground service so the OS does not kill the process mid-run.
        val keepService = outcome is RecordingOutcome.Recorded && outcome.mimeType == PcmCapture.MIME_TYPE
        if (keepService) {
            RecordingForegroundService.showProcessing(appContext)
        } else {
            stopMicForegroundService(appContext)
        }

        when (outcome) {
            is RecordingOutcome.SkippedSilent -> {
                recordingStartTarget = null
                showTemporaryError(appContext, outcome.reason)
                recheckSensitiveHideAfterIdle(appContext)
            }
            is RecordingOutcome.Error -> {
                recordingStartTarget = null
                showTemporaryError(appContext, outcome.message)
                recheckSensitiveHideAfterIdle(appContext)
            }
            is RecordingOutcome.Recorded -> {
                val capturedTarget = recordingStartTarget
                recordingStartTarget = null
                processAudio(appContext, outcome.audioBytes, outcome.durationSec, outcome.mimeType, capturedTarget)
            }
        }
    }

    private fun processAudio(
        appContext: Context,
        audioBytes: ByteArray,
        durationSec: Double,
        mimeType: String,
        capturedTarget: FocusTargetSnapshot?,
    ) {
        val container = VoiscribeAppContainer.get(appContext)
        val capturedSettings = recordingSettings
        val processingLabel = if (capturedSettings?.sttBackend == SttBackend.Local) {
            "로컬 인식 중 · 길게 눌러 취소"
        } else {
            "음성 인식 중..."
        }
        _phase.value = DictationPhase.Processing(processingLabel)

        processingJob = scope.launch(Dispatchers.IO) {
            try {
                val settings = capturedSettings ?: container.settingsRepository.current()
                // Release the service while still Processing, so it cannot stop a newer recording's.
                val result = try {
                    val pipeline = DictationPipeline(
                        sttProvider = ProviderFactory.stt(
                            settings,
                            container.secretVault,
                            container.localModels,
                            container.localSttRuntime,
                        ),
                        polisherProvider = ProviderFactory.polisher(
                            settings,
                            container.secretVault,
                            CustomEndpointManager(container.settingsRepository, container.secretVault),
                        ),
                        dictionaryStore = container.dictionaryStore,
                        usageHistoryStore = container.usageHistoryStore,
                        callRateGuard = container.callRateGuard,
                    )

                    pipeline.execute(
                        audioBytes = audioBytes,
                        mimeType = mimeType,
                        audioDurationSec = durationSec,
                        settings = settings,
                        targetApp = capturedTarget?.packageName ?: _lastFocusedPackage.value,
                    )
                } finally {
                    audioBytes.fill(0)
                    // A cancelled run already stopped the service; a newer recording may own it now.
                    if (isActive) stopMicForegroundService(appContext)
                }

                ensureActive()
                // Immediately notify UI (dashboard + history) even when unpaired/offline
                container.notifyDataChanged()

                val injector = AccessibilityTextInjector(
                    clipboard = AndroidClipboardAdapter(appContext),
                    scheduler = { delayMs, task ->
                        clipboardClearJob?.cancel()
                        clipboardClearJob = scope.launch(Dispatchers.Main.immediate) {
                            delay(delayMs)
                            try {
                                task()
                            } catch (_: Exception) {
                                // Ignore background clipboard access errors on cleanup
                            }
                        }
                    },
                )
                // Fetch editable node ONCE and reuse that exact node after FocusTargetMatcher verification (no TOCTOU)
                val focusedNode = VoiscribeAccessibilityService.currentEditableNode()
                val resolution = resolveVerifiedTargetNode(
                    capturedTarget = capturedTarget,
                    currentNode = focusedNode,
                    snapshotProvider = { VoiscribeAccessibilityService.snapshotOf(it) },
                )
                val targetStillMatches = resolution.targetStillMatches
                val targetNode = resolution.verifiedNode

                val injectionResult = injector.inject(
                    text = result.finalText,
                    targetNode = targetNode?.let { AccessibilityNodeInfoAdapter(it) },
                    clipboardOnlyMode = settings.clipboardOnlyMode || !targetStillMatches,
                    blockedPackages = settings.blockedPackages,
                )

                val toastMsg = if (!injectionResult.injectedIntoField && !injectionResult.copiedToClipboard) {
                    injectionResult.userMessage ?: AccessibilityTextInjector.MSG_COPY_FAILED
                } else if (!targetStillMatches && !settings.clipboardOnlyMode) {
                    "입력 대상 창이 변경되어 클립보드에 복사했습니다 — 붙여넣으세요"
                } else {
                    injectionResult.userMessage ?: result.warningMessage
                }
                if (!toastMsg.isNullOrBlank()) {
                    showToast(appContext, toastMsg)
                }

                // Trigger offline-first background Tailscale sync without delaying user input
                container.triggerBackgroundSync()

                resetStatusJob?.cancel()
                val nextPhase = when {
                    injectionResult.injectedIntoField -> DictationPhase.Done("입력 완료")
                    injectionResult.copiedToClipboard -> DictationPhase.Done("복사 완료")
                    else -> DictationPhase.Error(toastMsg ?: AccessibilityTextInjector.MSG_COPY_FAILED)
                }
                _phase.value = nextPhase
                val resetDelayMs = if (nextPhase is DictationPhase.Error) 3500L else 900L
                resetStatusJob = scope.launch {
                    delay(resetDelayMs)
                    _phase.value = DictationPhase.Idle
                    recheckSensitiveHideAfterIdle(appContext)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: BudgetExceededException) {
                showTemporaryError(appContext, e.message ?: "월간 예산 한도에 도달했습니다.")
                recheckSensitiveHideAfterIdle(appContext)
            } catch (e: ProviderException) {
                showTemporaryError(appContext, e.message)
                recheckSensitiveHideAfterIdle(appContext)
            } catch (_: Exception) {
                showTemporaryError(appContext, "음성 변환 중 오류가 발생했습니다.")
                recheckSensitiveHideAfterIdle(appContext)
            }
        }
    }

    private fun recheckSensitiveHideAfterIdle(context: Context) {
        if (_isSensitiveFocusActive.value && !isBusy) {
            hideOverlay(context)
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
                recheckSensitiveHideAfterIdle(context)
            }
        }
    }

    private fun showToast(context: Context, message: String) {
        mainHandler.post {
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun startMicForegroundService(context: Context, sessionId: Long): Boolean {
        val intent = Intent(context, RecordingForegroundService::class.java).apply {
            putExtra("session_id", sessionId)
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            true
        } catch (_: SecurityException) {
            onForegroundServiceFailed(
                context,
                "마이크 포그라운드 서비스 권한이 없어 녹음을 중단했습니다. 마이크 권한을 확인해 주세요.",
                sessionId,
            )
            false
        } catch (_: IllegalStateException) {
            onForegroundServiceFailed(
                context,
                "백그라운드 마이크 서비스를 시작할 수 없습니다. 앱을 한 번 연 뒤 다시 시도해 주세요.",
                sessionId,
            )
            false
        }
    }

    private fun stopMicForegroundService(context: Context) {
        context.stopService(Intent(context, RecordingForegroundService::class.java))
    }
}
