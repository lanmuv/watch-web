package com.wristweb.browser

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
import android.os.PowerManager
import com.wristweb.Colors
import com.wristweb.R
import com.wristweb.kernel.main

/** 有东西在下载时留在前台，离开浏览器或者熄屏后系统才不会断网、杀进程。全部下完自己结束 */
class DownloadService : Service() {

    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private val tick = object : Runnable {
        override fun run() {
            val text = status()
            if (text == null) {
                @Suppress("DEPRECATION")
                stopForeground(true)
                stopSelf()
                return
            }
            getSystemService(NotificationManager::class.java).notify(ID, notification(text))
            main.postDelayed(this, 1500)
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = notification(status() ?: "正在结束…")
        if (Build.VERSION.SDK_INT >= 29) startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(ID, notification)
        if (wake == null) {
            wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wristweb:download").apply {
                setReferenceCounted(false)
                acquire(MAX_MS)
            }
            @Suppress("DEPRECATION")
            wifi = applicationContext.getSystemService(WifiManager::class.java)?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "wristweb:download")?.apply {
                setReferenceCounted(false)
                runCatching { acquire() }
            }
        }
        main.removeCallbacks(tick)
        main.post(tick)
        // 进程没了下载也就断了，不用让系统重新拉起来
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        main.removeCallbacks(tick)
        runCatching { wake?.release() }
        runCatching { wifi?.release() }
        super.onDestroy()
    }

    /** 新系统限制这类服务每天能运行多久，到时间必须结束 */
    override fun onTimeout(startId: Int, fgsType: Int) = stopSelf()

    private fun notification(text: String): Notification = builder(this).setContentTitle("正在下载").setContentText(text).setOngoing(true).setOnlyAlertOnce(true).build()

    companion object {
        private const val ID = 1
        private const val DONE_ID = 2
        private const val CHANNEL = "download"
        private const val MAX_MS = 2 * 60 * 60 * 1000L
        const val SHOW_DOWNLOADS = "com.wristweb.DOWNLOADS"

        /** 在下载什么，没有时是 null */
        private fun status(): String? {
            val jobs = Downloads.running.toList()
            val update = Updater.progress
            return when {
                jobs.size > 1 -> "${jobs.size} 个文件"
                jobs.size == 1 -> "${jobs[0].name}  ${jobs[0].progress}"
                update != null -> "浏览器新版  $update"
                else -> null
            }
        }

        /** 开始下载后调用，这时浏览器还在前台。系统不让开的话照样下载，只是离开后可能中断 */
        fun start(context: Context) {
            runCatching { context.startForegroundService(Intent(context, DownloadService::class.java)) }
        }

        /** 不在浏览器里时，下完了用通知说一声 */
        fun announce(context: Context, text: String) {
            runCatching { context.getSystemService(NotificationManager::class.java).notify(DONE_ID, builder(context).setContentTitle(text).setAutoCancel(true).build()) }
        }

        private fun builder(context: Context): Notification.Builder {
            context.getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel(CHANNEL, "下载", NotificationManager.IMPORTANCE_LOW))
            val open = Intent(context, BrowserActivity::class.java).setAction(SHOW_DOWNLOADS)
            return Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_cloud_download).setColor(Colors.accent)
                .setContentIntent(PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
    }
}
