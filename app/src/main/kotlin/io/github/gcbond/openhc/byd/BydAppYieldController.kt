package io.github.gcbond.openhc.byd

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.edit
import io.github.gcbond.openhc.core.common.adb.AdbClient
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.wifi.AdbSwitchResult
import io.github.gcbond.openhc.wifi.LocalAdbRunner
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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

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
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OpenHC-BydYield").apply { isDaemon = true }
    }

    private val _status = MutableStateFlow(Status(disabledByCaro = readDisabledByCaro()))
    val status: StateFlow<Status> = _status.asStateFlow()

    @Volatile
    private var nextRetryAtMs = 0L

    /** 车机是否安装了任一目标避让包（如高德车机版）。 */
    fun isAnyTargetInstalled(): Boolean {
        val packages = BydAppYieldPolicy.sanitizePackages(settings.bydYieldPackages)
        return packages.any { isPackageInstalled(it) }
    }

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
    fun onProjectionAuthenticated(source: String) {
        worker.execute {
            if (!settings.bydYieldAmapDuringProjection) {
                val leftover = readDisabledByCaro()
                if (leftover.isNotEmpty() && settings.bydRestoreAmapOnProjectionEnd) {
                    restorePackagesSilent(leftover, source = "开关已关/$source", ignoreBackoff = false)
                }
                return@execute
            }
            val targets = BydAppYieldPolicy.sanitizePackages(settings.bydYieldPackages)
            if (targets.isEmpty()) {
                Log.i(TAG, "投屏认证避让跳过（$source）：有效包名清单为空")
                return@execute
            }
            val now = SystemClock.elapsedRealtime()
            if (BydAppYieldPolicy.shouldSkipDueToBackoff(now, nextRetryAtMs)) {
                Log.i(TAG, "投屏认证避让跳过（$source）：本机网络 ADB 处于 30 秒退避窗口内")
                return@execute
            }
            val access = runWithAdb(ask = false) { client ->
                val allPackagesOut = client.shell("pm list packages")
                val disabledPackagesOut = client.shell("pm list packages -d")
                val recorded = readDisabledByCaro().toMutableSet()
                for (pkg in targets) {
                    if (!BydAppYieldPolicy.isPackageInPmList(allPackagesOut, pkg)) {
                        Log.i(TAG, "投屏认证避让跳过 $pkg（$source）：车机未安装该应用")
                        continue
                    }
                    if (BydAppYieldPolicy.isPackageInPmList(disabledPackagesOut, pkg)) {
                        if (pkg in recorded) {
                            Log.i(TAG, "投屏认证避让跳过 $pkg（$source）：已由 CarO 停用，保持幂等")
                        } else {
                            Log.i(TAG, "投屏认证避让跳过 $pkg（$source）：原状态已被车主停用，保留原始状态")
                        }
                        continue
                    }
                    val disableOut = client.shell("pm disable-user --user 0 $pkg 2>&1; echo EXIT:\$?").trim()
                    val verifyOut = client.shell("pm list packages -d $pkg")
                    val ok = BydAppYieldPolicy.isPackageInPmList(verifyOut, pkg) ||
                        (disableOut.contains("EXIT:0") && disableOut.contains("disabled", ignoreCase = true))
                    if (ok) {
                        recorded.add(pkg)
                        writeDisabledByCaro(recorded)
                        Log.i(TAG, "投屏认证停用 $pkg（$source）：成功")
                    } else {
                        Log.w(TAG, "投屏认证停用 $pkg（$source）：失败（${disableOut.lineSequence().firstOrNull().orEmpty()}）")
                    }
                }
                AdbSwitchResult.DONE
            }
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
            if (recorded.isEmpty()) return@execute
            if (!settings.bydRestoreAmapOnProjectionEnd) {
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
     * 仅当磁盘存在 CarO 停用记录时触发，最多同步等待 800ms 以确保环回 ADB `pm enable` 在进程回收前落盘；
     * 若进程仍被系统提前回收，持久化标记保留，下次冷启动时必然完成二次兜底恢复。
     */
    fun onAppOrServiceExit(reason: String, anyProjectionActive: () -> Boolean) {
        val pending = readDisabledByCaro()
        if (pending.isEmpty()) return
        if (!settings.bydRestoreAmapOnProjectionEnd) return
        if (anyProjectionActive()) return
        val future = worker.submit {
            val current = readDisabledByCaro()
            if (current.isEmpty() || anyProjectionActive()) return@submit
            restorePackagesSilent(current, source = "应用退出/$reason", ignoreBackoff = true)
        }
        runCatching { future.get(EXIT_RESTORE_WAIT_MS, TimeUnit.MILLISECONDS) }
    }

    /**
     * 设置页手动点击「恢复车机高德」：允许车机弹一次 ADB 授权窗，恢复 CarO 停用记录及默认清单中的高德。
     */
    fun restoreNow(onComplete: (AdbSwitchResult, String) -> Unit = { _, _ -> }) {
        worker.execute {
            _status.value = _status.value.copy(busy = true, lastMessage = "正在通过本机网络 ADB 恢复车机高德…", lastWarn = false)
            val targets = LinkedHashSet<String>().apply {
                addAll(readDisabledByCaro())
                addAll(BydAppYieldPolicy.sanitizePackages(settings.bydYieldPackages))
            }
            if (targets.isEmpty()) {
                val msg = "没有需要恢复的应用"
                _status.value = Status(busy = false, disabledByCaro = readDisabledByCaro(), lastResult = AdbSwitchResult.DONE, lastMessage = msg, lastWarn = false)
                onComplete(AdbSwitchResult.DONE, msg)
                return@execute
            }
            val restored = mutableListOf<String>()
            val skipped = mutableListOf<String>()
            val failed = mutableListOf<String>()
            val access = runWithAdb(ask = true) { client ->
                val allPackagesOut = client.shell("pm list packages")
                val recorded = readDisabledByCaro().toMutableSet()
                for (pkg in targets) {
                    if (!BydAppYieldPolicy.isPackageInPmList(allPackagesOut, pkg)) {
                        recorded.remove(pkg)
                        skipped += "$pkg（未安装）"
                        Log.i(TAG, "手动恢复跳过 $pkg：车机未安装该应用")
                        continue
                    }
                    val out = client.shell("pm enable $pkg 2>&1; echo EXIT:\$?").trim()
                    val disabledCheck = client.shell("pm list packages -d $pkg")
                    val ok = !BydAppYieldPolicy.isPackageInPmList(disabledCheck, pkg) ||
                        (out.contains("EXIT:0") && out.contains("enabled", ignoreCase = true))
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
            onComplete(access, message)
        }
    }

    private fun restorePackagesSilent(packages: Set<String>, source: String, ignoreBackoff: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!ignoreBackoff && BydAppYieldPolicy.shouldSkipDueToBackoff(now, nextRetryAtMs)) {
            Log.i(TAG, "恢复车机高德跳过（$source）：本机网络 ADB 处于退避窗口内")
            return
        }
        val access = runWithAdb(ask = false) { client ->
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
                val disabledCheck = client.shell("pm list packages -d $pkg")
                val ok = !BydAppYieldPolicy.isPackageInPmList(disabledCheck, pkg) ||
                    (out.contains("EXIT:0") && out.contains("enabled", ignoreCase = true))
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

    private fun runWithAdb(ask: Boolean, block: (AdbClient) -> AdbSwitchResult): AdbSwitchResult {
        val keys = try {
            LocalAdbRunner.loadKeys(app)
        } catch (e: GeneralSecurityException) {
            Log.w(TAG, "读取本机 ADB 钥匙失败：${e.javaClass.simpleName}")
            return AdbSwitchResult.FAILED
        } catch (e: IOException) {
            Log.w(TAG, "读取本机 ADB 钥匙失败：${e.javaClass.simpleName}")
            return AdbSwitchResult.FAILED
        }
        if (!ask) return once(keys, mayAsk = false, handshakeMillis = LocalAdbRunner.HANDSHAKE_TIMEOUT_MS, block = block)
        val prompt = openSocket() ?: return AdbSwitchResult.ADB_OFF
        try {
            val first = executeOn(prompt, keys, mayAsk = true, handshakeMillis = LocalAdbRunner.OFFER_WAIT_MS, block = block)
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
                val poll = once(keys, mayAsk = false, handshakeMillis = LocalAdbRunner.HANDSHAKE_TIMEOUT_MS, block = block)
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
        handshakeMillis: Int,
        block: (AdbClient) -> AdbSwitchResult,
    ): AdbSwitchResult {
        val socket = openSocket() ?: return AdbSwitchResult.ADB_OFF
        return socket.use { executeOn(it, keys, mayAsk, handshakeMillis, block) }
    }

    private fun executeOn(
        socket: Socket,
        keys: KeyPair,
        mayAsk: Boolean,
        handshakeMillis: Int,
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
                socket.soTimeout = COMMAND_TIMEOUT_MS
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

    private fun openSocket(): Socket? = try {
        Socket().apply {
            connect(
                InetSocketAddress(InetAddress.getByName(LocalAdbRunner.LOCALHOST), LocalAdbRunner.PORT),
                LocalAdbRunner.CONNECT_TIMEOUT_MS,
            )
        }
    } catch (_: IOException) {
        null
    }

    companion object {
        private const val TAG = "OpenHC-BydYield"
        private const val PREFS_FILE = "openhc-byd-yield"
        private const val KEY_DISABLED_BY_CARO = "disabled_by_caro"
        private const val COMMAND_TIMEOUT_MS = 8_000
        private const val EXIT_RESTORE_WAIT_MS = 800L

        /** 快速检查磁盘是否留有待恢复的停用记录，避免无谓创建控制器的后台线程。 */
        fun hasPendingRestore(context: Context): Boolean {
            val set = context.applicationContext
                .getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
                .getStringSet(KEY_DISABLED_BY_CARO, null)
            return !set.isNullOrEmpty()
        }
    }
}
