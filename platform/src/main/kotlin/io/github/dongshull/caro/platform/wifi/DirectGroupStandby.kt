package io.github.dongshull.caro.platform.wifi

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean

/**
 * WiFi 直连组预热与接管器：
 * - 在蓝牙 ACL_CONNECTED 或发起无线回连时提前并行建立 WiFi 直连组，与蓝牙控制/认证握手重叠；
 * - 会话认证通过后通过 [takeOrCreate] 零等待接管已就绪或在途直连组；
 * - 预热失败只记日志不报错，接管时自动回落现建；未消费的预热组超过 [STANDBY_TTL_MS] 自动释放。
 */
class DirectGroupStandby(
    private val createOwner: (DirectGroupEvents, (String) -> Unit) -> LocalHotspotHandle,
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
    private val schedule: (Long, Runnable) -> Unit = { delay, task -> mainHandler.postDelayed(task, delay) },
    private val cancelScheduled: (Runnable) -> Unit = { task -> mainHandler.removeCallbacks(task) },
    private val log: (String) -> Unit = {},
) {
    constructor(
        context: Context,
        log: (String) -> Unit = {},
    ) : this(
        createOwner = { events, ownerLog -> WifiDirectGroupOwner(context.applicationContext, events, ownerLog) },
        log = log,
    )

    private class Slot(
        val source: String,
        val startedAtMs: Long,
    ) {
        lateinit var owner: LocalHotspotHandle
        var readyGroup: DirectGroup? = null
        var readyAtMs: Long = 0L
        var consumer: DirectGroupEvents? = null
        var consumerLog: ((String) -> Unit)? = null
        var expiryTask: Runnable? = null
        var stopped: Boolean = false
        var failedOrLost: Boolean = false
    }

    private val lock = Any()
    private var standby: Slot? = null

    /** 幂等预热直连组：已有在途或就绪预热组时不重复建立。 */
    fun warm(source: String): Boolean {
        val slot: Slot
        synchronized(lock) {
            val existing = standby
            if (existing != null && !existing.stopped && !existing.failedOrLost) {
                val age = (nowMs() - existing.startedAtMs).coerceAtLeast(0L)
                val state = if (existing.readyGroup != null) "已就绪" else "建设中"
                log("直连预热幂等复用（$state，来源=${existing.source}，已存活 ${age}ms，新触发=$source）")
                return false
            }
            slot = Slot(source = source, startedAtMs = nowMs())
            val events = object : DirectGroupEvents {
                override fun onReady(group: DirectGroup) {
                    val consumerToNotify: DirectGroupEvents?
                    val elapsed: Long
                    synchronized(lock) {
                        if (slot.stopped) return
                        slot.readyGroup = group
                        slot.readyAtMs = nowMs()
                        elapsed = (slot.readyAtMs - slot.startedAtMs).coerceAtLeast(0L)
                        consumerToNotify = slot.consumer
                    }
                    if (consumerToNotify != null) {
                        consumerToNotify.onReady(group)
                    } else {
                        log("直连预热就绪（来源=$source，耗时=${elapsed}ms，频率=${group.frequencyMhz} MHz，等待会话接管）")
                    }
                }

                override fun onFailed(message: String) {
                    val consumerToNotify: DirectGroupEvents?
                    synchronized(lock) {
                        if (slot.stopped) return
                        slot.failedOrLost = true
                        if (standby === slot) standby = null
                        slot.expiryTask?.let(cancelScheduled)
                        slot.expiryTask = null
                        consumerToNotify = slot.consumer
                    }
                    if (consumerToNotify != null) {
                        consumerToNotify.onFailed(message)
                    } else {
                        log("直连预热失败（仅记日志不弹窗，来源=$source）：$message")
                    }
                }

                override fun onLost(message: String) {
                    val consumerToNotify: DirectGroupEvents?
                    synchronized(lock) {
                        if (slot.stopped) return
                        slot.failedOrLost = true
                        if (standby === slot) standby = null
                        slot.expiryTask?.let(cancelScheduled)
                        slot.expiryTask = null
                        consumerToNotify = slot.consumer
                    }
                    if (consumerToNotify != null) {
                        consumerToNotify.onLost(message)
                    } else {
                        log("直连预热组已失效（来源=$source）：$message")
                    }
                }
            }
            slot.owner = createOwner(events) { line ->
                val sink = synchronized(lock) { slot.consumerLog }
                if (sink != null) sink(line) else log("[预热] $line")
            }
            val expiry = Runnable { coolDownSlot(slot, "预热超时未消费(${STANDBY_TTL_MS / 1000}s)") }
            slot.expiryTask = expiry
            standby = slot
            schedule(STANDBY_TTL_MS, expiry)
        }
        log("开始直连组并行预热（来源=$source）")
        slot.owner.start()
        return true
    }

    /** 释放尚未被会话接管的预热直连组；已被会话接管的不受影响。 */
    fun coolDown(reason: String) {
        val current = synchronized(lock) { standby } ?: return
        coolDownSlot(current, reason)
    }

    private fun coolDownSlot(slot: Slot, reason: String) {
        val toStop: LocalHotspotHandle?
        synchronized(lock) {
            if (standby !== slot || slot.consumer != null || slot.stopped) return
            standby = null
            slot.stopped = true
            slot.expiryTask?.let(cancelScheduled)
            slot.expiryTask = null
            toStop = slot.owner
        }
        log("释放未消费的预热直连组（原因=$reason，来源=${slot.source}）")
        toStop?.stop()
    }

    /**
     * 供会话接管直连组：若预热组已就绪或在途则直接接管（0ms 跳过重建），否则自动回落现建。
     */
    fun takeOrCreate(
        events: DirectGroupEvents,
        ownerLog: (String) -> Unit,
    ): LocalHotspotHandle = object : LocalHotspotHandle {
        private val started = AtomicBoolean(false)
        private val stopped = AtomicBoolean(false)
        @Volatile
        private var delegate: LocalHotspotHandle? = null
        @Volatile
        private var takenSlot: Slot? = null

        override fun start() {
            if (!started.compareAndSet(false, true) || stopped.get()) return
            var readyToDeliver: DirectGroup? = null
            var hitSlot: Slot? = null
            synchronized(lock) {
                val candidate = standby
                if (candidate != null && !candidate.stopped && !candidate.failedOrLost) {
                    standby = null
                    candidate.expiryTask?.let(cancelScheduled)
                    candidate.expiryTask = null
                    candidate.consumer = events
                    candidate.consumerLog = ownerLog
                    hitSlot = candidate
                    readyToDeliver = candidate.readyGroup
                    takenSlot = candidate
                    delegate = candidate.owner
                }
            }
            val slot = hitSlot
            if (slot != null) {
                val ready = readyToDeliver
                if (ready != null) {
                    val warmMs = (slot.readyAtMs - slot.startedAtMs).coerceAtLeast(0L)
                    ownerLog("直连组预热命中（已就绪，接管耗时=0ms，原预热耗时=${warmMs}ms，来源=${slot.source}）")
                    if (!stopped.get()) events.onReady(ready)
                } else {
                    val inFlightMs = (nowMs() - slot.startedAtMs).coerceAtLeast(0L)
                    ownerLog("直连组预热命中（在途接管，已预热 ${inFlightMs}ms，来源=${slot.source}）")
                }
                return
            }
            ownerLog("直连组未命中预热，现建直连组")
            val fresh = createOwner(events, ownerLog)
            delegate = fresh
            if (stopped.get()) {
                fresh.stop()
            } else {
                fresh.start()
            }
        }

        override fun stop() {
            if (!stopped.compareAndSet(false, true)) return
            takenSlot?.let { slot ->
                synchronized(lock) {
                    slot.stopped = true
                    slot.consumer = null
                }
            }
            delegate?.stop()
        }
    }

    companion object {
        const val STANDBY_TTL_MS = 30_000L
        private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    }
}
