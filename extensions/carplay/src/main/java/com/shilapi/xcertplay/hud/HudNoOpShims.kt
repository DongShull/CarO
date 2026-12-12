package com.shilapi.xcertplay.hud

import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import io.github.dongshull.caro.platform.log.Log
import com.shilapi.xcertplay.iap2.body.Iap2BodyReader
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import com.shilapi.xcertplay.telecom.PhoneAudioRoute
import io.github.dongshull.caro.platform.bluetooth.CarBluetoothMusicDrop
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * CarPlay 比亚迪专属输出调度（零阻塞：每个外部服务独立单线程队列，不阻塞协议主线程）：
 * - 0x5201 / 0x5202 路线引导 -> 比亚迪挡风玻璃 HUD（SOME/IP）+ 原车仪表盘（高德适配广播），DiLink 4/5 零 ADB；
 * - 0x5001 媒体信息 -> 比亚迪原车仪表盘歌名卡片（可选网络 ADB，默认关）；
 * - 跨协议蓝牙音乐防冲突 -> 复用 `:platform` 层的 [CarBluetoothMusicDrop]（仅断开 A2DP Sink，保留 HFP 通话与配对）。
 */
internal object BydNavigationOutputs {
    enum class CallPhase { RINGING, DIALING, ACTIVE }

    private val hud = NavigationOutputWorker("caro-hud-output", BydHudBridge::clear)
    private val cluster = NavigationOutputWorker("caro-cluster-output", BydClusterBridge::clear)
    private val callLock = Any()
    private val activeCalls = LinkedHashMap<String, Int>()
    @Volatile
    private var currentCall: CallPhase? = null

    fun start(context: Context) {
        val app = context.applicationContext
        hud.start { BydHudBridge.initialize(app) }
        cluster.start { BydClusterBridge.initialize(app) }
        BydClusterSong.attach(app)
        PhoneAudioRoute.attach(app)
    }

    fun carPlaySessionStarted() {}

    fun currentCallPhase(): CallPhase? = currentCall

    fun endNow(preserveTurnOverlay: Boolean = false) {
        hud.clear()
        cluster.clear()
        BydClusterSong.end()
        synchronized(callLock) {
            activeCalls.clear()
            currentCall = null
        }
        PhoneAudioRoute.carPlayCall(false)
    }

    fun onFrame(frame: Iap2Frame) {
        if (frame.messageId == CALL_STATE_UPDATE) {
            onCallStateFrame(frame)
            return
        }
        if (frame.messageId == ClusterSongState.NOW_PLAYING_UPDATE) {
            BydClusterSong.onFrame(frame)
            return
        }
        if (frame.messageId != BydHudRouteState.ROUTE_GUIDANCE_UPDATE &&
            frame.messageId != BydHudRouteState.ROUTE_GUIDANCE_MANEUVER_UPDATE
        ) return
        hud.submit { BydHudBridge.onFrame(frame) }
        cluster.submit { BydClusterBridge.onFrame(frame) }
    }

    private fun onCallStateFrame(frame: Iap2Frame) {
        val body = runCatching { Iap2BodyReader.of(frame) }.getOrNull() ?: return
        val status = runCatching { body.optionalU8(2) }.getOrNull() ?: return
        val remote = runCatching { body.optionalString(0) }.getOrNull()?.trim().orEmpty()
        val id = runCatching { body.optionalString(4) }.getOrNull()?.takeIf { it.isNotBlank() } ?: remote
        val nextPhase: CallPhase?
        synchronized(callLock) {
            if (status == 0 || status == 6) {
                activeCalls.remove(id)
            } else {
                activeCalls[id] = status
            }
            nextPhase = when {
                activeCalls.values.any { it == 2 } -> CallPhase.RINGING
                activeCalls.values.any { it == 4 || it == 5 } -> CallPhase.ACTIVE
                activeCalls.values.any { it == 1 || it == 3 } -> CallPhase.DIALING
                else -> null
            }
            if (nextPhase == currentCall) return
            currentCall = nextPhase
        }
        Log.i("CarO-CarPlay-Call", "CarPlay 通话状态变更：${nextPhase ?: "空闲"}")
        PhoneAudioRoute.carPlayCall(nextPhase != null)
    }

    private const val CALL_STATE_UPDATE = 0x4155

    fun navigationOutputChanged(enabled: Boolean) {
        if (!enabled) {
            hud.clear()
            cluster.clear()
        }
    }

    fun clusterSongChanged(enabled: Boolean) = BydClusterSong.settingChanged(enabled)

    fun setClusterStreamControl(control: ((Boolean) -> Unit)?) {}

    fun clearClusterStreamControl(control: ((Boolean) -> Unit)?) {}
}

/** 保持无侵入空实现：不使用激进的整机蓝牙开关挂起，改由 [CarMusicLinkDrop] 精准断开 A2DP Sink。 */
internal object BydBluetoothSuspend {
    fun suspend(
        context: Context,
        owner: Any,
        delayMillis: Long = 0L,
        log: (String) -> Unit = {},
        stillActive: () -> Boolean = { true },
    ) {}

    fun resume(context: Context, owner: Any, log: (String) -> Unit = {}) {}

    fun resumeAndWait(
        context: Context,
        adapter: BluetoothAdapter?,
        timeoutMillis: Long = 5_000L,
    ): Boolean = true

    fun isSuspendedByUs(context: Context): Boolean = false
}

/** 桥接到 CarO 跨协议蓝牙防冲突组件（HiCar + CarPlay 共享 A2DP+HFP 双断策略与崩溃恢复日志）。 */
internal object CarMusicLinkDrop {
    fun start(
        context: Context,
        owner: Any,
        enabled: Boolean,
        carBluetoothAudio: Boolean,
        address: String?,
        stillActive: () -> Boolean,
        log: (String) -> Unit = {},
    ) {
        val dropCall = context.applicationContext
            .getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE)
            .getBoolean("car_call_link_drop", false)
        CarBluetoothMusicDrop.start(
            context = context,
            owner = owner,
            enabled = enabled,
            audioMutedToCar = carBluetoothAudio,
            address = address,
            stillActive = stillActive,
            dropCallLink = dropCall,
            allowSingleConnectedFallback = address.isNullOrBlank(),
            log = log,
        )
    }

    fun stop(context: Context, owner: Any, log: (String) -> Unit = {}) {
        CarBluetoothMusicDrop.stop(context = context, owner = owner, log = log)
    }
}

internal object NavigationOutputLog {
    private const val MAX_LINES_PER_KEY = 12
    private val lock = Any()
    private val current = LinkedHashMap<String, String>()
    private val written = HashMap<String, Int>()
    private var owner: Any? = null
    private var sink: ((String) -> Unit)? = null

    fun attach(owner: Any, sink: (String) -> Unit) {
        val state = synchronized(lock) {
            this.owner = owner
            this.sink = sink
            written.clear()
            current.values.toList()
        }
        state.forEach { line -> runCatching { sink("导航输出（当前）：$line") } }
    }

    fun detach(owner: Any) = synchronized(lock) {
        if (this.owner !== owner) return@synchronized
        this.owner = null
        sink = null
    }

    fun note(tag: String, key: String, message: String) {
        val delivery = synchronized(lock) {
            if (current[key] == message) return
            current[key] = message
            val target = sink ?: return@synchronized null
            val count = (written[key] ?: 0) + 1
            written[key] = count
            if (count <= MAX_LINES_PER_KEY) target to "导航输出：$message" else null
        }
        runCatching { Log.i(tag, message) }
        delivery?.let { (target, line) -> runCatching { target(line) } }
    }
}

internal object BydOutputSettings {
    private const val PREFS = "caro_byd_outputs"
    private const val KEY_NAV_ENABLED = "navigation_enabled"
    private const val KEY_CLUSTER_SONG = "cluster_song"

    /** 导航投射比亚迪 HUD 与原车仪表（DiLink 4/5 零 ADB，默认开启）。 */
    fun enabled(context: Context): Boolean = prefs(context).getBoolean(KEY_NAV_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_NAV_ENABLED, enabled).apply()
    }

    /** 仪表盘多媒体卡片显示 CarPlay 当前歌名（需车机网络 ADB 授权，默认关闭）。 */
    fun clusterSong(context: Context): Boolean = prefs(context).getBoolean(KEY_CLUSTER_SONG, false)

    fun setClusterSong(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_CLUSTER_SONG, enabled).apply()
    }

    fun navigationReceivers(context: Context): List<String> = buildList {
        BydAmapAdapter.entries.filter { installed(context, it.packageName) }.forEach { add(it.packageName) }
        if (BydHudBridge.someIpServiceAvailable(context)) add(BydHudBridge.SOMEIP_PACKAGE)
    }

    fun receiverSummary(context: Context): String? {
        val hasCluster = BydAmapAdapter.entries.any { installed(context, it.packageName) }
        val hasHud = BydHudBridge.someIpServiceAvailable(context)
        return when {
            hasCluster && hasHud -> "已检测到比亚迪原车仪表与挡风玻璃 HUD 服务（免 ADB）"
            hasHud -> "已检测到比亚迪挡风玻璃 HUD 服务（免 ADB）"
            hasCluster -> "已检测到比亚迪原车仪表导航服务（免 ADB）"
            else -> null
        }
    }

    /** 是否为比亚迪车机或检测到比亚迪 HUD/仪表接收服务。 */
    fun available(context: Context): Boolean =
        navigationReceivers(context).isNotEmpty() ||
            installed(context, "com.byd.carsettings") ||
            installed(context, "com.byd.appmgr") ||
            installed(context, "com.byd.deviceinfo") ||
            installed(context, "com.byd.service") ||
            Build.FINGERPRINT.contains("BYD", ignoreCase = true) ||
            Build.BRAND.contains("BYD", ignoreCase = true) ||
            Build.MANUFACTURER.contains("BYD", ignoreCase = true) ||
            Build.PRODUCT.contains("BYD", ignoreCase = true) ||
            Build.DEVICE.contains("BYD", ignoreCase = true)

    fun phoneAudioRoute(context: Context): Boolean = prefs(context).getBoolean(KEY_PHONE_AUDIO_ROUTE, false)

    fun setPhoneAudioRoute(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_PHONE_AUDIO_ROUTE, enabled).apply()
        PhoneAudioRoute.settingsChanged(context)
    }

    fun phoneAudioRouteApps(context: Context): Boolean = false

    private const val KEY_PHONE_AUDIO_ROUTE = "phone_audio_route"

    private fun installed(context: Context, pkg: String): Boolean =
        runCatching { context.packageManager.getPackageInfo(pkg, 0) }.isSuccess

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

internal class RouteGuidanceTally {
    private val lock = Any()
    private var updates = 0
    private var maneuvers = 0

    fun accept(messageId: Int, payload: ByteArray) = synchronized(lock) {
        when (messageId) {
            BydHudRouteState.ROUTE_GUIDANCE_UPDATE -> updates++
            BydHudRouteState.ROUTE_GUIDANCE_MANEUVER_UPDATE -> maneuvers++
        }
    }

    fun finish(navigationOutput: Boolean, receivers: List<String>): String = synchronized(lock) {
        val line = "本次导航引导统计：0x5201=$updates 0x5202=$maneuvers " +
            "开关=$navigationOutput 接收服务=${receivers.ifEmpty { listOf("无") }.joinToString(",")}"
        updates = 0
        maneuvers = 0
        line
    }
}

internal class NavigationOutputWorker(name: String, private val clearOutput: () -> Unit) {
    private val executor = ThreadPoolExecutor(
        1,
        1,
        0,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(128),
        { task -> Thread(task, name).apply { isDaemon = true } },
    )
    private var accepting = false

    @Synchronized
    fun start(initialize: () -> Unit) {
        if (accepting) return
        accepting = true
        executor.queue.clear()
        execute(Runnable { runCatching { clearOutput(); initialize() } })
    }

    @Synchronized
    fun submit(action: () -> Unit) {
        if (!accepting) return
        execute(Frame(action))
    }

    private class Frame(private val action: () -> Unit) : Runnable {
        override fun run() { runCatching(action) }
    }

    private fun execute(task: Runnable) {
        try {
            executor.execute(task)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // Keep initialization/clear ordered ahead of the frames for this session.
            executor.queue.firstOrNull { it is Frame }?.let { executor.queue.remove(it) }
            try {
                executor.execute(task)
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                // The executor is unavailable.
            }
        }
    }

    @Synchronized
    fun clear() {
        accepting = false
        executor.queue.clear()
        execute(Runnable { runCatching(clearOutput) })
    }
}
