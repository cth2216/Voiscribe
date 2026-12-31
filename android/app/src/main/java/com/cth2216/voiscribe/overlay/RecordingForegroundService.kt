package com.cth2216.voiscribe.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.cth2216.voiscribe.R
import com.cth2216.voiscribe.ui.MainActivity

/**
 * Microphone foreground service active strictly during audio recording,
 * released immediately on stop/cancel/error. Guards Android 14+ SecurityException.
 */
class RecordingForegroundService : Service() {

    private var startedSessionId: Long = -1L

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startedSessionId = intent?.getLongExtra("session_id", -1L) ?: -1L
        ensureNotificationChannel()
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: SecurityException) {
            OverlayCoordinator.onForegroundServiceFailed(
                applicationContext,
                "마이크 포그라운드 서비스 권한이 없어 녹음을 중단했습니다. 마이크 권한을 확인해 주세요.",
                startedSessionId,
            )
            stopSelf()
            return START_NOT_STICKY
        } catch (_: IllegalStateException) {
            OverlayCoordinator.onForegroundServiceFailed(
                applicationContext,
                "백그라운드 마이크 서비스를 시작할 수 없습니다. 앱을 한 번 연 뒤 다시 시도해 주세요.",
                startedSessionId,
            )
            stopSelf()
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (startedSessionId > 0L && OverlayCoordinator.phase.value is DictationPhase.Recording) {
            OverlayCoordinator.cancelActiveRecordingIfRunning(startedSessionId)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Voiscribe 음성 녹음",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "음성 받아쓰기 녹음 중 마이크 포그라운드 서비스 알림"
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic_tile)
            .setContentTitle("Voiscribe 녹음 중")
            .setContentText("플로팅 아이콘을 다시 탭하면 녹음을 종료하고 변환합니다.")
            .setOngoing(true)
            .setContentIntent(pending)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "voiscribe_recording_channel"
        const val NOTIFICATION_ID = 4102

        /** Swaps the "recording" text while on-device inference keeps the service alive. */
        fun showProcessing(context: android.content.Context) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_mic_tile)
                .setContentTitle("Voiscribe 음성 인식 중")
                .setContentText("플로팅 아이콘을 길게 누르면 취소합니다.")
                .setOngoing(true)
                .build()
            runCatching { manager.notify(NOTIFICATION_ID, notification) }
        }
    }
}
