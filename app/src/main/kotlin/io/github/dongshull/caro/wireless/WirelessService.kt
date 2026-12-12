package io.github.dongshull.caro.wireless

import android.Manifest
import android.app.Notification
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.dongshull.caro.AppIntents
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.platform.log.Log
import java.util.concurrent.Executors

/**
 * 无线投屏的前台服务：有连接期间（等扫码、连接、投屏）留在前台，切到后台也不断。连接本身由 [WirelessController] 调度，
 * 这里只负责前台状态和通知。写法与有线的前台服务相同，分开是为了两边各自演进、互不牵连。
 *
 * 类型是 connectedDevice。安卓 14 起这个类型要满足运行时前置条件之一：本应用有清单里的 CHANGE_NETWORK_STATE，
 * 无线开始前也已拿到蓝牙运行时权限（安卓 12 起）。
 */
class WirelessService : Service() {

    private lateinit var controller: WirelessController
    private var inForeground = false
    private var lastStartId = 0
    private var leaving = false
    private var locksRequested = false
    private var lastNotification: Content? = null
    // 生命周期和通知状态由主线程维护，锁的获取与释放按入队顺序在后台执行。
    private val serviceWorker = Executors.newSingleThreadExecutor { task -> Thread(task, "CarO-WirelessService") }
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val listener = WirelessController.HostListener { onControllerChanged() }

    override fun onCreate() {
        super.onCreate()
        controller = (application as CaroApp).wireless
        controller.addHostListener(listener)
        createChannel()
        initLocks()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        leaving = false
        // 用 startForegroundService 起的服务必须尽快进前台，哪怕马上就要退出。
        if (!enterForeground()) return START_NOT_STICKY
        if (controller.wantsForeground) {
            if (!locksRequested && !serviceWorker.isShutdown) {
                locksRequested = true
                serviceWorker.execute { acquireLocks() }
            }
        } else {
            leave()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        (application as? CaroApp)?.restoreBydYieldOnExit("无线服务/应用从最近任务划掉")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        controller.removeHostListener(listener)
        locksRequested = false
        if (!serviceWorker.isShutdown) {
            serviceWorker.execute { releaseLocks() }
            serviceWorker.shutdown()
        }
        if (inForeground) controller.serviceInForeground = false
        if (!leaving) controller.onServiceDestroyed()
        (application as? CaroApp)?.restoreBydYieldOnExit("无线投屏服务销毁")
        super.onDestroy()
    }

    private fun enterForeground(): Boolean {
        val content = Content.of(controller.state.value, controller.autoRetryPending)
        return try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, build(content), foregroundType())
            inForeground = true
            controller.serviceInForeground = true
            lastNotification = content
            true
        } catch (e: RuntimeException) {
            Log.e(TAG, "进不了前台", e)
            controller.onServiceStartFailed("${e.javaClass.simpleName}：${e.message}")
            leave()
            false
        }
    }

    private fun onControllerChanged() {
        if (!controller.wantsForeground) {
            leave()
            return
        }
        if (!inForeground) return
        val content = Content.of(controller.state.value, controller.autoRetryPending)
        if (content == lastNotification) return
        lastNotification = content
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        ) {
            try {
                NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, build(content))
            } catch (e: SecurityException) {
                Log.w(TAG, "更新通知失败：${e.message}")
            }
        }
    }

    private fun leave() {
        if (leaving || lastStartId == 0) return
        leaving = true
        inForeground = false
        locksRequested = false
        controller.serviceInForeground = false
        val startId = lastStartId
        // 先异步释放锁，stopSelf 不等待 binder release，避免 release 卡住拖死退出或错过 FGS 5s 窗口。
        if (!serviceWorker.isShutdown) {
            serviceWorker.execute { releaseLocks() }
        }
        // 系统只会停止匹配最新 startId 的服务，并在停止时一并移除前台通知。
        measureCleanup("stopSelf") { stopSelf(startId) }
    }

    @Suppress("DEPRECATION")
    private fun initLocks() {
        try {
            val wm = applicationContext.getSystemService(WIFI_SERVICE) as? WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm?.createWifiLock(mode, "CarO:Wireless")?.apply { setReferenceCounted(false) }
        } catch (e: RuntimeException) {
            Log.w(TAG, "创建 WifiLock 失败：${e.message}")
        }
        try {
            val pm = applicationContext.getSystemService(POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CarO:Wireless")?.apply { setReferenceCounted(false) }
        } catch (e: RuntimeException) {
            Log.w(TAG, "创建 WakeLock 失败：${e.message}")
        }
    }

    private fun acquireLocks() {
        try {
            if (wifiLock?.isHeld == false) wifiLock?.acquire()
        } catch (e: RuntimeException) {
            Log.w(TAG, "申请 WifiLock 失败：${e.message}")
        }
        try {
            if (wakeLock?.isHeld == false) wakeLock?.acquire(WAKELOCK_TIMEOUT_MS)
        } catch (e: RuntimeException) {
            Log.w(TAG, "申请 WakeLock 失败：${e.message}")
        }
    }

    private fun releaseLocks() {
        measureCleanup("WifiLock.release") {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        measureCleanup("WakeLock.release") {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
    }

    private inline fun measureCleanup(operation: String, block: () -> Unit) {
        val start = SystemClock.elapsedRealtime()
        try {
            block()
        } catch (e: RuntimeException) {
            Log.w(TAG, "无线服务收尾 $operation 失败：${e.message}")
        } finally {
            val elapsed = SystemClock.elapsedRealtime() - start
            if (elapsed >= 50) Log.w(TAG, "无线服务收尾 $operation 耗时 ${elapsed}ms")
        }
    }

    private fun createChannel() {
        val channel = NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(getString(R.string.notification_channel_name))
            .setShowBadge(false)
            .build()
        NotificationManagerCompat.from(this).createNotificationChannel(channel)
    }

    private fun build(content: Content): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(content.title))
            .setContentText(getString(content.text))
            .setContentIntent(AppIntents.openApp(this))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()

    private fun foregroundType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0

    /** 通知的两行文字（字符串资源 id）。 */
    private data class Content(val title: Int, val text: Int) {
        companion object {
            /** [autoRetryPending]：两次等待之间（自动回连排着下一次）。 */
            fun of(state: WirelessUiState, autoRetryPending: Boolean): Content = when (state.phase) {
                WirelessPhase.PROJECTING -> Content(R.string.notification_projecting, R.string.notification_projecting_text)
                WirelessPhase.CONNECTING -> Content(R.string.wireless_notification_connecting, R.string.notification_connecting_text)
                WirelessPhase.STOPPING -> Content(R.string.wireless_notification_waiting, R.string.notification_stopping_text)
                WirelessPhase.IDLE, WirelessPhase.PREPARING, WirelessPhase.WAITING_FOR_SCAN ->
                    if (state.autoReconnect || autoRetryPending) {
                        Content(R.string.wireless_notification_waiting, R.string.wireless_auto_notification_text)
                    } else {
                        Content(R.string.wireless_notification_waiting, R.string.wireless_notification_scan_text)
                    }
            }
        }
    }

    private companion object {
        const val TAG = "CarO-Wireless"

        /** 与有线共用一个通知渠道（同一类通知）。 */
        const val CHANNEL_ID = "connection"
        const val NOTIFICATION_ID = 2

        /** WakeLock 兜底超时（4 小时），防止后台 release 卡死导致熄火常持。 */
        const val WAKELOCK_TIMEOUT_MS = 4 * 60 * 60 * 1000L
    }
}
