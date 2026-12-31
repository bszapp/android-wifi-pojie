package io.github.bszapp.wifitoolbox

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build

/** 转换器的外连使用本应用UID，前台服务对应这段用户主动开启的共享。 */
class NetworkSharingService : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        val channel = "network-sharing"
        val notification = if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channel, "网络转换器", NotificationManager.IMPORTANCE_LOW))
            Notification.Builder(this, channel)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        startForeground(2817, notification
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("网络转换器正在运行")
            .setContentText("正在向管线共享应用网络")
            .setOngoing(true)
            .build())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_NOT_STICKY
}
