package io.github.dongshull.caro.startup

import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.input.CaroWheelKeyService
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.settings.WirelessPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 周期检查无障碍绑定状态和待恢复的投屏租约。 */
internal class PermissionWatchdog(private val app: CaroApp) {

    private val worker = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "CarO-AuthWatchdog").apply { isDaemon = true }
    }
    private val started = AtomicBoolean(false)
    private val sweepQueued = AtomicBoolean(false)
    private val _a11yState = MutableStateFlow(PermissionWatchdogPolicy.A11yWatchdogState.HEALTHY)
    val a11yState: StateFlow<PermissionWatchdogPolicy.A11yWatchdogState> = _a11yState.asStateFlow()

    /** 启动每 5 分钟一次的周期巡检，并立即执行一次启动自查。 */
    fun start(reason: String = "应用启动") {
        if (started.compareAndSet(false, true)) {
            worker.scheduleWithFixedDelay(
                { sweepSafely("5分钟周期巡检") },
                PermissionWatchdogPolicy.SWEEP_INTERVAL_MINUTES,
                PermissionWatchdogPolicy.SWEEP_INTERVAL_MINUTES,
                TimeUnit.MINUTES,
            )
            Log.i(TAG, "全权限授权看门狗已启动（周期 ${PermissionWatchdogPolicy.SWEEP_INTERVAL_MINUTES} 分钟，台账 ${PermissionWatchdogPolicy.LEDGER.size} 项）")
        }
        triggerNow(reason)
    }

    /** 加急触发一次巡检（开机、亮屏、投屏开始、ADB 授权通过、首次向导完成）。 */
    fun triggerNow(reason: String) {
        if (!sweepQueued.compareAndSet(false, true)) return
        worker.execute {
            sweepQueued.set(false)
            sweepSafely(reason)
        }
    }

    private fun sweepSafely(reason: String) {
        runCatching { runSweep(reason) }
            .onFailure { Log.w(TAG, "看门狗巡检异常（$reason）：${it.javaClass.simpleName}: ${it.message}") }
    }

    private fun runSweep(reason: String) {
        val wireless = WirelessPreferences(app)
        val keys = io.github.dongshull.caro.settings.MediaKeyPreferences(app)
        val needsWheelService = keys.anyEnabled || keys.blockCarVoiceDuringProjection ||
            (wireless.bluetoothSilentMode && !wireless.wiredOnly)
        val state = if (!CaroWheelKeyService.isConnected &&
            (needsWheelService || CaroWheelKeyService.isListedEnabled(app))
        ) {
            PermissionWatchdogPolicy.A11yWatchdogState.AWAITING_MANUAL
        } else {
            PermissionWatchdogPolicy.A11yWatchdogState.HEALTHY
        }
        if (_a11yState.value != state) Log.i(TAG, "无障碍绑定状态更新（$reason）：$state")
        _a11yState.value = state
        if (!app.hasAnyProjectionActive()) {
            app.recoverAdbSwitchesIfNeeded("看门狗巡检/$reason")
        }
    }

    private companion object {
        const val TAG = "CarO-Watchdog"
    }
}
