package org.caro.receiver.byd

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import org.caro.receiver.core.common.adb.AdbClient
import org.caro.receiver.platform.log.Log
import org.caro.receiver.platform.log.BydResults
import org.caro.receiver.settings.AppSettings
import org.caro.receiver.wifi.AdbSwitchResult
import org.caro.receiver.wifi.LocalAdbRunner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors
import org.caro.receiver.hicar.HiCarCapabilityRegistry

/**
 * 比亚迪车机原生来电浮窗屏蔽控制器（HiCar + CarPlay 通用；比亚迪车机默认开启）：
 * - 第一层（防弹出）：CarO 投屏或融合桌面处于前台时，复用本应用共用的 `127.0.0.1:5555` 本地网络 ADB 钥匙，
 *   临时对 `com.byd.bluetoothcall` 设置包级 `SYSTEM_ALERT_WINDOW=ignore`，阻止原生蓝牙来电大弹窗弹出；
 *   脱离运行的 [BydCallPopupTool] 带 10 秒心跳超时自动还原机制，即便 CarO 闪退或被强杀也会在 10 秒内恢复原状；
 *   助手接管前会把原始模式记进账本（original.mode），若助手被 SIGKILL 无机会还原，下个租约或关闭开关时的
 *   一次性清理会按账还原遗留的 MODE_IGNORED（appops 跨重启持久，无此机制会永久屏蔽来电弹窗）；
 * - 第二层（原厂 HiCar 联动，免 ADB 亦生效）：HiCar 通话/微信语音激活或挂断时，按比亚迪 `BluetoothCallService`
 *   原厂广播契约发送 `com.hicar.action.CALL_STATE`（`sys.hicar.callstate=1/0`），通知原车蓝牙电话主动销毁并退出通话弹窗；
 * - 后台运行绝不弹 ADB 授权框；仅在设置页用户点击开启或测试（[check]）时发起授权请求。
 */
internal class BydCallPopupController(context: Context) {
    enum class Phase { IDLE, CHECKING, HIDDEN }

    data class Status(
        val phase: Phase = Phase.IDLE,
        val last: AdbSwitchResult? = null,
    )

    private val app = context.applicationContext
    private val settings = AppSettings(app)
    private val gate = java.lang.Object()
    private val worker = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "CarO-BydCallPopup").apply { isDaemon = true }
    }
    /** 注册监听和处理 HFP 切换，避免被 [runLease] 的 ADB 长连接阻塞。 */
    private val signalWorker = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "CarO-BydCallPopup-Signal").apply { isDaemon = true }
    }
    private val checkWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CarO-BydCallPopup-Check").apply { isDaemon = true }
    }
    private val hfpGuard = BydHfpGuard.createAndroid(app, signalWorker)

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    // 以下字段均由 gate 同步保护。
    private var owner: Any? = null
    private var activeCheck: () -> Boolean = { false }
    private var generation = 0L
    private var attempted = -1L
    private var retries = 0
    private var running = false
    private var leased = false
    private var activeSocket: Socket? = null
    private var hiCarCallSignaled = false
    private val hiCarCallFollowups = ArrayList<Runnable>()
    private var lastSignalSentAtMs = 0L
    private var hiCarSessionOwner: Any? = null
    private var hiCarSessionMac: String? = null
    /** 仅在 [signalWorker] 线程读写，避免 register/unregister 竞态。 */
    private var popupWatcherRegistered = false

    private fun virtualModemEnabled() = HiCarCapabilityRegistry.isPlugged(523) &&
        HiCarCapabilityRegistry.modemProbe == org.caro.receiver.core.dmsdp.ModemProbe.VIRTUAL

    init {
        HiCarCapabilityRegistry.addPlugListener { type, plugged ->
            if (type == 523) {
                if (!plugged || !virtualModemEnabled()) {
                    signalWorker.execute { hfpGuard.deactivate(reason = "用户拔出523切换回蓝牙HFP") }
                } else {
                    val (sessionOwner, sessionMac) = synchronized(gate) { hiCarSessionOwner to hiCarSessionMac }
                    if (sessionOwner != null && sessionMac != null && settings.hideBydCallPopup && isDeviceCandidate()) {
                        signalWorker.execute { hfpGuard.activate(sessionOwner, sessionMac) }
                    }
                }
            }
        }
    }

    // 原车在 Dialog.show 前发通知。投屏主线程繁忙时也要及时处理这条广播。
    private val popupHandler by lazy {
        val thread = HandlerThread("CarO-CallWindow", Process.THREAD_PRIORITY_DISPLAY)
        thread.start()
        Handler(thread.looper)
    }

    private val popupWatcher = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action != ACTION_BYD_CLOSE_SPLIT_SCREEN_DIALOG && action != ACTION_HFP_CLIENT_CALL_CHANGED) return
            if (action == ACTION_HFP_CLIENT_CALL_CHANGED && isHfpCallTerminated(intent)) return
            onHiCarCallState(true, source = action, forceImmediate = true)
        }
    }

    /** 当前车机是否具备使用本功能的系统条件（Android 10+ 且安装了 com.byd.bluetoothcall，结果内存缓存避免主线程重复 Binder IPC）。 */
    fun isDeviceCandidate(): Boolean = isDeviceCandidate(app)

    /** 设置页打开开关时检查网络 ADB 授权与系统环境（会按需触发一次车机 ADB 授权弹窗，不改动任何系统设置）。 */
    fun check() {
        checkWorker.execute {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || !isDeviceCandidate()) {
                _status.value = Status(Phase.IDLE, AdbSwitchResult.UNSUPPORTED)
                Log.i(TAG, "检查「屏蔽比亚迪来电浮窗」：当前车机无 ${BydCallPopupTool.PACKAGE} 或系统低于 Android 10")
                return@execute
            }
            _status.value = Status(Phase.CHECKING, _status.value.last)
            val result = probeAdbWithApproval()
            Log.i(TAG, "检查「屏蔽比亚迪来电浮窗」结果：$result")
            _status.value = Status(if (leased) Phase.HIDDEN else Phase.IDLE, result)
        }
    }

    /** 设置开关关闭时立即释放租约并恢复原生来电浮窗及原车蓝牙 HFP，并顺手清理可能的历史遗留屏蔽。 */
    fun onSettingChanged(enabled: Boolean) {
        if (!enabled) {
            onHiCarCallState(false, source = "开关关闭")
            signalWorker.execute { hfpGuard.deactivate(reason = "关闭比亚迪来电浮窗屏蔽") }
            synchronized(gate) {
                if (owner != null) {
                    owner = null
                    activeCheck = { false }
                    generation++
                    gate.notifyAll()
                    if (!leased) runCatching { activeSocket?.close() }
                }
            }
            scheduleSyncPopupWatcher()
            recoverLeftoverOnce()
        } else {
            val (sessionOwner, sessionMac) = synchronized(gate) { hiCarSessionOwner to hiCarSessionMac }
            if (sessionOwner != null && sessionMac != null && virtualModemEnabled() && isDeviceCandidate()) {
                signalWorker.execute { hfpGuard.activate(sessionOwner, sessionMac) }
            }
        }
    }

    /**
     * 清理可能的历史遗留屏蔽：若此前的助手进程被系统强杀（SIGKILL 没机会执行还原），`com.byd.bluetoothcall`
     * 的 SYSTEM_ALERT_WINDOW 会遗留在 MODE_IGNORED 且跨重启持久，关闭开关也不会自行恢复。
     * 起一个一次性助手走 START→STOP：新租约按账本（original.mode）识别遗留并先还原，再接管、再还原，
     * 等价于把模式交回原值；无遗留时空跑一遍无副作用。后台执行、绝不弹 ADB 授权框；无 ADB 时跳过
     * （下次投屏的正常租约 START 也会按账自愈）。助手还在收尾时可能撞 active.lock，跳过即可。
     */
    private fun recoverLeftoverOnce() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || !isDeviceCandidate()) return
        checkWorker.execute {
            runCatching {
                val keys = LocalAdbRunner.loadKeys(app)
                val socket = openSocket() ?: return@execute
                try {
                    socket.tcpNoDelay = true
                    socket.soTimeout = HANDSHAKE_TIMEOUT_MS
                    val client = AdbClient(
                        BufferedInputStream(socket.getInputStream()),
                        socket.getOutputStream(),
                        keys,
                        LocalAdbRunner.KEY_COMMENT,
                    )
                    val access = client.connect(mayAsk = false)
                    if (access != AdbClient.Access.READY) {
                        Log.i(TAG, "遗留屏蔽清理跳过：本机 ADB $access（下次投屏自愈链路会兜底）")
                        return@execute
                    }
                    socket.soTimeout = COMMAND_TIMEOUT_MS
                    val channel = LeaseChannel.prepare(app.applicationInfo.sourceDir) { cmd -> client.shell(cmd) }
                    channel.use { ch ->
                        val start = ch.exchange("START")
                        val stop = ch.exchange("STOP")
                        Log.i(TAG, "遗留屏蔽清理完成：START=$start STOP=$stop ${ch.modes}")
                    }
                } finally {
                    runCatching { socket.close() }
                }
            }.onFailure { e ->
                Log.i(TAG, "遗留屏蔽清理未执行：${e.javaClass.simpleName}：${e.message}")
            }
        }
    }

    /**
     * HiCar 虚拟通话会话状态变更时联动 [BydHfpGuard]：
     * - [active]=true 且 `523` 插通（方案 1）且屏蔽开关打开时，临时断开当前连接手机的车机蓝牙 HFP，
     *   从源头避免比亚迪 `BluetoothCallService` 收到 `AG_CALL_CHANGED` 反复弹出 `PhoneCallDialog` 与 HiCar 打架；
     * - [active]=false（HiCar 会话断开）时立即恢复原车蓝牙 HFP 连接。
     */
    fun onHiCarVirtualModemSession(sessionOwner: Any, active: Boolean, phoneMac: String?) {
        if (!isDeviceCandidate()) return
        if (active) {
            val normalized = BydHfpGuard.normalizeMac(phoneMac) ?: return
            synchronized(gate) {
                hiCarSessionOwner = sessionOwner
                hiCarSessionMac = normalized
            }
            if (settings.hideBydCallPopup && virtualModemEnabled()) {
                signalWorker.execute { hfpGuard.activate(sessionOwner, normalized) }
            }
        } else {
            synchronized(gate) {
                if (hiCarSessionOwner === sessionOwner) {
                    hiCarSessionOwner = null
                    hiCarSessionMac = null
                }
            }
            signalWorker.execute { hfpGuard.deactivate(sessionOwner, reason = "HiCar会话断开") }
        }
    }

    /**
     * 联动比亚迪原生 `com.byd.bluetoothcall` 的 HiCar 通话广播（`BluetoothCallService$3` 原厂接收，无需额外权限）：
     * - [active]=true 时通知原车电话立即调用 `setHicarUI(true) -> destroyUI()` 销毁 `PhoneCallDialog`/`PhoneCallFloatScreen`，
     *   在独立线程补发，覆盖原车窗口尚未完成注册的情况；
     * - [forceImmediate]=true 时跳过节流（如捕获到 `PhoneCallDialog.show()` 发出的 `CLOSE_SPLIT_SCREEN_DIALOG`），
     *   尽量在首帧绘制前销毁弹窗；
     * - [active]=false 时仅在先前发过激活态的情况下复位为 `"0"`，绝不遗留脏状态。
     */
    fun onHiCarCallState(active: Boolean, source: String = "HiCar", forceImmediate: Boolean = false) {
        if (!isDeviceCandidate()) return
        synchronized(gate) {
            if (active && (owner == null || !settings.hideBydCallPopup)) return
            if (!active) {
                cancelFollowupsLocked()
                if (hiCarCallSignaled) sendHiCarCallStateBroadcast(false, "复位/$source")
                hiCarCallSignaled = false
                lastSignalSentAtMs = 0L
                return
            }
            val now = SystemClock.elapsedRealtime()
            if (!shouldSignalPopup(forceImmediate, hiCarCallSignaled, now - lastSignalSentAtMs)) return
            hiCarCallSignaled = true
            lastSignalSentAtMs = now
            sendHiCarCallStateBroadcast(true, "即时/$source")
            cancelFollowupsLocked()
            val session = generation
            for (delayMs in popupRetryDelays(forceImmediate)) {
                val task = Runnable {
                    synchronized(gate) {
                        if (session == generation && owner != null && hiCarCallSignaled && settings.hideBydCallPopup) {
                            sendHiCarCallStateBroadcast(true, "补发+${delayMs}ms/$source")
                        }
                    }
                }
                popupHandler.postDelayed(task, delayMs)
                hiCarCallFollowups += task
            }
        }
    }

    private fun cancelFollowupsLocked() {
        for (task in hiCarCallFollowups) popupHandler.removeCallbacks(task)
        hiCarCallFollowups.clear()
    }

    private fun scheduleSyncPopupWatcher() {
        if (!isDeviceCandidate()) return
        signalWorker.execute(::syncPopupWatcherOnSignalThread)
    }

    private fun syncPopupWatcherOnSignalThread() {
        val wantActive = synchronized(gate) { owner != null && settings.hideBydCallPopup }
        if (popupWatcherRegistered == wantActive) return
        if (wantActive) {
            val filter = IntentFilter().apply {
                priority = IntentFilter.SYSTEM_HIGH_PRIORITY - 1
                addAction(ACTION_BYD_CLOSE_SPLIT_SCREEN_DIALOG)
                addAction(ACTION_HFP_CLIENT_CALL_CHANGED)
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    app.registerReceiver(popupWatcher, filter, null, popupHandler, Context.RECEIVER_EXPORTED)
                } else {
                    app.registerReceiver(popupWatcher, filter, null, popupHandler)
                }
                popupWatcherRegistered = true
                Log.i(TAG, "已开启比亚迪通话弹窗实时监听（CLOSE_SPLIT_SCREEN_DIALOG / HFP CALL_CHANGED）")
            }.onFailure { e ->
                Log.w(TAG, "注册比亚迪通话弹窗实时监听失败：${e.javaClass.simpleName}：${e.message}")
            }
        } else {
            runCatching { app.unregisterReceiver(popupWatcher) }
            popupWatcherRegistered = false
            Log.i(TAG, "已停止比亚迪通话弹窗实时监听")
        }
    }

    private fun sendHiCarCallStateBroadcast(active: Boolean, tagSuffix: String) {
        runCatching {
            app.sendBroadcast(buildHiCarCallStateIntent(active))
            Log.i(TAG, "已发送比亚迪原生电话 HiCar 通话态($tagSuffix)：$EXTRA_HICAR_CALLSTATE=${if (active) "1" else "0"}")
        }.onFailure { e ->
            Log.w(TAG, "发送比亚迪 HiCar 通话态广播失败：${e.javaClass.simpleName}：${e.message}")
        }
    }

    /** 前台投屏状态变化时调用（任何协议进入/退出前台投屏均触发）。 */
    fun update(candidate: Any, foregroundProjecting: Boolean, stillProjecting: () -> Boolean) {
        val wantHide = foregroundProjecting && settings.hideBydCallPopup && isDeviceCandidate()
        var changedTo: Boolean? = null
        synchronized(gate) {
            if (!wantHide && owner !== candidate) return
            if (wantHide && owner === candidate) return
            retries = 0
            owner = if (wantHide) candidate else null
            activeCheck = if (wantHide) stillProjecting else ({ false })
            generation++
            changedTo = wantHide
            gate.notifyAll()
            // START 可能已生效，未拿到租约前可取消慢握手；拿到租约后保留连接用于发送 STOP。
            if (!leased) runCatching { activeSocket?.close() }
            if (wantHide && !running) {
                running = true
                worker.execute(::drain)
            }
        }
        changedTo?.let { active ->
            scheduleSyncPopupWatcher()
            if (!active) onHiCarCallState(false, source = "退出前台或断连")
        }
    }

    private fun isCurrent(gen: Long): Boolean {
        var clearedOwner = false
        val current = synchronized(gate) {
            if (owner == null || generation != gen) {
                false
            } else if (activeCheck()) {
                true
            } else {
                owner = null
                activeCheck = { false }
                generation++
                clearedOwner = true
                false
            }
        }
        if (clearedOwner) {
            scheduleSyncPopupWatcher()
            onHiCarCallState(false, source = "会话结束")
        }
        return current
    }

    private fun drain() {
        while (true) {
            val gen = synchronized(gate) {
                if (owner == null || attempted == generation) {
                    running = false
                    return
                }
                attempted = generation
                generation
            }
            var socket: Socket? = null
            try {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    _status.value = Status(Phase.IDLE, AdbSwitchResult.UNSUPPORTED)
                    continue
                }
                val keys = LocalAdbRunner.loadKeys(app)
                val opened = openSocket()
                if (opened == null) {
                    BydResults.record(app, "来电浮窗", "租约 $gen ADB 不可达")
                    Log.w(TAG, "未屏蔽比亚迪来电浮窗：车机本机网络 ADB（127.0.0.1:5555）未开启")
                    _status.value = Status(Phase.IDLE, AdbSwitchResult.ADB_OFF)
                    continue
                }
                socket = opened
                val stillValid = synchronized(gate) {
                    if (!isCurrent(gen)) {
                        runCatching { opened.close() }
                        false
                    } else {
                        activeSocket = opened
                        true
                    }
                }
                if (!stillValid) continue
                socket.tcpNoDelay = true
                socket.soTimeout = HANDSHAKE_TIMEOUT_MS
                val client = AdbClient(
                    BufferedInputStream(socket.getInputStream()),
                    socket.getOutputStream(),
                    keys,
                    LocalAdbRunner.KEY_COMMENT,
                )
                when (client.connect(mayAsk = false).also { BydResults.record(app, "来电浮窗", "租约 $gen ADB $it") }) {
                    AdbClient.Access.READY -> {
                        socket.soTimeout = COMMAND_TIMEOUT_MS
                        val channel = LeaseChannel.prepare(app.applicationInfo.sourceDir) { cmd -> client.shell(cmd) }
                        channel.use { ch ->
                            synchronized(gate) { leased = true }
                            runLease(gen, ch)
                        }
                    }
                    AdbClient.Access.NOT_APPROVED -> {
                        Log.w(TAG, "未屏蔽比亚迪来电浮窗：车机尚未授权本应用的网络 ADB")
                        _status.value = Status(Phase.IDLE, AdbSwitchResult.NOT_APPROVED)
                    }
                    AdbClient.Access.TLS_ONLY -> {
                        _status.value = Status(Phase.IDLE, AdbSwitchResult.TLS_ONLY)
                    }
                    AdbClient.Access.FAILED -> {
                        _status.value = Status(Phase.IDLE, AdbSwitchResult.FAILED)
                    }
                }
            } catch (e: Exception) {
                BydResults.record(app, "来电浮窗", "租约 $gen 异常 ${e.javaClass.simpleName}，还原待确认")
                Log.w(TAG, "比亚迪来电浮窗租约异常（后台守护将在 10 秒内自动还原）：${e.javaClass.simpleName}：${e.message}")
                _status.value = Status(Phase.IDLE, AdbSwitchResult.FAILED)
            } finally {
                synchronized(gate) {
                    activeSocket = null
                    leased = false
                    if (owner != null && generation == gen && retries < 2 &&
                        _status.value.last in setOf(AdbSwitchResult.FAILED, AdbSwitchResult.ADB_OFF)
                    ) {
                        retries++
                        worker.schedule({
                            synchronized(gate) {
                                if (generation == gen && owner != null && !running) {
                                    attempted = -1L
                                    running = true
                                    worker.execute(::drain)
                                }
                            }
                        }, retries.toLong(), java.util.concurrent.TimeUnit.SECONDS)
                    }
                }
                runCatching { socket?.close() }
            }
        }
    }

    private fun runLease(gen: Long, channel: LeaseChannel) {
        var terminal = false
        try {
            if (!isCurrent(gen)) return
            var reply = channel.exchange("START")
            BydResults.record(app, "来电浮窗", "租约 $gen 启动 $reply SYSTEM_ALERT_WINDOW ${channel.modes}")
            while (true) {
                if (reply == "HIDDEN") {
                    if (_status.value.phase != Phase.HIDDEN) {
                        Log.i(TAG, "投屏前台已临时屏蔽比亚迪原生来电浮窗（退出前台或断连自动恢复）")
                        _status.value = Status(Phase.HIDDEN, AdbSwitchResult.DONE)
                    }
                }
                if (reply in LeaseChannel.TERMINAL) {
                    terminal = true
                    BydResults.record(app, "来电浮窗", "租约 $gen 结束 $reply ${channel.modes}")
                    _status.value = Status(Phase.IDLE, AdbSwitchResult.DONE)
                    return
                }
                if (reply != "HIDDEN") throw IOException("HELPER_STATE_UNKNOWN:$reply")
                if (!isCurrent(gen)) break
                synchronized(gate) {
                    if (isCurrent(gen)) gate.wait(HEARTBEAT_MILLIS)
                }
                if (!isCurrent(gen)) break
                reply = channel.exchange("PING")
            }
        } finally {
            if (!terminal) {
                val restored = channel.exchange("STOP")
                if (restored !in LeaseChannel.TERMINAL) throw IOException("RESTORE_UNCONFIRMED:$restored")
                BydResults.record(app, "来电浮窗", "租约 $gen 停止 $restored ${channel.modes}")
                _status.value = Status(Phase.IDLE, AdbSwitchResult.DONE)
            }
        }
    }

    private fun probeAdbWithApproval(): AdbSwitchResult {
        val keys = runCatching { LocalAdbRunner.loadKeys(app) }.getOrNull() ?: return AdbSwitchResult.FAILED
        val prompt = openSocket() ?: return AdbSwitchResult.ADB_OFF
        try {
            val first = probeOn(prompt, keys, mayAsk = true, timeoutMs = OFFER_WAIT_MS)
            if (first != AdbSwitchResult.NOT_APPROVED) return first
            Log.i(TAG, "已向车机请求网络 ADB 授权，等待车主点击「允许」")
            val deadline = System.currentTimeMillis() + APPROVAL_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(APPROVAL_POLL_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return AdbSwitchResult.FAILED
                }
                val retry = openSocket()?.use { probeOn(it, keys, mayAsk = false, timeoutMs = HANDSHAKE_TIMEOUT_MS) }
                    ?: return AdbSwitchResult.ADB_OFF
                if (retry != AdbSwitchResult.NOT_APPROVED) return retry
            }
            return AdbSwitchResult.NOT_APPROVED
        } finally {
            runCatching { prompt.close() }
        }
    }

    private fun probeOn(socket: Socket, keys: java.security.KeyPair, mayAsk: Boolean, timeoutMs: Int): AdbSwitchResult =
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = timeoutMs
            val client = AdbClient(
                BufferedInputStream(socket.getInputStream()),
                socket.getOutputStream(),
                keys,
                LocalAdbRunner.KEY_COMMENT,
            )
            when (client.connect(mayAsk)) {
                AdbClient.Access.READY -> {
                    socket.soTimeout = COMMAND_TIMEOUT_MS
                    val out = client.shell("test -x /system/bin/nohup && test -x /system/bin/setsid && echo READY").trim()
                    if (out == "READY") AdbSwitchResult.READY else AdbSwitchResult.UNSUPPORTED
                }
                AdbClient.Access.NOT_APPROVED -> AdbSwitchResult.NOT_APPROVED
                AdbClient.Access.TLS_ONLY -> AdbSwitchResult.TLS_ONLY
                AdbClient.Access.FAILED -> AdbSwitchResult.FAILED
            }
        } catch (_: IOException) {
            AdbSwitchResult.FAILED
        }

    private fun openSocket(): Socket? {
        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress(InetAddress.getByName(LOCALHOST), PORT), CONNECT_TIMEOUT_MS)
            socket
        } catch (_: IOException) {
            runCatching { socket.close() }
            null
        }
    }

    private class LeaseChannel private constructor(
        private val base: String,
        private val shell: (String) -> String,
    ) : Closeable {
        private var sequence = 0L
        private var terminal = false

        var modes = ""
            private set

        fun exchange(command: String): String {
            val next = ++sequence
            val write = "umask 077; test ! -L $base.control.tmp && " +
                "printf '%s\\n' '$next $command' > $base.control.tmp && mv $base.control.tmp $base.control && echo OK"
            if (shell(write).trim() != "OK") throw IOException("HELPER_CONTROL_FAILED")
            val deadline = System.nanoTime() + if (command == "STOP") 15_000_000_000L else 5_000_000_000L
            do {
                val parts = shell("cat $base.status").trim().split(' ', limit = 2)
                val ack = parts.firstOrNull()?.toLongOrNull()
                val state = parts.getOrNull(1)?.substringBefore("|")
                if (ack == next || state in TERMINAL) modes = parts.getOrNull(1)?.substringAfter("|", "").orEmpty()
                if (ack == null || ack < 0 || ack > next) throw IOException("INVALID_STATUS")
                if (state in TERMINAL) {
                    terminal = true
                    return state!!
                }
                if (state?.startsWith("ERROR") == true) throw IOException(state)
                if (ack == next && state == "HIDDEN") return state
                if (state !in setOf("READY", "HIDDEN")) throw IOException("INVALID_STATUS")
                Thread.sleep(100L)
            } while (System.nanoTime() < deadline)
            throw IOException("HELPER_TIMEOUT")
        }

        override fun close() {
            if (terminal) {
                runCatching { shell("rm -f $base.control $base.control.tmp $base.status $base.status.tmp") }
            }
        }

        companion object {
            val TERMINAL = setOf("RESTORED", "ALREADY_HIDDEN", "EXTERNAL_CHANGE", "CANCELLED")

            fun prepare(apk: String, shell: (String) -> String): LeaseChannel {
                val token = UUID.randomUUID().toString().replace("-", "")
                val base = "${BydCallPopupTool.DIRECTORY}/$token"
                val quotedApk = "'" + apk.replace("'", "'\\''") + "'"
                val launch = "umask 077; test -x /system/bin/nohup && test -x /system/bin/setsid && " +
                    "test ! -e $base.status && test ! -L $base.status && " +
                    "{ CLASSPATH=$quotedApk /system/bin/nohup /system/bin/setsid /system/bin/app_process /system/bin " +
                    "${BydCallPopupTool::class.java.name} $token </dev/null >/dev/null 2>&1 & " +
                    "for n in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20 21 22 23 24 25 26 27 28 29 30; do " +
                    "if test -s $base.status; then cat $base.status; exit 0; fi; sleep 0.1; done; echo ERROR_START; }"
                if (shell(launch).trim() != "0 READY") throw IOException("HELPER_NOT_READY")
                return LeaseChannel(base, shell)
            }
        }
    }

    companion object {
        @Volatile
        private var candidateCache: Boolean? = null

        /** 无需实例化控制器（不创建后台线程池）即可判断当前车机是否安装了比亚迪蓝牙电话组件。 */
        fun isDeviceCandidate(context: Context): Boolean {
            candidateCache?.let { return it }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                candidateCache = false
                return false
            }
            val pm = context.applicationContext.packageManager
            val detected = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(BydCallPopupTool.PACKAGE, PackageManager.PackageInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(BydCallPopupTool.PACKAGE, 0)
                }
                true
            } catch (_: PackageManager.NameNotFoundException) {
                false
            } catch (_: RuntimeException) {
                false
            }
            candidateCache = detected
            return detected
        }

        private const val TAG = "CarO-BydCallPopup"
        const val ACTION_HICAR_CALL_STATE = "com.hicar.action.CALL_STATE"
        const val EXTRA_HICAR_CALLSTATE = "sys.hicar.callstate"
        internal const val ACTION_BYD_CLOSE_SPLIT_SCREEN_DIALOG = "byd.intent.action.CLOSE_SPLIT_SCREEN_DIALOG"
        internal const val ACTION_HFP_CLIENT_CALL_CHANGED = "android.bluetooth.headsetclient.profile.action.CALL_CHANGED"
        private const val EXTRA_HFP_CLIENT_CALL = "android.bluetooth.headsetclient.extra.CALL"
        internal const val HFP_CALL_STATE_TERMINATED = 7
        internal fun shouldSignalPopup(urgent: Boolean, signaled: Boolean, elapsedMs: Long) =
            urgent || !signaled || elapsedMs >= SIGNAL_DEBOUNCE_MS

        internal fun popupRetryDelays(urgent: Boolean) =
            if (urgent) listOf(8L, 32L, 150L, 450L) else listOf(150L, 450L)

        private const val SIGNAL_DEBOUNCE_MS = 80L
        private const val LOCALHOST = "127.0.0.1"
        private const val PORT = 5555
        private const val CONNECT_TIMEOUT_MS = 2_000
        private const val HANDSHAKE_TIMEOUT_MS = 8_000
        private const val OFFER_WAIT_MS = 3_000
        private const val APPROVAL_TIMEOUT_MS = 60_000L
        private const val APPROVAL_POLL_MS = 2_000L
        private const val COMMAND_TIMEOUT_MS = 18_000
        private const val HEARTBEAT_MILLIS = 2_000L

        /** 构造比亚迪 `BluetoothCallService` 原厂 HiCar 通话态广播（仅定向发往 `com.byd.bluetoothcall`）。 */
        fun buildHiCarCallStateIntent(active: Boolean): Intent =
            Intent(ACTION_HICAR_CALL_STATE)
                .setPackage(BydCallPopupTool.PACKAGE)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND or Intent.FLAG_RECEIVER_REGISTERED_ONLY)
                .putExtra(EXTRA_HICAR_CALLSTATE, if (active) "1" else "0")

        /**
         * 判断 `ACTION_HFP_CLIENT_CALL_CHANGED` 携带的 `BluetoothHeadsetClientCall` 是否为已挂断态（state=7）。
         * 仅通过标准无参反射读取 `getState()`；无法解析时返回 false（保守继续执行弹窗拦截）。
         */
        @Suppress("DEPRECATION")
        internal fun isHfpCallTerminated(intent: Intent): Boolean {
            val call = runCatching { intent.extras?.get(EXTRA_HFP_CLIENT_CALL) }.getOrNull()
            return isHfpCallObjectTerminated(call)
        }

        internal fun isHfpCallObjectTerminated(call: Any?): Boolean {
            if (call == null) return false
            val state = runCatching { call.javaClass.getMethod("getState").invoke(call) as? Int }.getOrNull()
            return state == HFP_CALL_STATE_TERMINATED
        }
    }
}
