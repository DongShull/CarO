package io.github.dongshull.caro.projection

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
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
import io.github.dongshull.caro.AppIntents
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.R
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.projection.api.ProjectionPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 可拔插扩展协议（如 CarPlay）统一前台保活服务：
 * - 扩展协议进入活动态（准备/等待/连接/投屏）时自动升为前台，避免切回桌面或进 360 全景时被车机限频/查杀；
 * - Android 11+ 动态附加 `MICROPHONE` 与 `LOCATION` 前台类型，保证切后台通话/Siri 不断麦、车机 GPS 持续转发；
 * - 持有 `PARTIAL_WAKE_LOCK` 与低延迟 `WifiLock`，避免无线投屏息屏或切后台时网络抖动断流；
 * - 在 `onTaskRemoved()` 时第一时间清理比亚迪 HUD / 仪表导航卡片并触发高德避让强还原，防止最近任务划掉后残留。
 */
class ExtensionSessionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watchJob: Job? = null
    private var inForeground = false
    private var leaving = false
    private var latestStartId: Int? = null
    private var lastTitle: String? = null
    private var lastText: String? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        initLocks()
        val app = application as? CaroApp ?: return
        watchJob = scope.launch {
            app.projectionRegistry.extensions.collect { list ->
                onExtensionsChanged(list)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        leaving = false
        if (intent?.action == ACTION_STOP) {
            val app = application as? CaroApp
            io.github.dongshull.caro.connection.ManualStopGuard.markUserStopped(this, "通知栏停止扩展投屏")
            app?.projectionRegistryIfCreated?.stopAllExtensions()
            leave()
            return START_NOT_STICKY
        }
        val app = application as? CaroApp
        val active = app?.projectionRegistryIfCreated?.extensions?.value?.firstOrNull { it.state.isActive }
        val (title, text) = formatContent(active)
        if (!enterForeground(title, text, active?.protocol?.id)) return START_NOT_STICKY
        if (active == null) leave()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        val app = application as? CaroApp
        if (app != null) {
            runCatching { app.projectionRegistryIfCreated?.onTaskRemoved() }
            runCatching { app.projectionRegistryIfCreated?.stopAllExtensions() }
            app.restoreBydYieldOnExit("扩展投屏服务/应用从最近任务划掉", forceIgnoreActive = true)
        }
        leave()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        watchJob?.cancel()
        scope.cancel()
        releaseLocks()
        inForeground = false
        val app = application as? CaroApp
        if (!leaving) {
            runCatching { app?.projectionRegistryIfCreated?.stopAllExtensions() }
        }
        app?.restoreBydYieldOnExit("扩展投屏服务销毁", forceIgnoreActive = true)
        super.onDestroy()
    }

    private fun onExtensionsChanged(list: List<ExtensionUiSnapshot>) {
        val active = list.firstOrNull { it.state.isActive }
        if (active == null) {
            leave()
            return
        }
        if (!inForeground) return
        val (title, text) = formatContent(active)
        if (title == lastTitle && text == lastText) return
        lastTitle = title
        lastText = text
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        ) {
            try {
                NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification(title, text))
            } catch (e: SecurityException) {
                Log.w(TAG, "更新扩展投屏通知失败：${e.message}")
            }
        }
    }

    private fun enterForeground(title: String, text: String, protocolId: String?): Boolean {
        val notification = buildNotification(title, text)
        val fullType = foregroundType(protocolId)
        return try {
            try {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fullType)
            } catch (e: SecurityException) {
                // Android 14+ 后台拉起 FGS 不允许附带 MICROPHONE/LOCATION，立即降级为 CONNECTED_DEVICE 保活，杜绝崩溃。
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    fullType != ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                ) {
                    Log.w(TAG, "前台服务附带麦克风/定位类型被系统拒绝，降级为 connectedDevice 保活：${e.message}")
                    ServiceCompat.startForeground(
                        this,
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                    )
                } else {
                    throw e
                }
            }
            inForeground = true
            lastTitle = title
            lastText = text
            acquireLocks()
            true
        } catch (e: RuntimeException) {
            Log.e(TAG, "扩展投屏前台服务启动失败：${e.javaClass.simpleName}：${e.message}", e)
            leave()
            false
        }
    }

    private fun leave() {
        val startId = latestStartId ?: return
        if (leaving || !stopSelfResult(startId)) return
        leaving = true
        releaseLocks()
        if (inForeground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            inForeground = false
        }
    }

    private fun foregroundType(protocolId: String?): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (protocolId != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            io.github.dongshull.caro.settings.AudioPreferences(this).micEnabled &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        val needsLocation = protocolId?.let {
            (application as? CaroApp)?.projectionRegistryIfCreated?.backend(it)?.forwardsVehicleLocation
        } == true
        if (needsLocation && ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        }
        return types
    }

    private fun formatContent(active: ExtensionUiSnapshot?): Pair<String, String> {
        if (active == null) {
            return getString(R.string.app_name) to "扩展投屏保活中"
        }
        val name = active.protocol.displayName
        val detail = when (active.state.phase) {
            ProjectionPhase.PROJECTING -> {
                val dev = active.state.deviceName?.takeIf { it.isNotBlank() }
                if (dev != null) "正在投屏：$dev" else "正在投屏"
            }
            ProjectionPhase.CONNECTING, ProjectionPhase.PAIRING -> active.state.statusDetail ?: "正在连接手机…"
            ProjectionPhase.WAITING -> active.state.statusDetail ?: "等待手机连接…"
            ProjectionPhase.STOPPING -> "正在断开连接…"
            else -> active.state.statusDetail ?: "正在准备连接…"
        }
        return "$name · 运行中" to detail
    }

    private fun buildNotification(title: String, text: String): Notification {
        val stopIntent = Intent(this, ExtensionSessionService::class.java).setAction(ACTION_STOP)
        val stopFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val stopPending = PendingIntent.getService(this, 102, stopIntent, stopFlags)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(AppIntents.openApp(this))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, "断开", stopPending)
            .build()
    }

    private fun createChannel() {
        val channel = NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName("扩展投屏连接")
            .setDescription("保持 CarPlay 等扩展投屏在车机切后台或 360 全景时持续稳定运行")
            .setShowBadge(false)
            .build()
        NotificationManagerCompat.from(this).createNotificationChannel(channel)
    }

    private fun initLocks() {
        try {
            val pm = applicationContext.getSystemService(POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CarO:Extension")?.apply {
                setReferenceCounted(false)
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "创建扩展 WakeLock 失败：${e.message}")
        }
        try {
            val wm = applicationContext.getSystemService(WIFI_SERVICE) as? WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm?.createWifiLock(mode, "CarO:ExtensionWifi")?.apply {
                setReferenceCounted(false)
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "创建扩展 WifiLock 失败：${e.message}")
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireLocks() {
        io.github.dongshull.caro.root.RootWifi.reconcile(this)
        runCatching { if (wakeLock?.isHeld == false) wakeLock?.acquire() }
        runCatching { if (wifiLock?.isHeld == false) wifiLock?.acquire() }
    }

    private fun releaseLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
    }

    companion object {
        private const val TAG = "CarO-ExtService"
        private const val CHANNEL_ID = "extension_projection"
        private const val NOTIFICATION_ID = 1003
        private const val ACTION_STOP = "io.github.dongshull.caro.action.STOP_EXTENSION"

        fun start(context: Context) {
            val intent = Intent(context.applicationContext, ExtensionSessionService::class.java)
            try {
                ContextCompat.startForegroundService(context.applicationContext, intent)
            } catch (e: RuntimeException) {
                Log.w(TAG, "拉起扩展前台保活服务失败：${e.javaClass.simpleName}：${e.message}")
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context.applicationContext, ExtensionSessionService::class.java)
            runCatching { context.applicationContext.stopService(intent) }
        }
    }
}
