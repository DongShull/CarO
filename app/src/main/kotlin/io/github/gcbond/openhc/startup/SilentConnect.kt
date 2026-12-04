package io.github.gcbond.openhc.startup

import android.content.BroadcastReceiver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.gcbond.openhc.IdentityLoader
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.connection.ConnectionUiState
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.net.VpnConsent
import io.github.gcbond.openhc.wireless.WirelessNetworkPlan
import io.github.gcbond.openhc.wireless.WirelessUiState

internal class SilentBootWatch(
    private val app: OpenHcApp,
    private val pending: BroadcastReceiver.PendingResult?,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val atMillis = System.currentTimeMillis()
    private val sinceBootMillis = SystemClock.elapsedRealtime()
    private val installStamp = BootStart.installedAtMillis(app)
    private var route = BootRoute.OPEN_UI
    private var startedAt = 0L
    private var done = false

    fun start() {
        val kind = if (BootStartPolicy.isFreshBoot(sinceBootMillis)) "系统刚启动" else "系统已运行 ${sinceBootMillis / 60_000} 分钟"
        val hiCar = app.hiCarRuntime
        if (hiCar == null) {
            openUi("尚未安装华为 HiCar 协议模块")
            return
        }
        route = SilentConnectPolicy.route(
            silent = true,
            waitForCable = BootStart.waitForCable(app),
            identityLoaded = IdentityLoader.load(app) is IdentityLoader.Result.Loaded,
            vpnGranted = VpnConsent.isGranted(app),
            wirelessPermissionsGranted = BootStart.wirelessPermissionsGranted(app),
            hotspotSupported = WirelessNetworkPlan.hotspotSupported(Build.VERSION.SDK_INT),
        )
        Log.i(BootStart.TAG, "收到开机广播（$kind），开机静默连接开着：$route，安卓 API ${Build.VERSION.SDK_INT}")
        if (route.opensUi) return openUi("后台等待缺前提（$route）")
        record(BootOutcome.PENDING)
        if (route == BootRoute.SILENT_WIRED) startWired() else hiCar.wireless.onSilentBoot()
        startedAt = SystemClock.elapsedRealtime()
        handler.postDelayed(::check, SilentConnectPolicy.POLL_MS)
    }

    private fun startWired() {
        val hiCar = app.hiCarRuntime ?: return
        hiCar.wireless.yieldToWired()
        hiCar.wired.start()
    }

    private fun check() {
        if (done) return
        val deadline = SystemClock.elapsedRealtime() - startedAt >= SilentConnectPolicy.SETTLE_LIMIT_MS
        val result = SilentConnectPolicy.check(route, snapshot(), deadline)
        when (result) {
            SilentCheck.PENDING -> handler.postDelayed(::check, SilentConnectPolicy.POLL_MS)
            SilentCheck.OPEN_UI -> openUi("后台等待没建立起来（${snapshotText()}）")
            SilentCheck.WIRED_INSTEAD -> {
                route = SilentConnectPolicy.wiredRoute(VpnConsent.isGranted(app))
                if (route.opensUi) return openUi("用不了无线，改等插线也缺前提（$route）")
                Log.i(BootStart.TAG, "开机静默连接：这台车机用不了无线，改在后台等插线")
                startWired()
                startedAt = SystemClock.elapsedRealtime()
                handler.postDelayed(::check, SilentConnectPolicy.POLL_MS)
            }
            SilentCheck.WAITING, SilentCheck.STANDBY -> {
                done = true
                SilentConnectPolicy.outcome(route, result)?.let { record(it) }
                Log.i(BootStart.TAG, "开机静默连接：$result（${snapshotText()}），不打开界面")
                pending?.finish()
            }
        }
    }

    private fun snapshot(): SilentSnapshot {
        val hiCar = app.hiCarRuntime
        val wired = hiCar?.wired
        val wiredState = wired?.state?.value ?: ConnectionUiState()
        val wireless = hiCar?.wireless
        return SilentSnapshot(
            wiredWaiting = wired != null && wired.wantsForeground && wired.serviceInForeground,
            wiredBlocked = wired != null && !wiredState.active && wiredState.notice != null && !wired.wantsForeground,
            wirelessWaiting = wireless != null && wireless.wantsForeground && wireless.serviceInForeground,
            wirelessHold = wireless?.state?.value?.autoHold,
        )
    }

    private fun snapshotText(): String {
        val s = snapshot()
        return "有线 ${if (s.wiredWaiting) "在等" else if (s.wiredBlocked) "开始不了" else "没在等"}，" +
            "无线 ${if (s.wirelessWaiting) "在等" else "没在等（${s.wirelessHold ?: "还没判断"}）"}"
    }

    private fun openUi(why: String) {
        done = true
        handler.removeCallbacksAndMessages(null)
        Log.i(BootStart.TAG, "开机静默连接：$why，改为打开界面")
        BootLaunchWatch(app, pending).start()
    }

    private fun record(outcome: BootOutcome) {
        try {
            BootStart.saveRecord(app, BootRecord(atMillis, sinceBootMillis, outcome, installStamp))
        } catch (e: RuntimeException) {
            Log.w(BootStart.TAG, "记录开机结果失败：${e.message}")
        }
    }
}

internal class ProjectionSurfacer(private val app: OpenHcApp) {
    private val tracker = SilentSurfaceTracker()

    fun onStateChanged() {
        val hiCar = app.hiCarRuntime ?: return
        val wired = if (hiCar.wiredCreated) hiCar.wired.state.value else ConnectionUiState()
        val wireless = if (hiCar.wirelessCreated) hiCar.wireless.state.value else WirelessUiState()
        val surface = tracker.observe(
            uiVisible = app.uiVisibility.visible,
            wiredPhase = wired.phase,
            wiredAttempt = wired.attempt,
            wirelessPhase = wireless.phase,
            wirelessStep = wireless.step,
            wirelessAttempt = wireless.attempt,
        ) { BootStart.silentEffective(app) } ?: return
        val overlay = !BootStartPolicy.overlayRequired(Build.VERSION.SDK_INT) || BootStart.canDrawOverlays(app)
        Log.i(
            BootStart.TAG,
            "开机静默连接：${if (surface.wireless) "无线" else "有线"}第 ${surface.attempt} 次连接 ${surface.what}，" +
                "界面不在前台，带到前台${if (overlay) "" else "（没有悬浮窗权限，多半被系统拦下）"}",
        )
        try {
            app.startActivity(BootStart.surfaceIntent(app))
        } catch (e: RuntimeException) {
            Log.w(BootStart.TAG, "带不到前台：${e.javaClass.simpleName}：${e.message}")
        }
    }
}
