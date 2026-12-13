package io.github.dongshull.caro.platform.bluetooth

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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import io.github.dongshull.caro.platform.log.Log
import io.github.dongshull.caro.platform.wifi.MacText

/** 车机端经典蓝牙音频链路类型（仅单次 disconnect/connect，不删配对、不改 PRIORITY_OFF，保留下次上车自动回连）。 */
enum class CarBtProfile(
    val profileId: Int,
    val journalKey: String,
    val label: String,
    val stateAction: String,
) {
    /** 经典蓝牙音乐（BluetoothProfile.A2DP_SINK = 11）。 */
    A2DP_SINK(
        profileId = 11,
        journalKey = "dropped_address",
        label = "蓝牙音乐",
        stateAction = "android.bluetooth.a2dp-sink.profile.action.CONNECTION_STATE_CHANGED",
    ),

    /** 经典蓝牙通话免提（BluetoothProfile.HEADSET_CLIENT = 16，防止手机来电时车机 HFP 抢占 SCO 通话频道）。 */
    HEADSET_CLIENT(
        profileId = 16,
        journalKey = "dropped_hfp_address",
        label = "蓝牙通话",
        stateAction = "android.bluetooth.headsetclient.profile.action.CONNECTION_STATE_CHANGED",
    ),
}

/** 车机端经典蓝牙音频链路（A2DP Sink / HFP Client）抽象，便于纯 JVM 单元测试。 */
interface CarMusicLink {
    /** 当前已连上该蓝牙配置文件的手机 MAC 列表；读取不到配置文件时返回 null。 */
    fun connected(): List<String>?

    /** 返回 true 表示车机接受请求，false 表示被拒绝，null 表示该车机未提供此隐藏接口。 */
    fun disconnect(address: String): Boolean?

    fun connect(address: String): Boolean?

    /** 手机是否仍与车机保持配对；读取不到蓝牙状态时返回 null。 */
    fun bonded(address: String): Boolean?
}

/** 持久化记录被本应用临时断开蓝牙链路的手机 MAC（跨进程强杀保留，下次启动自动补恢复）。 */
interface CarMusicLinkJournal {
    fun dropped(): String?
    fun write(address: String?): Boolean
}

/**
 * 纯逻辑状态机（零 Android 依赖）：
 * - 投屏建立后仅对目标手机单次断开指定蓝牙链路（A2DP 音乐与可选 HFP 通话），**绝不关蓝牙总开关、绝不删配对、绝不改 PRIORITY_OFF**；
 * - 有线连接未拿到手机蓝牙地址时，若当前仅连接 1 台手机则自动精准匹配该手机，连着多台时自动跳过以防误断；
 * - 每次断开前先落盘 `commit()` 恢复记号；会话结束后自动重连恢复。
 */
internal class CarBluetoothMusicGuard(
    private val journal: CarMusicLinkJournal,
    private val label: String = "蓝牙音乐",
) {
    /** 本次调用 [drop] 是否真的发起了断开（用于 60 秒滑窗熔断计数）。 */
    var dropped: Boolean = false
        private set

    var staleRestorePending = false
        private set
    var restoreConfirmed = false
        private set

    fun drop(link: CarMusicLink, address: String?): String {
        dropped = false
        staleRestorePending = false
        val up = link.connected() ?: return "跳过暂停车机${label}：当前读不到蓝牙配置文件"
        val target = resolveTarget(up, address)
            ?: return if (address.isNullOrBlank()) {
                if (up.isEmpty()) "当前无手机连接车机${label}，无需断开"
                else "当前连接了多台蓝牙设备（${up.size} 台），有线模式跳过自动断开${label}以防误断"
            } else {
                "该手机未连车机${label}，无需断开"
            }
        val stale = runCatching { journal.dropped() }.getOrElse {
            return "跳过暂停车机$label：无法读取恢复记号"
        }
        val staleLine = if (stale != null && !stale.equals(target, ignoreCase = true)) {
            val line = restore(link)
            staleRestorePending = runCatching { journal.dropped() != null }.getOrDefault(true)
            if (staleRestorePending) return "$line；旧设备仍待恢复，暂缓暂停车机$label"
            line
        } else null
        return listOfNotNull(staleLine, dropOwn(link, target)).joinToString("；")
    }

    private fun dropOwn(link: CarMusicLink, address: String): String {
        if (!runCatching { journal.write(address) }.getOrDefault(false)) {
            return "跳过暂停车机$label：无法保存恢复记号"
        }
        return when (link.disconnect(address)) {
            true -> {
                dropped = true
                "已暂停车机$label（${MacText.mask(address)}），保留蓝牙配对，投屏结束后自动恢复"
            }
            false -> {
                clear()
                "车机拒绝断开$label（${MacText.mask(address)}），已跳过"
            }
            null -> {
                clear()
                "当前车机未开放$label 断开接口，已自动跳过"
            }
        }
    }

    fun restore(link: CarMusicLink, requestReconnect: Boolean = true): String? {
        restoreConfirmed = false
        val address = runCatching { journal.dropped() }.getOrNull() ?: return null
        when (link.bonded(address)) {
            false -> {
                clear()
                return "未恢复车机$label：该手机已取消配对"
            }
            null -> return "暂缓恢复车机$label：当前读不到蓝牙状态，下次打开应用时补恢复"
            true -> Unit
        }
        val up = link.connected() ?: return "暂缓恢复车机$label：读不到蓝牙配置文件，下次打开应用时补恢复"
        if (up.any { it.equals(address, ignoreCase = true) }) {
            restoreConfirmed = true
            return if (clear()) "车机$label 已处于连接状态，清理恢复记号"
            else "车机$label 已处于连接状态，恢复记号暂未清除"
        }
        if (!requestReconnect) return "尚未确认车机$label 已恢复，保留恢复记号"
        return when (link.connect(address)) {
            true -> "已请求恢复车机$label（${MacText.mask(address)}），等待确认连接"
            null -> "当前车机未开放$label 重连接口，保留恢复记号"
            false -> "车机暂时拒绝重连$label，保留恢复记号"
        }
    }

    private fun clear(): Boolean = runCatching { journal.write(null) }.getOrDefault(false)

    companion object {
        fun skipReason(
            enabled: Boolean,
            audioMutedToCar: Boolean,
            address: String?,
            allowSingleConnectedFallback: Boolean = false,
        ): String? = when {
            !enabled -> "设置项已关闭"
            audioMutedToCar -> "当前声音不经车机投屏播放，保留原车蓝牙音频"
            address.isNullOrBlank() && !allowSingleConnectedFallback -> "未获取到当前投屏手机的蓝牙地址"
            else -> null
        }

        fun resolveTarget(connected: List<String>, requested: String?): String? {
            if (!requested.isNullOrBlank()) {
                val trimmed = requested.trim()
                return connected.firstOrNull { it.equals(trimmed, ignoreCase = true) }
            }
            val unique = connected.map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.uppercase() }
            return unique.singleOrNull()
        }

        fun linkUp(state: Int, device: String?, phone: String?): Boolean {
            if (state != BluetoothProfile.STATE_CONNECTED && state != BluetoothProfile.STATE_CONNECTING) return false
            if (device.isNullOrBlank()) return false
            return phone.isNullOrBlank() || device.equals(phone, ignoreCase = true)
        }

        /** 仅在明确进入已连接（STATE_CONNECTED）时判定回连成立，避免 STATE_CONNECTING 过渡态诱发秒级乒乓。 */
        fun linkConnected(state: Int, device: String?, phone: String?): Boolean {
            if (state != BluetoothProfile.STATE_CONNECTED) return false
            if (device.isNullOrBlank()) return false
            return phone.isNullOrBlank() || device.equals(phone, ignoreCase = true)
        }

        /**
         * 蓝牙隔离防抖锁定计算（纯 JVM）：
         * 恢复车机蓝牙音乐后在 [lockMillis]（默认 10 秒）内禁止再次暂停，返回剩余需等待的毫秒数（0 表示已过锁定期）。
         */
        fun remainingRestoreLockMillis(
            nowMillis: Long,
            lastRestoreCompletedAt: Long,
            lockMillis: Long = RESTORE_LOCK_MILLIS,
        ): Long {
            if (lastRestoreCompletedAt <= 0L) return 0L
            val elapsed = nowMillis - lastRestoreCompletedAt
            return if (elapsed in 0L until lockMillis) lockMillis - elapsed else 0L
        }

        /** 恢复蓝牙隔离后的最短防抖锁定时长（10 秒，消除「恢复→2秒重暂停」乒乓）。 */
        const val RESTORE_LOCK_MILLIS = 10_000L

        /** 同一 Profile 两次主动隔离断开之间的最短冷却间隔（3 秒）。 */
        const val MIN_DROP_INTERVAL_MILLIS = 3_000L
    }
}

/**
 * 跨协议公共设施（HiCar 有线/无线 + CarPlay 共用，无需 ADB / Root）：
 * - 投屏进入画面且由车机播放声音时，临时断开目标手机的车机 `A2DP_SINK`（profile 11 蓝牙音乐）；
 * - 方案 A（推荐）：当同时启用「暂停车机蓝牙通话」且车机麦克风已就绪时，同步断开 `HEADSET_CLIENT`（profile 16 HFP 蓝牙通话），
 *   彻底根治手机来电时比亚迪原车蓝牙抢占 SCO 通话频道和音频焦点、同时阻止原生来电浮窗；
 * - 全程不动蓝牙总开关、不删配对记录、不改 PRIORITY_OFF，投屏结束 20 秒后自动双路重连恢复，崩溃后冷启动自动补恢复。
 */
object CarBluetoothMusicDrop {
    private const val TAG = "CarO-BtMusicDrop"
    private const val PREFS = "caro_bt_music_drop"
    private const val INITIAL_DROP_DELAY_MILLIS = 1_500L
    private const val HFP_VERIFY_MILLIS = 1_500L
    private const val DEBOUNCE_MILLIS = 500L

    /** 会话结束 20 秒后再恢复，避免无线瞬断重连时旧蓝牙链路先一步抢走焦点。 */
    private const val RESTORE_DELAY_MILLIS = 20_000L
    private const val PROXY_TIMEOUT_MILLIS = 5_000L
    private const val PROXY_RETRY_DELAY_MILLIS = 2_000L
    private const val MAX_PROXY_RETRIES = 2
    private const val RESTORE_CHECK_DELAY_MILLIS = 8_000L
    private const val MAX_RESTORE_CHECKS = 3
    private const val MAX_DROPS_PER_WINDOW = 5
    private const val DROP_WINDOW_MILLIS = 60_000L

/** 等虚拟 Modem 建流的最长时间；超过后按失败处理，放行 HFP 隔离。 */
private const val MODEM_FALLBACK_MILLIS = 12_000L

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val ioWorker by lazy {
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "CarO-BtMusicDrop").apply { isDaemon = true }
        }
    }
    private val lock = Any()

    private class ProfileRuntime {
        var pendingDrop: Runnable? = null
        var dropWindowStart = 0L
        var dropsInWindow = 0
        var refusedForSession = false
        var lastDropAt = 0L
        var lastRestoreCompletedAt = 0L
    }

    private var sessionEpoch = 0L
    private var activeOwner: Any? = null
    private var activeAddress: String? = null
    private var activeCall = false
    private var activeProfiles: Set<CarBtProfile> = emptySet()
    private var activeCheck: () -> Boolean = { false }
    private var callLinkCheck: () -> Boolean = { true }
    // 虚拟 Modem 迟迟没建起来时的 HFP 隔离放行时刻：到点仍未有双向通话就按“Modem 失败”处理，
    // 恢复“投屏期间断 HFP、通话走 DMSDP”的旧行为，避免双路 HFP 回音。
    private var callDropFallbackAt = 0L
    private var callFallbackLogged = false
    private var activeLog: (String) -> Unit = {}
    private var receiver: BroadcastReceiver? = null
    private var appContext: Context? = null
    private var pendingRestore: Runnable? = null
    private val runtimes = CarBtProfile.entries.associateWith { ProfileRuntime() }

    /** 应用冷启动时调用一次：补恢复上次进程意外结束前尚未恢复的车机蓝牙音乐/通话链路。 */
    fun restoreIfNeeded(context: Context) {
        val app = context.applicationContext
        val epoch = synchronized(lock) {
            if (activeOwner != null) return
            sessionEpoch
        }
        for (profile in CarBtProfile.entries) {
            restoreProfile(app, profile, epoch, {}, "冷启动兜底恢复")
        }
    }

    private fun restoreProfile(
        app: Context,
        profile: CarBtProfile,
        epoch: Long,
        log: (String) -> Unit,
        reason: String,
        retriesLeft: Int = MAX_PROXY_RETRIES,
        checksLeft: Int = MAX_RESTORE_CHECKS,
    ) {
        fun isCurrent() = synchronized(lock) { activeOwner == null && sessionEpoch == epoch }
        if (!isCurrent()) return
        val journal = prefsJournal(app, profile)
        if (journal.dropped().isNullOrBlank()) return
        withProfileProxy(app, profile, log, onFailure = {
            if (retriesLeft > 0 && isCurrent()) {
                main.postDelayed({
                    restoreProfile(app, profile, epoch, log, reason, retriesLeft - 1, checksLeft)
                }, PROXY_RETRY_DELAY_MILLIS)
            }
        }) { link ->
            if (!isCurrent()) return@withProfileProxy
            val guard = CarBluetoothMusicGuard(journal, profile.label)
            val line = guard.restore(link, requestReconnect = checksLeft > 0)
            if (guard.restoreConfirmed) {
                synchronized(lock) {
                    runtimes.getValue(profile).lastRestoreCompletedAt = SystemClock.elapsedRealtime()
                }
            }
            if (line != null) emit(log, "$line（触发原因=$reason）")
            if (checksLeft > 0 && journal.dropped() != null && isCurrent()) {
                main.postDelayed({
                    restoreProfile(app, profile, epoch, log, reason, checksLeft = checksLeft - 1)
                }, RESTORE_CHECK_DELAY_MILLIS)
            }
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
        dropCallLink: Boolean = false,
        allowSingleConnectedFallback: Boolean = false,
        callActive: Boolean = false,
        canDropCallLink: () -> Boolean = { true },
        log: (String) -> Unit = {},
    ) {
        val app = context.applicationContext
        val reason = CarBluetoothMusicGuard.skipReason(enabled, audioMutedToCar, address, allowSingleConnectedFallback)
        if (reason != null) {
            synchronized(lock) {
                if (activeOwner != null) endSessionLocked(app, log)
            }
            emit(log, "未启用车机蓝牙防冲突隔离：$reason")
            return
        }
        val normalized = address?.trim()?.takeIf { it.isNotEmpty() }
        val profiles = buildSet {
            add(CarBtProfile.A2DP_SINK)
            if (dropCallLink) add(CarBtProfile.HEADSET_CLIENT)
        }
        val now = SystemClock.elapsedRealtime()
        val epoch = synchronized(lock) {
            cancelPendingRestoreLocked()
            unregisterReceiverLocked()
            sessionEpoch++
            activeOwner = owner
            activeAddress = normalized
            activeCall = callActive
            activeProfiles = profiles
            activeCheck = stillActive
            callLinkCheck = canDropCallLink
            callDropFallbackAt = if (dropCallLink) now + MODEM_FALLBACK_MILLIS else 0L
            callFallbackLogged = false
            activeLog = log
            appContext = app
            for (rt in runtimes.values) {
                rt.pendingDrop?.let { main.removeCallbacks(it) }
                rt.pendingDrop = null
                rt.dropWindowStart = now
                rt.dropsInWindow = 0
                rt.refusedForSession = false
            }
            registerReceiverLocked(app, owner, sessionEpoch, normalized, profiles)
            sessionEpoch
        }
        val modeDesc = if (dropCallLink) "蓝牙音乐 + 蓝牙通话（防来电抢频道）" else "仅蓝牙音乐（保留原车蓝牙通话）"
        emit(log, "已启用投屏蓝牙防冲突隔离：$modeDesc（触发原因=投屏画面就绪）")
        // 首帧刚切换进投屏页时略延 1.5s 再做蓝牙 Profile 断开；若刚恢复过蓝牙则遵守 10 秒防抖锁定。
        for (profile in profiles) {
            scheduleDrop(app, owner, epoch, normalized, profile, delayMillis = INITIAL_DROP_DELAY_MILLIS, reason = "投屏开始初始隔离")
        }
    }

    /** 投屏确认替代通话链路可用后，重新检查待隔离的 HFP。 */
    fun callAudioReady(owner: Any) {
        synchronized(lock) {
            if (activeOwner !== owner || CarBtProfile.HEADSET_CLIENT !in activeProfiles) return
            callDropFallbackAt = 0L
            val app = appContext ?: return
            scheduleDrop(app, owner, sessionEpoch, activeAddress, CarBtProfile.HEADSET_CLIENT, 0L, "投屏双向通话就绪")
        }
    }

    /** HFP 是否允许断开：Modem 已就绪，或等待超时后按 Modem 失败放行。 */
    private fun callDropAllowedLocked(profile: CarBtProfile, log: (String) -> Unit): Boolean {
        if (profile != CarBtProfile.HEADSET_CLIENT) return true
        if (callLinkCheck()) return true
        val now = SystemClock.elapsedRealtime()
        if (callDropFallbackAt > 0L && now >= callDropFallbackAt) {
            if (!callFallbackLogged) {
                callFallbackLogged = true
                emit(log, "虚拟 Modem ${MODEM_FALLBACK_MILLIS / 1000} 秒内未建立双向通话，按 Modem 失败处理，放行 HFP 隔离")
            }
            return true
        }
        return false
    }

    /** 入通话时补查 HFP，覆盖车机漏发回连广播的情况。设置和隔离熔断仍然生效。 */
    fun callStateChanged(owner: Any, active: Boolean) {
        synchronized(lock) {
            if (activeOwner !== owner || activeCall == active) return
            activeCall = active
            if (!active || CarBtProfile.HEADSET_CLIENT !in activeProfiles) return
            val app = appContext ?: return
            if (runtimes.getValue(CarBtProfile.HEADSET_CLIENT).refusedForSession) {
                emit(activeLog, "通话开始，但本次投屏的 HFP 隔离已失效，请检查原车蓝牙通话是否抢占")
                return
            }
            scheduleDrop(app, owner, sessionEpoch, activeAddress, CarBtProfile.HEADSET_CLIENT, 0L, "通话开始补查 HFP")
        }
    }

    /** 投屏会话结束或停止时调用；延迟 20 秒自动重连恢复已断开的原车蓝牙音乐与通话链路。 */
    /** 用户关闭蓝牙隔离时立即取消本次会话的隔离并安排恢复。 */
    fun stopForDisabledSetting(context: Context) {
        val app = context.applicationContext
        synchronized(lock) {
            if (activeOwner != null) endSessionLocked(app, activeLog)
        }
    }

    fun stop(context: Context, owner: Any, log: (String) -> Unit = {}) {
        val app = context.applicationContext
        synchronized(lock) {
            if (activeOwner !== owner) return
            endSessionLocked(app, log)
        }
    }

    private fun endSessionLocked(app: Context, log: (String) -> Unit) {
        sessionEpoch++
        activeOwner = null
        activeAddress = null
        activeCall = false
        activeProfiles = emptySet()
        activeCheck = { false }
        callLinkCheck = { true }
        callDropFallbackAt = 0L
        callFallbackLogged = false
        activeLog = {}
        for (rt in runtimes.values) {
            rt.pendingDrop?.let { main.removeCallbacks(it) }
            rt.pendingDrop = null
        }
        unregisterReceiverLocked()
        appContext = null
        if (CarBtProfile.entries.none { !prefsJournal(app, it).dropped().isNullOrBlank() }) return
        val epoch = sessionEpoch
        val task = Runnable {
            synchronized(lock) {
                if (activeOwner != null || sessionEpoch != epoch) return@Runnable
                pendingRestore = null
            }
            for (profile in CarBtProfile.entries) {
                restoreProfile(app, profile, epoch, log, "投屏结束恢复")
            }
        }
        cancelPendingRestoreLocked()
        pendingRestore = task
        main.postDelayed(task, RESTORE_DELAY_MILLIS)
    }

    private fun scheduleDrop(
        app: Context,
        owner: Any,
        epoch: Long,
        address: String?,
        profile: CarBtProfile,
        delayMillis: Long,
        reason: String,
        retriesLeft: Int = MAX_PROXY_RETRIES,
        checksLeft: Int = MAX_RESTORE_CHECKS,
    ) {
        val rt = runtimes.getValue(profile)
        val effectiveDelay = synchronized(lock) {
            if (sessionEpoch != epoch || activeOwner !== owner) return
            val now = SystemClock.elapsedRealtime()
            val lockRemain = CarBluetoothMusicGuard.remainingRestoreLockMillis(now, rt.lastRestoreCompletedAt)
            val cooldownRemain = if (rt.lastDropAt > 0L) {
                (CarBluetoothMusicGuard.MIN_DROP_INTERVAL_MILLIS - (now - rt.lastDropAt)).coerceAtLeast(0L)
            } else {
                0L
            }
            val computed = maxOf(delayMillis, lockRemain, cooldownRemain)
            if (lockRemain > delayMillis) {
                emit(activeLog, "车机${profile.label}隔离处于恢复后 10 秒防抖锁定，延后 ${lockRemain}ms 再执行（触发原因=$reason）")
            }
            computed
        }
        val task = Runnable {
            val (ok, log) = synchronized(lock) {
                if (sessionEpoch != epoch || activeOwner !== owner || profile !in activeProfiles || rt.refusedForSession || !activeCheck()) {
                    return@Runnable
                }
                rt.pendingDrop = null
                if (!callDropAllowedLocked(profile, activeLog)) return@Runnable
                val now = SystemClock.elapsedRealtime()
                if (now - rt.dropWindowStart > DROP_WINDOW_MILLIS) {
                    rt.dropWindowStart = now
                    rt.dropsInWindow = 0
                }
                if (rt.dropsInWindow >= MAX_DROPS_PER_WINDOW) {
                    rt.refusedForSession = true
                    emit(activeLog, "60 秒内车机${profile.label}反复重连超过上限，已自动停止拦截以防循环（触发原因=$reason）")
                    return@Runnable
                }
                true to activeLog
            }
            if (!ok) return@Runnable
            withProfileProxy(app, profile, log, onFailure = {
                if (retriesLeft > 0) {
                    synchronized(lock) {
                        if (rt.pendingDrop == null) {
                            scheduleDrop(app, owner, epoch, address, profile, PROXY_RETRY_DELAY_MILLIS, reason, retriesLeft - 1, checksLeft)
                        }
                    }
                }
            }) { link ->
                // 异步绑定 proxy 完成后再次核验会话代次与活跃状态，彻底杜绝 stop() 后残留滞后断开。
                val stillValid = synchronized(lock) {
                    sessionEpoch == epoch && activeOwner === owner && profile in activeProfiles && !rt.refusedForSession &&
                        activeCheck() && callDropAllowedLocked(profile, log)
                }
                if (!stillValid) return@withProfileProxy
                val journal = prefsJournal(app, profile)
                val guard = CarBluetoothMusicGuard(journal, profile.label)
                val line = guard.drop(link, address)
                emit(log, "$line（触发原因=$reason）")
                if (profile == CarBtProfile.HEADSET_CLIENT && guard.dropped) {
                    journal.dropped()?.let { target -> verifyHfpDrop(app, owner, epoch, target, log) }
                } else if (profile == CarBtProfile.HEADSET_CLIENT && line.contains("读不到")) {
                    emit(log, "HFP 隔离状态未知，车机无法读取通话配置文件")
                }
                val restoreEpoch = synchronized(lock) {
                    if (sessionEpoch == epoch && activeOwner === owner) {
                        if (guard.dropped) {
                            rt.dropsInWindow++
                            rt.lastDropAt = SystemClock.elapsedRealtime()
                            if (activeAddress == null) {
                                activeAddress = journal.dropped()
                            }
                        } else if (guard.staleRestorePending) {
                            if (checksLeft > 0 && rt.pendingDrop == null) {
                                scheduleDrop(app, owner, epoch, address, profile, RESTORE_CHECK_DELAY_MILLIS, reason,
                                    checksLeft = checksLeft - 1)
                            }
                        } else if (line.contains("拒绝") || line.contains("未开放")) {
                            rt.refusedForSession = true
                        }
                        null
                    } else {
                        // stop 可能在断开记号写入前已检查过 journal，需为迟到的断开补排恢复。
                        sessionEpoch.takeIf { guard.dropped && activeOwner == null && pendingRestore == null }
                    }
                }
                if (restoreEpoch != null) {
                    main.postDelayed({
                        restoreProfile(app, profile, restoreEpoch, log, "收尾竞态补恢复")
                    }, RESTORE_DELAY_MILLIS)
                }
            }
        }
        synchronized(lock) {
            if (sessionEpoch != epoch || activeOwner !== owner) return
            rt.pendingDrop?.let { main.removeCallbacks(it) }
            rt.pendingDrop = task
            if (effectiveDelay <= 0L) main.post(task) else main.postDelayed(task, effectiveDelay)
        }
    }

    private fun verifyHfpDrop(app: Context, owner: Any, epoch: Long, target: String, log: (String) -> Unit) {
        val profile = CarBtProfile.HEADSET_CLIENT
        fun current() = synchronized(lock) { activeOwner === owner && sessionEpoch == epoch && activeCheck() }
        main.postDelayed({
            if (!current()) return@postDelayed
            withProfileProxy(app, profile, log, onFailure = {
                if (current()) emit(log, "HFP 断开结果未确认")
            }) { link ->
                if (!current()) return@withProfileProxy
                val connected = link.connected()
                when {
                    connected == null -> emit(log, "HFP 断开结果未确认")
                    connected.none { it.equals(target, ignoreCase = true) } -> emit(log, "已确认 HFP 隔离")
                    else -> synchronized(lock) {
                        if (!current()) return@synchronized
                        emit(log, "HFP 隔离失效：断开请求后目标仍在线，通话中=$activeCall")
                        if (activeCall && runtimes.getValue(profile).pendingDrop == null) {
                            scheduleDrop(app, owner, epoch, target, profile, 0L, "通话中 HFP 仍在线")
                        }
                    }
                }
            }
        }, HFP_VERIFY_MILLIS)
    }

    @android.annotation.SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerReceiverLocked(
        app: Context,
        owner: Any,
        epoch: Long,
        address: String?,
        profiles: Set<CarBtProfile>,
    ) {
        val rec = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val action = intent.action ?: return
                val profile = profiles.firstOrNull { it.stateAction == action } ?: return
                val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                @Suppress("DEPRECATION")
                val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                val deviceAddress = runCatching { device?.address }.getOrNull() ?: return
                val targetAddress = synchronized(lock) { activeAddress ?: address }
                // 仅在真正进入 STATE_CONNECTED 时防抖隔离，忽略过渡态 STATE_CONNECTING 抖动。
                if (CarBluetoothMusicGuard.linkConnected(state, deviceAddress, targetAddress)) {
                    scheduleDrop(
                        app,
                        owner,
                        epoch,
                        targetAddress ?: deviceAddress,
                        profile,
                        delayMillis = DEBOUNCE_MILLIS,
                        reason = "检测到车机${profile.label}已回连广播",
                    )
                }
            }
        }
        val filter = IntentFilter().apply {
            for (profile in profiles) addAction(profile.stateAction)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // 这两项受系统保护的广播由蓝牙进程发出，非导出 receiver 可能收不到。
                app.registerReceiver(rec, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                app.registerReceiver(rec, filter)
            }
            receiver = rec
        }.onFailure { e ->
            Log.w(TAG, "注册车机蓝牙音频状态监听失败（已忽略）：${e.message}")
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
    private fun withProfileProxy(
        app: Context,
        profile: CarBtProfile,
        log: (String) -> Unit,
        onFailure: () -> Unit,
        action: (CarMusicLink) -> Unit,
    ) {
        fun reportFailure(reason: String) {
            emit(log, "获取车机${profile.label}配置文件失败：$reason")
            onFailure()
        }
        val adapter = BluetoothStatus.adapter(app)
        if (adapter == null || !runCatching { adapter.isEnabled }.getOrDefault(false)) {
            reportFailure("蓝牙不可用")
            return
        }
        val done = AtomicBoolean()
        val disconnected = AtomicBoolean()
        val timeout = Runnable {
            if (done.compareAndSet(false, true)) reportFailure("等待代理超时")
        }
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profileId: Int, proxy: BluetoothProfile) {
                val accepted = done.compareAndSet(false, true)
                main.removeCallbacks(timeout)
                // 蓝牙 Binder IPC、反射 disconnect 及 SharedPreferences.commit() 全部移到后台线程。
                ioWorker.execute {
                    try {
                        if (accepted) {
                            if (disconnected.get()) reportFailure("代理在操作前断开")
                            else action(AndroidProfileLink(adapter, proxy))
                        }
                    } finally {
                        runCatching { adapter.closeProfileProxy(profileId, proxy) }
                    }
                }
            }

            override fun onServiceDisconnected(profileId: Int) {
                disconnected.set(true)
                if (done.compareAndSet(false, true)) {
                    main.removeCallbacks(timeout)
                    reportFailure("代理在连接前断开")
                }
            }
        }
        main.postDelayed(timeout, PROXY_TIMEOUT_MILLIS)
        val requested = runCatching { adapter.getProfileProxy(app, listener, profile.profileId) }.getOrDefault(false)
        if (!requested && done.compareAndSet(false, true)) {
            main.removeCallbacks(timeout)
            emit(log, "车机不支持读取${profile.label}配置文件（profile ${profile.profileId}），已自动跳过")
        }
    }

    @SuppressLint("MissingPermission")
    private class AndroidProfileLink(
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

    private fun prefsJournal(app: Context, profile: CarBtProfile): CarMusicLinkJournal {
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return object : CarMusicLinkJournal {
            override fun dropped(): String? = prefs.getString(profile.journalKey, null)?.takeIf { it.isNotBlank() }
            override fun write(address: String?): Boolean = prefs.edit().apply {
                if (address.isNullOrBlank()) remove(profile.journalKey) else putString(profile.journalKey, address)
            }.commit()
        }
    }

    private fun emit(log: (String) -> Unit, message: String) {
        Log.i(TAG, message)
        runCatching { log(message) }
    }
}
