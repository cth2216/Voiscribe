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
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.cth2216.voiscribe.R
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
    private var iconView: ImageView? = null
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
            setStroke((1.5f * density).toInt(), COLOR_BORDER_IDLE)
        }
        pillBackground = bg

        val iconSize = (32 * density).toInt()
        val icon = ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher_foreground)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Voiscribe"
            layoutParams = LinearLayout.LayoutParams(iconSize, iconSize)
        }
        iconView = icon

        val label = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(
                (6 * density).toInt(),
                0,
                (4 * density).toInt(),
                0,
            )
        }
        statusLabel = label

        val padH = (8 * density).toInt()
        val padV = (8 * density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = bg
            elevation = 8f * density
            minimumWidth = (48 * density).toInt()
            minimumHeight = (48 * density).toInt()
            setPadding(padH, padV, padH, padV)
            addView(icon)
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
            val density = resources.displayMetrics.density
            OverlayCoordinator.phase.collect { phase ->
                val label = statusLabel ?: return@collect
                val bg = pillBackground ?: return@collect
                when (phase) {
                    is DictationPhase.Idle -> {
                        bg.setColor(COLOR_IDLE)
                        bg.setStroke((1.5f * density).toInt(), COLOR_BORDER_IDLE)
                        label.visibility = View.GONE
                    }
                    is DictationPhase.Recording -> {
                        bg.setColor(COLOR_IDLE)
                        bg.setStroke((2.5f * density).toInt(), COLOR_RECORDING_RING)
                        val min = phase.elapsedSec / 60
                        val sec = phase.elapsedSec % 60
                        val timeText = String.format("%d:%02d", min, sec)
                        label.text = if (phase.countdownSec != null) {
                            "$timeText (-${phase.countdownSec}s)"
                        } else {
                            timeText
                        }
                        label.visibility = View.VISIBLE
                    }
                    is DictationPhase.Processing -> {
                        bg.setColor(COLOR_IDLE)
                        bg.setStroke((2.5f * density).toInt(), COLOR_PROCESSING_RING)
                        label.text = "변환 중"
                        label.visibility = View.VISIBLE
                    }
                    is DictationPhase.Done -> {
                        bg.setColor(COLOR_DONE)
                        bg.setStroke(0, Color.TRANSPARENT)
                        label.text = "✓ ${phase.summary}"
                        label.visibility = View.VISIBLE
                    }
                    is DictationPhase.Error -> {
                        bg.setColor(COLOR_ERROR)
                        bg.setStroke(0, Color.TRANSPARENT)
                        label.text = "⚠ 오류"
                        label.visibility = View.VISIBLE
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
        iconView = null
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

        private val COLOR_IDLE = Color.parseColor("#101828")
        private val COLOR_BORDER_IDLE = Color.parseColor("#1E293B")
        private val COLOR_RECORDING_RING = Color.parseColor("#F59E0B")
        private val COLOR_PROCESSING_RING = Color.parseColor("#35D0BA")
        private val COLOR_DONE = Color.parseColor("#0E7C72")
        private val COLOR_ERROR = Color.parseColor("#7F1D1D")
    }
}
