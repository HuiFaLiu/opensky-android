package app.opensky.android.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import app.opensky.android.MainActivity

/**
 * Android 14+ (API 34+) two-phase ForegroundService lifecycle helper:
 *  - Phase 1 (onCreate): SPECIAL_USE only (never requires RECORD_AUDIO on idle boot).
 *  - Phase 2 (on dictation/standby/barge-in): promotes to SPECIAL_USE | MICROPHONE.
 */
object OverlayForegroundHelper {
    private const val CHANNEL_ID = "opensky_overlay_service"
    private const val NOTIF_ID = 1001

    fun startPhase1SpecialUse(service: Service) {
        val nm = service.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                nm.notificationChannels
                    .filter { it.id != CHANNEL_ID && it.name?.toString()?.contains("浮光") == true }
                    .forEach { nm.deleteNotificationChannel(it.id) }
            }
            val existing = nm.getNotificationChannel(CHANNEL_ID)
            if (existing == null || existing.name?.toString()?.contains("浮光") == true || existing.name?.toString() != "Sora") {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Sora", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
        val pi = PendingIntent.getActivity(
            service,
            0,
            Intent(service, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notif: Notification = NotificationCompat.Builder(service, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Sora 就绪")
            .setContentText("待命")
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            service.startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            service.startForeground(NOTIF_ID, notif)
        }
    }

    fun promoteToMicrophone(service: Service) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val notif = NotificationCompat.Builder(service, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Sora 聆听中")
                .setContentText("聆听中")
                .setOngoing(true)
                .build()
            runCatching {
                service.startForeground(
                    NOTIF_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            }
        }
    }
}
