package io.github.dongshull.caro.byd

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import io.github.dongshull.caro.core.common.adb.AdbClient
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.platform.log.BydResults
import io.github.dongshull.caro.settings.AppSettings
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
import java.util.UUID
import java.util.concurrent.Executors

/**
 * 比亚迪车机原生来电浮窗屏蔽控制器（HiCar + CarPlay 通用，默认关闭，可选网络 ADB）：
 * - 投屏处于前台时，复用本应用共用的 `127.0.0.1:5555` 本地网络 ADB 钥匙，仅临时对 `com.byd.bluetoothcall`
 *   设置包级 `SYSTEM_ALERT_WINDOW=ignore`，防止比亚迪原生蓝牙来电大弹窗盖住正在投屏的 HiCar / CarPlay；
 * - 脱离运行的 [BydCallPopupTool] 带 10 秒心跳超时自动还原机制，即便 CarO 闪退或被强杀也会在 10 秒内恢复原状；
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
    private val checkWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CarO-BydCallPopup-Check").apply { isDaemon = true }
    }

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

    /** 设置开关关闭时立即释放租约并恢复原生来电浮窗。 */
    fun onSettingChanged(enabled: Boolean) {
        if (!enabled) {
            synchronized(gate) {
                if (owner != null) {
                    owner = null
                    activeCheck = { false }
                    generation++
                    gate.notifyAll()
                    if (!leased) runCatching { activeSocket?.close() }
                }
            }
        }
    }

    /** 前台投屏状态变化时调用（任何协议进入/退出前台投屏均触发）。 */
    fun update(candidate: Any, foregroundProjecting: Boolean, stillProjecting: () -> Boolean) {
        val wantHide = foregroundProjecting && settings.hideBydCallPopup && isDeviceCandidate()
        synchronized(gate) {
            if (!wantHide && owner !== candidate) return
            if (wantHide && owner === candidate) return
            retries = 0
            owner = if (wantHide) candidate else null
            activeCheck = if (wantHide) stillProjecting else ({ false })
            generation++
            gate.notifyAll()
            // START 可能已生效，未拿到租约前可取消慢握手；拿到租约后保留连接用于发送 STOP。
            if (!leased) runCatching { activeSocket?.close() }
            if (wantHide && !running) {
                running = true
                worker.execute(::drain)
            }
        }
    }

    private fun isCurrent(gen: Long): Boolean = synchronized(gate) {
        if (owner == null || generation != gen) {
            false
        } else if (activeCheck()) {
            true
        } else {
            owner = null
            activeCheck = { false }
            generation++
            false
        }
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
        private const val LOCALHOST = "127.0.0.1"
        private const val PORT = 5555
        private const val CONNECT_TIMEOUT_MS = 2_000
        private const val HANDSHAKE_TIMEOUT_MS = 8_000
        private const val OFFER_WAIT_MS = 3_000
        private const val APPROVAL_TIMEOUT_MS = 60_000L
        private const val APPROVAL_POLL_MS = 2_000L
        private const val COMMAND_TIMEOUT_MS = 18_000
        private const val HEARTBEAT_MILLIS = 2_000L
    }
}
