package io.github.dongshull.caro.byd

import android.content.Context
import android.os.SystemClock
import android.util.Base64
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
    private var latest: SongCard? = null

    fun check() {
        checkWorker.execute {
            _status.value = Status(Phase.CHECKING, _status.value.last)
            val result = probeAdbWithApproval()
            Log.i(TAG, "检查「比亚迪仪表显示当前歌名」结果：$result")
            _status.value = Status(Phase.IDLE, result)
            if (result == AdbSwitchResult.READY) {
                onSettingChanged(true)
                (app as? io.github.dongshull.caro.CaroApp)?.let { host ->
                    android.os.Handler(app.mainLooper).post {
                        if (settings.bydClusterSong) host.projectionRegistryIfCreated?.setExtensionFeatureToggle("carplay", "byd_cluster_song", true)
                    }
                }
            } else BydResults.record(app, "仪表", "授权检查 $result")
        }
    }

    fun onSettingChanged(enabled: Boolean) {
        if (enabled) {
            writer.execute {
                retryAtMillis = 0
                synchronized(lock) {
                    if (settings.bydClusterSong) wanted = latest
                    wanted
                }?.let { writeOnWorker(it) } ?: Log.i(TAG, "HiCar 当前无缓存曲目，等待 515 音频元数据")
            }
        } else {
            synchronized(lock) { wanted = null }
            writer.execute { clearOnWorker() }
        }
    }

    /** 收到 HiCar 音频元数据（type 515）时调用；相同曲目与播放态（如 1s ElapsedTime 进度包）不重复刷仪表。 */
    fun onMetadata(title: String?, artist: String?, playing: Boolean) {
        val enabled = settings.bydClusterSong
        val formatted = formatSongText(title, artist)
        val card = synchronized(lock) {
            val next = when {
                formatted != null -> SongCard(formatted, playing)
                latest != null -> latest!!.copy(playing = playing)
                else -> null
            }
            latest = next
            val changed = next != wanted
            if (changed || !enabled) {
                Log.i(
                    TAG,
                    "HiCar 515 仪表歌名链路：raw(title=$title, artist=$artist, playing=$playing) -> " +
                        "translated=${next?.text ?: "-"} -> switch(bydClusterSong)=$enabled changed=$changed",
                )
            }
            if (!enabled) {
                return
            }
            if (!changed) return
            wanted = next
            next
        }
        writer.execute {
            if (card == null) clearOnWorker() else writeOnWorker(card)
        }
    }

    /** HiCar 会话结束或关闭开关时清空仪表盘歌名卡片。 */
    fun clear() {
        synchronized(lock) { wanted = null; latest = null }
        writer.execute { clearOnWorker() }
    }

    private fun writeOnWorker(card: SongCard) {
        if (synchronized(lock) { wanted } != card || card == shown) {
            Log.i(TAG, "HiCar 515 仪表写入跳过：已与当前仪表显示一致（text=${card.text} playing=${card.playing}）")
            return
        }
        val playState = if (card.playing) STATE_PLAYING else STATE_PAUSED
        if (writeDirectInProcess(source = SOURCE_OTHERS, state = playState, text = card.text, clearing = false)) {
            shown = card
            return
        }
        val encoded = Base64.encodeToString(card.text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val now = SystemClock.elapsedRealtime()
        if (now < retryAtMillis) {
            Log.w(TAG, "HiCar 515 仪表 ADB 回退处于退避期（剩余 ${(retryAtMillis - now) / 1000}s），跳过本次写入 text=${card.text}")
            synchronized(lock) { if (wanted == card) wanted = null }
            return
        }
        if (runTool("$SOURCE_OTHERS $playState $encoded", clearing = false)) {
            shown = card
        } else {
            synchronized(lock) { if (wanted == card) wanted = null }
        }
    }

    private fun clearOnWorker() {
        if (shown == null || synchronized(lock) { wanted } != null) return
        if (writeDirectInProcess(source = null, state = STATE_STOPPED, text = null, clearing = true)) {
            shown = null
            return
        }
        if (runTool("- $STATE_STOPPED -", clearing = true)) {
            shown = null
        }
    }

    /** 优先进程内反射直连 BYDAutoInstrumentDevice(1007)，免依赖本机 ADB 永久授权；失败再回落 ADB app_process。 */
    private fun writeDirectInProcess(source: Int?, state: Int, text: String?, clearing: Boolean): Boolean {
        return try {
            val deviceClass = Class.forName("android.hardware.bydauto.instrument.BYDAutoInstrumentDevice", false, app.classLoader)
            val device = try {
                deviceClass.getMethod("getInstance", Context::class.java).invoke(null, app)
            } catch (_: java.lang.reflect.InvocationTargetException) {
                val ctor = deviceClass.getDeclaredConstructor(Context::class.java)
                ctor.isAccessible = true
                ctor.newInstance(app)
            } ?: return false
            val setState = deviceClass.getMethod("setMediaState", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            val setInfo = deviceClass.getMethod("setMediaInfo", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, ByteArray::class.java)
            val out = StringBuilder()
            if (source != null) {
                val r = setState.invoke(device, DEVICE_INSTRUMENT, CMD_SOURCE, source)
                out.append("source=").append(r).append('\n')
            }
            val rState = setState.invoke(device, DEVICE_INSTRUMENT, CMD_STATE, state)
            out.append("state=").append(rState).append('\n')
            if (text != null) {
                val utf16le = text.toByteArray(Charsets.UTF_16LE)
                if (utf16le.size > MAX_TEXT_BYTES) {
                    out.append("text=ERR\n")
                } else {
                    val rText = setInfo.invoke(device, DEVICE_INSTRUMENT, CMD_TEXT, utf16le)
                    out.append("text=").append(rText).append('\n')
                }
            }
            val summary = out.toString().trim()
            val ok = accepted(summary, clearing)
            Log.i(TAG, "HiCar 515 进程内直连 BYDAutoInstrumentDevice clear=$clearing text=${text ?: "-"} -> [${summary.replace('\n', ' ')}] ok=$ok")
            if (ok) BydResults.record(app, "仪表", "HiCar 进程内直连 clear=$clearing 返回=[${summary.replace('\n', ' ')}] ok=true")
            ok
        } catch (e: Throwable) {
            val cause = e.cause ?: e
            Log.i(TAG, "HiCar 515 进程内直连 BYDAutoInstrumentDevice 不可用(${cause.javaClass.simpleName}: ${cause.message})，回落本机 ADB")
            false
        }
    }

    private fun runTool(args: String, clearing: Boolean): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now < retryAtMillis) return false
        val keys = runCatching { LocalAdbRunner.loadKeys(app) }.getOrNull() ?: return false.also { BydResults.record(app, "仪表", "HiCar  ADB 密钥不可用") }
        val socket = openSocket()
        if (socket == null) {
            BydResults.record(app, "仪表", "HiCar  ADB 不可达，退避 30 秒")
            retryAtMillis = now + RETRY_BACKOFF_MS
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
                val access = client.connect(mayAsk = false)
                if (access != AdbClient.Access.READY) {
                    BydResults.record(app, "仪表", "HiCar  ADB 握手=$access")
                    retryAtMillis = now + RETRY_BACKOFF_MS
                    return@use false
                }
                s.soTimeout = COMMAND_TIMEOUT_MS
                val quotedApk = "'" + app.applicationInfo.sourceDir.replace("'", "'\\''") + "'"
                val output = client.shell("CLASSPATH=$quotedApk app_process /system/bin ${BydClusterSongMain::class.java.name} $args")
                accepted(output, clearing).also {
                    val codes = output.lines().filter { line -> line.matches(Regex("(source|state|text)=-?[0-9]+|write=ERR [A-Za-z0-9_.]+(Exception|Error)")) }
                    BydResults.record(app, "仪表", "HiCar clear=$clearing 返回码=$codes 符合预期=$it")
                }
            } catch (e: IOException) {
                BydResults.record(app, "仪表", "HiCar 通信失败 ${e.javaClass.name}")
                retryAtMillis = now + RETRY_BACKOFF_MS
                false
            }
        }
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
                AdbClient.Access.READY -> AdbSwitchResult.READY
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
        private const val DEVICE_INSTRUMENT = 1007
        private const val CMD_SOURCE = 0x33F00030
        private const val CMD_STATE = 0x43E0000A
        private const val CMD_TEXT = 0x43FB1008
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
