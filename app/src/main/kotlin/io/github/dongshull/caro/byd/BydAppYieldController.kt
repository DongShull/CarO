package io.github.dongshull.caro.byd

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.edit
import io.github.dongshull.caro.core.common.adb.AdbClient
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.settings.AppSettings
import io.github.dongshull.caro.wifi.AdbSwitchResult
import io.github.dongshull.caro.wifi.LocalAdbRunner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.GeneralSecurityException
import java.security.KeyPair
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 投屏认证期间自动停用车机高德与全退出路径强还原控制器（HiCar + CarPlay 双协议通用）：
 * - 复用全应用唯一本机网络 ADB RSA 钥匙（[LocalAdbRunner.loadKeys]，`127.0.0.1:5555`）；
 * - 投屏认证进入时以静默 ADB（`mayAsk = false`）执行 `pm disable-user --user 0 <pkg>`，失败 30 秒退避、绝不阻塞投屏；
 * - 幂等判定：若目标包原本已被车主停用，直接跳过且绝不记入 CarO 停用集合，不破坏车主原始状态；
 * - 强还原闭环：持久化记录 CarO 实际停用的包集合（`disabled_by_caro`），在投屏结束、应用/服务关闭或被划掉、
 *   以及异常闪退/kill-9 后下次启动时自动 `pm enable <pkg>` 还原；
 * - 严禁停用 `com.byd.autovoice`（经 [BydAppYieldPolicy.sanitizePackages] 硬拦截）。
 */
internal class BydAppYieldController(context: Context) {

    data class Status(
        val busy: Boolean = false,
        val disabledByCaro: Set<String> = emptySet(),
        val lastResult: AdbSwitchResult? = null,
        val lastMessage: String? = null,
        val lastWarn: Boolean = false,
    )

    private val app = context.applicationContext
    private val settings = AppSettings(app)
    private val prefs = app.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
    /** 串行保护 `disabled_by_caro` 读改写与持久化状态，避免多线程交错覆盖。 */
    private val stateLock = Any()
    /** 单线程优先级串行调度器：停用、恢复与退出恢复全部串行执行，且退出恢复优先于排队的普通任务。 */
    private val executor = BydYieldSerialExecutor("CarO-BydYield")

    private val _status = MutableStateFlow(Status(disabledByCaro = readDisabledByCaro()))
    val status: StateFlow<Status> = _status.asStateFlow()

    @Volatile
    private var nextRetryAtMs = 0L

    /** 车机是否安装了任一目标避让包（如高德车机版）。 */
    fun isAnyTargetInstalled(): Boolean = isAnyTargetInstalled(app)

    /**
     * 应用冷启动恢复检查：若上次进程因崩溃或系统强杀留下 CarO 停用记录，立即静默恢复。
     */
    fun recoverOnStartup(reason: String = "应用启动") {
        val pending = readDisabledByCaro()
        if (pending.isEmpty()) return
        executor.executeNormal {
            val current = readDisabledByCaro()
            if (current.isEmpty()) return@executeNormal
            Log.i(TAG, "检测到上次异常退出残留停用记录（${current.joinToString(",")}），触发自动恢复（$reason）")
            restorePackagesSilent(current, source = reason, ignoreBackoff = true)
        }
    }

    /**
     * HiCar / CarPlay 投屏认证就绪时调用：
     * 1. 若总开关关闭但磁盘仍有上次残留停用记录，先顺手恢复；
     * 2. 若总开关开启，静默停用清单内所有「已安装且当前处于启用状态」的目标包并持久化记录。
     */
    fun onSettingChanged(enabled: Boolean, projecting: Boolean) {
        nextRetryAtMs = 0L
        if (!enabled || projecting) onProjectionAuthenticated("比亚迪设置")
    }

    fun onProjectionAuthenticated(source: String) {
        val capturedEpoch = executor.disableEpoch
        executor.executeNormal {
            if (!settings.bydYieldAmapDuringProjection) {
                val leftover = readDisabledByCaro()
                if (leftover.isNotEmpty()) {
                    restorePackagesSilent(leftover, source = "开关已关/$source", ignoreBackoff = true)
                }
                return@executeNormal
            }
            if (executor.disableEpoch != capturedEpoch) {
                Log.i(TAG, "投屏认证避让取消（$source）：投屏已结束或应用正在退出")
                return@executeNormal
            }
            if (!io.github.dongshull.caro.update.AppUpdater.isBydHeadUnit(app) &&
                !BydCallPopupController.isDeviceCandidate(app)
            ) return@executeNormal
            val targets = BydAppYieldPolicy.sanitizePackages(settings.bydYieldPackages)
            if (targets.isEmpty()) {
                Log.i(TAG, "投屏认证避让跳过（$source）：有效包名清单为空")
                return@executeNormal
            }
            val now = SystemClock.elapsedRealtime()
            if (BydAppYieldPolicy.shouldSkipDueToBackoff(now, nextRetryAtMs)) {
                Log.i(TAG, "投屏认证避让跳过（$source）：本机网络 ADB 处于 30 秒退避窗口内")
                return@executeNormal
            }
            var installed = 0
            var failed = false
            var cancelled = false
            val access = runWithAdb(ask = false) { client ->
                if (executor.disableEpoch != capturedEpoch) {
                    cancelled = true
                    Log.i(TAG, "投屏认证避让取消（$source）：ADB 就绪时投屏已结束或应用正在退出")
                    return@runWithAdb AdbSwitchResult.DONE
                }
                val allPackagesOut = client.shell("pm list packages")
                val disabledPackagesOut = client.shell("pm list packages -d")
                for (pkg in targets) {
                    if (executor.disableEpoch != capturedEpoch) {
                        cancelled = true
                        Log.i(TAG, "投屏认证避让中止（$source）：投屏已结束或应用正在退出，不再停用 $pkg")
                        break
                    }
                    val recorded = readDisabledByCaro()
                    if (BydAppYieldPolicy.isPackageInPmList(allPackagesOut, pkg)) installed++
                    when (BydAppYieldPolicy.decideYieldAction(pkg, allPackagesOut, disabledPackagesOut, recorded)) {
                        BydAppYieldPolicy.YieldAction.SKIP_NOT_INSTALLED -> {
                            Log.i(TAG, "投屏认证避让跳过 $pkg（$source）：车机未安装该应用")
                            continue
                        }
                        BydAppYieldPolicy.YieldAction.SKIP_ALREADY_DISABLED_BY_CARO -> {
                            Log.i(TAG, "投屏认证避让跳过 $pkg（$source）：已由 CarO 停用，保持幂等")
                            continue
                        }
                        BydAppYieldPolicy.YieldAction.SKIP_DISABLED_BY_USER -> {
                            Log.i(TAG, "投屏认证避让跳过 $pkg（$source）：原状态已被车主停用，保留原始状态")
                            continue
                        }
                        BydAppYieldPolicy.YieldAction.DISABLE -> Unit
                    }
                    // 预记录模式：先在锁下原子持久化记录再执行停用，彻底消除「停用成功但落盘前进程被杀」导致高德永久停用的窗口。
                    updateDisabledByCaro { it.add(pkg) }
                    val disableOut = client.shell("pm disable-user --user 0 $pkg 2>&1; echo EXIT:\$?").trim()
                    val verifyOut = client.shell("pm list packages -d $pkg")
                    val ok = BydAppYieldPolicy.isPackageInPmList(verifyOut, pkg)
                    if (ok) {
                        Log.i(TAG, "投屏认证停用 $pkg（$source）：成功")
                    } else {
                        failed = true
                        updateDisabledByCaro { it.remove(pkg) }
                        Log.w(TAG, "投屏认证停用 $pkg（$source）：失败（${disableOut.lineSequence().firstOrNull().orEmpty()}）")
                    }
                }
                when {
                    cancelled -> AdbSwitchResult.DONE
                    installed == 0 -> AdbSwitchResult.UNSUPPORTED
                    failed -> AdbSwitchResult.DENIED
                    else -> AdbSwitchResult.DONE
                }
            }
            if (cancelled) {
                refreshStatus(lastResult = null)
                return@executeNormal
            }
            (app as? io.github.dongshull.caro.CaroApp)?.localAdbManagerIfCreated?.reportExternalResult(access, "高德避让/$source")
            if (access == AdbSwitchResult.NOT_APPROVED) {
                (app as? io.github.dongshull.caro.CaroApp)?.localAdbManager?.registerPendingAction("byd_yield_disable") {
                    if ((app as? io.github.dongshull.caro.CaroApp)?.hasAnyProjectionActive() == true) {
                        nextRetryAtMs = 0L
                        onProjectionAuthenticated("ADB授权通过自动补执行/$source")
                    }
                }
            }
            if (access != AdbSwitchResult.DONE && access != AdbSwitchResult.UNSUPPORTED) {
                nextRetryAtMs = SystemClock.elapsedRealtime() + BydAppYieldPolicy.FAILURE_BACKOFF_MS
                Log.w(TAG, "投屏认证停用车机高德未执行（$source）：网络 ADB 状态 $access（30 秒内静默跳过，不影响投屏）")
            }
            refreshStatus(lastResult = access)
            _status.value = _status.value.copy(
                lastMessage = when (access) {
                    AdbSwitchResult.UNSUPPORTED -> "当前车机用户未检测到受支持的高德应用"
                    AdbSwitchResult.DENIED -> "车机拒绝停用高德，系统状态未按预期改变"
                    AdbSwitchResult.NOT_APPROVED -> "网络 ADB 尚未授权，请先在车机工具中完成配对"
                    AdbSwitchResult.ADB_OFF -> "本机网络 ADB 未开启，请开启后重新检测"
                    AdbSwitchResult.TLS_ONLY -> "车机要求 TLS 调试配对，当前本机 ADB 通道不支持"
                    AdbSwitchResult.FAILED -> "高德避让执行失败，请查看诊断日志"
                    else -> null
                },
                lastWarn = access != AdbSwitchResult.DONE,
            )
        }
    }

    /**
     * 投屏结束时调用：若没有其他活跃投屏会话，且开启了「投屏结束时恢复高德」，立即还原由 CarO 停用的包。
     */
    fun onProjectionEnded(source: String, anyProjectionActive: () -> Boolean) {
        (app as? io.github.dongshull.caro.CaroApp)?.localAdbManagerIfCreated?.cancelPendingAction("byd_yield_disable")
        if (!anyProjectionActive()) {
            executor.invalidatePendingDisables()
        }
        executor.executeNormal {
            val recorded = readDisabledByCaro()
            if (recorded.isEmpty()) return@executeNormal
            if (!settings.bydRestoreAmapOnProjectionEnd) {
                Log.i(TAG, "投屏结束保留停用状态（$source）：用户已关闭「投屏结束时恢复高德」")
                return@executeNormal
            }
            if (anyProjectionActive()) {
                Log.i(TAG, "投屏结束暂不恢复高德（$source）：当前仍有其他协议正在投屏")
                return@executeNormal
            }
            restorePackagesSilent(recorded, source = "投屏结束/$source", ignoreBackoff = true)
        }
    }

    /**
     * 应用从最近任务划掉、主界面关闭或投屏服务销毁时的强还原兜底：
     * 立即令在途/排队的停用请求失效，并在同一串行执行器的高优先级通道上 fire-and-forget 派发恢复，
     * 绝不阻塞主线程（`onDestroy`/`onTaskRemoved`）；即便进程随即被系统强杀，持久化记录会在下次启动兜底恢复。
     */
    fun onAppOrServiceExit(reason: String, anyProjectionActive: () -> Boolean) {
        if (!settings.bydRestoreAmapOnProjectionEnd) return
        if (anyProjectionActive()) return
        executor.invalidatePendingDisables()
        if (readDisabledByCaro().isEmpty() && !executor.isBusyOrQueued) return
        executor.executePriority {
            val current = readDisabledByCaro()
            if (current.isEmpty() || anyProjectionActive()) return@executePriority
            restorePackagesSilent(
                packages = current,
                source = "应用退出/$reason",
                ignoreBackoff = true,
                connectTimeoutMs = EXIT_CONNECT_TIMEOUT_MS,
                commandTimeoutMs = EXIT_COMMAND_TIMEOUT_MS,
            )
        }
    }

    /**
     * 设置页手动点击「恢复车机高德」：
     * - 属于车主显式意图，覆盖来源判定（即使高德不是由 CarO 停用、或停用记录为空，也会对其执行 `pm enable` 并如实反馈）；
     * - 若 ADB 当前未授权，自动登记待执行任务：一旦授权通过立即自动补恢复，无需车主反复点击。
     */
    fun restoreNow(onComplete: (AdbSwitchResult, String) -> Unit = { _, _ -> }) {
        executor.executeNormal {
            _status.value = _status.value.copy(busy = true, lastMessage = "正在通过本机网络 ADB 检查并恢复车机高德…", lastWarn = false)
            val recordedSnapshot = readDisabledByCaro()
            val configured = BydAppYieldPolicy.sanitizePackages(settings.bydYieldPackages)
            val targets = LinkedHashSet<String>().apply {
                addAll(recordedSnapshot)
                addAll(configured)
            }
            if (targets.isEmpty()) {
                val msg = "没有需要检查的应用"
                _status.value = Status(busy = false, disabledByCaro = recordedSnapshot, lastResult = AdbSwitchResult.DONE, lastMessage = msg, lastWarn = false)
                onComplete(AdbSwitchResult.DONE, msg)
                return@executeNormal
            }
            val restored = mutableListOf<String>()
            val forceRestoredExternal = mutableListOf<String>()
            val skipped = mutableListOf<String>()
            val failed = mutableListOf<String>()
            val access = runWithAdb(ask = true) { client ->
                val allPackagesOut = client.shell("pm list packages")
                val disabledPackagesOut = client.shell("pm list packages -d")
                for (pkg in targets) {
                    val recorded = readDisabledByCaro()
                    val wasRecordedByCaro = pkg in recorded
                    when (
                        BydAppYieldPolicy.decideRestoreAction(
                            pkg = pkg,
                            allPackagesOut = allPackagesOut,
                            disabledPackagesOut = disabledPackagesOut,
                            recordedByCaro = recorded,
                            explicitUserIntent = true,
                        )
                    ) {
                        BydAppYieldPolicy.RestoreAction.SKIP_NOT_INSTALLED -> {
                            updateDisabledByCaro { it.remove(pkg) }
                            skipped += "$pkg（未安装）"
                            Log.i(TAG, "手动恢复跳过 $pkg：车机未安装该应用")
                            continue
                        }
                        BydAppYieldPolicy.RestoreAction.ALREADY_ENABLED -> {
                            updateDisabledByCaro { it.remove(pkg) }
                            continue
                        }
                        BydAppYieldPolicy.RestoreAction.SKIP_NOT_DISABLED_BY_CARO -> continue
                        BydAppYieldPolicy.RestoreAction.ENABLE -> Unit
                    }
                    val out = client.shell("pm enable $pkg 2>&1; echo EXIT:\$?").trim()
                    val enabledCheck = client.shell("pm list packages -e $pkg")
                    val ok = BydAppYieldPolicy.isPackageInPmList(enabledCheck, pkg)
                    if (ok) {
                        updateDisabledByCaro { it.remove(pkg) }
                        if (wasRecordedByCaro) {
                            restored += pkg
                            Log.i(TAG, "手动恢复 $pkg：成功")
                        } else {
                            forceRestoredExternal += pkg
                            Log.i(TAG, "手动强制恢复 $pkg（非 CarO 停用，按车主显式操作启用）：成功")
                        }
                    } else {
                        failed += pkg
                        Log.w(TAG, "手动恢复 $pkg：失败（${out.lineSequence().firstOrNull().orEmpty()}）")
                    }
                }
                if (failed.isEmpty()) AdbSwitchResult.DONE else AdbSwitchResult.FAILED
            }
            (app as? io.github.dongshull.caro.CaroApp)?.localAdbManager?.reportExternalResult(access, "手动恢复车机高德")
            if (access == AdbSwitchResult.NOT_APPROVED) {
                (app as? io.github.dongshull.caro.CaroApp)?.localAdbManager?.registerPendingAction("byd_yield_restore") {
                    restoreNow()
                }
            }
            if (access == AdbSwitchResult.DONE) {
                nextRetryAtMs = 0L
            }
            val message = when (access) {
                AdbSwitchResult.DONE -> when {
                    restored.isNotEmpty() && forceRestoredExternal.isNotEmpty() ->
                        "已恢复：${(restored + forceRestoredExternal).joinToString("、")}"
                    restored.isNotEmpty() -> "已恢复：${restored.joinToString("、")}"
                    forceRestoredExternal.isNotEmpty() ->
                        "已强制启用：${forceRestoredExternal.joinToString("、")}（原为非 CarO 停用状态）"
                    skipped.isNotEmpty() -> "已检查（${skipped.joinToString("、")}）"
                    else -> "车机高德已处于可用状态，无需恢复"
                }
                AdbSwitchResult.ADB_OFF -> "本机网络 ADB（127.0.0.1:5555）未开启，请先打开无线/网络调试"
                AdbSwitchResult.NOT_APPROVED -> "车机未同意调试授权，请在弹窗中勾选「一律允许」（同意后将自动重试恢复）"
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
            onComplete(access, message)
        }
    }

    private fun restorePackagesSilent(
        packages: Set<String>,
        source: String,
        ignoreBackoff: Boolean,
        connectTimeoutMs: Int = LocalAdbRunner.CONNECT_TIMEOUT_MS,
        commandTimeoutMs: Int = COMMAND_TIMEOUT_MS,
    ) {
        val now = SystemClock.elapsedRealtime()
        if (!ignoreBackoff && BydAppYieldPolicy.shouldSkipDueToBackoff(now, nextRetryAtMs)) {
            Log.i(TAG, "恢复车机高德跳过（$source）：本机网络 ADB 处于退避窗口内")
            return
        }
        val access = runWithAdb(ask = false, connectTimeoutMs = connectTimeoutMs, commandTimeoutMs = commandTimeoutMs) { client ->
            val allPackagesOut = client.shell("pm list packages")
            var anyFailed = false
            for (pkg in BydAppYieldPolicy.sanitizePackages(packages)) {
                if (!BydAppYieldPolicy.isPackageInPmList(allPackagesOut, pkg)) {
                    updateDisabledByCaro { it.remove(pkg) }
                    Log.i(TAG, "恢复跳过 $pkg（$source）：车机未安装该应用，已清理记录")
                    continue
                }
                val out = client.shell("pm enable $pkg 2>&1; echo EXIT:\$?").trim()
                val enabledCheck = client.shell("pm list packages -e $pkg")
                val ok = BydAppYieldPolicy.isPackageInPmList(enabledCheck, pkg)
                if (ok) {
                    updateDisabledByCaro { it.remove(pkg) }
                    Log.i(TAG, "恢复 $pkg（$source）：成功")
                } else {
                    anyFailed = true
                    Log.w(TAG, "恢复 $pkg（$source）：失败（${out.lineSequence().firstOrNull().orEmpty()}）")
                }
            }
            if (anyFailed) AdbSwitchResult.FAILED else AdbSwitchResult.DONE
        }
        if (access != AdbSwitchResult.DONE) {
            nextRetryAtMs = SystemClock.elapsedRealtime() + BydAppYieldPolicy.FAILURE_BACKOFF_MS
            Log.w(TAG, "自动恢复车机高德未完成（$source）：网络 ADB 状态 $access（残留记录已保留，下次启动将继续尝试）")
        } else {
            nextRetryAtMs = 0L
        }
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

    private fun readDisabledByCaro(): Set<String> = synchronized(stateLock) {
        readDisabledByCaroLocked()
    }

    private fun readDisabledByCaroLocked(): Set<String> =
        prefs.getStringSet(KEY_DISABLED_BY_CARO, null)
            ?.let { BydAppYieldPolicy.sanitizePackages(it).toSet() }
            ?: emptySet()

    private fun writeDisabledByCaroLocked(packages: Set<String>) {
        val sanitized = BydAppYieldPolicy.sanitizePackages(packages).toSet()
        prefs.edit(commit = true) {
            if (sanitized.isEmpty()) remove(KEY_DISABLED_BY_CARO) else putStringSet(KEY_DISABLED_BY_CARO, sanitized)
        }
    }

    /** 在 [stateLock] 下原子执行 `disabled_by_caro` 的读-改-写，杜绝交错覆盖或记录丢失。 */
    private fun updateDisabledByCaro(transform: (MutableSet<String>) -> Unit): Set<String> = synchronized(stateLock) {
        val updated = readDisabledByCaroLocked().toMutableSet()
        transform(updated)
        writeDisabledByCaroLocked(updated)
        updated.toSet()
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

    private fun runWithAdb(
        ask: Boolean,
        connectTimeoutMs: Int = LocalAdbRunner.CONNECT_TIMEOUT_MS,
        commandTimeoutMs: Int = COMMAND_TIMEOUT_MS,
        block: (AdbClient) -> AdbSwitchResult,
    ): AdbSwitchResult {
        val keys = try {
            LocalAdbRunner.loadKeys(app)
        } catch (e: GeneralSecurityException) {
            Log.w(TAG, "读取本机 ADB 钥匙失败：${e.javaClass.simpleName}")
            return AdbSwitchResult.FAILED
        } catch (e: IOException) {
            Log.w(TAG, "读取本机 ADB 钥匙失败：${e.javaClass.simpleName}")
            return AdbSwitchResult.FAILED
        }
        if (!ask) {
            return once(
                keys = keys,
                mayAsk = false,
                connectTimeoutMs = connectTimeoutMs,
                handshakeMillis = minOf(LocalAdbRunner.HANDSHAKE_TIMEOUT_MS, commandTimeoutMs),
                commandTimeoutMs = commandTimeoutMs,
                block = block,
            )
        }
        val prompt = openSocket(connectTimeoutMs) ?: return AdbSwitchResult.ADB_OFF
        try {
            val first = executeOn(prompt, keys, mayAsk = true, handshakeMillis = LocalAdbRunner.OFFER_WAIT_MS, commandTimeoutMs = commandTimeoutMs, block = block)
            if (first != AdbSwitchResult.NOT_APPROVED) return first
            Log.i(TAG, "已向车机发起 ADB 授权请求（恢复车机高德），等待车主点击「允许」")
            val deadline = System.currentTimeMillis() + LocalAdbRunner.APPROVAL_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(LocalAdbRunner.APPROVAL_POLL_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return AdbSwitchResult.FAILED
                }
                val poll = once(
                    keys = keys,
                    mayAsk = false,
                    connectTimeoutMs = connectTimeoutMs,
                    handshakeMillis = LocalAdbRunner.HANDSHAKE_TIMEOUT_MS,
                    commandTimeoutMs = commandTimeoutMs,
                    block = block,
                )
                if (poll != AdbSwitchResult.NOT_APPROVED) return poll
            }
            return AdbSwitchResult.NOT_APPROVED
        } finally {
            runCatching { prompt.close() }
        }
    }

    private fun once(
        keys: KeyPair,
        mayAsk: Boolean,
        connectTimeoutMs: Int,
        handshakeMillis: Int,
        commandTimeoutMs: Int,
        block: (AdbClient) -> AdbSwitchResult,
    ): AdbSwitchResult {
        val socket = openSocket(connectTimeoutMs) ?: return AdbSwitchResult.ADB_OFF
        return socket.use { executeOn(it, keys, mayAsk, handshakeMillis, commandTimeoutMs, block) }
    }

    private fun executeOn(
        socket: Socket,
        keys: KeyPair,
        mayAsk: Boolean,
        handshakeMillis: Int,
        commandTimeoutMs: Int,
        block: (AdbClient) -> AdbSwitchResult,
    ): AdbSwitchResult = try {
        socket.tcpNoDelay = true
        socket.soTimeout = handshakeMillis
        val client = AdbClient(
            BufferedInputStream(socket.getInputStream()),
            socket.getOutputStream(),
            keys,
            LocalAdbRunner.KEY_COMMENT,
        )
        when (client.connect(mayAsk = mayAsk)) {
            AdbClient.Access.READY -> {
                socket.soTimeout = commandTimeoutMs
                block(client)
            }
            AdbClient.Access.NOT_APPROVED -> AdbSwitchResult.NOT_APPROVED
            AdbClient.Access.TLS_ONLY -> AdbSwitchResult.TLS_ONLY
            AdbClient.Access.FAILED -> AdbSwitchResult.FAILED
        }
    } catch (e: IOException) {
        Log.w(TAG, "执行本机网络 ADB 避让命令失败：${e.javaClass.simpleName}：${e.message}")
        AdbSwitchResult.FAILED
    }

    private fun openSocket(connectTimeoutMs: Int = LocalAdbRunner.CONNECT_TIMEOUT_MS): Socket? {
        val socket = Socket()
        return try {
            socket.connect(
                InetSocketAddress(InetAddress.getByName(LocalAdbRunner.LOCALHOST), LocalAdbRunner.PORT),
                connectTimeoutMs,
            )
            socket
        } catch (_: IOException) {
            runCatching { socket.close() }
            null
        }
    }

    companion object {
        private const val TAG = "CarO-BydYield"
        private const val PREFS_FILE = "caro-byd-yield"
        private const val KEY_DISABLED_BY_CARO = "disabled_by_caro"
        private const val COMMAND_TIMEOUT_MS = 4_000
        private const val EXIT_CONNECT_TIMEOUT_MS = 600
        private const val EXIT_COMMAND_TIMEOUT_MS = 1_500

        /** 无需实例化控制器（不创建后台线程池）即可判断车机是否安装了目标避让包。 */
        fun isAnyTargetInstalled(context: Context): Boolean {
            val app = context.applicationContext
            val packages = BydAppYieldPolicy.sanitizePackages(AppSettings(app).bydYieldPackages)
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

/**
 * 比亚迪高德避让的单线程优先级串行调度器：
 * - 所有停用、恢复与退出恢复在同一单线程串行执行，避免双线程池并发操作 `pm disable/enable` 与 `disabled_by_caro`；
 * - 退出恢复任务走高优先级槽位（fire-and-forget，绝不阻塞主线程），优先于排队的普通任务；
 * - 投屏结束/应用退出时递增 [disableEpoch]，令尚未开始或在途的旧停用请求立即作废，防止退出恢复后反向重停高德。
 */
internal class BydYieldSerialExecutor(
    private val threadName: String = "CarO-BydYield",
) {
    private val queueLock = ReentrantLock()
    private val hasWork = queueLock.newCondition()
    private val normalQueue = ArrayDeque<Runnable>()
    private var pendingPriorityTask: Runnable? = null
    private var workerStarted = false
    private var runningTask = false
    private val disableEpochCounter = AtomicLong(0L)

    val disableEpoch: Long get() = disableEpochCounter.get()

    val isBusyOrQueued: Boolean
        get() = queueLock.withLock {
            runningTask || pendingPriorityTask != null || normalQueue.isNotEmpty()
        }

    fun invalidatePendingDisables(): Long = disableEpochCounter.incrementAndGet()

    fun executeNormal(task: Runnable) {
        queueLock.withLock {
            normalQueue.addLast(task)
            ensureWorkerLocked()
            hasWork.signal()
        }
    }

    fun executePriority(task: Runnable) {
        queueLock.withLock {
            pendingPriorityTask = task
            ensureWorkerLocked()
            hasWork.signal()
        }
    }

    private fun ensureWorkerLocked() {
        if (workerStarted) return
        workerStarted = true
        Thread({ runLoop() }, threadName).apply {
            isDaemon = true
            start()
        }
    }

    private fun runLoop() {
        while (true) {
            val next = queueLock.withLock {
                runningTask = false
                while (pendingPriorityTask == null && normalQueue.isEmpty()) {
                    try {
                        hasWork.await()
                    } catch (_: InterruptedException) {
                        return
                    }
                }
                runningTask = true
                pendingPriorityTask?.also { pendingPriorityTask = null }
                    ?: normalQueue.removeFirst()
            }
            runCatching { next.run() }
        }
    }
}
