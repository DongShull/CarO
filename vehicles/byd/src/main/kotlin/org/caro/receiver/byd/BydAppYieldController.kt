package org.caro.receiver.byd

import org.caro.receiver.platform.log.BydResults

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.edit
import org.caro.receiver.platform.log.Log
import org.caro.receiver.vehicle.api.AdbChannelResult
import org.caro.receiver.vehicle.api.VehicleAdbChannel
import org.caro.receiver.vehicle.api.VehicleAdbConnection
import org.caro.receiver.wifi.AdbSwitchResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 投屏认证期间自动停用车机高德与全退出路径强还原控制器（HiCar + CarPlay 双协议通用）：
 * - 经底座的本机网络 ADB 通道（`127.0.0.1:5555`，钥匙归底座保管，车型侧不接触）跑命令；
 * - 投屏认证进入时以静默 ADB（`mayAsk = false`）执行 `pm disable-user --user 0 <pkg>`，失败 30 秒退避、绝不阻塞投屏；
 * - 幂等判定：若目标包原本已被车主停用，直接跳过且绝不记入 CarO 停用集合，不破坏车主原始状态；
 * - 强还原闭环：持久化记录 CarO 实际停用的包集合（`disabled_by_caro`），在投屏结束、应用/服务关闭或被划掉、
 *   以及异常闪退/kill-9 后下次启动时自动 `pm enable <pkg>` 还原；
 * - 严禁停用 `com.byd.autovoice`（经 [BydAppYieldPolicy.sanitizePackages] 硬拦截）。
 */
class BydAppYieldController(context: Context, private val adb: VehicleAdbChannel) {

    data class Status(
        val busy: Boolean = false,
        val disabledByCaro: Set<String> = emptySet(),
        val lastResult: AdbSwitchResult? = null,
        val lastMessage: String? = null,
        val lastWarn: Boolean = false,
    )

    private val app = context.applicationContext
    private val settings = BydSettings(app)
    private val prefs = app.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CarO-BydYield").apply { isDaemon = true }
    }
    /** 专用于应用/服务退出强还原的独立高优通道，绝不被主工作队列的停用或授权轮询阻塞。 */
    private val exitWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CarO-BydYieldExit").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = false
        }
    }
    private val exitRestoreInFlight = AtomicBoolean(false)

    private val _status = MutableStateFlow(Status(disabledByCaro = readDisabledByCaro()))
    val status: StateFlow<Status> = _status.asStateFlow()

    @Volatile
    private var nextRetryAtMs = 0L

    /** 切换离开车型时尽量还原被停用的应用并停止后台队列（已排队任务允许执行完）。 */
    fun teardown() {
        val pending = readDisabledByCaro()
        if (pending.isNotEmpty()) {
            runCatching { worker.execute { restorePackagesSilent(pending, source = "车型切换", ignoreBackoff = true) } }
        }
        worker.shutdown()
        exitWorker.shutdown()
    }

    /** 车机是否安装了任一目标避让包（如高德车机版）。 */
    fun isAnyTargetInstalled(): Boolean = isAnyTargetInstalled(app)

    /**
     * 应用冷启动恢复检查：若上次进程因崩溃或系统强杀留下 CarO 停用记录，立即静默恢复。
     */
    fun recoverOnStartup(reason: String = "应用启动") {
        val pending = readDisabledByCaro()
        if (pending.isEmpty()) return
        worker.execute {
            val current = readDisabledByCaro()
            if (current.isEmpty()) return@execute
            Log.i(TAG, "检测到上次异常退出残留停用记录（${current.joinToString(",")}），触发自动恢复（$reason）")
            restorePackagesSilent(current, source = reason, ignoreBackoff = true)
        }
    }

    /**
     * HiCar / CarPlay 投屏认证就绪时调用：
     * 1. 若总开关关闭但磁盘仍有上次残留停用记录，先顺手恢复；
     * 2. 若总开关开启，静默停用清单内所有「已安装且当前处于启用状态」的目标包并持久化记录。
     */
    fun onProjectionAuthenticated(source: String, manual: Boolean = false) {
        worker.execute {
            Log.i(TAG, "高德触发=$source 开关=${settings.yieldAmapDuringProjection} mayAsk=$manual")
            if (!manual && !settings.yieldAmapDuringProjection) {
                val leftover = readDisabledByCaro()
                if (leftover.isNotEmpty() && settings.restoreAmapOnProjectionEnd) {
                    restorePackagesSilent(leftover, source = "开关已关/$source", ignoreBackoff = true)
                }
                return@execute
            }
            val targets = BydAppYieldPolicy.sanitizePackages(settings.yieldPackages)
            if (targets.isEmpty()) {
                Log.i(TAG, "投屏认证避让跳过（$source）：有效包名清单为空")
                return@execute
            }
            val now = SystemClock.elapsedRealtime()
            if (!manual && BydAppYieldPolicy.shouldSkipDueToBackoff(now, nextRetryAtMs)) {
                Log.i(TAG, "投屏认证避让跳过（$source）：本机网络 ADB 处于 30 秒退避窗口内")
                return@execute
            }
            _status.value = _status.value.copy(busy = true, lastMessage = null)
            val outcomes = mutableListOf<String>()
            val access = runWithAdb(ask = manual) { client ->
                val allPackagesOut = client.shell("pm list packages")
                val disabledPackagesOut = client.shell("pm list packages -d")
                val recorded = readDisabledByCaro().toMutableSet()
                for (pkg in targets) {
                    if (!BydAppYieldPolicy.isPackageInPmList(allPackagesOut, pkg)) {
                        outcomes += "未查到 $pkg"
                        Log.i(TAG, "投屏认证避让跳过 $pkg（$source）：车机未安装该应用")
                        continue
                    }
                    if (BydAppYieldPolicy.isPackageInPmList(disabledPackagesOut, pkg)) {
                        outcomes += "$pkg 已停用，CarO 记录=${pkg in recorded}"
                        if (pkg in recorded) {
                            Log.i(TAG, "投屏认证避让跳过 $pkg（$source）：已由 CarO 停用，保持幂等")
                        } else {
                            Log.i(TAG, "投屏认证避让跳过 $pkg（$source）：原状态已被车主停用，保留原始状态")
                        }
                        continue
                    }
                    // 预记录模式：先持久化记录再执行停用，彻底消除「停用成功但落盘前进程被杀」导致高德永久停用的窗口。
                    recorded.add(pkg)
                    writeDisabledByCaro(recorded)
                    val disableOut = client.shell("pm disable-user --user 0 $pkg 2>&1; echo EXIT:\$?").trim()
                    val verifyOut = client.shell("pm list packages -d $pkg")
                    val ok = BydAppYieldPolicy.isPackageInPmList(verifyOut, pkg)
                    outcomes += if (ok) "$pkg 已核实停用" else "$pkg 停用未通过回读"
                    if (ok) {
                        Log.i(TAG, "投屏认证停用 $pkg（$source）：成功")
                    } else {
                        recorded.remove(pkg)
                        writeDisabledByCaro(recorded)
                        Log.w(TAG, "投屏认证停用 $pkg（$source）：失败（${disableOut.lineSequence().firstOrNull().orEmpty()}）")
                    }
                }
                AdbSwitchResult.DONE
            }
            if (access == AdbSwitchResult.DONE) nextRetryAtMs = 0L
            BydResults.record(app, "高德", "$source ADB=$access ${outcomes.joinToString()}")
            if (access != AdbSwitchResult.DONE) {
                nextRetryAtMs = SystemClock.elapsedRealtime() + BydAppYieldPolicy.FAILURE_BACKOFF_MS
                Log.w(TAG, "投屏认证停用车机高德未执行（$source）：网络 ADB 状态 $access（30 秒内静默跳过，不影响投屏）")
            }
            refreshStatus(lastResult = access)
        }
    }

    /**
     * 投屏结束时调用：若没有其他活跃投屏会话，且开启了「投屏结束时恢复高德」，立即还原由 CarO 停用的包。
     */
    fun onProjectionEnded(source: String, anyProjectionActive: () -> Boolean) {
        worker.execute {
            val recorded = readDisabledByCaro()
            if (recorded.isEmpty()) { Log.i(TAG, "无待恢复的高德组件"); return@execute }
            if (!settings.restoreAmapOnProjectionEnd) {
                Log.i(TAG, "投屏结束保留停用状态（$source）：用户已关闭「投屏结束时恢复高德」")
                return@execute
            }
            if (anyProjectionActive()) {
                Log.i(TAG, "投屏结束暂不恢复高德（$source）：当前仍有其他协议正在投屏")
                return@execute
            }
            restorePackagesSilent(recorded, source = "投屏结束/$source", ignoreBackoff = true)
        }
    }

    /**
     * 应用从最近任务划掉、主界面关闭或投屏服务销毁时的强还原兜底：
     * 走独立 [exitWorker] 高优通道与极短 ADB 超时，绝不被主工作线程排队阻塞；
     * 通过 [exitRestoreInFlight] 防止 onTaskRemoved + onDestroy 连续叠加阻塞主线程，最多同步等 400ms 即返回。
     */
    fun onAppOrServiceExit(reason: String, anyProjectionActive: () -> Boolean) {
        val pending = readDisabledByCaro()
        if (pending.isEmpty() || !settings.restoreAmapOnProjectionEnd || anyProjectionActive() ||
            !exitRestoreInFlight.compareAndSet(false, true)
        ) {
            Log.i(TAG, "跳过退出恢复 reason=$reason pending=$pending enabled=${settings.restoreAmapOnProjectionEnd} inFlight=${exitRestoreInFlight.get()}")
            return
        }
        val future = exitWorker.submit {
            try {
                val current = readDisabledByCaro()
                if (current.isEmpty() || anyProjectionActive()) return@submit
                restorePackagesSilent(
                    packages = current,
                    source = "应用退出/$reason",
                    ignoreBackoff = true,
                    connectTimeoutMs = EXIT_CONNECT_TIMEOUT_MS,
                    commandTimeoutMs = EXIT_COMMAND_TIMEOUT_MS,
                )
            } finally {
                exitRestoreInFlight.set(false)
            }
        }
        runCatching { future.get(EXIT_RESTORE_WAIT_MS, TimeUnit.MILLISECONDS) }
            .onFailure { Log.w(TAG, "退出恢复未确认，后台任务继续 reason=$reason error=$it") }
    }

    /**
     * 设置页手动点击「恢复车机高德」：允许车机弹一次 ADB 授权窗，仅恢复由 CarO 停用并记录在 `disabled_by_caro` 的包；
     * 若高德处于停用但不在 CarO 记录中，明确提示「非 CarO 停用」而不擅自改动车主原始停用状态。
     */
    fun restoreNow(onComplete: (AdbSwitchResult, String) -> Unit = { _, _ -> }) {
        worker.execute {
            _status.value = _status.value.copy(busy = true, lastMessage = "正在通过本机网络 ADB 检查并恢复车机高德…", lastWarn = false)
            val recordedSnapshot = readDisabledByCaro()
            val configured = BydAppYieldPolicy.sanitizePackages(settings.yieldPackages)
            val targets = LinkedHashSet<String>().apply {
                addAll(recordedSnapshot)
                addAll(configured)
            }
            if (targets.isEmpty()) {
                val msg = "没有需要检查的应用"
                _status.value = Status(busy = false, disabledByCaro = recordedSnapshot, lastResult = AdbSwitchResult.DONE, lastMessage = msg, lastWarn = false)
                onComplete(AdbSwitchResult.DONE, msg)
                return@execute
            }
            val restored = mutableListOf<String>()
            val userDisabled = mutableListOf<String>()
            val skipped = mutableListOf<String>()
            val failed = mutableListOf<String>()
            val access = runWithAdb(ask = true) { client ->
                val allPackagesOut = client.shell("pm list packages")
                val disabledPackagesOut = client.shell("pm list packages -d")
                val recorded = readDisabledByCaro().toMutableSet()
                for (pkg in targets) {
                    if (!BydAppYieldPolicy.isPackageInPmList(allPackagesOut, pkg)) {
                        recorded.remove(pkg)
                        skipped += "$pkg（未安装）"
                        Log.i(TAG, "手动恢复跳过 $pkg：车机未安装该应用")
                        continue
                    }
                    if (pkg !in recorded) {
                        if (BydAppYieldPolicy.isPackageInPmList(disabledPackagesOut, pkg)) {
                            userDisabled += pkg
                            Log.i(TAG, "手动恢复跳过 $pkg：当前停用非 CarO 触发，保留车主原始状态")
                        }
                        continue
                    }
                    val out = client.shell("pm enable $pkg 2>&1; echo EXIT:\$?").trim()
                    val enabledCheck = client.shell("pm list packages -e $pkg")
                    val ok = BydAppYieldPolicy.isPackageInPmList(enabledCheck, pkg)
                    if (ok) {
                        recorded.remove(pkg)
                        restored += pkg
                        Log.i(TAG, "手动恢复 $pkg：成功")
                    } else {
                        failed += pkg
                        Log.w(TAG, "手动恢复 $pkg：失败（${out.lineSequence().firstOrNull().orEmpty()}）")
                    }
                }
                writeDisabledByCaro(recorded)
                if (failed.isEmpty()) AdbSwitchResult.DONE else AdbSwitchResult.FAILED
            }
            if (access == AdbSwitchResult.DONE) {
                nextRetryAtMs = 0L
            }
            val message = when (access) {
                AdbSwitchResult.DONE -> when {
                    restored.isNotEmpty() -> "已恢复：${restored.joinToString("、")}"
                    userDisabled.isNotEmpty() -> "未改动：${userDisabled.joinToString("、")}（非 CarO 停用，已保留原状）"
                    skipped.isNotEmpty() -> "已检查（${skipped.joinToString("、")}）"
                    else -> "车机高德已处于可用状态"
                }
                AdbSwitchResult.ADB_OFF -> "本机网络 ADB（127.0.0.1:5555）未开启，请先打开无线/网络调试"
                AdbSwitchResult.NOT_APPROVED -> "车机未同意调试授权，请在弹窗中勾选「一律允许」后重试"
                AdbSwitchResult.TLS_ONLY -> "车机仅开启了 TLS 无线调试，未开放 5555 本地网络 ADB"
                else -> if (failed.isNotEmpty()) "恢复失败：${failed.joinToString("、")}" else "恢复失败（ADB 状态：$access）"
            }
            val warn = access != AdbSwitchResult.DONE
            _status.value = Status(
                busy = false,
                disabledByCaro = readDisabledByCaro(),
                lastResult = access,
                lastMessage = message,
                lastWarn = warn,
            )
            BydResults.record(app, "高德", "手动恢复 $message")
            onComplete(access, message)
        }
    }

    private fun restorePackagesSilent(
        packages: Set<String>,
        source: String,
        ignoreBackoff: Boolean,
        connectTimeoutMs: Int = VehicleAdbChannel.DEFAULT_CONNECT_TIMEOUT_MILLIS,
        commandTimeoutMs: Int = COMMAND_TIMEOUT_MS,
    ) {
        val now = SystemClock.elapsedRealtime()
        if (!ignoreBackoff && BydAppYieldPolicy.shouldSkipDueToBackoff(now, nextRetryAtMs)) {
            Log.i(TAG, "恢复车机高德跳过（$source）：本机网络 ADB 处于退避窗口内")
            return
        }
        val access = runWithAdb(ask = false, connectTimeoutMs = connectTimeoutMs, commandTimeoutMs = commandTimeoutMs) { client ->
            val allPackagesOut = client.shell("pm list packages")
            val recorded = readDisabledByCaro().toMutableSet()
            var anyFailed = false
            for (pkg in BydAppYieldPolicy.sanitizePackages(packages)) {
                if (!BydAppYieldPolicy.isPackageInPmList(allPackagesOut, pkg)) {
                    recorded.remove(pkg)
                    Log.i(TAG, "恢复跳过 $pkg（$source）：车机未安装该应用，已清理记录")
                    continue
                }
                val out = client.shell("pm enable $pkg 2>&1; echo EXIT:\$?").trim()
                val enabledCheck = client.shell("pm list packages -e $pkg")
                val ok = BydAppYieldPolicy.isPackageInPmList(enabledCheck, pkg)
                if (ok) {
                    recorded.remove(pkg)
                    Log.i(TAG, "恢复 $pkg（$source）：成功")
                } else {
                    anyFailed = true
                    Log.w(TAG, "恢复 $pkg（$source）：失败（${out.lineSequence().firstOrNull().orEmpty()}）")
                }
            }
            writeDisabledByCaro(recorded)
            if (anyFailed) AdbSwitchResult.FAILED else AdbSwitchResult.DONE
        }
        if (access != AdbSwitchResult.DONE) {
            nextRetryAtMs = SystemClock.elapsedRealtime() + BydAppYieldPolicy.FAILURE_BACKOFF_MS
            Log.w(TAG, "自动恢复车机高德未完成（$source）：网络 ADB 状态 $access（残留记录已保留，下次启动将继续尝试）")
        } else {
            nextRetryAtMs = 0L
        }
        BydResults.record(app, "高德", "恢复 $source $access 剩余记录=${readDisabledByCaro().size}")
        refreshStatus(lastResult = access)
    }

    private fun refreshStatus(lastResult: AdbSwitchResult?) {
        val current = readDisabledByCaro()
        _status.value = _status.value.copy(
            busy = false,
            disabledByCaro = current,
            lastResult = lastResult,
        )
    }

    private fun readDisabledByCaro(): Set<String> =
        prefs.getStringSet(KEY_DISABLED_BY_CARO, null)
            ?.let { BydAppYieldPolicy.sanitizePackages(it).toSet() }
            ?: emptySet()

    private fun writeDisabledByCaro(packages: Set<String>) {
        val sanitized = BydAppYieldPolicy.sanitizePackages(packages).toSet()
        prefs.edit(commit = true) {
            if (sanitized.isEmpty()) remove(KEY_DISABLED_BY_CARO) else putStringSet(KEY_DISABLED_BY_CARO, sanitized)
        }
    }

    private fun isPackageInstalled(pkg: String): Boolean = try {
        val pm = app.packageManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(pkg, 0)
        }
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    } catch (_: RuntimeException) {
        false
    }

    /**
     * 经底座的本机网络 ADB 通道执行 [block]。钥匙、握手、请求授权与轮询都由底座的通道负责；
     * 这里只把结果翻译成本控制器用的 [AdbSwitchResult]，并按自己的口径记失败日志。
     */
    private fun runWithAdb(
        ask: Boolean,
        connectTimeoutMs: Int = VehicleAdbChannel.DEFAULT_CONNECT_TIMEOUT_MILLIS,
        commandTimeoutMs: Int = COMMAND_TIMEOUT_MS,
        block: (VehicleAdbConnection) -> AdbSwitchResult,
    ): AdbSwitchResult = try {
        val result = adb.run(
            ask = ask,
            connectTimeoutMillis = connectTimeoutMs,
            // 静默通道等握手最多与命令同寿（退出兜底那条通道只给 1.5 秒）；请求授权的轮询照常等满。
            handshakeTimeoutMillis = if (ask) {
                VehicleAdbChannel.DEFAULT_HANDSHAKE_TIMEOUT_MILLIS
            } else {
                minOf(VehicleAdbChannel.DEFAULT_HANDSHAKE_TIMEOUT_MILLIS, commandTimeoutMs)
            },
            commandTimeoutMillis = commandTimeoutMs,
            onAuthorizationRequested = {
                Log.i(TAG, "已向车机发起 ADB 授权请求（恢复车机高德），等待车主点击「允许」")
            },
        ) { connection -> block(connection) }
        when (result) {
            is AdbChannelResult.Ok -> result.value
            AdbChannelResult.AdbOff -> AdbSwitchResult.ADB_OFF
            AdbChannelResult.NotApproved -> AdbSwitchResult.NOT_APPROVED
            AdbChannelResult.TlsOnly -> AdbSwitchResult.TLS_ONLY
            is AdbChannelResult.Failed -> AdbSwitchResult.FAILED
        }
    } catch (e: IOException) {
        Log.w(TAG, "执行本机网络 ADB 避让命令失败：${e.javaClass.simpleName}：${e.message}")
        AdbSwitchResult.FAILED
    } catch (e: GeneralSecurityException) {
        Log.w(TAG, "读取本机 ADB 钥匙失败：${(e.cause ?: e).javaClass.simpleName}")
        AdbSwitchResult.FAILED
    }

    companion object {
        private const val TAG = "CarO-BydYield"
        private const val PREFS_FILE = "caro-byd-yield"
        private const val KEY_DISABLED_BY_CARO = "disabled_by_caro"
        private const val COMMAND_TIMEOUT_MS = 4_000
        private const val EXIT_CONNECT_TIMEOUT_MS = 600
        private const val EXIT_COMMAND_TIMEOUT_MS = 1_500
        private const val EXIT_RESTORE_WAIT_MS = 400L

        /** 无需实例化控制器（不创建后台线程池）即可判断车机是否安装了目标避让包。 */
        fun isAnyTargetInstalled(context: Context): Boolean {
            val app = context.applicationContext
            val packages = BydAppYieldPolicy.sanitizePackages(BydSettings(app).yieldPackages)
            val pm = app.packageManager
            return packages.any { pkg ->
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
                    } else {
                        @Suppress("DEPRECATION")
                        pm.getPackageInfo(pkg, 0)
                    }
                    true
                } catch (_: PackageManager.NameNotFoundException) {
                    false
                } catch (_: RuntimeException) {
                    false
                }
            }
        }

        /** 快速检查磁盘是否留有待恢复的停用记录，避免无谓创建控制器的后台线程。 */
        fun hasPendingRestore(context: Context): Boolean {
            val set = context.applicationContext
                .getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
                .getStringSet(KEY_DISABLED_BY_CARO, null)
            return !set.isNullOrEmpty()
        }
    }
}
