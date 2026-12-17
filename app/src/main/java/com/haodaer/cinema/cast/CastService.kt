package com.haodaer.cinema.cast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.haodaer.cinema.R

/**
 * Foreground keep-alive for a cast session (v0.16). While casting,
 * the TV pulls the media stream FROM this phone — if the process
 * dozes, the TV starves. The service therefore holds the process
 * foreground plus a WifiLock and a partial WakeLock for the whole
 * session; the screen may sleep, the radios may not. The actual
 * proxy server and control channel live in CastSession; this
 * service owns only liveness and the notification (whose 停止
 * action ends the session). Mirrors BackgroundPlayService's
 * mediaPlayback-type setup.
 */
class CastService : Service() {

    companion object {
        private const val CHANNEL_ID = "jibo_cast"
        private const val NOTIFICATION_ID = 4310
        private const val ACTION_STOP = "com.haodaer.cinema.cast.STOP"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_DEVICE = "device"

        fun start(context: Context, title: String, deviceName: String) {
            val intent = Intent(context, CastService::class.java)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_DEVICE, deviceName)
            try {
                context.startForegroundService(intent)
            } catch (_: Exception) {
                // Background-start refusal: the session continues,
                // only the keep-alive guarantee is lost.
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, CastService::class.java))
            } catch (_: Exception) {
            }
        }
    }

    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "投屏", NotificationManager.IMPORTANCE_LOW)
                    .apply { description = "投屏期间的保活通知" }
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            CastSession.stop(applicationContext)
            stopSelf()
            return START_NOT_STICKY
        }
        val title = intent?.getStringExtra(EXTRA_TITLE)?.ifBlank { null } ?: "极播"
        val device = intent?.getStringExtra(EXTRA_DEVICE)?.ifBlank { null } ?: "电视"
        acquireLocks()
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, CastActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, CastService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_jibo_cast)
            .setContentTitle("投屏中：$title")
            .setContentText("正在投到「$device」")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(0, "停止投屏", stopIntent)
            .build()
        // Bug-hunt C13: same guard as BackgroundPlayService —
        // startForeground can throw inside onStartCommand where
        // the starter's catch cannot reach it. The cast session
        // itself continues; only keep-alive is lost.
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            com.haodaer.cinema.core.DiagLog.log("投屏", "前台服务启动被系统拒绝：${e.javaClass.simpleName}")
            releaseLocks()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun acquireLocks() {
        if (wifiLock == null) {
            val wifi = applicationContext
                .getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wifi?.createWifiLock(
                if (Build.VERSION.SDK_INT >= 29) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL
                },
                "jibo-cast-wifi"
            )?.apply {
                setReferenceCounted(false)
                try { acquire() } catch (_: Exception) { }
            }
        }
        if (wakeLock == null) {
            val pm = applicationContext
                .getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "jibo:cast"
            )?.apply {
                setReferenceCounted(false)
                // Bounded at 6h: a forgotten session must not hold
                // the radio open forever.
                try { acquire(6 * 60 * 60 * 1000L) } catch (_: Exception) { }
            }
        }
    }

    private fun releaseLocks() {
        try { wifiLock?.release() } catch (_: Exception) { }
        wifiLock = null
        try { wakeLock?.release() } catch (_: Exception) { }
        wakeLock = null
    }

    override fun onDestroy() {
        releaseLocks()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}
