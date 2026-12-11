package io.github.dongshull.caro.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.widget.RemoteViews
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.MainActivity
import io.github.dongshull.caro.R
import io.github.dongshull.caro.connection.ManualStopGuard
import io.github.dongshull.caro.connection.ManualStopPolicy
import io.github.dongshull.caro.connection.Phase
import io.github.dongshull.caro.device.DeviceProfile
import io.github.dongshull.caro.multidevice.MultiDeviceLogic
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.platform.net.VpnConsent
import io.github.dongshull.caro.settings.AppSettings
import io.github.dongshull.caro.settings.WiredNetworkMode
import io.github.dongshull.caro.settings.WiredNetworkPreferences
import io.github.dongshull.caro.settings.WirelessPreferences
import io.github.dongshull.caro.startup.BootStart
import io.github.dongshull.caro.startup.ConnectionLaunchToken
import io.github.dongshull.caro.wireless.WirelessPhase
import java.util.concurrent.atomic.AtomicLong

/**
 * 桌面小组件广播动作与刷新器（0.3.54 改进 3，复刻车机酷我小组件 RemoteViews + PendingIntent.getBroadcast 机制）：
 * - 点击按钮由桌面代发显式广播，即使 CarO 进程被杀也可唤醒进程直接执行连接/停止；
 * - 「停止」置位 [ManualStopGuard] 抑制自动重连；「连接」清除抑制并发起投屏；
 * - 状态变化时实时推送更新到 2×2 基础控制卡（[CaroControlWidgetProvider]）与 4×1 横条控制卡（[CaroBarWidgetProvider]）。
 */
internal object CaroWidgetActions {
    const val ACTION_CONNECT = "io.github.dongshull.caro.widget.CONNECT"
    const val ACTION_STOP = "io.github.dongshull.caro.widget.STOP"
    const val ACTION_SWITCH_PROTOCOL = "io.github.dongshull.caro.widget.SWITCH_PROTOCOL"
    const val ACTION_REFRESH = "io.github.dongshull.caro.widget.REFRESH"
}

internal object CaroWidgetUpdater {
    private const val TAG = "CarO-Widget"
    private const val TELEMETRY_THROTTLE_MS = 4_000L
    private val lastTelemetryUpdateAtMs = AtomicLong(0L)

    /** 投屏帧率遥测刷新（节流每 4 秒最多刷新一次小组件，避免高频跨进程 Binder 开销）。 */
    fun updateTelemetryThrottled(context: Context) {
        val now = SystemClock.elapsedRealtime()
        val prev = lastTelemetryUpdateAtMs.get()
        if (now - prev < TELEMETRY_THROTTLE_MS) return
        if (!lastTelemetryUpdateAtMs.compareAndSet(prev, now)) return
        updateAll(context)
    }

    /** 立即刷新桌面上所有 CarO 小组件（2×2 与 4×1）。 */
    fun updateAll(context: Context) {
        val app = context.applicationContext ?: context
        val mgr = runCatching { AppWidgetManager.getInstance(app) }.getOrNull() ?: return
        val controlIds = runCatching {
            mgr.getAppWidgetIds(ComponentName(app, CaroControlWidgetProvider::class.java))
        }.getOrDefault(IntArray(0))
        val barIds = runCatching {
            mgr.getAppWidgetIds(ComponentName(app, CaroBarWidgetProvider::class.java))
        }.getOrDefault(IntArray(0))
        if (controlIds.isEmpty() && barIds.isEmpty()) return

        val snap = buildCurrentSnapshot(app)
        if (controlIds.isNotEmpty()) {
            val views = buildViews(app, R.layout.widget_caro_control, CaroControlWidgetProvider::class.java, snap, allowProtocolToggle = false)
            runCatching { mgr.updateAppWidget(controlIds, views) }
                .onFailure { Log.w(TAG, "刷新 2×2 小组件失败：${it.message}") }
        }
        if (barIds.isNotEmpty()) {
            val views = buildViews(app, R.layout.widget_caro_bar, CaroBarWidgetProvider::class.java, snap, allowProtocolToggle = true)
            runCatching { mgr.updateAppWidget(barIds, views) }
                .onFailure { Log.w(TAG, "刷新 4×1 小组件失败：${it.message}") }
        }
    }

    private fun buildCurrentSnapshot(context: Context): CaroWidgetLogic.Snapshot {
        val caroApp = context.applicationContext as? CaroApp
        val wired = caroApp?.connectionIfCreated?.state?.value
        val wireless = caroApp?.wirelessIfCreated?.state?.value
        val extensions = caroApp?.projectionRegistryIfCreated?.extensions?.value.orEmpty()
        val enabledExts = extensions.filter { it.enabled }
        val activeExt = enabledExts.firstOrNull { it.state.isActive }
        val hasCarPlay = enabledExts.any { it.protocol.id == MultiDeviceLogic.PROTOCOL_CARPLAY }

        val wiredActive = wired != null && wired.phase != Phase.IDLE
        val wirelessActive = wireless != null && wireless.phase != WirelessPhase.IDLE
        val isActive = wiredActive || wirelessActive || activeExt != null
        val isProjecting = wired?.phase == Phase.PROJECTING ||
            wireless?.phase == WirelessPhase.PROJECTING ||
            activeExt?.state?.isProjecting == true

        val activeProtoName = when {
            activeExt != null -> activeExt.protocol.displayName
            wiredActive -> "HiCar 有线"
            wirelessActive -> "HiCar 无线"
            else -> null
        }
        val telemetry = DeviceProfile.telemetry.value
        val liveFps = if (isProjecting && telemetry.active) telemetry.fps else 0
        val suppressed = ManualStopGuard.ensureLoaded(context).suppressed
        val settings = AppSettings(context)
        return CaroWidgetLogic.buildSnapshot(
            isActive = isActive,
            isProjecting = isProjecting,
            activeProtocolName = activeProtoName,
            protocolMode = settings.protocolMode,
            hasCarPlayExtension = hasCarPlay,
            userStopped = suppressed,
            liveFps = liveFps,
        )
    }

    private fun buildViews(
        context: Context,
        layoutResId: Int,
        providerClass: Class<out AppWidgetProvider>,
        snap: CaroWidgetLogic.Snapshot,
        allowProtocolToggle: Boolean,
    ): RemoteViews {
        val rv = RemoteViews(context.packageName, layoutResId)
        rv.setTextViewText(R.id.widget_status_title, snap.statusTitle)
        rv.setTextViewText(R.id.widget_status_subtitle, snap.subtitle)
        rv.setTextViewText(R.id.widget_protocol_badge, snap.protocolBadge)
        rv.setTextViewText(R.id.widget_primary_btn, snap.primaryButtonText)
        rv.setInt(
            R.id.widget_primary_btn,
            "setBackgroundResource",
            if (snap.isActive) R.drawable.widget_btn_stop else R.drawable.widget_btn_connect,
        )

        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        }
        val openAppPending = PendingIntent.getActivity(
            context,
            layoutResId,
            openAppIntent,
            pendingIntentFlags(),
        )
        rv.setOnClickPendingIntent(R.id.widget_root, openAppPending)

        val primaryAction = if (snap.isActive) CaroWidgetActions.ACTION_STOP else CaroWidgetActions.ACTION_CONNECT
        val primaryIntent = Intent(context, providerClass).setAction(primaryAction)
        val wiredRequested = WirelessPreferences(context).wiredOnly || BootStart.phonePlugged(context)
        val requiresVpnConsent = wiredRequested &&
            AppSettings(context).protocolMode != AppSettings.PROTOCOL_MODE_CARPLAY &&
            WiredNetworkPreferences(context).mode == WiredNetworkMode.TUN &&
            !VpnConsent.isGranted(context)
        val primaryPending = if (!snap.isActive && requiresVpnConsent) {
            PendingIntent.getActivity(context, layoutResId + 1, widgetConnectIntent(context), pendingIntentFlags())
        } else {
            PendingIntent.getBroadcast(context, layoutResId + 1, primaryIntent, pendingIntentFlags())
        }
        rv.setOnClickPendingIntent(R.id.widget_primary_btn, primaryPending)

        if (allowProtocolToggle) {
            val switchIntent = Intent(context, providerClass).setAction(CaroWidgetActions.ACTION_SWITCH_PROTOCOL)
            val switchPending = PendingIntent.getBroadcast(
                context,
                layoutResId + 2,
                switchIntent,
                pendingIntentFlags(),
            )
            rv.setOnClickPendingIntent(R.id.widget_protocol_badge, switchPending)
        }
        return rv
    }

    private fun pendingIntentFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
}

abstract class CaroBaseWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        CaroWidgetUpdater.updateAll(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val action = intent.action ?: return
        when (action) {
            CaroWidgetActions.ACTION_CONNECT -> handleConnect(context)
            CaroWidgetActions.ACTION_STOP -> handleStop(context)
            CaroWidgetActions.ACTION_SWITCH_PROTOCOL -> handleSwitchProtocol(context)
            CaroWidgetActions.ACTION_REFRESH -> CaroWidgetUpdater.updateAll(context)
        }
    }

    private fun handleConnect(context: Context) {
        val app = context.applicationContext as? CaroApp
        Log.i(TAG, "桌面小组件收到「连接」广播")
        ManualStopGuard.clearUserStopped(context, "桌面小组件点击连接")
        if (app == null) {
            launchMainForConnect(context)
            return
        }
        val settings = AppSettings(app)
        val wp = WirelessPreferences(app)
        val carplaySelected = settings.protocolMode == AppSettings.PROTOCOL_MODE_CARPLAY
        if (!carplaySelected) {
            val plugged = BootStart.phonePlugged(app)
            if (wp.wiredOnly || plugged) {
                val wiredMode = WiredNetworkPreferences(app).mode
                if (wiredMode != WiredNetworkMode.TUN || VpnConsent.isGranted(app)) {
                    app.wirelessIfCreated?.yieldToWired(plugged = plugged)
                    app.connection.start()
                    CaroWidgetUpdater.updateAll(app)
                    return
                }
            } else {
                val lastPhone = wp.lastPhone
                if (!lastPhone.isNullOrBlank() && BootStart.wirelessPermissionsGranted(app)) {
                    app.wireless.reconnectPhone(lastPhone, "桌面小组件点击连接")
                    CaroWidgetUpdater.updateAll(app)
                    return
                }
            }
        }
        launchMainForConnect(app)
        CaroWidgetUpdater.updateAll(app)
    }

    private fun handleStop(context: Context) {
        val app = context.applicationContext as? CaroApp
        Log.i(TAG, "桌面小组件收到「停止」广播，置位手动停止抑制并断开全部投屏")
        ManualStopGuard.markUserStopped(context, "桌面小组件点击停止")
        app?.connectionIfCreated?.stop(userInitiated = true)
        app?.wirelessIfCreated?.stop(userInitiated = true)
        app?.projectionRegistryIfCreated?.stopAllExtensions()
        CaroWidgetUpdater.updateAll(context)
    }

    private fun handleSwitchProtocol(context: Context) {
        val app = context.applicationContext as? CaroApp
        val hasCarPlay = app?.projectionRegistry?.extensions?.value
            ?.any { it.enabled && it.protocol.id == MultiDeviceLogic.PROTOCOL_CARPLAY } == true
        val settings = AppSettings(context)
        val next = CaroWidgetLogic.nextProtocolMode(settings.protocolMode, hasCarPlay)
        settings.protocolMode = next
        if (next == AppSettings.DEFAULT_PROTOCOL_HICAR || next == AppSettings.PROTOCOL_MODE_CARPLAY) {
            settings.defaultProtocolId = next
        }
        Log.i(TAG, "桌面小组件切换协议模式 -> $next")
        CaroWidgetUpdater.updateAll(context)
    }

    private fun launchMainForConnect(context: Context) {
        runCatching { context.startActivity(widgetConnectIntent(context)) }
            .onFailure { Log.w(TAG, "桌面小组件拉起主界面失败：${it.message}") }
    }

    private companion object {
        const val TAG = "CarO-Widget"
    }
}

/** 2×2 基础控制小组件（状态 + 协议徽章 + 连接/停止双态按钮）。 */
class CaroControlWidgetProvider : CaroBaseWidgetProvider()

/** 4×1 横条控制小组件（状态 + 点击徽章切换协议 + 连接/停止双态按钮）。 */
class CaroBarWidgetProvider : CaroBaseWidgetProvider()


private fun widgetConnectIntent(context: Context): Intent =
    ConnectionLaunchToken.attach(
        context,
        Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            .putExtra(ManualStopPolicy.EXTRA_WIDGET_CONNECT, true),
        ManualStopPolicy.EXTRA_WIDGET_CONNECT,
        reusePending = true,
    )
