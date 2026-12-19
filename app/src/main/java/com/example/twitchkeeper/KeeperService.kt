package com.example.twitchkeeper

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat

/**
 * OriginOS 保活前台服务：
 * - 使用 mediaPlayback 前台服务类型降低被系统冻结/查杀概率
 * - 可选持有 Partial WakeLock 防止 Doze 模式拉长定时器
 * - 通知栏提供「刷新」「停止」快捷动作，并通过广播通知 MainActivity
 */
class KeeperService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var currentStatusText: String = "准备中..."
    private val serviceHandler = Handler(Looper.getMainLooper())
    private var wakeLockEnabled = true

    // 每 6 小时自动续期 WakeLock，支持 24/7 连续挂机不因 12 小时超时失效
    private val wakeLockRenewRunnable = object : Runnable {
        override fun run() {
            if (wakeLockEnabled) {
                acquireWakeLockInternal()
                serviceHandler.postDelayed(this, WAKELOCK_RENEW_INTERVAL_MS)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        acquireWakeLockIfEnabled()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                sendBroadcast(Intent(BROADCAST_COMMAND).putExtra(EXTRA_COMMAND, CMD_STOP))
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RELOAD -> {
                sendBroadcast(Intent(BROADCAST_COMMAND).putExtra(EXTRA_COMMAND, CMD_RELOAD))
            }
            ACTION_UPDATE_STATUS -> {
                currentStatusText = intent.getStringExtra(EXTRA_STATUS_TEXT) ?: currentStatusText
                updateNotification(currentStatusText)
            }
            ACTION_WAKELOCK -> {
                val enabled = intent.getBooleanExtra(EXTRA_WAKELOCK_ENABLED, true)
                setWakeLock(enabled)
            }
            else -> {
                currentStatusText = intent?.getStringExtra(EXTRA_STATUS_TEXT) ?: "后台挂机运行中"
                startForegroundCompat(buildNotification(currentStatusText))
            }
        }
        // 被系统异常杀死后尽量重启
        return START_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val reloadIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, KeeperService::class.java).apply { action = ACTION_RELOAD },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, KeeperService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("TwitchKeeper 挂机中")
            .setContentText(statusText)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(android.R.drawable.ic_popup_sync, "刷新", reloadIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", stopIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "TwitchKeeper 后台保活",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "用于在 OriginOS 后台保持 Twitch 挂机和掉宝监测"
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(channel)
    }

    private fun acquireWakeLockIfEnabled() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        setWakeLock(prefs.getBoolean(KEY_WAKELOCK_ENABLED, true))
    }

    private fun setWakeLock(enabled: Boolean) {
        wakeLockEnabled = enabled
        serviceHandler.removeCallbacks(wakeLockRenewRunnable)
        if (enabled) {
            acquireWakeLockInternal()
            serviceHandler.postDelayed(wakeLockRenewRunnable, WAKELOCK_RENEW_INTERVAL_MS)
        } else {
            releaseWakeLock()
        }
    }

    private fun acquireWakeLockInternal() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "TwitchKeeper::KeepAliveWakeLock"
            ).apply { setReferenceCounted(false) }
        }
        try {
            wakeLock?.acquire(WAKELOCK_TIMEOUT_MS)
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        serviceHandler.removeCallbacks(wakeLockRenewRunnable)
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
    }

    companion object {
        const val CHANNEL_ID = "twitch_keeper_channel"
        const val NOTIFICATION_ID = 1001
        private const val WAKELOCK_TIMEOUT_MS = 12 * 60 * 60 * 1000L
        private const val WAKELOCK_RENEW_INTERVAL_MS = 6 * 60 * 60 * 1000L

        const val PREFS_NAME = "twitch_keeper_prefs"
        const val KEY_WAKELOCK_ENABLED = "wakelock_enabled"
        const val KEY_CHANNEL_URL = "channel_url"
        const val KEY_LOW_QUALITY = "low_quality_enabled"
        const val KEY_AUTO_MUTE = "auto_mute_enabled"
        const val KEY_AUTO_CLAIM_DROPS = "auto_claim_drops"

        const val ACTION_START = "com.example.twitchkeeper.ACTION_START"
        const val ACTION_STOP = "com.example.twitchkeeper.ACTION_STOP"
        const val ACTION_RELOAD = "com.example.twitchkeeper.ACTION_RELOAD"
        const val ACTION_UPDATE_STATUS = "com.example.twitchkeeper.ACTION_UPDATE_STATUS"
        const val ACTION_WAKELOCK = "com.example.twitchkeeper.ACTION_WAKELOCK"

        const val EXTRA_STATUS_TEXT = "extra_status_text"
        const val EXTRA_WAKELOCK_ENABLED = "extra_wakelock_enabled"

        const val BROADCAST_COMMAND = "com.example.twitchkeeper.BROADCAST_COMMAND"
        const val EXTRA_COMMAND = "extra_command"
        const val CMD_STOP = "cmd_stop"
        const val CMD_RELOAD = "cmd_reload"

        fun start(context: Context, statusText: String = "后台挂机运行中") {
            val intent = Intent(context, KeeperService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_STATUS_TEXT, statusText)
            }
            context.startForegroundService(intent)
        }

        fun updateStatus(context: Context, statusText: String) {
            val intent = Intent(context, KeeperService::class.java).apply {
                action = ACTION_UPDATE_STATUS
                putExtra(EXTRA_STATUS_TEXT, statusText)
            }
            context.startService(intent)
        }

        fun setWakeLockEnabled(context: Context, enabled: Boolean) {
            val intent = Intent(context, KeeperService::class.java).apply {
                action = ACTION_WAKELOCK
                putExtra(EXTRA_WAKELOCK_ENABLED, enabled)
            }
            context.startService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, KeeperService::class.java))
        }
    }
}
