package com.cth2216.voiscribe.overlay

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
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
    private var processingRingView: ProcessingRingView? = null
    private var pulseAnimator: ObjectAnimator? = null
    private var micBlinkAnimator: ValueAnimator? = null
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
        val overlaySize = (48 * density).toInt()
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(COLOR_IDLE)
            setStroke((1.5f * density).toInt(), COLOR_BORDER_IDLE)
        }
        pillBackground = bg

        val iconSize = (42 * density).toInt()
        val icon = ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher_foreground)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Voiscribe"
            layoutParams = FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER)
        }
        iconView = icon

        val ringView = ProcessingRingView(this, 3f * density, COLOR_PROCESSING_RING).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        processingRingView = ringView

        val root = FrameLayout(this).apply {
            background = bg
            elevation = 8f * density
            addView(icon)
            addView(ringView)
        }

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            overlaySize,
            overlaySize,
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
                val bg = pillBackground ?: return@collect
                val root = overlayView ?: return@collect
                val ringView = processingRingView ?: return@collect
                val icon = iconView ?: return@collect

                when (phase) {
                    is DictationPhase.Idle -> {
                        stopPulse(root)
                        stopMicBlink(icon)
                        ringView.stop()
                        bg.setColor(COLOR_IDLE)
                        bg.setStroke((1.5f * density).toInt(), COLOR_BORDER_IDLE)
                    }
                    is DictationPhase.Recording -> {
                        stopPulse(root)
                        ringView.stop()
                        bg.setColor(COLOR_IDLE)
                        bg.setStroke((1.5f * density).toInt(), COLOR_BORDER_IDLE)
                        startMicBlink(icon)
                    }
                    is DictationPhase.Processing -> {
                        stopPulse(root)
                        stopMicBlink(icon)
                        bg.setColor(COLOR_IDLE)
                        bg.setStroke(0, android.graphics.Color.TRANSPARENT)
                        ringView.start()
                    }
                    is DictationPhase.Done -> {
                        stopPulse(root)
                        stopMicBlink(icon)
                        ringView.stop()
                        bg.setColor(COLOR_IDLE)
                        bg.setStroke((1.5f * density).toInt(), COLOR_BORDER_IDLE)
                    }
                    is DictationPhase.Error -> {
                        stopPulse(root)
                        stopMicBlink(icon)
                        ringView.stop()
                        bg.setColor(COLOR_ERROR_TINT)
                        bg.setStroke((3f * density).toInt(), COLOR_ERROR_RING)
                    }
                }
            }
        }
    }

    private fun startPulse(target: View) {
        if (pulseAnimator?.isRunning == true) return
        pulseAnimator = ObjectAnimator.ofFloat(target, View.ALPHA, 1f, 0.72f).apply {
            duration = 650L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            start()
        }
    }

    private fun startMicBlink(icon: ImageView) {
        if (micBlinkAnimator?.isRunning == true) return
        micBlinkAnimator = ValueAnimator.ofObject(
            android.animation.ArgbEvaluator(),
            Color.WHITE,
            COLOR_RECORDING_MIC,
        ).apply {
            duration = 550L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { anim ->
                val color = anim.animatedValue as Int
                icon.imageTintList = ColorStateList.valueOf(color)
            }
            start()
        }
    }

    private fun stopMicBlink(icon: ImageView) {
        micBlinkAnimator?.cancel()
        micBlinkAnimator = null
        icon.imageTintList = null
    }

    private fun stopPulse(target: View) {
        pulseAnimator?.cancel()
        pulseAnimator = null
        target.alpha = 1f
    }

    private fun removeOverlay() {
        phaseJob?.cancel()
        phaseJob = null
        pulseAnimator?.cancel()
        pulseAnimator = null
        processingRingView?.stop()
        overlayView?.let { v ->
            runCatching { windowManager.removeView(v) }
        }
        overlayView = null
        iconView = null
        processingRingView = null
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

    private class ProcessingRingView(
        context: Context,
        private val strokeWidthPx: Float,
        ringColor: Int,
    ) : View(context) {

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokeWidthPx
            strokeCap = Paint.Cap.ROUND
            color = ringColor
        }
        private val arcRect = RectF()
        private var startAngle = 0f
        private var animator: ValueAnimator? = null

        fun start() {
            visibility = VISIBLE
            if (animator?.isRunning == true) return
            animator = ValueAnimator.ofFloat(0f, 360f).apply {
                duration = 1000L
                interpolator = LinearInterpolator()
                repeatCount = ValueAnimator.INFINITE
                addUpdateListener { anim ->
                    startAngle = anim.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        fun stop() {
            animator?.cancel()
            animator = null
            visibility = GONE
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val halfStroke = strokeWidthPx / 2f
            arcRect.set(halfStroke, halfStroke, width - halfStroke, height - halfStroke)
            canvas.drawArc(arcRect, startAngle, 100f, false, paint)
        }
    }

    companion object {
        const val ACTION_SHOW = "com.cth2216.voiscribe.overlay.SHOW"
        const val ACTION_HIDE = "com.cth2216.voiscribe.overlay.HIDE"

        private val COLOR_IDLE = Color.parseColor("#101828")
        private val COLOR_BORDER_IDLE = Color.parseColor("#1E293B")
        private val COLOR_RECORDING_RING = Color.parseColor("#F59E0B")
        private val COLOR_RECORDING_MIC = Color.parseColor("#EF4444")
        private val COLOR_PROCESSING_RING = Color.parseColor("#35D0BA")
        private val COLOR_DONE = Color.parseColor("#0E7C72")
        private val COLOR_DONE_TINT = Color.parseColor("#132A2E")
        private val COLOR_ERROR_RING = Color.parseColor("#EF4444")
        private val COLOR_ERROR_TINT = Color.parseColor("#2A1519")
    }
}
