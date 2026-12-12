package io.github.dongshull.caro.adb

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Base64
import io.github.dongshull.caro.core.common.adb.AdbClient
import io.github.dongshull.caro.multidevice.MultiDevicePreferences
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.settings.WirelessPreferences
import io.github.dongshull.caro.wifi.AdbSwitchResult
import io.github.dongshull.caro.wifi.LocalAdbRunner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyPair
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

/**
 * 进程级本机网络 ADB（127.0.0.1:5555）统一管理中心，聚合三大核心能力：
 * 1. **授权状态机与钥匙重配（改进 3）**：投屏前/手动授权前检测授权与重装指纹，等待弹窗期间提供 60 秒倒计时提示，
 *    60 秒未确认按防抖策略（单次最多 2 次、间隔 30 秒）自动重配 RSA 钥匙并重发弹窗，支持手动「重新配钥匙」；
 *    授权由未授权变为 APPROVED 后自动重试此前因未授权跳过的待执行操作（高德让路/恢复等）。
 * 2. **ADB 蓝牙唤醒哨兵（改进 5）**：在应用启动、投屏认证成功、授权转 APPROVED 时幂等向 `/data/local/tmp/`
 *    注入轻量守护脚本，覆盖「App 被划掉（force-stop）」后手机连上蓝牙自动 `am start` 拉活 CarO 的场景。
 * 3. **7 天有效期保活心跳（改进 6）**：每 24 小时发送一次轻量 `echo keepalive`（<100ms），持续刷新车机
 *    `AdbDebuggingManager` 的 `lastConnectionTime` 滚动窗口，并记录距首次授权天数便于实车验证滚动/绝对策略。
 */
internal class LocalAdbManager(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val stateLock = Any()

    private val machine = AdbAuthStateMachine(
        initialFirstApprovedAtMs = prefs.getLong(KEY_FIRST_APPROVED_AT, 0L),
        initialLastApprovedAtMs = prefs.getLong(KEY_LAST_APPROVED_AT, 0L),
        initialLastKeepaliveAtMs = prefs.getLong(KEY_LAST_KEEPALIVE_AT, 0L),
        initialKeyFingerprint = prefs.getString(KEY_FINGERPRINT, "").orEmpty(),
    )

    private val _authSnapshot = MutableStateFlow(machine.snapshot(System.currentTimeMillis()))
    val authSnapshot: StateFlow<AdbAuthSnapshot> = _authSnapshot.asStateFlow()

    private val _sentinelStatus = MutableStateFlow(
        AdbBluetoothSentinelPolicy.SentinelStatus(
            lastInjectedAtMs = prefs.getLong(KEY_SENTINEL_INJECTED_AT, 0L),
        ),
    )
    val sentinelStatus: StateFlow<AdbBluetoothSentinelPolicy.SentinelStatus> = _sentinelStatus.asStateFlow()

    private val authCancellation = AuthPromptCancellation()
    private val pendingOnApproved = ConcurrentHashMap<String, () -> Unit>()

    private val worker = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "CarO-AdbManager").apply { isDaemon = true }
    }
    /** 独立交互授权线程：避免 60s 倒计时等待阻塞保活心跳、哨兵检测与投屏前状态查询。 */
    private val authWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CarO-AdbAuth").apply { isDaemon = true }
    }
    private val ticker = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "CarO-AdbTicker").apply { isDaemon = true }
    }
    private var keepaliveTask: ScheduledFuture<*>? = null

    init {
        val currentStamp = computeInstallStamp()
        val savedStamp = prefs.getString(KEY_INSTALL_STAMP, null)
        if (savedStamp == null) {
            prefs.edit().putString(KEY_INSTALL_STAMP, currentStamp).apply()
        } else {
            val stale = synchronized(stateLock) {
                machine.evaluateInstallFingerprint(savedStamp, currentStamp, System.currentTimeMillis())
            }
            if (stale) {
                Log.w(TAG, "检测到应用重装或包名/签名变更，标记旧 ADB 钥匙为 KEY_STALE，待重新配钥匙")
                publishAuthSnapshot()
            }
        }
    }

    /** 启动后台保活调度（应用冷启动预热线程调用）：开机检查授权 + 按设备能力决定哨兵注入 + 自动补全蓝牙 MAC / 热点配置。 */
    fun startBackgroundTasks(reason: String = "应用启动") {
        worker.execute {
            runKeepaliveIfDue(reason, force = false)
            ensureSentinelInjectedInternal(reason = reason, ask = false)
            AdbDeviceAutoReader.syncMissingConfigsSilently(app, reason)
        }
        synchronized(stateLock) {
            if (keepaliveTask == null) {
                keepaliveTask = worker.scheduleWithFixedDelay(
                    { runCatching { runKeepaliveIfDue("周期巡检", force = false) } },
                    KEEPALIVE_POLL_HOURS,
                    KEEPALIVE_POLL_HOURS,
                    TimeUnit.HOURS,
                )
            }
        }
    }

    /**
     * 注册一条「因 ADB 未授权被跳过」的待执行操作（按 [key] 去重）。
     * 一旦授权状态从非 APPROVED 变为 APPROVED，自动触发一次并清空队列，无需用户再次点击。
     */
    fun registerPendingAction(key: String, action: () -> Unit) {
        pendingOnApproved[key] = action
        Log.i(TAG, "已登记 ADB 授权通过后的待重试任务：$key")
    }

    /** 取消不再需要的待重试任务（例如投屏结束时取消尚未执行的「高德停用」任务，防止投屏结束后误停用）。 */
    fun cancelPendingAction(key: String) {
        if (pendingOnApproved.remove(key) != null) {
            Log.i(TAG, "已取消过期 ADB 待重试任务：$key")
        }
    }

    /** 每次投屏认证开始前轻量检测授权状态；若检测到换包名/重装导致的 KEY_STALE，自动先重配新钥匙。 */
    fun checkAuthBeforeProjection(source: String) {
        worker.execute {
            synchronized(stateLock) {
                machine.resetSessionRekeyBudget()
            }
            val currentState = _authSnapshot.value.state
            if (currentState == AdbAuthState.KEY_STALE) {
                Log.i(TAG, "投屏前检测发现旧 ADB 钥匙失效（$source），主动重配 RSA 钥匙")
                rekeyKeysOnly("投屏前检测到换包名/重装")
            }
            val access = probeSilent(source)
            if (access == AdbSwitchResult.DONE) {
                ensureSentinelInjectedInternal(reason = "投屏认证/$source", ask = false)
            }
            (app as? io.github.dongshull.caro.CaroApp)?.permissionWatchdogIfCreated?.triggerNow("投屏开始/$source")
        }
    }

    /** 投屏认证成功后调用：顺手刷新保活时间并幂等确保蓝牙唤醒哨兵在岗。 */
    fun onProjectionAuthenticated(source: String) {
        worker.execute {
            val access = probeSilent("投屏成功/$source")
            if (access == AdbSwitchResult.DONE) {
                ensureSentinelInjectedInternal(reason = "投屏认证成功/$source", ask = false)
            }
        }
    }

    /** 外部 ADB 调用方（如 BydAppYieldController / ScanPause 等）上报一次结果，联动更新状态机与待执行任务。 */
    fun reportExternalResult(result: AdbSwitchResult, source: String) {
        val now = System.currentTimeMillis()
        var becameApproved = false
        synchronized(stateLock) {
            when (result) {
                AdbSwitchResult.DONE, AdbSwitchResult.READY, AdbSwitchResult.ALREADY_ON -> {
                    val fp = runCatching { LocalAdbRunner.keyFingerprint(LocalAdbRunner.loadKeys(app)) }.getOrNull()
                    becameApproved = machine.onApproved(now, fp, "本机网络 ADB 已授权（$source）")
                    persistAuthTimestampsLocked()
                }
                AdbSwitchResult.NOT_APPROVED -> machine.onNotApproved("本机网络 ADB 未授权（$source）")
                AdbSwitchResult.ADB_OFF -> machine.onAdbOff("本机网络 ADB（127.0.0.1:5555）未开启")
                else -> Unit
            }
        }
        publishAuthSnapshot()
        if (becameApproved) {
            onTransitionedToApproved(source)
        }
    }

    /**
     * 主动发起网络 ADB 授权请求（供首页倒计时条 [重新弹窗]、设置页「一键 ADB 授权」调用）：
     * - 全程每 1 秒更新 [authSnapshot] 剩余倒计时（60 -> 0 秒），UI 显著展示避免车机弹窗被遮挡；
     * - 60 秒仍未通过则按防抖规则（单次最多 2 次、最小间隔 30 秒）自动重配新 RSA 钥匙并重新弹窗；
     * - 任一次确认后立即转 APPROVED、清理旧缓存、触发待重试操作并注入蓝牙哨兵。
     */
    fun requestAuthorization(
        rekeyFirst: Boolean = false,
        reason: String = "用户点击一键授权",
        onComplete: (AdbSwitchResult, String) -> Unit = { _, _ -> },
    ) {
        // 若已有旧等待轮询在进行（如用户点击首页倒计时条「重新弹窗」或「重配钥匙」），立即取消旧连接与旧等待，重新发新弹窗。
        val myGen = authCancellation.nextGenerationAndCancel()
        authWorker.execute {
            // 防御性清除复用单线程上可能残留的中断标志，避免后续轮询等待立即失败并误触发自动重配钥匙。
            Thread.interrupted()
            if (!authCancellation.isCurrent(myGen)) {
                onComplete(AdbSwitchResult.FAILED, "授权请求已被新操作替换")
                return@execute
            }
            var completed = false
            try {
                if (rekeyFirst || _authSnapshot.value.state == AdbAuthState.KEY_STALE) {
                    rekeyKeysOnly(reason)
                }
                var finalResult = AdbSwitchResult.NOT_APPROVED
                var finalMessage = "等待车机授权超时"
                while (authCancellation.isCurrent(myGen)) {
                    finalResult = runInteractiveApprovalOnce(reason, myGen)
                    if (!authCancellation.isCurrent(myGen)) return@execute
                    if (finalResult == AdbSwitchResult.DONE) {
                        finalMessage = "本机网络 ADB 授权已通过"
                        break
                    }
                    if (finalResult == AdbSwitchResult.ADB_OFF) {
                        finalMessage = "本机网络 ADB（127.0.0.1:5555）未开启，请先打开车机网络调试"
                        break
                    }
                    if (finalResult == AdbSwitchResult.TLS_ONLY) {
                        finalMessage = "车机仅开启 TLS 无线调试，未开放 5555 本地端口"
                        break
                    }
                    // 60 秒未通过：询问状态机是否可以自动重配钥匙并重发弹窗（最多 2 次、防抖 30 秒）。
                    val decision = synchronized(stateLock) { machine.decideAutoRekey(System.currentTimeMillis()) }
                    when (decision) {
                        is AdbRekeyDecision.RekeyAndRetry -> {
                            Log.w(TAG, "ADB 授权等待 60 秒无确认，自动重配 RSA 钥匙并重新弹窗（第 ${decision.attempt} 次）")
                            rekeyKeysOnly("60 秒未确认自动重配 #${decision.attempt}")
                            continue
                        }
                        is AdbRekeyDecision.Cooldown -> {
                            finalMessage = "授权未确认，请 ${decision.waitMs / 1000L} 秒后再试或点击「重配钥匙」"
                            break
                        }
                        AdbRekeyDecision.Exhausted -> {
                            finalMessage = "车机未确认 ADB 授权（已自动重发 ${AdbAuthStateMachine.MAX_REKEY_ATTEMPTS_PER_SESSION} 次），可点击「重配钥匙」手动重试"
                            break
                        }
                    }
                }
                if (!authCancellation.isCurrent(myGen)) return@execute
                if (finalResult != AdbSwitchResult.DONE) {
                    synchronized(stateLock) {
                        if (finalResult == AdbSwitchResult.ADB_OFF) {
                            machine.onAdbOff(finalMessage)
                        } else {
                            machine.onNotApproved(finalMessage)
                        }
                    }
                    publishAuthSnapshot()
                }
                completed = true
                onComplete(finalResult, finalMessage)
            } finally {
                if (!completed) {
                    onComplete(AdbSwitchResult.FAILED, "授权请求已被新操作替换")
                }
            }
        }
    }

    /** 手动「重新配钥匙」按钮入口：重置会话重发额度、立即生成新 RSA 钥匙对并重新弹窗授权。 */
    fun rekeyAndRequestAuthorization(
        reason: String = "用户手动重配钥匙",
        onComplete: (AdbSwitchResult, String) -> Unit = { _, _ -> },
    ) {
        synchronized(stateLock) {
            machine.resetSessionRekeyBudget()
        }
        requestAuthorization(rekeyFirst = true, reason = reason, onComplete = onComplete)
    }

    /** 立即执行一次保活心跳（设置页可手动触发，或后台每 24 小时自动执行）。 */
    fun runKeepaliveNow(reason: String = "手动心跳", onComplete: (Boolean, String) -> Unit = { _, _ -> }) {
        worker.execute {
            val (ok, msg) = runKeepaliveIfDue(reason, force = true)
            onComplete(ok, msg)
        }
    }

    /** 查询当前蓝牙唤醒哨兵存活状态（不弹窗），同时刷新本机 ADB 授权状态快照。 */
    fun refreshSentinelStatus() {
        worker.execute {
            val macs = collectWatchedBluetoothMacs()
            val pkg = app.packageName
            val (result, output) = runShellSilent(AdbBluetoothSentinelPolicy.buildStatusCheckCommand(pkg), "查询蓝牙哨兵状态")
            reportExternalResult(result, "哨兵状态检查")
            val pid = if (result == AdbSwitchResult.DONE) AdbBluetoothSentinelPolicy.parseRunningPid(output) else null
            val unsupportedCached = pid == null && io.github.dongshull.caro.device.DeviceCapabilities.isSentinelUnsupported(app)
            if (pid != null) {
                io.github.dongshull.caro.device.DeviceCapabilities.clearSentinelUnsupported(app)
            }
            _sentinelStatus.value = _sentinelStatus.value.copy(
                running = pid != null,
                pid = pid,
                watchedMacCount = macs.size,
                busy = false,
                unsupported = unsupportedCached,
                lastMessage = when {
                    pid != null -> "蓝牙唤醒哨兵运行中（PID $pid，监听 ${macs.size} 台已配对手机）"
                    unsupportedCached -> "本设备不支持蓝牙唤醒哨兵（精简固件或未开放本机 ADB 后台守护）"
                    result == AdbSwitchResult.ADB_OFF -> "本机网络 ADB 未开启，无法检查哨兵"
                    result == AdbSwitchResult.NOT_APPROVED -> "本机网络 ADB 未授权，请先授权后再注入哨兵"
                    else -> "蓝牙唤醒哨兵未运行"
                },
                lastWarn = pid == null && !unsupportedCached && result != AdbSwitchResult.DONE,
            )
        }
    }

    /** 手动或自动向 `/data/local/tmp/` 注入蓝牙唤醒哨兵（幂等：已在跑则不重复启动）。 */
    fun ensureSentinelInjected(
        reason: String = "手动注入",
        ask: Boolean = false,
        forceRestart: Boolean = false,
        onComplete: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        worker.execute {
            prefs.edit().putBoolean(KEY_SENTINEL_ENABLED, true).apply()
            if (!ask) {
                val (ok, msg) = ensureSentinelInjectedInternal(reason, ask = false, forceRestart = forceRestart)
                onComplete(ok, msg)
                return@execute
            }
            val (access, _) = runShellSilent(
                AdbBluetoothSentinelPolicy.buildStatusCheckCommand(app.packageName),
                "蓝牙哨兵/$reason",
            )
            if (access != AdbSwitchResult.NOT_APPROVED) {
                val (ok, msg) = ensureSentinelInjectedInternal(reason, ask = true, forceRestart = forceRestart)
                onComplete(ok, msg)
                return@execute
            }
            requestAuthorization(reason = "注入蓝牙哨兵/$reason") { result, message ->
                if (result != AdbSwitchResult.DONE) {
                    onComplete(false, message)
                } else {
                    worker.execute {
                        val (ok, msg) = ensureSentinelInjectedInternal(reason, ask = true, forceRestart = forceRestart)
                        onComplete(ok, msg)
                    }
                }
            }
        }
    }

    fun disableSentinel() {
        worker.execute {
            prefs.edit().putBoolean(KEY_SENTINEL_ENABLED, false).apply()
            stopSentinelInternal("蓝牙唤醒哨兵已关闭")
        }
    }

    private fun stopSentinelInternal(message: String): Pair<Boolean, String> {
        _sentinelStatus.value = _sentinelStatus.value.copy(busy = true, watchedMacCount = 0)
        val (result, output) = runShellSilent(
            AdbBluetoothSentinelPolicy.buildStopCommand(app.packageName),
            "清理蓝牙哨兵",
        )
        val removed = result == AdbSwitchResult.DONE && output.lineSequence().any { it.trim() == "CARO_REMOVED" }
        val status = _sentinelStatus.value
        val msg = if (removed) message else "$message（暂无法通过本机 ADB 确认旧脚本已停止）"
        _sentinelStatus.value = status.copy(
            running = !removed && status.running,
            pid = if (removed) null else status.pid,
            busy = false,
            lastMessage = msg,
            lastWarn = !removed,
        )
        return removed to msg
    }

    // -------------------------------------------------------------------------
    // 内部实现
    // -------------------------------------------------------------------------

    private fun rekeyKeysOnly(reason: String) {
        try {
            val newPair = LocalAdbRunner.regenerateKeys(app, reason)
            val fp = LocalAdbRunner.keyFingerprint(newPair)
            val now = System.currentTimeMillis()
            val currentStamp = computeInstallStamp()
            synchronized(stateLock) {
                machine.onKeyRegenerated(now, fp)
                prefs.edit()
                    .putString(KEY_FINGERPRINT, fp)
                    .putString(KEY_INSTALL_STAMP, currentStamp)
                    .remove(KEY_FIRST_APPROVED_AT)
                    .remove(KEY_LAST_APPROVED_AT)
                    .remove(KEY_LAST_KEEPALIVE_AT)
                    .apply()
            }
            // 清理可能关联旧钥匙的本地会话缓存状态
            pendingOnApproved.remove(KEY_STALE_SESSION_CACHE)
            publishAuthSnapshot()
            Log.i(TAG, "ADB 钥匙重配完成（$reason，新指纹=$fp）")
        } catch (t: Throwable) {
            // 幂等与安全：新钥匙生成失败不得影响投屏主流程
            Log.w(TAG, "ADB 钥匙重配失败（不影响投屏主流程）：${t.javaClass.simpleName}：${t.message}")
        }
    }

    private fun probeSilent(source: String): AdbSwitchResult {
        val (result, _) = runShellSilent("echo caro_probe", source)
        reportExternalResult(result, source)
        return result
    }

    private fun runKeepaliveIfDue(reason: String, force: Boolean): Pair<Boolean, String> {
        val now = System.currentTimeMillis()
        val due = synchronized(stateLock) { force || machine.shouldRunKeepalive(now) }
        if (!due) return true to "距离上次保活心跳未满 24 小时，无需重复发送"
        val startMs = System.currentTimeMillis()
        val (result, out) = runShellSilent("echo keepalive", "保活心跳/$reason")
        val costMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
        val ok = result == AdbSwitchResult.DONE && "keepalive" in out
        val adbOff = result == AdbSwitchResult.ADB_OFF
        val shouldWarnRekey = synchronized(stateLock) {
            val needRekey = machine.onKeepaliveResult(ok = ok, adbOff = adbOff, nowMs = System.currentTimeMillis())
            persistAuthTimestampsLocked()
            needRekey
        }
        val snap = publishAuthSnapshot()
        return if (ok) {
            Log.i(
                TAG,
                "ADB 7 天保活心跳成功（$reason，耗时 ${costMs}ms，距首次授权第 ${snap.daysSinceFirstApproval} 天）",
            )
            true to "保活心跳成功（耗时 ${costMs}ms，距首次授权第 ${snap.daysSinceFirstApproval} 天）"
        } else {
            Log.w(
                TAG,
                "ADB 7 天保活心跳失败（$reason，状态=$result，连续失败=${snap.consecutiveKeepaliveFailures} 次，需重配=$shouldWarnRekey）",
            )
            false to snap.statusMessage
        }
    }

    private fun runInteractiveApprovalOnce(reason: String, myGen: Int): AdbSwitchResult {
        val keys = try {
            LocalAdbRunner.loadKeys(app)
        } catch (t: Throwable) {
            Log.w(TAG, "读取 ADB 钥匙失败：${t.javaClass.simpleName}")
            return AdbSwitchResult.FAILED
        }
        val promptSocket = openLocalSocket() ?: return AdbSwitchResult.ADB_OFF
        if (!authCancellation.attachSocketIfCurrent(myGen, promptSocket)) {
            return AdbSwitchResult.FAILED
        }
        var tickFuture: ScheduledFuture<*>? = null
        try {
            synchronized(stateLock) {
                machine.onWaitingStarted(
                    remainingSec = AdbAuthStateMachine.WAITING_TIMEOUT_SEC,
                    message = "车机屏幕正在等待 ADB 授权确认（$reason）",
                )
            }
            publishAuthSnapshot()

            val first = executeOnSocket(promptSocket, keys, "echo approved", mayAsk = true, handshakeMs = LocalAdbRunner.OFFER_WAIT_MS)
            if (!authCancellation.isCurrent(myGen)) return AdbSwitchResult.FAILED
            if (first.first == AdbSwitchResult.DONE) {
                reportExternalResult(AdbSwitchResult.DONE, reason)
                return AdbSwitchResult.DONE
            }
            if (first.first != AdbSwitchResult.NOT_APPROVED) {
                return first.first
            }

            Log.i(TAG, "已向车机发送 ADB 公钥弹窗请求（$reason），开始 60 秒倒计时轮询")
            val deadline = System.currentTimeMillis() + LocalAdbRunner.APPROVAL_TIMEOUT_MS
            tickFuture = ticker.scheduleAtFixedRate(
                {
                    if (!authCancellation.isCurrent(myGen)) return@scheduleAtFixedRate
                    val rem = ((deadline - System.currentTimeMillis()).coerceAtLeast(0L) / 1000L).toInt()
                    synchronized(stateLock) { machine.onWaitingTick(rem) }
                    publishAuthSnapshot()
                },
                1L,
                1L,
                TimeUnit.SECONDS,
            )

            while (System.currentTimeMillis() < deadline && authCancellation.isCurrent(myGen)) {
                // 不用 Thread.sleep + interrupt：可中断的等待靠条件变量唤醒，复用线程上不会残留中断标志。
                if (!authCancellation.awaitPollInterval(myGen, LocalAdbRunner.APPROVAL_POLL_MS)) {
                    return AdbSwitchResult.FAILED
                }
                if (!authCancellation.isCurrent(myGen)) return AdbSwitchResult.FAILED
                val (pollResult, _) = runShellSilentWithKeys(keys, "echo approved", "等待授权轮询")
                if (pollResult == AdbSwitchResult.DONE) {
                    reportExternalResult(AdbSwitchResult.DONE, reason)
                    return AdbSwitchResult.DONE
                }
                if (pollResult != AdbSwitchResult.NOT_APPROVED) {
                    return pollResult
                }
            }
            return AdbSwitchResult.NOT_APPROVED
        } finally {
            tickFuture?.cancel(false)
            authCancellation.detachSocket(promptSocket)
            runCatching { promptSocket.close() }
        }
    }

    private fun ensureSentinelInjectedInternal(
        reason: String,
        ask: Boolean,
        forceRestart: Boolean = false,
    ): Pair<Boolean, String> {
        if (!prefs.getBoolean(KEY_SENTINEL_ENABLED, true)) {
            return stopSentinelInternal("蓝牙唤醒哨兵已关闭")
        }
        val macs = collectWatchedBluetoothMacs()
        if (macs.isEmpty()) {
            val (_, msg) = stopSentinelInternal("暂无已知手机，未注入蓝牙唤醒哨兵")
            return false to msg
        }
        if (!ask && !forceRestart && io.github.dongshull.caro.device.DeviceCapabilities.isSentinelUnsupported(app)) {
            val msg = "本设备不支持蓝牙唤醒哨兵（精简固件或未开放本机 ADB 后台守护）"
            _sentinelStatus.value = _sentinelStatus.value.copy(
                running = false,
                pid = null,
                busy = false,
                unsupported = true,
                lastMessage = msg,
                lastWarn = false,
            )
            return false to msg
        }
        val pkg = app.packageName
        _sentinelStatus.value = _sentinelStatus.value.copy(busy = true, watchedMacCount = macs.size)

        val checkCmd = AdbBluetoothSentinelPolicy.buildStatusCheckCommand(pkg)
        val (checkRes, checkOut) = runShellSilent(checkCmd, "蓝牙哨兵/$reason")
        reportExternalResult(checkRes, "蓝牙哨兵/$reason")

        if (checkRes != AdbSwitchResult.DONE) {
            val isByd = io.github.dongshull.caro.update.AppUpdater.isBydHeadUnit(app)
            val markedUnsupported = if (!ask && (checkRes == AdbSwitchResult.ADB_OFF || checkRes == AdbSwitchResult.DENIED || checkRes == AdbSwitchResult.TLS_ONLY || (!isByd && checkRes == AdbSwitchResult.FAILED))) {
                io.github.dongshull.caro.device.DeviceCapabilities.recordSentinelSilentFailure(
                    app,
                    immediate = !isByd && (checkRes == AdbSwitchResult.ADB_OFF || checkRes == AdbSwitchResult.DENIED),
                )
            } else {
                io.github.dongshull.caro.device.DeviceCapabilities.isSentinelUnsupported(app)
            }
            val msg = when {
                markedUnsupported && !ask -> "本设备不支持蓝牙唤醒哨兵（未开放本机网络 ADB 或系统限制后台守护）"
                checkRes == AdbSwitchResult.ADB_OFF -> "本机网络 ADB 未开启，暂无法注入蓝牙唤醒哨兵"
                checkRes == AdbSwitchResult.NOT_APPROVED -> "本机网络 ADB 未授权，授权后将自动注入蓝牙唤醒哨兵"
                else -> "检查蓝牙唤醒哨兵状态失败（$checkRes）"
            }
            _sentinelStatus.value = _sentinelStatus.value.copy(
                running = false,
                pid = null,
                busy = false,
                unsupported = markedUnsupported,
                lastMessage = msg,
                lastWarn = ask,
            )
            return false to msg
        }

        val existingPid = AdbBluetoothSentinelPolicy.parseRunningPid(checkOut)
        val scriptPath = AdbBluetoothSentinelPolicy.scriptPath(pkg)
        val script = AdbBluetoothSentinelPolicy.buildScript(watchedMacs = macs, packageName = pkg)
        val encoded = Base64.encodeToString(script.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        if (existingPid != null && !forceRestart) {
            val (res, output) = runShellSilent(
                "if [ \"\$(base64 < '$scriptPath' 2>/dev/null | tr -d '\\r\\n')\" = '$encoded' ]; then echo CARO_CURRENT; fi",
                "检查哨兵脚本版本",
            )
            if (res != AdbSwitchResult.DONE) {
                val msg = "暂时无法检查旧哨兵版本，请重新检测本机 ADB"
                _sentinelStatus.value = _sentinelStatus.value.copy(busy = false, lastMessage = msg, lastWarn = true)
                return false to msg
            }
            if (output.lineSequence().any { it.trim() == "CARO_CURRENT" }) {
                io.github.dongshull.caro.device.DeviceCapabilities.clearSentinelUnsupported(app)
                val msg = "蓝牙唤醒哨兵已在运行（PID $existingPid，监听 ${macs.size} 台已配对手机）"
                _sentinelStatus.value = _sentinelStatus.value.copy(
                    running = true,
                    pid = existingPid,
                    busy = false,
                    unsupported = false,
                    lastMessage = msg,
                    lastWarn = false,
                )
                return true to msg
            }
        }

        val injectCmd = AdbBluetoothSentinelPolicy.buildStopCommand(pkg) + " && " +
            "umask 077 && echo '$encoded' | base64 -d > '$scriptPath.new' && " +
            "chmod 700 '$scriptPath.new' && mv -f '$scriptPath.new' '$scriptPath' && " +
            "((nohup /system/bin/sh '$scriptPath' </dev/null >/dev/null 2>&1 &) || (/system/bin/sh '$scriptPath' </dev/null >/dev/null 2>&1 &)) && " +
            "sleep 1 && " +
            checkCmd

        val (injectRes, injectOut) = runShellSilent(injectCmd, "注入蓝牙哨兵/$reason")
        val newPid = if (injectRes == AdbSwitchResult.DONE) AdbBluetoothSentinelPolicy.parseRunningPid(injectOut) else null
        val now = System.currentTimeMillis()
        return if (newPid != null) {
            io.github.dongshull.caro.device.DeviceCapabilities.clearSentinelUnsupported(app)
            prefs.edit().putLong(KEY_SENTINEL_INJECTED_AT, now).apply()
            val msg = "蓝牙唤醒哨兵已注入运行（PID $newPid，监听 ${macs.size} 台已配对手机）"
            _sentinelStatus.value = AdbBluetoothSentinelPolicy.SentinelStatus(
                running = true,
                pid = newPid,
                lastInjectedAtMs = now,
                watchedMacCount = macs.size,
                busy = false,
                lastMessage = msg,
                lastWarn = false,
                unsupported = false,
            )
            Log.i(TAG, "蓝牙唤醒哨兵注入成功（$reason）：PID=$newPid，白名单=${macs.size} 台")
            true to msg
        } else {
            val isByd = io.github.dongshull.caro.update.AppUpdater.isBydHeadUnit(app)
            val markedUnsupported = if (!ask) {
                io.github.dongshull.caro.device.DeviceCapabilities.recordSentinelSilentFailure(
                    app,
                    immediate = !isByd,
                )
            } else {
                false
            }
            val msg = if (markedUnsupported) {
                "本设备不支持蓝牙唤醒哨兵（精简固件限制后台守护，已停止自动重试）"
            } else {
                "蓝牙唤醒哨兵注入未确认存活（ADB=$injectRes）"
            }
            _sentinelStatus.value = _sentinelStatus.value.copy(
                running = false,
                pid = null,
                busy = false,
                unsupported = markedUnsupported,
                lastMessage = msg,
                lastWarn = !markedUnsupported,
            )
            Log.w(TAG, "蓝牙唤醒哨兵注入失败（$reason）：ADB=$injectRes，unsupported=$markedUnsupported")
            false to msg
        }
    }

    private fun onTransitionedToApproved(source: String) {
        Log.i(TAG, "ADB 授权状态转为 APPROVED（$source），自动执行待重试任务并注入蓝牙唤醒哨兵")
        val pending = pendingOnApproved.entries.toList()
        pendingOnApproved.clear()
        for ((key, action) in pending) {
            worker.execute {
                Log.i(TAG, "授权通过，自动重试此前跳过的待执行任务：$key")
                runCatching { action() }
                    .onFailure { Log.w(TAG, "待执行任务 $key 重试失败：${it.message}") }
            }
        }
        worker.execute {
            ensureSentinelInjectedInternal(reason = "授权转 APPROVED/$source", ask = false)
            AdbDeviceAutoReader.syncMissingConfigsSilently(app, "授权转 APPROVED/$source")
            (app as? io.github.dongshull.caro.CaroApp)?.permissionWatchdogIfCreated?.triggerNow("ADB授权通过/$source")
        }
    }

    /** 在后台线程静默触发一次车机蓝牙 MAC 与自带热点配置自动读取（不弹窗）。 */
    fun syncDeviceConfigsAsync(reason: String) {
        worker.execute {
            AdbDeviceAutoReader.syncMissingConfigsSilently(app, reason)
        }
    }

    /** 线程安全读取全部白名单手机蓝牙 MAC（不跨线程访问主线程专用的 MultiDeviceCoordinator 状态集合）。 */
    private fun collectWatchedBluetoothMacs(): List<String> {
        val raw = LinkedHashSet<String>()
        runCatching {
            val multiPrefs = MultiDevicePreferences(app)
            for (p in multiPrefs.profiles) {
                if (p.enabled) raw += p.bluetoothAddress
            }
        }
        runCatching {
            val wirelessPrefs = WirelessPreferences(app)
            raw.addAll(wirelessPrefs.knownPhoneList)
        }
        return AdbBluetoothSentinelPolicy.sanitizeMacs(raw)
    }

    /** 同步执行一条静默 ADB shell 命令（不弹窗，供看门狗第一层自愈等后台线程调用）并同步更新状态机。 */
    internal fun runSilentShellSync(command: String, source: String): Pair<AdbSwitchResult, String> {
        val result = runShellSilent(command, source)
        reportExternalResult(result.first, source)
        return result
    }

    /** 异步执行一条静默 ADB shell 命令（供 UI 按钮调用）。 */
    internal fun runSilentShellAsync(
        command: String,
        source: String,
        onComplete: (AdbSwitchResult, String) -> Unit = { _, _ -> },
    ) {
        worker.execute {
            val (res, out) = runSilentShellSync(command, source)
            onComplete(res, out)
        }
    }

    private fun runShellSilent(command: String, source: String): Pair<AdbSwitchResult, String> {
        val keys = try {
            LocalAdbRunner.loadKeys(app)
        } catch (t: Throwable) {
            Log.w(TAG, "读取 ADB 钥匙失败（$source）：${t.javaClass.simpleName}")
            return AdbSwitchResult.FAILED to ""
        }
        return runShellSilentWithKeys(keys, command, source)
    }

    private fun runShellSilentWithKeys(keys: KeyPair, command: String, source: String): Pair<AdbSwitchResult, String> {
        val socket = openLocalSocket() ?: return AdbSwitchResult.ADB_OFF to ""
        return socket.use {
            executeOnSocket(it, keys, command, mayAsk = false, handshakeMs = LocalAdbRunner.HANDSHAKE_TIMEOUT_MS)
        }
    }

    private fun openLocalSocket(): Socket? {
        val socket = Socket()
        return try {
            socket.connect(
                InetSocketAddress(InetAddress.getByName(LocalAdbRunner.LOCALHOST), LocalAdbRunner.PORT),
                LocalAdbRunner.CONNECT_TIMEOUT_MS,
            )
            socket
        } catch (_: IOException) {
            runCatching { socket.close() }
            null
        }
    }

    private fun executeOnSocket(
        socket: Socket,
        keys: KeyPair,
        command: String,
        mayAsk: Boolean,
        handshakeMs: Int,
    ): Pair<AdbSwitchResult, String> = try {
        socket.tcpNoDelay = true
        socket.soTimeout = handshakeMs
        val client = AdbClient(
            BufferedInputStream(socket.getInputStream()),
            socket.getOutputStream(),
            keys,
            LocalAdbRunner.KEY_COMMENT,
        )
        when (client.connect(mayAsk)) {
            AdbClient.Access.READY -> {
                socket.soTimeout = SHELL_TIMEOUT_MS
                val output = client.shell(command)
                AdbSwitchResult.DONE to output
            }
            AdbClient.Access.NOT_APPROVED -> AdbSwitchResult.NOT_APPROVED to ""
            AdbClient.Access.TLS_ONLY -> AdbSwitchResult.TLS_ONLY to ""
            AdbClient.Access.FAILED -> AdbSwitchResult.FAILED to ""
        }
    } catch (_: IOException) {
        AdbSwitchResult.FAILED to ""
    }

    @Suppress("DEPRECATION")
    private fun computeInstallStamp(): String {
        val pkg = app.packageName
        val certHash = runCatching {
            val pm = app.packageManager
            val sigBytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
                val signers = info.signingInfo?.apkContentsSigners ?: info.signingInfo?.signingCertificateHistory
                signers?.firstOrNull()?.toByteArray()
            } else {
                val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES)
                info.signatures?.firstOrNull()?.toByteArray()
            }
            if (sigBytes != null) {
                MessageDigest.getInstance("SHA-256").digest(sigBytes)
                    .take(8).joinToString("") { "%02x".format(it) }
            } else {
                "nosig"
            }
        }.getOrDefault("err")
        val firstInstall = runCatching {
            app.packageManager.getPackageInfo(pkg, 0).firstInstallTime
        }.getOrDefault(0L)
        return "$pkg:$certHash:$firstInstall"
    }

    private fun persistAuthTimestampsLocked() {
        val snap = machine.snapshot(System.currentTimeMillis())
        prefs.edit()
            .putLong(KEY_FIRST_APPROVED_AT, snap.firstApprovedAtMs)
            .putLong(KEY_LAST_APPROVED_AT, snap.lastApprovedAtMs)
            .putLong(KEY_LAST_KEEPALIVE_AT, snap.lastKeepaliveAtMs)
            .putString(KEY_FINGERPRINT, snap.keyFingerprint)
            .apply()
    }

    private fun publishAuthSnapshot(): AdbAuthSnapshot {
        val snap = synchronized(stateLock) { machine.snapshot(System.currentTimeMillis()) }
        _authSnapshot.value = snap
        return snap
    }

    companion object {
        private const val TAG = "CarO-AdbMgr"
        private const val PREFS_NAME = "caro-adb-state"
        private const val KEY_FIRST_APPROVED_AT = "first_approved_at"
        private const val KEY_LAST_APPROVED_AT = "last_approved_at"
        private const val KEY_LAST_KEEPALIVE_AT = "last_keepalive_at"
        private const val KEY_FINGERPRINT = "key_fingerprint"
        private const val KEY_INSTALL_STAMP = "install_stamp"
        private const val KEY_SENTINEL_ENABLED = "sentinel_enabled"
        private const val KEY_SENTINEL_INJECTED_AT = "sentinel_injected_at"
        private const val KEY_STALE_SESSION_CACHE = "__stale_cache__"
        private const val SHELL_TIMEOUT_MS = 8_000
        private const val KEEPALIVE_POLL_HOURS = 6L
    }
}

/**
 * 交互式 ADB 授权弹窗的代次取消协调器：
 * 通过递增代次、关闭当前弹窗 socket 并唤醒条件等待来取消旧尝试，
 * 绝不对复用单线程工作池调用 [Thread.interrupt]，避免残留中断标志毒化下一次授权轮询。
 */
internal class AuthPromptCancellation {
    private val generation = AtomicInteger(0)
    private val lock = ReentrantLock()
    private val cancelled = lock.newCondition()
    private var activePromptSocket: Closeable? = null

    fun nextGenerationAndCancel(): Int {
        val next = generation.incrementAndGet()
        val socketToClose: Closeable?
        lock.lock()
        try {
            socketToClose = activePromptSocket
            activePromptSocket = null
            cancelled.signalAll()
        } finally {
            lock.unlock()
        }
        runCatching { socketToClose?.close() }
        return next
    }

    fun isCurrent(gen: Int): Boolean = generation.get() == gen

    fun attachSocketIfCurrent(gen: Int, socket: Closeable): Boolean {
        lock.lock()
        val attached = try {
            if (generation.get() != gen) {
                false
            } else {
                activePromptSocket = socket
                true
            }
        } finally {
            lock.unlock()
        }
        if (!attached) {
            runCatching { socket.close() }
        }
        return attached
    }

    fun detachSocket(socket: Closeable) {
        lock.lock()
        try {
            if (activePromptSocket === socket) activePromptSocket = null
        } finally {
            lock.unlock()
        }
    }

    /**
     * 在 [gen] 仍为当前代次的前提下等待 [waitMs] 毫秒；
     * 若期间被新代次取消则立即唤醒并返回 false，不依赖也不会残留线程中断标志。
     */
    fun awaitPollInterval(gen: Int, waitMs: Long): Boolean {
        if (waitMs <= 0L) return isCurrent(gen)
        var remainingNs = TimeUnit.MILLISECONDS.toNanos(waitMs)
        lock.lock()
        try {
            while (generation.get() == gen && remainingNs > 0L) {
                remainingNs = try {
                    cancelled.awaitNanos(remainingNs)
                } catch (_: InterruptedException) {
                    return false
                }
            }
            return generation.get() == gen
        } finally {
            lock.unlock()
        }
    }
}
