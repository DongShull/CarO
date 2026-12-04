package io.github.gcbond.openhc.platform.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.gcbond.openhc.platform.log.Log
import io.github.gcbond.openhc.platform.wifi.MacText

/** 车机端经典蓝牙音乐（A2DP Sink）链路抽象，便于纯 JVM 单元测试。 */
interface CarMusicLink {
    /** 当前已连上车机蓝牙音乐的手机 MAC 列表；读取不到配置文件时返回 null。 */
    fun connected(): List<String>?

    /** 返回 true 表示车机接受请求，false 表示被拒绝，null 表示该车机未提供此隐藏接口。 */
    fun disconnect(address: String): Boolean?

    fun connect(address: String): Boolean?

    /** 手机是否仍与车机保持配对；读取不到蓝牙状态时返回 null。 */
    fun bonded(address: String): Boolean?
}

/** 持久化记录被本应用临时断开 A2DP 的手机 MAC（跨进程强杀保留，下次启动自动补恢复）。 */
interface CarMusicLinkJournal {
    fun dropped(): String?
    fun write(address: String?): Boolean
}

/**
 * 纯逻辑状态机（零 Android 依赖）：
 * - 投屏建立后仅断开目标手机的 A2DP Sink（蓝牙音乐），**绝不动 HFP 通话与蓝牙配对**，避免破坏无线蓝牙回连；
 * - 每次断开前先落盘 `commit()` 恢复记号；会话结束后自动重连回原车机蓝牙音乐；
 * - 遇到车机不支持 `connect()` 时清理记号不死循环；遇到短暂拒绝时保留记号待下次启动补恢复。
 */
internal class CarBluetoothMusicGuard(private val journal: CarMusicLinkJournal) {
    /** 本次调用 [drop] 是否真的发起了断开（用于 60 秒滑窗熔断计数）。 */
    var dropped: Boolean = false
        private set

    fun drop(link: CarMusicLink, address: String): String {
        dropped = false
        val up = link.connected() ?: return "跳过暂停车机蓝牙音乐：当前读不到 A2DP Sink 配置文件"
        if (up.none { it.equals(address, ignoreCase = true) }) {
            return "该手机未连车机蓝牙音乐，无需断开"
        }
        val stale = runCatching { journal.dropped() }.getOrNull()
        val staleLine = if (stale != null && !stale.equals(address, ignoreCase = true)) restore(link) else null
        return listOfNotNull(staleLine, dropOwn(link, address)).joinToString("；")
    }

    private fun dropOwn(link: CarMusicLink, address: String): String {
        if (!runCatching { journal.write(address) }.getOrDefault(false)) {
            return "跳过暂停车机蓝牙音乐：无法保存恢复记号"
        }
        return when (link.disconnect(address)) {
            true -> {
                dropped = true
                "已暂停该手机的车机蓝牙音乐（${MacText.mask(address)}），保留通话与配对，投屏结束后自动恢复"
            }
            false -> {
                clear()
                "车机拒绝断开蓝牙音乐（${MacText.mask(address)}），已跳过"
            }
            null -> {
                clear()
                "当前车机未开放蓝牙音乐断开接口，已自动跳过"
            }
        }
    }

    fun restore(link: CarMusicLink): String? {
        val address = runCatching { journal.dropped() }.getOrNull() ?: return null
        when (link.bonded(address)) {
            false -> {
                clear()
                return "未恢复车机蓝牙音乐：该手机已取消配对"
            }
            null -> return "暂缓恢复车机蓝牙音乐：当前读不到蓝牙状态，下次打开应用时补恢复"
            true -> Unit
        }
        val up = link.connected() ?: return "暂缓恢复车机蓝牙音乐：读不到 A2DP Sink，下次打开应用时补恢复"
        if (up.any { it.equals(address, ignoreCase = true) }) {
            clear()
            return "车机蓝牙音乐已处于连接状态，清理恢复记号"
        }
        return when (link.connect(address)) {
            true -> {
                clear()
                "已请求恢复车机蓝牙音乐（${MacText.mask(address)}）"
            }
            null -> {
                clear()
                "当前车机未开放蓝牙音乐重连接口，已清理恢复记号"
            }
            false -> "车机暂时拒绝重连蓝牙音乐，保留记号待下次打开应用重试"
        }
    }

    private fun clear() {
        runCatching { journal.write(null) }
    }

    companion object {
        fun skipReason(enabled: Boolean, audioMutedToCar: Boolean, address: String?): String? = when {
            !enabled -> "设置项已关闭"
            audioMutedToCar -> "当前声音不经车机投屏播放，保留原车蓝牙音乐"
            address.isNullOrBlank() -> "未获取到当前投屏手机的蓝牙地址"
            else -> null
        }

        fun linkUp(state: Int, device: String?, phone: String?): Boolean =
            !phone.isNullOrBlank() && device.equals(phone, ignoreCase = true) &&
                (state == BluetoothProfile.STATE_CONNECTED || state == BluetoothProfile.STATE_CONNECTING)
    }
}

/**
 * 跨协议公共设施（HiCar + CarPlay 共用，无需 ADB / Root）：
 * 投屏进入画面传输且由车机播放声音时，仅临时断开该手机的车机 `A2DP_SINK`（profile 11）蓝牙音乐链路，
 * 防止车机原生蓝牙与投屏媒体互抢音频焦点或向手机下发 AVRCP Pause 导致音乐暂停；
 * 保留 HFP 通话与配对关系，不破坏比亚迪等车机的无线自动回连。
 */
object CarBluetoothMusicDrop {
    private const val TAG = "OpenHC-BtMusicDrop"
    private const val PREFS = "openhc_bt_music_drop"
    private const val KEY_DROPPED = "dropped_address"

    /** Android 隐藏常量 BluetoothProfile.A2DP_SINK。 */
    private const val PROFILE_A2DP_SINK = 11
    private const val ACTION_STATE = "android.bluetooth.a2dp-sink.profile.action.CONNECTION_STATE_CHANGED"
    private const val DEBOUNCE_MILLIS = 500L

    /** 会话结束 20 秒后再恢复，避免无线瞬断重连时旧蓝牙音乐链路先一步抢走焦点。 */
    private const val RESTORE_DELAY_MILLIS = 20_000L
    private const val PROXY_TIMEOUT_MILLIS = 5_000L
    private const val MAX_DROPS_PER_WINDOW = 5
    private const val DROP_WINDOW_MILLIS = 60_000L

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val lock = Any()

    private var activeOwner: Any? = null
    private var activeAddress: String? = null
    private var activeCheck: () -> Boolean = { false }
    private var activeLog: (String) -> Unit = {}
    private var receiver: BroadcastReceiver? = null
    private var appContext: Context? = null
    private var pendingDrop: Runnable? = null
    private var pendingRestore: Runnable? = null
    private var dropWindowStart = 0L
    private var dropsInWindow = 0
    private var refusedForSession = false

    /** 应用冷启动时调用一次：补恢复上次进程意外结束前尚未恢复的车机蓝牙音乐。 */
    fun restoreIfNeeded(context: Context) {
        val app = context.applicationContext
        val journal = prefsJournal(app)
        if (journal.dropped().isNullOrBlank()) return
        synchronized(lock) {
            if (activeOwner != null) return
        }
        withA2dpSink(app, { Log.i(TAG, it) }) { link ->
            CarBluetoothMusicGuard(journal).restore(link)?.let { Log.i(TAG, it) }
        }
    }

    /** 投屏会话已由 Wi-Fi / USB 接管并开始播放画面后调用。 */
    fun start(
        context: Context,
        owner: Any,
        enabled: Boolean,
        audioMutedToCar: Boolean,
        address: String?,
        stillActive: () -> Boolean,
        log: (String) -> Unit = {},
    ) {
        val app = context.applicationContext
        val reason = CarBluetoothMusicGuard.skipReason(enabled, audioMutedToCar, address)
        if (reason != null) {
            emit(log, "未启用车机蓝牙音乐隔离：$reason")
            return
        }
        val normalized = address!!.trim()
        synchronized(lock) {
            cancelPendingRestoreLocked()
            unregisterReceiverLocked()
            activeOwner = owner
            activeAddress = normalized
            activeCheck = stillActive
            activeLog = log
            appContext = app
            dropWindowStart = SystemClock.elapsedRealtime()
            dropsInWindow = 0
            refusedForSession = false
            registerReceiverLocked(app, owner, normalized)
        }
        scheduleDrop(app, owner, normalized, delayMillis = 0L)
    }

    /** 投屏会话结束或停止时调用；延迟 20 秒恢复原车蓝牙音乐。 */
    fun stop(context: Context, owner: Any, log: (String) -> Unit = {}) {
        val app = context.applicationContext
        val shouldScheduleRestore = synchronized(lock) {
            if (activeOwner !== owner) return
            activeOwner = null
            activeAddress = null
            activeCheck = { false }
            pendingDrop?.let { main.removeCallbacks(it) }
            pendingDrop = null
            unregisterReceiverLocked()
            !prefsJournal(app).dropped().isNullOrBlank()
        }
        if (!shouldScheduleRestore) return
        val task = Runnable {
            synchronized(lock) {
                if (activeOwner != null) return@Runnable
                pendingRestore = null
            }
            withA2dpSink(app, log) { link ->
                CarBluetoothMusicGuard(prefsJournal(app)).restore(link)?.let { emit(log, it) }
            }
        }
        synchronized(lock) {
            cancelPendingRestoreLocked()
            pendingRestore = task
            main.postDelayed(task, RESTORE_DELAY_MILLIS)
        }
    }

    private fun scheduleDrop(app: Context, owner: Any, address: String, delayMillis: Long) {
        val task = Runnable {
            val (ok, log) = synchronized(lock) {
                pendingDrop = null
                if (activeOwner !== owner || refusedForSession || !activeCheck()) return@Runnable
                val now = SystemClock.elapsedRealtime()
                if (now - dropWindowStart > DROP_WINDOW_MILLIS) {
                    dropWindowStart = now
                    dropsInWindow = 0
                }
                if (dropsInWindow >= MAX_DROPS_PER_WINDOW) {
                    refusedForSession = true
                    emit(activeLog, "60 秒内车机蓝牙音乐反复重连超过上限，已自动停止拦截以防循环")
                    return@Runnable
                }
                true to activeLog
            }
            if (!ok) return@Runnable
            withA2dpSink(app, log) { link ->
                val guard = CarBluetoothMusicGuard(prefsJournal(app))
                val line = guard.drop(link, address)
                emit(log, line)
                synchronized(lock) {
                    if (activeOwner === owner) {
                        if (guard.dropped) {
                            dropsInWindow++
                        } else if (line.contains("拒绝") || line.contains("未开放")) {
                            refusedForSession = true
                        }
                    }
                }
            }
        }
        synchronized(lock) {
            pendingDrop?.let { main.removeCallbacks(it) }
            pendingDrop = task
            if (delayMillis <= 0L) main.post(task) else main.postDelayed(task, delayMillis)
        }
    }

    private fun registerReceiverLocked(app: Context, owner: Any, address: String) {
        val rec = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action != ACTION_STATE) return
                val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                @Suppress("DEPRECATION")
                val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                if (CarBluetoothMusicGuard.linkUp(state, device?.address, address)) {
                    scheduleDrop(app, owner, address, DEBOUNCE_MILLIS)
                }
            }
        }
        val filter = IntentFilter(ACTION_STATE)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.registerReceiver(rec, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                app.registerReceiver(rec, filter)
            }
            receiver = rec
        }.onFailure { e ->
            Log.w(TAG, "注册车机 A2DP Sink 状态监听失败（已忽略）：${e.message}")
        }
    }

    private fun unregisterReceiverLocked() {
        val rec = receiver ?: return
        receiver = null
        val app = appContext ?: return
        runCatching { app.unregisterReceiver(rec) }
    }

    private fun cancelPendingRestoreLocked() {
        pendingRestore?.let { main.removeCallbacks(it) }
        pendingRestore = null
    }

    @SuppressLint("MissingPermission")
    private fun withA2dpSink(app: Context, log: (String) -> Unit, action: (CarMusicLink) -> Unit) {
        val adapter = BluetoothStatus.adapter(app)
        if (adapter == null || !adapter.isEnabled) {
            emit(log, "蓝牙未开启，跳过 A2DP Sink 操作")
            return
        }
        var done = false
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (done) {
                    runCatching { adapter.closeProfileProxy(profile, proxy) }
                    return
                }
                done = true
                try {
                    action(AndroidA2dpSinkLink(adapter, proxy))
                } finally {
                    runCatching { adapter.closeProfileProxy(profile, proxy) }
                }
            }

            override fun onServiceDisconnected(profile: Int) = Unit
        }
        val requested = runCatching { adapter.getProfileProxy(app, listener, PROFILE_A2DP_SINK) }.getOrDefault(false)
        if (!requested) {
            emit(log, "车机不支持读取 A2DP Sink 配置文件，已自动跳过")
            return
        }
        main.postDelayed({ done = true }, PROXY_TIMEOUT_MILLIS)
    }

    @SuppressLint("MissingPermission")
    private class AndroidA2dpSinkLink(
        private val adapter: BluetoothAdapter,
        private val proxy: BluetoothProfile,
    ) : CarMusicLink {
        override fun connected(): List<String>? = runCatching {
            proxy.connectedDevices.mapNotNull { it.address }
        }.getOrNull()

        override fun disconnect(address: String): Boolean? = invokeDeviceMethod("disconnect", address)

        override fun connect(address: String): Boolean? = invokeDeviceMethod("connect", address)

        override fun bonded(address: String): Boolean? = runCatching {
            adapter.bondedDevices?.any { it.address.equals(address, ignoreCase = true) }
        }.getOrNull()

        private fun invokeDeviceMethod(methodName: String, address: String): Boolean? {
            val device = runCatching { adapter.getRemoteDevice(address) }.getOrNull() ?: return false
            val method = runCatching {
                proxy.javaClass.getMethod(methodName, BluetoothDevice::class.java)
            }.getOrNull() ?: return null
            return runCatching {
                (method.invoke(proxy, device) as? Boolean) ?: false
            }.getOrDefault(false)
        }
    }

    private fun prefsJournal(app: Context): CarMusicLinkJournal {
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return object : CarMusicLinkJournal {
            override fun dropped(): String? = prefs.getString(KEY_DROPPED, null)?.takeIf { it.isNotBlank() }
            override fun write(address: String?): Boolean = prefs.edit().apply {
                if (address.isNullOrBlank()) remove(KEY_DROPPED) else putString(KEY_DROPPED, address)
            }.commit()
        }
    }

    private fun emit(log: (String) -> Unit, message: String) {
        Log.i(TAG, message)
        runCatching { log(message) }
    }
}
