package org.caro.receiver.byd

import org.caro.receiver.platform.log.BydResults

import android.content.Context
import android.os.SystemClock
import android.util.Base64
import org.caro.receiver.platform.log.Log
import org.caro.receiver.vehicle.api.AdbChannelResult
import org.caro.receiver.vehicle.api.AdbHandshake
import org.caro.receiver.vehicle.api.VehicleAdbChannel
import org.caro.receiver.vehicle.api.VehicleAdbConnection
import org.caro.receiver.vehicle.api.VehicleHost
import org.caro.receiver.vehicle.api.VehicleSetting
import org.caro.receiver.wifi.AdbSwitchResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * 比亚迪原车仪表盘歌名/歌手推送控制器（HiCar 通道；并与 CarPlay 共享同一个总开关和本机网络 ADB 通道）：
 * - 经底座的本机网络 ADB 通道跑命令（钥匙归底座保管，全应用只需授权一次）；
 * - 动态读取车机 `BYDAutoFeatureIds`（自动适配 CAN-FD 与传统 CAN 车型），同步写音源、播放状态、歌名/歌手与可选歌手/进度；
 * - 后台推送绝不弹 ADB 授权框，不可用时 30 秒退避静默跳过；
 * - 仅当用户在设置页点击开启时发起一次网络 ADB 授权与探活检查（[check]）。
 */
class BydClusterSongController(
    context: Context,
    private val adb: VehicleAdbChannel,
    private val host: VehicleHost,
) {
    enum class Phase { IDLE, CHECKING }

    data class Status(
        val phase: Phase = Phase.IDLE,
        val last: AdbSwitchResult? = null,
    )

    private data class SongCard(
        val text: String,
        val artist: String?,
        val playing: Boolean,
    )

    private val app = context.applicationContext
    private val settings = BydSettings(app)
    private val writer = Executors.newSingleThreadScheduledExecutor { r ->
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
    private var latestProgressPercent: Int? = null
    private var pendingWrite: ScheduledFuture<*>? = null
    @Volatile
    private var directUnavailable = false

    fun check() {
        checkWorker.execute {
            _status.value = Status(Phase.CHECKING, _status.value.last)
            val result = probeAdbWithApproval()
            Log.i(TAG, "检查「比亚迪仪表显示当前歌名」结果：$result")
            _status.value = Status(Phase.IDLE, result)
            if (result == AdbSwitchResult.READY) {
                onSettingChanged(true)
            } else BydResults.record(app, "仪表", "授权检查 $result")
        }
    }

    fun onSettingChanged(enabled: Boolean) {
        // 协议侧的同名开关由底座同步（车型侧不认识任何协议）。投屏参数与 CarPlay 扩展开关都跟着它走。
        val effective = settings.clusterSong
        val notifyHost = { host.onVehicleSettingChanged(VehicleSetting.CLUSTER_SONG, effective) }
        if (android.os.Looper.myLooper() == app.mainLooper) {
            notifyHost()
        } else {
            android.os.Handler(app.mainLooper).post(notifyHost)
        }
        if (enabled) {
            writer.execute {
                retryAtMillis = 0
                val pair = synchronized(lock) {
                    if (settings.clusterSong) wanted = latest
                    wanted to latestProgressPercent
                }
                pair.first?.let { writeOnWorker(it, pair.second) }
                    ?: Log.i(TAG, "HiCar 当前无缓存曲目，等待 515 音频元数据")
            }
        } else {
            synchronized(lock) {
                pendingWrite?.cancel(false)
                pendingWrite = null
                wanted = null
            }
            writer.execute { clearOnWorker() }
        }
    }

    /** 收到 HiCar 音频元数据（type 515）时调用；相同曲目与播放态（如 1s ElapsedTime 进度包）不重复刷仪表。 */
    fun onMetadata(
        title: String?,
        artist: String?,
        playing: Boolean,
        elapsedSec: Int? = null,
        totalSec: Int? = null,
    ) {
        val enabled = settings.clusterSong
        val formatted = formatSongText(title, artist)
        val cleanArtist = artist?.trim()?.takeIf { it.isNotEmpty() }
        val progress = computeProgressPercent(elapsedSec, totalSec)
        val card = synchronized(lock) {
            val next = when {
                formatted != null -> SongCard(formatted, cleanArtist, playing)
                latest != null -> latest!!.copy(playing = playing)
                else -> null
            }
            latest = next
            if (progress != null) latestProgressPercent = progress
            val changed = next != wanted
            if (changed || !enabled) {
                Log.i(
                    TAG,
                    "HiCar 515 仪表歌名链路：raw(title=$title, artist=$artist, playing=$playing, progress=${progress ?: "-"}) -> " +
                        "translated=${next?.text ?: "-"} -> switch(bydClusterSong)=$enabled changed=$changed",
                )
            }
            if (!enabled) {
                return
            }
            if (!changed) return
            wanted = next
            pendingWrite?.cancel(false)
            pendingWrite = if (next == null) {
                writer.schedule({ clearOnWorker() }, 0L, TimeUnit.MILLISECONDS)
            } else {
                val snapProgress = latestProgressPercent
                writer.schedule({ writeOnWorker(next, snapProgress) }, WRITE_COALESCE_MS, TimeUnit.MILLISECONDS)
            }
            next
        }
        if (card == null) {
            Log.d(TAG, "HiCar 515 曲目为空，安排清空仪表")
        }
    }

    /** 切换离开车型时清空仪表卡片并停止后台调度（排队中的清空先执行完再关线程池）。 */
    fun teardown() {
        synchronized(lock) {
            pendingWrite?.cancel(false)
            pendingWrite = null
            wanted = null
            latest = null
            latestProgressPercent = null
        }
        runCatching { writer.execute { clearOnWorker() } }
        writer.shutdown()
        checkWorker.shutdownNow()
    }

    /** HiCar 会话结束或关闭开关时清空仪表盘歌名卡片。 */
    fun clear() {
        synchronized(lock) {
            pendingWrite?.cancel(false)
            pendingWrite = null
            wanted = null
            latest = null
            latestProgressPercent = null
        }
        writer.execute { clearOnWorker() }
    }

    private fun writeOnWorker(card: SongCard, progressPercent: Int?) {
        if (synchronized(lock) { wanted } != card || card == shown) {
            Log.i(TAG, "HiCar 515 仪表写入跳过：已与当前仪表显示一致（text=${card.text} playing=${card.playing}）")
            return
        }
        val playState = if (card.playing) STATE_PLAYING else STATE_PAUSED
        if (!directUnavailable && writeDirectInProcess(source = SOURCE_OTHERS, state = playState, text = card.text, clearing = false)) {
            shown = card
            return
        }
        val encodedText = Base64.encodeToString(card.text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val encodedArtist = card.artist?.let { Base64.encodeToString(it.toByteArray(Charsets.UTF_8), Base64.NO_WRAP) } ?: "-"
        val progressArg = progressPercent?.toString() ?: "-"
        val now = SystemClock.elapsedRealtime()
        if (now < retryAtMillis) {
            Log.w(TAG, "HiCar 515 仪表 ADB 回退处于退避期（剩余 ${(retryAtMillis - now) / 1000}s），跳过本次写入 text=${card.text}")
            synchronized(lock) { if (wanted == card) wanted = null }
            return
        }
        if (runTool("$SOURCE_OTHERS $playState $encodedText $encodedArtist $progressArg", clearing = false)) {
            shown = card
        } else {
            synchronized(lock) { if (wanted == card) wanted = null }
        }
    }

    private fun clearOnWorker() {
        if (shown == null || synchronized(lock) { wanted } != null) return
        if (!directUnavailable && writeDirectInProcess(source = null, state = STATE_STOPPED, text = null, clearing = true)) {
            shown = null
            return
        }
        if (runTool("- $STATE_STOPPED - - -", clearing = true)) {
            shown = null
        }
    }

    private fun resolveFeatureId(fieldName: String, fallback: Int): Int = runCatching {
        Class.forName("android.hardware.bydauto.BYDAutoFeatureIds", false, app.classLoader)
            .getField(fieldName)
            .getInt(null)
    }.getOrDefault(fallback)

    /** 优先进程内反射直连 BYDAutoInstrumentDevice(1007)，免依赖本机 ADB 永久授权；遇系统权限拒绝时仅记一次并切到本机 ADB。 */
    private fun writeDirectInProcess(source: Int?, state: Int, text: String?, clearing: Boolean): Boolean {
        return try {
            val sourceCmd = resolveFeatureId("INSTRUMENT_MUSIC_SOURCE_SET", CMD_SOURCE)
            val stateCmd = resolveFeatureId("INSTRUMENT_MUSIC_STATE_SET", CMD_STATE)
            val textCmd = resolveFeatureId("INSTRUMENT_MUSIC_INFO_SET", CMD_TEXT)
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
            val sendSource3 = runCatching {
                deviceClass.getMethod("sendMusicSource", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            }.getOrNull()
            val out = StringBuilder()
            if (source != null) {
                val r = sendSource3?.invoke(device, DEVICE_INSTRUMENT, sourceCmd, source)
                    ?: setState.invoke(device, DEVICE_INSTRUMENT, sourceCmd, source)
                out.append("source=").append(r).append('\n')
            }
            val rState = setState.invoke(device, DEVICE_INSTRUMENT, stateCmd, state)
            out.append("state=").append(rState).append('\n')
            if (text != null) {
                val utf16le = text.toByteArray(Charsets.UTF_16LE)
                if (utf16le.size > MAX_TEXT_BYTES) {
                    out.append("text=ERR\n")
                } else {
                    val rText = setInfo.invoke(device, DEVICE_INSTRUMENT, textCmd, utf16le)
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
            if (cause is SecurityException || cause is ClassNotFoundException || cause is NoSuchMethodException) {
                directUnavailable = true
                Log.i(TAG, "HiCar 515 进程内直连无比亚迪系统签名权限，后续统一走本机 ADB 写仪表")
            } else {
                Log.i(TAG, "HiCar 515 进程内直连 BYDAutoInstrumentDevice 不可用(${cause.javaClass.simpleName})，回落本机 ADB")
            }
            false
        }
    }

    /** 经底座的本机网络 ADB 通道跑一次写仪表的小程序；握手、钥匙都由底座负责，这里只认结果。 */
    private fun runTool(args: String, clearing: Boolean): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now < retryAtMillis) return false
        // 钥匙读不了（底座抛 GeneralSecurityException）与端口连不上分开记。
        val connection = try {
            adb.open()
        } catch (_: GeneralSecurityException) {
            return false.also { BydResults.record(app, "仪表", "HiCar ADB 密钥不可用") }
        }
        if (connection == null) {
            BydResults.record(app, "仪表", "HiCar ADB 不可达，退避 30 秒")
            retryAtMillis = now + RETRY_BACKOFF_MS
            return false
        }
        return try {
            val access = connection.connect(mayAsk = false, HANDSHAKE_TIMEOUT_MS, COMMAND_TIMEOUT_MS)
            if (access != AdbHandshake.READY) {
                BydResults.record(app, "仪表", "HiCar ADB 握手=$access")
                retryAtMillis = now + RETRY_BACKOFF_MS
                return false
            }
            val quotedApk = "'" + app.applicationInfo.sourceDir.replace("'", "'\\''") + "'"
            val output = connection.shell("CLASSPATH=$quotedApk app_process /system/bin ${BydClusterSongMain::class.java.name} $args")
            accepted(output, clearing).also {
                val codes = output.lines().filter { line ->
                    line.matches(Regex("(cmd=[0-9a-fA-F/]+|(source|state|text|singer|progress|broadcast)=-?[0-9]+|write=ERR [A-Za-z0-9_.]+(Exception|Error))"))
                }
                Log.i(TAG, "HiCar 515 ADB 写仪表 clear=$clearing 返回=$codes 符合预期=$it")
                BydResults.record(app, "仪表", "HiCar clear=$clearing 返回码=$codes 符合预期=$it")
            }
        } catch (e: IOException) {
            BydResults.record(app, "仪表", "HiCar 通信失败 ${e.javaClass.name}")
            retryAtMillis = now + RETRY_BACKOFF_MS
            false
        } finally {
            connection.close()
        }
    }

    /** 请求授权时底座先回调这里：按本功能的口径记一行日志，再去等车主点「允许」。 */
    private val probeAuthorizationLog: () -> Unit = {
        Log.i(TAG, "已向车机请求网络 ADB 授权（仪表歌名），等待车主点击「允许」")
    }

    private fun probeAdbWithApproval(): AdbSwitchResult = try {
        when (val result = adb.run(ask = true, commandTimeoutMillis = COMMAND_TIMEOUT_MS, onAuthorizationRequested = probeAuthorizationLog) { connection -> probeOn(connection) }) {
            is AdbChannelResult.Ok -> result.value
            AdbChannelResult.AdbOff -> AdbSwitchResult.ADB_OFF
            AdbChannelResult.NotApproved -> AdbSwitchResult.NOT_APPROVED
            AdbChannelResult.TlsOnly -> AdbSwitchResult.TLS_ONLY
            is AdbChannelResult.Failed -> AdbSwitchResult.FAILED
        }
    } catch (_: GeneralSecurityException) {
        AdbSwitchResult.FAILED
    } catch (_: IOException) {
        AdbSwitchResult.FAILED
    }

    private fun probeOn(connection: VehicleAdbConnection): AdbSwitchResult =
        try {
            val out = connection.shell("test -x /system/bin/nohup && test -x /system/bin/setsid && echo READY").trim()
            if (out == "READY") AdbSwitchResult.READY else AdbSwitchResult.UNSUPPORTED
        } catch (_: IOException) {
            AdbSwitchResult.FAILED
        }

    companion object {
        private const val TAG = "CarO-BydSong"
        private const val HANDSHAKE_TIMEOUT_MS = 8_000
        private const val COMMAND_TIMEOUT_MS = 12_000
        private const val RETRY_BACKOFF_MS = 30_000L
        private const val WRITE_COALESCE_MS = 150L
        private const val SOURCE_OTHERS = 11
        private const val DEVICE_INSTRUMENT = 1007
        private const val CMD_SOURCE = 0x43E00030
        private const val CMD_STATE = 0x43E0000A
        private const val CMD_TEXT = 0x43FB1008
        private const val STATE_PLAYING = 1
        private const val STATE_PAUSED = 2
        private const val STATE_STOPPED = 3
        private const val MAX_TEXT_BYTES = 96
        private const val OBSERVED_VENDOR_RESULT = -2147482648
        private val AUXILIARY_KEYS = setOf("cmd", "broadcast", "singer", "progress")

        fun computeProgressPercent(elapsedSec: Int?, totalSec: Int?): Int? {
            if (elapsedSec == null || totalSec == null || totalSec <= 0) return null
            return ((elapsedSec.coerceIn(0, totalSec) * 100L) / totalSec).toInt().coerceIn(0, 100)
        }

        fun formatSongText(title: String?, artist: String?): String? {
            val name = title?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val full = artist?.trim()?.takeIf { it.isNotEmpty() }?.let { "$name — $it" } ?: name
            var end = minOf(full.length, MAX_TEXT_BYTES / 2)
            while (end > 0 && full.substring(0, end).toByteArray(Charsets.UTF_16LE).size > MAX_TEXT_BYTES) {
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
                if (name in AUXILIARY_KEYS) continue
                val result = line.substringAfter('=').trim().toIntOrNull() ?: return false
                if (name !in expected || !received.add(name) ||
                    (result != 0 && result != OBSERVED_VENDOR_RESULT)
                ) return false
            }
            return received == expected
        }
    }
}
