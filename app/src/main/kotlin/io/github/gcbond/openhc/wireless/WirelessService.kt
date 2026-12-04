package io.github.gcbond.openhc.wireless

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
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.gcbond.openhc.AppIntents
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.host.HiCarWirelessBridge
import io.github.gcbond.openhc.host.R
import io.github.gcbond.openhc.platform.log.Log

/**
 * 无线投屏前台服务壳：本身零 HiCar 协议逻辑，只把前台状态与锁管理委派给已加载的 `hicar` 补丁调度器。
 */
class WirelessService : Service() {

    private var controller: HiCarWirelessBridge? = null
    private var inForeground = false
    private var lastStartId = 0
    private var leaving = false
    private var lastNotification: Content? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val listener = HiCarWirelessBridge.HostListener { onControllerChanged() }

    override fun onCreate() {
        super.onCreate()
        controller = (application as? OpenHcApp)?.hiCarRuntime?.wireless
        controller?.addHostListener(listener)
        createChannel()
        initLocks()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        leaving = false
        val ctrl = controller
        if (ctrl == null) {
            leaving = true
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!enterForeground(ctrl)) return START_NOT_STICKY
        if (!ctrl.wantsForeground) leave()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        releaseLocks()
        val ctrl = controller
        if (ctrl != null) {
            ctrl.removeHostListener(listener)
            if (inForeground) ctrl.serviceInForeground = false
            if (!leaving) ctrl.onServiceDestroyed()
        }
        super.onDestroy()
    }

    private fun enterForeground(ctrl: HiCarWirelessBridge): Boolean {
        val content = Content.of(ctrl.state.value, ctrl.autoRetryPending)
        return try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, build(content), foregroundType())
            inForeground = true
            ctrl.serviceInForeground = true
            lastNotification = content
            acquireLocks()
            true
        } catch (e: RuntimeException) {
            Log.e(TAG, "进不了前台", e)
            ctrl.onServiceStartFailed("${e.javaClass.simpleName}：${e.message}")
            leaving = true
            stopSelf(lastStartId)
            false
        }
    }

    private fun onControllerChanged() {
        val ctrl = controller ?: return
        if (!ctrl.wantsForeground) {
            leave()
            return
        }
        if (!inForeground) return
        val content = Content.of(ctrl.state.value, ctrl.autoRetryPending)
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
        if (leaving) return
        leaving = true
        releaseLocks()
        if (inForeground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            inForeground = false
            controller?.serviceInForeground = false
        }
        stopSelf(lastStartId)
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
            wifiLock = wm?.createWifiLock(mode, "OpenHC:Wireless")?.apply { setReferenceCounted(false) }
        } catch (e: RuntimeException) {
            Log.w(TAG, "创建 WifiLock 失败：${e.message}")
        }
        try {
            val pm = applicationContext.getSystemService(POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OpenHC:Wireless")?.apply { setReferenceCounted(false) }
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
            if (wakeLock?.isHeld == false) wakeLock?.acquire()
        } catch (e: RuntimeException) {
            Log.w(TAG, "申请 WakeLock 失败：${e.message}")
        }
    }

    private fun releaseLocks() {
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: RuntimeException) {
        }
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: RuntimeException) {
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

    private data class Content(val title: Int, val text: Int) {
        companion object {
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
        const val TAG = "OpenHC-Wireless"
        const val CHANNEL_ID = "connection"
        const val NOTIFICATION_ID = 2
    }
}
