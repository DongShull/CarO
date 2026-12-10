package io.github.dongshull.caro.byd

import android.content.Context
import android.os.SystemClock
import android.util.Base64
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
import java.util.concurrent.Executors

/**
 * 比亚迪原车仪表盘歌名/歌手推送控制器（HiCar 通道；并与 CarPlay 共享同一个总开关和本机网络 ADB RSA 钥匙）：
 * - 复用 [LocalAdbRunner.loadKeys] 同一把钥匙，全应用只需授权一次；
 * - 后台推送绝不弹 ADB 授权框，不可用时 30 秒退避静默跳过；
 * - 仅当用户在设置页点击开启时发起一次网络 ADB 授权与探活检查（[check]）。
 */
internal class BydClusterSongController(context: Context) {
    enum class Phase { IDLE, CHECKING }

    data class Status(
        val phase: Phase = Phase.IDLE,
        val last: AdbSwitchResult? = null,
    )

    private data class SongCard(val text: String, val playing: Boolean)

    private val app = context.applicationContext
    private val settings = AppSettings(app)
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CarO-BydSong").apply { isDaemon = true }
    }
    private val checkWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CarO-BydSong-Check").apply { isDaemon = true }
    }

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    private val lock = Any()
    private var wanted: SongCard? = null
    private var shown: SongCard? = null
    private var retryAtMillis = 0L
    private var loggedFirst = false

    fun check() {
        checkWorker.execute {
            _status.value = Status(Phase.CHECKING, _status.value.last)
            val result = probeAdbWithApproval()
            Log.i(TAG, "检查「比亚迪仪表显示当前歌名」结果：$result")
            _status.value = Status(Phase.IDLE, result)
            if (result == AdbSwitchResult.READY) {
                writer.execute {
                    retryAtMillis = 0
                    synchronized(lock) { wanted }?.let(::writeOnWorker)
                }
            }
        }
    }

    fun onSettingChanged(enabled: Boolean) {
        if (!enabled) clear()
    }

    /** 收到 HiCar 媒体元数据（type 507）时调用。 */
    fun onMetadata(title: String?, artist: String?, playing: Boolean) {
        if (!settings.bydClusterSong) return
        val formatted = formatSongText(title, artist)
        val card = formatted?.let { SongCard(it, playing) }
        synchronized(lock) {
            wanted = card
        }
        writer.execute {
            if (card == null) clearOnWorker() else writeOnWorker(card)
        }
    }

    /** HiCar 会话结束或关闭开关时清空仪表盘歌名卡片。 */
    fun clear() {
        synchronized(lock) { wanted = null }
        writer.execute { clearOnWorker() }
    }

    private fun writeOnWorker(card: SongCard) {
        if (!settings.bydClusterSong || synchronized(lock) { wanted } != card || card == shown) return
        val encoded = Base64.encodeToString(card.text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val playState = if (card.playing) STATE_PLAYING else STATE_PAUSED
        if (runTool("$SOURCE_OTHERS $playState $encoded", clearing = false)) {
            shown = card
            if (!loggedFirst) {
                loggedFirst = true
                Log.i(TAG, "比亚迪仪表盘已开始同步 HiCar 当前播放歌名")
            }
        }
    }

    private fun clearOnWorker() {
        if (shown == null || synchronized(lock) { wanted } != null) return
        if (runTool("- $STATE_STOPPED -", clearing = true)) {
            shown = null
        }
    }

    private fun runTool(args: String, clearing: Boolean): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now < retryAtMillis) return false
        val keys = runCatching { LocalAdbRunner.loadKeys(app) }.getOrNull() ?: return false
        val socket = openSocket()
        if (socket == null) {
            recordWriteFailure(now, AdbSwitchResult.ADB_OFF)
            return false
        }
        return socket.use { s ->
            try {
                s.tcpNoDelay = true
                s.soTimeout = HANDSHAKE_TIMEOUT_MS
                val client = AdbClient(
                    BufferedInputStream(s.getInputStream()),
                    s.getOutputStream(),
                    keys,
                    LocalAdbRunner.KEY_COMMENT,
                )
                when (client.connect(mayAsk = false)) {
                    AdbClient.Access.READY -> Unit
                    AdbClient.Access.NOT_APPROVED -> return@use recordWriteFailure(now, AdbSwitchResult.NOT_APPROVED)
                    AdbClient.Access.TLS_ONLY -> return@use recordWriteFailure(now, AdbSwitchResult.TLS_ONLY)
                    AdbClient.Access.FAILED -> return@use recordWriteFailure(now, AdbSwitchResult.FAILED)
                }
                s.soTimeout = COMMAND_TIMEOUT_MS
                val quotedApk = "'" + app.applicationInfo.sourceDir.replace("'", "'\\''") + "'"
                val output = client.shell("CLASSPATH=$quotedApk app_process /system/bin ${BydClusterSongMain::class.java.name} $args")
                if (accepted(output, clearing)) {
                    _status.value = Status(Phase.IDLE, AdbSwitchResult.DONE)
                    true
                } else {
                    Log.w(TAG, "仪表写入未获车机确认：${output.lineSequence().firstOrNull().orEmpty().take(120)}")
                    recordWriteFailure(now, AdbSwitchResult.DENIED)
                }
            } catch (_: IOException) {
                recordWriteFailure(now, AdbSwitchResult.FAILED)
            }
        }
    }

    private fun recordWriteFailure(now: Long, result: AdbSwitchResult): Boolean {
        retryAtMillis = now + RETRY_BACKOFF_MS
        _status.value = Status(Phase.IDLE, result)
        return false
    }

    private fun probeAdbWithApproval(): AdbSwitchResult {
        val keys = runCatching { LocalAdbRunner.loadKeys(app) }.getOrNull() ?: return AdbSwitchResult.FAILED
        val prompt = openSocket() ?: return AdbSwitchResult.ADB_OFF
        try {
            val first = probeOn(prompt, keys, mayAsk = true, timeoutMs = OFFER_WAIT_MS)
            if (first != AdbSwitchResult.NOT_APPROVED) return first
            Log.i(TAG, "已向车机请求网络 ADB 授权（仪表歌名），等待车主点击「允许」")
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
                    val quotedApk = "'" + app.applicationInfo.sourceDir.replace("'", "'\\''") + "'"
                    val output = client.shell("CLASSPATH=$quotedApk app_process /system/bin ${BydClusterSongMain::class.java.name} --probe")
                    if (output.lineSequence().any { it.trim() == "probe=READY" }) {
                        AdbSwitchResult.READY
                    } else {
                        Log.w(TAG, "车机仪表接口检测失败：${output.lineSequence().firstOrNull().orEmpty().take(120)}")
                        AdbSwitchResult.UNSUPPORTED
                    }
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

    companion object {
        private const val TAG = "CarO-BydSong"
        private const val LOCALHOST = "127.0.0.1"
        private const val PORT = 5555
        private const val CONNECT_TIMEOUT_MS = 2_000
        private const val HANDSHAKE_TIMEOUT_MS = 8_000
        private const val OFFER_WAIT_MS = 3_000
        private const val APPROVAL_TIMEOUT_MS = 60_000L
        private const val APPROVAL_POLL_MS = 2_000L
        private const val COMMAND_TIMEOUT_MS = 12_000
        private const val RETRY_BACKOFF_MS = 30_000L
        private const val SOURCE_OTHERS = 11
        private const val STATE_PLAYING = 1
        private const val STATE_PAUSED = 2
        private const val STATE_STOPPED = 3
        private const val MAX_TEXT_BYTES = 255
        private const val OBSERVED_VENDOR_RESULT = -2147482648

        fun formatSongText(title: String?, artist: String?): String? {
            val name = title?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val full = artist?.trim()?.takeIf { it.isNotEmpty() }?.let { "$name — $it" } ?: name
            var end = minOf(full.length, MAX_TEXT_BYTES / 2 + 2)
            while (full.substring(0, end).toByteArray(Charsets.UTF_16LE).size > MAX_TEXT_BYTES) {
                end--
                if (end > 0 && Character.isLowSurrogate(full[end])) end--
            }
            return full.substring(0, end)
        }

        fun accepted(output: String, clearing: Boolean): Boolean {
            val expected = if (clearing) setOf("state") else setOf("source", "state", "text")
            val received = mutableSetOf<String>()
            for (line in output.lineSequence().map { it.trim() }.filter { '=' in it }) {
                val name = line.substringBefore('=').trim()
                val result = line.substringAfter('=').trim().toIntOrNull() ?: return false
                if (name !in expected || !received.add(name) ||
                    (result != 0 && result != OBSERVED_VENDOR_RESULT)
                ) return false
            }
            return received == expected
        }
    }
}
