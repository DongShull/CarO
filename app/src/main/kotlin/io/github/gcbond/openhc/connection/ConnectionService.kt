package io.github.gcbond.openhc.connection

import android.Manifest
import android.app.Notification
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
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
import io.github.gcbond.openhc.host.HiCarWiredBridge
import io.github.gcbond.openhc.host.R
import io.github.gcbond.openhc.platform.log.Log

/**
 * 有线投屏前台服务壳：本身零 HiCar 协议逻辑，只把前台状态与通知委派给已加载的 `hicar` 补丁调度器。
 */
class ConnectionService : Service() {

    private var controller: HiCarWiredBridge? = null
    private var inForeground = false
    private var lastStartId = 0
    private var leaving = false
    private var lastNotification: NotificationContent? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val listener = HiCarWiredBridge.HostListener { onControllerChanged() }

    override fun onCreate() {
        super.onCreate()
        controller = (application as? OpenHcApp)?.hiCarRuntime?.wired
        controller?.addHostListener(listener)
        createChannel()
        try {
            val pm = applicationContext.getSystemService(POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OpenHC:Wired")?.apply { setReferenceCounted(false) }
        } catch (e: RuntimeException) {
            Log.w(TAG, "创建有线 WakeLock 失败：${e.message}")
        }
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
        releaseWakeLock()
        val ctrl = controller
        if (ctrl != null) {
            ctrl.removeHostListener(listener)
            if (inForeground) ctrl.serviceInForeground = false
            if (!leaving) ctrl.onServiceDestroyed()
        }
        super.onDestroy()
    }

    private fun enterForeground(ctrl: HiCarWiredBridge): Boolean {
        val content = NotificationContent.of(ctrl.state.value)
        return try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, build(content), foregroundType())
            inForeground = true
            ctrl.serviceInForeground = true
            lastNotification = content
            try {
                if (wakeLock?.isHeld == false) wakeLock?.acquire()
            } catch (e: RuntimeException) {
                Log.w(TAG, "申请有线 WakeLock 失败：${e.message}")
            }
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
        val content = NotificationContent.of(ctrl.state.value)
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
        releaseWakeLock()
        if (inForeground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            inForeground = false
            controller?.serviceInForeground = false
        }
        stopSelf(lastStartId)
    }

    private fun releaseWakeLock() {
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

    private fun build(content: NotificationContent): Notification =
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

    private data class NotificationContent(val title: Int, val text: Int) {
        companion object {
            fun of(state: ConnectionUiState): NotificationContent = when (state.phase) {
                Phase.PROJECTING -> NotificationContent(R.string.notification_projecting, R.string.notification_projecting_text)
                Phase.PAIRING -> NotificationContent(R.string.notification_connecting, R.string.notification_pairing_text)
                Phase.CONFIRM_ON_PHONE, Phase.CONNECTING, Phase.WAITING_USB_PERMISSION, Phase.USB_DEBUGGING_ON ->
                    NotificationContent(R.string.notification_connecting, R.string.notification_connecting_text)
                Phase.REPLUG_REQUIRED -> NotificationContent(R.string.notification_waiting, R.string.notification_replug_text)
                Phase.STOPPING -> NotificationContent(R.string.notification_waiting, R.string.notification_stopping_text)
                Phase.IDLE, Phase.PREPARING, Phase.WAITING_FOR_PHONE ->
                    NotificationContent(R.string.notification_waiting, R.string.notification_waiting_text)
            }
        }
    }

    private companion object {
        const val TAG = "OpenHC-Connection"
        const val CHANNEL_ID = "connection"
        const val NOTIFICATION_ID = 1
    }
}
