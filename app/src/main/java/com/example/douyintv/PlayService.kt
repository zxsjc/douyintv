package com.example.douyintv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * 前台播放服务：提升进程优先级（对齐 B 站 TV 的存活策略）。
 * API 17（4.2）startForeground 可用（无需通知渠道，通知栏显示一条播放状态）。
 * ★ targetSdk 26：API 26+ 必须建通知渠道，否则通知不显示、前台服务形同虚设；
 *   且 manifest 已补 FOREGROUND_SERVICE 权限（否则 startForegroundService 抛 SecurityException）。
 *
 * ★ 2.45 锁屏后台播放：
 *   - 增加 PartialWakeLock：锁屏后没有 FLAG_KEEP_SCREEN_ON，老盒子 ROM 会在
 *     几秒内让 CPU 深睡 → 解码停摆 → 音频断。前台服务只保进程不死，
 *     不保 CPU 常开，必须配 PartialWakeLock 才能锁屏继续出声。
 *   - 服务销毁（播放页 onDestroy 调 stopService）时释放锁，不漏电。
 */
class PlayService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val noti = buildNotification()
            // API 17 支持两参 startForeground；通知图标用应用图标兜底
            startForeground(1, noti)
        } catch (_: Throwable) {}
        acquireWakeLock()
        return START_STICKY
    }

    /** 持 PARTIAL_WAKE_LOCK：锁屏后 CPU 继续跑解码/网络，屏幕允许熄灭 */
    private fun acquireWakeLock() {
        if (wakeLock != null) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "douyintv:play")
            wl.setReferenceCounted(false)
            wl.acquire()
            wakeLock = wl
        } catch (_: Throwable) {}
    }

    private fun releaseWakeLock() {
        try { wakeLock?.release() } catch (_: Throwable) {}
        wakeLock = null
    }

    override fun onDestroy() {
        releaseWakeLock()
        try { stopForeground(true) } catch (_: Throwable) {}
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, PlayerActivity::class.java), 0)
        val builder: Notification.Builder =
            if (Build.VERSION.SDK_INT >= 26) {
                try {
                    val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                    nm.createNotificationChannel(
                        NotificationChannel(CHANNEL_ID, "播放", NotificationManager.IMPORTANCE_LOW)
                    )
                } catch (_: Throwable) {}
                Notification.Builder(this, CHANNEL_ID)
            } else {
                Notification.Builder(this)
            }
        builder.setSmallIcon(android.R.drawable.ic_media_play)
        builder.setContentTitle("抖音TV")
        builder.setContentText("正在播放（锁屏也可继续）")
        builder.setContentIntent(pi)
        builder.setOngoing(true)
        return if (Build.VERSION.SDK_INT >= 16) builder.build() else builder.notification
    }

    companion object {
        private const val CHANNEL_ID = "playback"
    }
}
