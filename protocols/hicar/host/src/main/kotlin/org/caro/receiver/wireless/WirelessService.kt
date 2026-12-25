package org.caro.receiver.wireless

import android.Manifest
import android.app.Notification
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import org.caro.receiver.AppIntents
import org.caro.receiver.CaroApp
import org.caro.receiver.protocol.hicar.host.R
import org.caro.receiver.audio.startAudioForeground
import org.caro.receiver.platform.log.Log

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
    private var lastNotification: Content? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val listener = WirelessController.HostListener { onControllerChanged() }

    private val stationEvents = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
            stationSnapshot("${intent.action} updated=${intent.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false)} error=${intent.getIntExtra(WifiManager.EXTRA_SUPPLICANT_ERROR, -1)}")
        }
    }

    @Suppress("DEPRECATION")
    private fun stationSnapshot(event: String) {
        val time = android.os.SystemClock.elapsedRealtime()
        runCatching {
            val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            val info = wifi.connectionInfo
            val mhz = info?.frequency ?: 0
            val channel = when (mhz) {
                2484 -> 14
                in 2412..2472 -> (mhz - 2407) / 5
                in 5000..5895 -> (mhz - 5000) / 5
                else -> -1
            }
            val name = org.caro.receiver.diagnostics.DiagnosticsLogPipeline.quoteFieldValue(info?.ssid.orEmpty())
            Log.i(TAG, "t=$time $event wifi=${wifi.wifiState} station=${info?.supplicantState} SSID=$name MHz=$mhz channel=$channel RSSI=${info?.rssi}")
        }.onFailure { Log.w(TAG, "t=$time $event station 不可读 ${it.javaClass.simpleName}") }
    }

    override fun onCreate() {
        super.onCreate()
        stationSnapshot("无线服务开始")
        runCatching {
            androidx.core.content.ContextCompat.registerReceiver(this, stationEvents, android.content.IntentFilter().apply {
                addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
                addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
                addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
                addAction(WifiManager.SUPPLICANT_STATE_CHANGED_ACTION)
                addAction(WifiManager.RSSI_CHANGED_ACTION)
            }, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        }.onFailure { Log.w(TAG, "WiFi 监听失败 ${it.javaClass.simpleName}") }
        controller = (application as CaroApp).wireless
        controller.addHostListener(listener)
        createChannel()
        initLocks()
        // 无障碍假绑定自愈：投屏前台服务起来时后台对账一次（写名单走 WRITE_SECURE_SETTINGS，不碰本服务逻辑）。
        org.caro.receiver.vehicle.VehicleBridge.accessibility(this)?.reconcile("前台服务")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        leaving = false
        // 用 startForegroundService 起的服务必须尽快进前台，哪怕马上就要退出。
        if (!enterForeground()) return START_NOT_STICKY
        if (!controller.wantsForeground) leave()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        (application as? CaroApp)?.restoreVehicleYieldOnExit("无线服务/应用从最近任务划掉")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        releaseLocks()
        controller.removeHostListener(listener)
        if (inForeground) controller.serviceInForeground = false
        if (!leaving) controller.onServiceDestroyed()
        (application as? CaroApp)?.restoreVehicleYieldOnExit("无线投屏服务销毁")
        // 投屏会话断开：自动全量日志上报补一次增量（有网且配置正确才动，无网继续本地积攒）。
        org.caro.receiver.diagnostics.AutoLogUploader.requestDrain(applicationContext, "无线会话断开")
        stationSnapshot("无线服务结束")
        runCatching { unregisterReceiver(stationEvents) }
        super.onDestroy()
    }

    private fun enterForeground(): Boolean {
        val content = Content.of(controller.state.value, controller.autoRetryPending)
        return try {
            startAudioForeground(NOTIFICATION_ID, build(content), TAG)
            inForeground = true
            controller.serviceInForeground = true
            lastNotification = content
            acquireLocks()
            true
        } catch (e: RuntimeException) {
            Log.e(TAG, "进不了前台", e)
            controller.onServiceStartFailed("${e.javaClass.simpleName}：${e.message}")
            leaving = true
            stopSelf(lastStartId)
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
        if (leaving) return
        leaving = true
        releaseLocks()
        if (inForeground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            inForeground = false
            controller.serviceInForeground = false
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
            if (wakeLock?.isHeld == false) wakeLock?.acquire()
        } catch (e: RuntimeException) {
            Log.w(TAG, "申请 WakeLock 失败：${e.message}")
        }
    }

    private fun releaseLocks() {
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (e: RuntimeException) {
            // 忽略。
        }
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (e: RuntimeException) {
            // 忽略。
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
    }
}
