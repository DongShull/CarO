package com.shilapi.xcertplay.hud

import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import android.util.Base64
import org.caro.receiver.platform.log.Log
import org.caro.receiver.platform.vehicleui.VehicleMetricLog
import com.shilapi.xcertplay.adb.AdbKeys
import com.shilapi.xcertplay.adb.LocalAdb
import com.shilapi.xcertplay.compat.Base64Compat
import com.shilapi.xcertplay.iap2.body.Iap2BodyReader
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Executors

internal data class ClusterSong(val text: String, val playing: Boolean)

/** 解析 iAP2 NowPlayingUpdate (0x5001) 中的歌名、歌手与播放状态。 */
internal class ClusterSongState {
    private var title: String? = null
    private var artist: String? = null
    private var playing = false
    private var last: ClusterSong? = null

    fun accept(frame: Iap2Frame): ClusterSong? {
        if (frame.messageId != NOW_PLAYING_UPDATE) return null
        val body = runCatching { Iap2BodyReader.of(frame) }.getOrNull() ?: return null
        runCatching { body.optionalGroup(ITEM) }.getOrNull()?.let { item ->
            val nextTitle = runCatching { item.optionalString(TITLE) }.getOrNull()
            if (nextTitle != null) {
                title = nextTitle
                if (nextTitle.isBlank()) artist = null
            }
            if (nextTitle?.isBlank() != true) {
                runCatching { item.optionalString(ARTIST) }.getOrNull()?.let { artist = it }
            }
        }
        runCatching { body.optionalGroup(PLAYBACK)?.optionalU8(STATUS) }.getOrNull()?.let { status ->
            playing = status == STATUS_PLAYING || status == STATUS_SEEK_FORWARD || status == STATUS_SEEK_BACKWARD
        }
        val next = text(title, artist)?.let { ClusterSong(it, playing) }
        if (next == last) return null
        last = next
        return next
    }

    fun current(): ClusterSong? = last

    fun clear() {
        title = null
        artist = null
        playing = false
        last = null
    }

    companion object {
        const val NOW_PLAYING_UPDATE = 0x5001
        private const val ITEM = 0
        private const val TITLE = 1
        private const val ARTIST = 12
        private const val PLAYBACK = 1
        private const val STATUS = 0
        private const val STATUS_PLAYING = 1
        private const val STATUS_SEEK_FORWARD = 3
        private const val STATUS_SEEK_BACKWARD = 4
        const val MAX_TEXT_BYTES = 255

        fun text(title: String?, artist: String?): String? {
            val name = title?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val full = artist?.trim()?.takeIf { it.isNotEmpty() }?.let { "$name — $it" } ?: name
            var end = minOf(full.length, MAX_TEXT_BYTES / 2 + 2)
            while (full.substring(0, end).toByteArray(Charsets.UTF_16LE).size > MAX_TEXT_BYTES) {
                end--
                if (end > 0 && Character.isLowSurrogate(full[end])) end--
            }
            return full.substring(0, end)
        }
    }
}

/**
 * 比亚迪仪表盘歌名/歌手显示（可选，默认关闭，复用 CarO 已授权的本机网络 ADB 钥匙，后台不弹授权窗）。
 */
internal object BydClusterSong {
    private const val TAG = "CarO-CarPlay-Song"
    private const val SOURCE_OTHERS = 11
    private const val STATE_PLAYING = 1
    private const val STATE_PAUSED = 2
    private const val STATE_STOPPED = 3

    private val shell = BydAdbShell(TAG)
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "caro-cluster-song").apply { isDaemon = true } }
    private val state = ClusterSongState()

    @Volatile
    private var context: Context? = null
    private var wanted: ClusterSong? = null
    private var shown: ClusterSong? = null
    private var firstLogged = false

    fun attach(appContext: Context) {
        context = appContext.applicationContext
    }

    fun onFrame(frame: Iap2Frame) {
        val app = context ?: return
        synchronized(state) {
            val previous = state.current()
            state.accept(frame)
            val song = state.current()
            if (song == previous) return
            Log.i(TAG, "CarPlay 元数据变化 enabled=${BydOutputSettings.clusterSong(app)} 有曲目=${song != null}")
            if (!BydOutputSettings.clusterSong(app)) return
            if (song == null) stopLocked(app) else showLocked(app, song)
        }
    }

    fun settingChanged(enabled: Boolean) {
        if (enabled) shell.resetBackoff()
        val app = context ?: return
        synchronized(state) {
            val song = state.current().takeIf { enabled }
            if (song == null) stopLocked(app) else showLocked(app, song)
        }
    }

    fun end() {
        val app = context ?: return
        synchronized(state) {
            state.clear()
            stopLocked(app)
        }
    }

    private fun showLocked(app: Context, song: ClusterSong) {
        wanted = song
        writer.execute { write(app, song) }
    }

    private fun stopLocked(app: Context) {
        wanted = null
        writer.execute { clear(app) }
    }

    private fun write(app: Context, song: ClusterSong) {
        if (synchronized(state) { wanted } != song || song == shown) return
        val text = Base64.encodeToString(song.text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val playing = if (song.playing) STATE_PLAYING else STATE_PAUSED
        if (run(app, "$SOURCE_OTHERS $playing $text")) {
            shown = song
            if (!firstLogged) {
                firstLogged = true
                Log.i(TAG, "仪表首次写入返回预期值，显示待核实")
            }
        }
    }

    private fun clear(app: Context) {
        if (shown == null || synchronized(state) { wanted } != null) return
        if (run(app, "- $STATE_STOPPED -", clearing = true)) shown = null
    }

    private fun run(app: Context, args: String, clearing: Boolean = false): Boolean {
        val apk = "'" + app.applicationInfo.sourceDir.replace("'", "'\\''") + "'"
        val output = shell.run(app, "CLASSPATH=$apk app_process /system/bin ${BydClusterSongTool::class.java.name} $args")
            ?: return false.also { VehicleMetricLog.record(app, "仪表", "CarPlay ADB ${shell.lastAccess} 无返回 clear=$clearing") }
        return ClusterSongWriteResult.accepted(output, clearing).also {
            val codes = output.lines().filter { line -> line.matches(Regex("(source|state|text)=-?[0-9]+|write=ERR [A-Za-z0-9_.]+(Exception|Error)")) }
            VehicleMetricLog.record(app, "仪表", "CarPlay clear=$clearing 返回码=$codes 符合预期=$it")
        }
    }
}

internal object ClusterSongWriteResult {
    private const val OBSERVED_VENDOR_RESULT = -2147482648

    fun accepted(output: String, clearing: Boolean = false): Boolean {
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

/** 经本机网络 ADB（app_process）以 shell 身份向比亚迪仪表多媒体卡片写入音源、播放状态与 UTF-16LE 歌名。 */
object BydClusterSongTool {
    private const val DEVICE = 1007
    private const val FALLBACK_SOURCE = 0x43E00030
    private const val FALLBACK_STATE = 0x43E0000A
    private const val FALLBACK_TEXT = 0x43FB1008
    private const val MAX_MCU_TEXT_BYTES = 96

    @JvmStatic
    fun main(args: Array<String>) {
        try {
            write(args)
        } catch (error: Throwable) {
            println("write=ERR ${error.javaClass.simpleName}")
        } finally {
            System.exit(0)
        }
    }

    private fun featureId(name: String, fallback: Int): Int = runCatching {
        Class.forName("android.hardware.bydauto.BYDAutoFeatureIds").getField(name).getInt(null)
    }.getOrDefault(fallback)

    @SuppressLint("PrivateApi")
    private fun write(args: Array<String>) {
        runCatching { android.os.Looper.prepareMainLooper() }
        val thread = Class.forName("android.app.ActivityThread")
        val main = thread.getMethod("systemMain").invoke(null)
        val context = thread.getMethod("getSystemContext").invoke(main) as Context
        val sourceCmd = featureId("INSTRUMENT_MUSIC_SOURCE_SET", FALLBACK_SOURCE)
        val stateCmd = featureId("INSTRUMENT_MUSIC_STATE_SET", FALLBACK_STATE)
        val textCmd = featureId("INSTRUMENT_MUSIC_INFO_SET", FALLBACK_TEXT)
        val deviceClass = Class.forName("android.hardware.bydauto.instrument.BYDAutoInstrumentDevice")
        val device = try {
            deviceClass.getMethod("getInstance", Context::class.java).invoke(null, context)
        } catch (_: InvocationTargetException) {
            deviceClass.getDeclaredConstructor(Context::class.java).apply { isAccessible = true }.newInstance(context)
        }
        val setState = deviceClass.getMethod("setMediaState", Int::class.java, Int::class.java, Int::class.java)
        val setInfo = deviceClass.getMethod("setMediaInfo", Int::class.java, Int::class.java, ByteArray::class.java)
        val sendSource3 = runCatching {
            deviceClass.getMethod("sendMusicSource", Int::class.java, Int::class.java, Int::class.java)
        }.getOrNull()
        args.getOrNull(0)?.takeIf { it != "-" }?.let { raw ->
            val sourceVal = raw.toInt()
            val ret = sendSource3?.invoke(device, DEVICE, sourceCmd, sourceVal)
                ?: setState.invoke(device, DEVICE, sourceCmd, sourceVal)
            println("source=$ret")
            runCatching {
                context.sendBroadcast(
                    android.content.Intent("byd.intent.action.INSTRUMENT_SOURCE")
                        .putExtra("byd.intent.extra.SOURCE", sourceVal),
                )
            }
        }
        args.getOrNull(1)?.takeIf { it != "-" }?.let { println("state=${setState.invoke(device, DEVICE, stateCmd, it.toInt())}") }
        args.getOrNull(2)?.takeIf { it != "-" }?.let { encoded ->
            val rawText = String(Base64Compat.decode(encoded), Charsets.UTF_8)
            var end = minOf(rawText.length, MAX_MCU_TEXT_BYTES / 2)
            while (end > 0 && rawText.substring(0, end).toByteArray(Charsets.UTF_16LE).size > MAX_MCU_TEXT_BYTES) {
                end--
                if (end > 0 && Character.isLowSurrogate(rawText[end])) end--
            }
            val text = rawText.substring(0, end).toByteArray(Charsets.UTF_16LE)
            println("text=${setInfo.invoke(device, DEVICE, textCmd, text)}")
        }
    }
}

internal class BydAdbShell(private val tag: String) {
    private var adb: LocalAdb? = null
    private var retryAtMillis = 0L
    private var unavailableLogged = false

    @Volatile
    var lastAccess: LocalAdb.Access? = null
        private set

    @Synchronized
    fun resetBackoff() { retryAtMillis = 0L }

    @Synchronized
    fun run(context: Context, command: String, readTimeoutMillis: Int? = null): String? {
        val now = SystemClock.elapsedRealtime()
        if (now < retryAtMillis) return null
        val client = adb ?: LocalAdb(AdbKeys.load(context)).also { adb = it }
        val access = client.connect(mayAsk = false)
        lastAccess = access
        if (access != LocalAdb.Access.READY) {
            retryAtMillis = now + RETRY_MILLIS
            if (!unavailableLogged) {
                unavailableLogged = true
                Log.w(tag, "本机网络 ADB 暂不可用：$access")
            }
            return null
        }
        unavailableLogged = false
        return if (readTimeoutMillis == null) client.shell(command) else client.shell(command, readTimeoutMillis)
    }

    @Synchronized
    fun close() {
        adb?.close()
        adb = null
    }

    private companion object {
        const val RETRY_MILLIS = 30_000L
    }
}
