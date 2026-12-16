package com.cth2216.voiscribe.overlay

import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.cth2216.voiscribe.VoiscribeAppContainer
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Non-focus-stealing floating microphone overlay (`FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL`).
 * Supports drag-to-move with persisted position, single tap to start/stop, long-press to cancel.
 */
class FloatingOverlayService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var windowManager: WindowManager
    private var overlayView: View? = null
    private var statusLabel: TextView? = null
    private var pillBackground: GradientDrawable? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var phaseJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_HIDE -> removeOverlay()
            else -> showOverlayIfPermitted()
        }
        return START_NOT_STICKY
    }

    private fun showOverlayIfPermitted() {
        if (!Settings.canDrawOverlays(this)) return
        if (overlayView != null) return

        val container = VoiscribeAppContainer.get(applicationContext)
        scope.launch {
            val saved = container.settingsRepository.current()
            attachOverlayView(saved.overlayX, saved.overlayY)
        }
    }

    private fun attachOverlayView(initialX: Int, initialY: Int) {
        if (overlayView != null) return

        val density = resources.displayMetrics.density
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 28f * density
            setColor(COLOR_IDLE)
        }
        pillBackground = bg

        val label = TextView(this).apply {
            text = "🎤"
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(
                (14 * density).toInt(),
                (10 * density).toInt(),
                (14 * density).toInt(),
                (10 * density).toInt(),
            )
        }
        statusLabel = label

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = bg
            elevation = 8f * density
            addView(label)
        }

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initialX
            y = initialY
        }
        layoutParams = params

        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        var longPressed = false
        var longPressRunnable: Runnable? = null

        root.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    longPressed = false
                    val r = Runnable {
                        if (!moved) {
                            longPressed = true
                            OverlayCoordinator.onOverlayLongPress(applicationContext)
                        }
                    }
                    longPressRunnable = r
                    v.postDelayed(r, longPressTimeout)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        moved = true
                        longPressRunnable?.let { v.removeCallbacks(it) }
                    }
                    if (moved) {
                        params.x = startX + dx
                        params.y = startY + dy
                        runCatching { windowManager.updateViewLayout(root, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    longPressRunnable?.let { v.removeCallbacks(it) }
                    if (moved) {
                        val finalX = params.x
                        val finalY = params.y
                        scope.launch {
                            VoiscribeAppContainer.get(applicationContext)
                                .settingsRepository
                                .saveOverlayPosition(finalX, finalY)
                        }
                    } else if (!longPressed && event.action == MotionEvent.ACTION_UP) {
                        OverlayCoordinator.onOverlayTap(applicationContext)
                    }
                    true
                }
                else -> false
            }
        }

        runCatching {
            windowManager.addView(root, params)
            overlayView = root
            observePhase()
        }
    }

    private fun observePhase() {
        phaseJob?.cancel()
        phaseJob = scope.launch {
            OverlayCoordinator.phase.collect { phase ->
                val label = statusLabel ?: return@collect
                val bg = pillBackground ?: return@collect
                when (phase) {
                    is DictationPhase.Idle -> {
                        bg.setColor(COLOR_IDLE)
                        label.text = "🎤"
                    }
                    is DictationPhase.Recording -> {
                        bg.setColor(COLOR_RECORDING)
                        val min = phase.elapsedSec / 60
                        val sec = phase.elapsedSec % 60
                        val timeText = String.format("%d:%02d", min, sec)
                        label.text = if (phase.countdownSec != null) {
                            "● $timeText (-${phase.countdownSec}s)"
                        } else {
                            "● $timeText"
                        }
                    }
                    is DictationPhase.Processing -> {
                        bg.setColor(COLOR_PROCESSING)
                        label.text = "⏳ 변환 중"
                    }
                    is DictationPhase.Done -> {
                        bg.setColor(COLOR_DONE)
                        label.text = "✓ ${phase.summary}"
                    }
                    is DictationPhase.Error -> {
                        bg.setColor(COLOR_ERROR)
                        label.text = "⚠ 오류"
                    }
                }
            }
        }
    }

    private fun removeOverlay() {
        phaseJob?.cancel()
        phaseJob = null
        overlayView?.let { v ->
            runCatching { windowManager.removeView(v) }
        }
        overlayView = null
        statusLabel = null
        pillBackground = null
        layoutParams = null
        stopSelf()
    }

    override fun onDestroy() {
        removeOverlay()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_SHOW = "com.cth2216.voiscribe.overlay.SHOW"
        const val ACTION_HIDE = "com.cth2216.voiscribe.overlay.HIDE"

        private val COLOR_IDLE = Color.parseColor("#1A56DB")
        private val COLOR_RECORDING = Color.parseColor("#DC2626")
        private val COLOR_PROCESSING = Color.parseColor("#D97706")
        private val COLOR_DONE = Color.parseColor("#059669")
        private val COLOR_ERROR = Color.parseColor("#7F1D1D")
    }
}
