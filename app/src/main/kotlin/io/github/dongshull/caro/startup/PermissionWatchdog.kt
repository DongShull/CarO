package io.github.dongshull.caro.startup

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import io.github.dongshull.caro.CaroApp
import io.github.dongshull.caro.adb.AdbAuthState
import io.github.dongshull.caro.input.AccessibilityRecoveryStore
import io.github.dongshull.caro.input.CaroWheelKeyService
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.settings.WirelessPreferences
import io.github.dongshull.caro.wifi.AdbSwitchResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 进程级全权限授权看门狗（0.3.51 改进 1 & 改进 2）：
 * - 挂在现有 `CaroApp` 进程与前台服务周期内，不新增独立进程；
 * - 每 5 分钟定期自检，并在 `应用启动 / BOOT_COMPLETED / ACTION_SCREEN_ON / 投屏开始 / 向导完成 / ADB 授权通过` 时加急巡检；
 * - 第一层静默自愈：持 `WRITE_SECURE_SETTINGS` 自写回无障碍列表（保留其他 App 条目）、本机 ADB `APPROVED` 时批量补齐后台 appops / WRITE_SETTINGS / VPN / 电池白名单 / WRITE_SECURE_SETTINGS；
 * - 连续写回未绑定后只更新状态，车主可从设置进入系统页处理。
 */
internal class PermissionWatchdog(private val app: CaroApp) {

    private val worker = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "CarO-AuthWatchdog").apply { isDaemon = true }
    }
    private val started = AtomicBoolean(false)
    private val sweepQueued = AtomicBoolean(false)
    private var periodicFuture: ScheduledFuture<*>? = null
    private val consecutiveA11yFailures = AtomicInteger(0)
    private val lastAdbHealAtMs = AtomicLong(0L)

    private val _a11yState = MutableStateFlow(PermissionWatchdogPolicy.A11yWatchdogState.HEALTHY)
    val a11yState: StateFlow<PermissionWatchdogPolicy.A11yWatchdogState> = _a11yState.asStateFlow()

    /** 启动每 5 分钟一次的周期巡检，并立即执行一次启动自查。 */
    fun start(reason: String = "应用启动") {
        if (started.compareAndSet(false, true)) {
            periodicFuture = worker.scheduleWithFixedDelay(
                { runCatching { runSweep("5分钟周期巡检") } },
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
            runCatching { runSweep(reason) }
                .onFailure { Log.w(TAG, "看门狗巡检异常（$reason）：${it.javaClass.simpleName}: ${it.message}") }
        }
    }

    private fun runSweep(reason: String) {
        val nowMs = SystemClock.elapsedRealtime()

        // 1. 第一层 B：若本机 ADB 已授权，按需静默批量补齐 shell 级权限/appops/电池白名单。
        var hasWriteSecure = hasPermission(Manifest.permission.WRITE_SECURE_SETTINGS)
        val adbState = app.localAdbManagerIfCreated?.authSnapshot?.value?.state ?: AdbAuthState.UNKNOWN
        val wireless = WirelessPreferences(app)
        val keys = io.github.dongshull.caro.settings.MediaKeyPreferences(app)
        val needsWheelService = keys.anyEnabled || keys.blockCarVoiceDuringProjection ||
            (wireless.bluetoothSilentMode && !wireless.wiredOnly)
        val locallyManagedAccessibility = needsWheelService && AccessibilityRecoveryStore.wasEverBound(app) &&
            !CaroWheelKeyService.requiresManualBinding(app)
        val needsOverlay = BootStartPolicy.overlayRequired(Build.VERSION.SDK_INT) &&
            (BootStart.isEnabled(app) || (!wireless.wiredOnly && wireless.bluetoothSilentMode))
        val shouldRunAdbHeal = adbState == AdbAuthState.APPROVED &&
            (locallyManagedAccessibility || needsOverlay) &&
            (lastAdbHealAtMs.get() == 0L || nowMs - lastAdbHealAtMs.get() >= ADB_HEAL_MIN_INTERVAL_MS)
        if (shouldRunAdbHeal) {
            lastAdbHealAtMs.set(nowMs)
            val needOverlayOp = needsOverlay && !BootStart.canDrawOverlays(app)
            val cmd = PermissionWatchdogPolicy.buildLayer1AdbHealCommand(
                packageName = app.packageName,
                grantWriteSecureSettings = locallyManagedAccessibility && !hasWriteSecure,
                grantOverlayAppOp = needOverlayOp,
            )
            val (res, out) = app.localAdbManager.runSilentShellSync(cmd, "看门狗第一层自愈/$reason")
            if (res == AdbSwitchResult.DONE && "CARO_WATCHDOG_OK" in out) {
                val nowGranted = hasPermission(Manifest.permission.WRITE_SECURE_SETTINGS)
                if (!hasWriteSecure && nowGranted) {
                    Log.i(TAG, "看门狗静默 ADB 自愈成功（$reason）：已自动补授 WRITE_SECURE_SETTINGS 与后台 appops/电池白名单")
                } else {
                    Log.d(TAG, "看门狗静默 ADB 自愈校验完成（$reason）：后台 appops 与电池白名单已对齐")
                }
                hasWriteSecure = nowGranted
            }
        }

        // 2. 第一层 A：检测并自愈无障碍服务（0.3.54 改进 2b：连续 3 次写回不绑定即收敛为「待人工确认」态，本点火周期不再循环写回刷屏）。
        val bootId = currentBootId()
        if (CaroWheelKeyService.isConnected) {
            val prevFailures = consecutiveA11yFailures.getAndSet(0)
            val wasPaused = loadPausedBootId() != null
            if (wasPaused) savePausedBootId(null)
            _a11yState.value = PermissionWatchdogPolicy.A11yWatchdogState.HEALTHY
            if (prevFailures > 0 || wasPaused) {
                Log.i(TAG, "看门狗确认方向盘无障碍服务已恢复绑定，重置失败计数与待人工确认状态")
            }
        } else if (locallyManagedAccessibility && hasWriteSecure) {
            val pausedBootId = loadPausedBootId()
            if (PermissionWatchdogPolicy.isAwaitingManualInCurrentBoot(pausedBootId, bootId)) {
                _a11yState.value = PermissionWatchdogPolicy.A11yWatchdogState.AWAITING_MANUAL
                Log.d(TAG, "无障碍本点火周期已进入「待人工确认」态，跳过重复自动写回（$reason）")
            } else {
                if (pausedBootId != null) {
                    // 新点火周期自动重置，再尝试一轮自愈
                    savePausedBootId(null)
                    consecutiveA11yFailures.set(0)
                }
                val listedBefore = CaroWheelKeyService.isListedEnabled(app)
                Log.i(
                    TAG,
                    "看门狗检测到无障碍服务未绑定（$reason，列表包含=$listedBefore），准备持 WRITE_SECURE_SETTINGS 静默写回",
                )
                val writeResult = CaroWheelKeyService.trySelfWriteEnabledList(app, "看门狗/$reason")
                var boundAfter = CaroWheelKeyService.isConnected
                if (writeResult == CaroWheelKeyService.SelfWriteResult.WRITTEN && !boundAfter) {
                    // 等待系统 AccessibilityManagerService 完成 bindService（最多 4 秒，每 400ms 复查一次）。
                    val deadline = SystemClock.elapsedRealtime() + A11Y_BIND_WAIT_MS
                    while (SystemClock.elapsedRealtime() < deadline) {
                        if (CaroWheelKeyService.isConnected) {
                            boundAfter = true
                            break
                        }
                        try {
                            Thread.sleep(400L)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            break
                        }
                    }
                }
                val decision = PermissionWatchdogPolicy.evaluateAccessibilityOutcome(
                    previousFailureCount = consecutiveA11yFailures.get(),
                    boundAfterWrite = boundAfter,
                )
                consecutiveA11yFailures.set(decision.nextFailureCount)
                if (boundAfter) {
                    savePausedBootId(null)
                    _a11yState.value = PermissionWatchdogPolicy.A11yWatchdogState.HEALTHY
                    Log.i(TAG, "看门狗无障碍静默写回并重新绑定成功（$reason），用户零感知自愈完成")
                } else if (decision.enterAwaitingManual) {
                    savePausedBootId(bootId)
                    _a11yState.value = PermissionWatchdogPolicy.A11yWatchdogState.AWAITING_MANUAL
                    Log.w(
                        TAG,
                        "看门狗连续 ${decision.nextFailureCount} 次无障碍写回仍未绑定（$reason），本点火周期停止自动写回并转为「待人工确认」态",
                    )
                } else {
                    _a11yState.value = PermissionWatchdogPolicy.A11yWatchdogState.RETRYING
                    Log.w(
                        TAG,
                        "看门狗本次无障碍写回后尚未回调绑定（第 ${decision.nextFailureCount}/${PermissionWatchdogPolicy.MAX_CONSECUTIVE_A11Y_WRITE_FAILURES} 次，$reason）",
                    )
                }
            }
        } else {
            _a11yState.value = if (needsWheelService || CaroWheelKeyService.isListedEnabled(app)) {
                PermissionWatchdogPolicy.A11yWatchdogState.AWAITING_MANUAL
            } else {
                PermissionWatchdogPolicy.A11yWatchdogState.HEALTHY
            }
        }

        // 3. 车机高德让路一致性兜底（未投屏但存在残留待恢复记录时自动拉起恢复）。
        if (!app.hasAnyProjectionActive()) {
            app.recoverAdbSwitchesIfNeeded("看门狗巡检/$reason")
        }

    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(app, permission) == PackageManager.PERMISSION_GRANTED

    private fun currentBootId(): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val count = runCatching { Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1) }.getOrDefault(-1)
            if (count >= 0) return "boot_$count"
        }
        val approxBootBucket = (System.currentTimeMillis() - SystemClock.elapsedRealtime()) / 120_000L
        return "boot_epoch_$approxBootBucket"
    }

    private fun loadPausedBootId(): String? =
        app.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE).getString(KEY_A11Y_PAUSED_BOOT_ID, null)

    private fun savePausedBootId(bootId: String?) {
        app.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE).edit {
            if (bootId == null) remove(KEY_A11Y_PAUSED_BOOT_ID) else putString(KEY_A11Y_PAUSED_BOOT_ID, bootId)
        }
    }

    private companion object {
        const val TAG = "CarO-Watchdog"
        const val PREFS_FILE = "caro-watchdog"
        const val KEY_A11Y_PAUSED_BOOT_ID = "a11y_awaiting_manual_boot_id"
        const val A11Y_BIND_WAIT_MS = 4_000L
        const val ADB_HEAL_MIN_INTERVAL_MS = 5 * 60_000L
    }
}
