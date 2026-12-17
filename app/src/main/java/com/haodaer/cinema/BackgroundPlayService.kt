package com.haodaer.cinema

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * Background-play keep-alive (v0.9, pragmatic form — no MediaSession
 * refactor): while the player page's 后台 chip is on, this foreground
 * service (mediaPlayback type, as targetSdk 34 requires) keeps the process
 * prominent and posts a persistent notification whose tap returns to the
 * existing PlayerActivity. The player itself stays in PlayerActivity; the
 * service owns no playback and has no media buttons in v1.
 */
class BackgroundPlayService : Service() {

    companion object {
        private const val CHANNEL_ID = "cinema_bg_play"
        private const val NOTIFICATION_ID = 4209
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_TARGET = "target"

        /**
         * v0.14.4: the notification's tap target is the CALLING
         * player page. Default keeps the historical Exo page, so the
         * existing PlayerActivity call sites are unchanged; the IJK
         * page passes its own class and the notification returns
         * there instead of teleporting into the Exo page.
         */
        fun start(
            context: Context,
            title: String,
            target: Class<*> = PlayerActivity::class.java
        ) {
            val intent = Intent(context, BackgroundPlayService::class.java)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_TARGET, target.name)
            try {
                context.startForegroundService(intent)
            } catch (_: Exception) {
                // Background-start restrictions etc.: playback continues in
                // the activity; only the keep-alive guarantee is lost.
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, BackgroundPlayService::class.java))
            } catch (_: Exception) {
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "后台播放", NotificationManager.IMPORTANCE_LOW)
                    .apply { description = "后台播放保活通知" }
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val title = intent?.getStringExtra(EXTRA_TITLE)?.ifBlank { null } ?: "极播"
        val targetClass = try {
            Class.forName(
                intent?.getStringExtra(EXTRA_TARGET) ?: PlayerActivity::class.java.name
            )
        } catch (_: Exception) {
            PlayerActivity::class.java
        }
        val contentIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, targetClass)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText("正在后台播放")
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .build()
        // Bug-hunt C13: startForeground itself can throw under
        // Android 12+/14 background/type restrictions; the caller's
        // catch only covers startForegroundService. Degrade to no
        // keep-alive instead of crashing the process.
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            com.haodaer.cinema.core.DiagLog.log("后台播放", "前台服务启动被系统拒绝：${e.javaClass.simpleName}")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}
