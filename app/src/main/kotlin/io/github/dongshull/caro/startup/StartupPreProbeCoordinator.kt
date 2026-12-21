package io.github.dongshull.caro.startup

import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 启动预探测并行协调器（纯 JVM 可测）：
 * - 首帧后异步并行执行「蓝牙 MAC 七路」与「宿主机热点七路」，绝不阻塞启动动画和首页；
 * - 整体受 [totalTimeoutMillis]（默认 2 秒）约束；
 * - 探测尚未完成时手机接入或用户发起连接，调用 [awaitInFlight] 最多等待 2 秒再决策，避免使用旧空值决策。
 */
internal class StartupPreProbeCoordinator(
    private val totalTimeoutMillis: Long = DEFAULT_TOTAL_TIMEOUT_MS,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
) {
    private val executor: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "CarO-StartupPreProbe").apply {
            isDaemon = true
            priority = (Thread.MIN_PRIORITY + 2).coerceAtMost(Thread.NORM_PRIORITY - 1)
        }
    }

    private val initialStarted = AtomicBoolean(false)
    private val inFlightLatch = AtomicReference<CountDownLatch?>(null)
    private val btInFlightLatch = AtomicReference<CountDownLatch?>(null)
    private val hotspotInFlightLatch = AtomicReference<CountDownLatch?>(null)

    /** 幂等触发首次启动预探测（L1 启动/首帧/蓝牙广播触发）；已启动过直接忽略。 */
    fun ensureStarted(
        trigger: String,
        probeBluetooth: (() -> String)?,
        probeHotspot: (() -> String)? = null,
    ): Boolean {
        if (probeBluetooth == null && probeHotspot == null) return false
        if (!initialStarted.compareAndSet(false, true)) return false
        launchParallel(trigger, probeBluetooth, probeHotspot)
        return true
    }

    /** 后台刷新（蓝牙/WiFi 状态变化、设置变更、缓存超过 5 分钟）；若当前已有在途探测则不叠跑。 */
    fun refreshAsync(
        trigger: String,
        probeBluetooth: (() -> String)? = null,
        probeHotspot: (() -> String)? = null,
    ): Boolean {
        if (probeBluetooth == null && probeHotspot == null) return false
        return launchParallel(trigger, probeBluetooth, probeHotspot)
    }

    /** 若当前存在在途预探测，等待其全部完成（最多 [maxWaitMillis]，默认 2 秒）；无在途探测立即返回 true。 */
    fun awaitInFlight(maxWaitMillis: Long = totalTimeoutMillis): Boolean =
        awaitLatch(inFlightLatch.get(), maxWaitMillis)

    /** 仅等待蓝牙 MAC 预探测完成（不被慢速热点探测拖住）；无在途蓝牙探测立即返回 true。 */
    fun awaitBluetoothInFlight(maxWaitMillis: Long = totalTimeoutMillis): Boolean =
        awaitLatch(btInFlightLatch.get(), maxWaitMillis)

    /** 仅等待宿主机热点预探测完成；无在途热点探测立即返回 true。 */
    fun awaitHotspotInFlight(maxWaitMillis: Long = totalTimeoutMillis): Boolean =
        awaitLatch(hotspotInFlightLatch.get(), maxWaitMillis)

    val isInFlight: Boolean get() = inFlightLatch.get() != null
    val isBluetoothInFlight: Boolean get() = btInFlightLatch.get() != null
    val isHotspotInFlight: Boolean get() = hotspotInFlightLatch.get() != null

    private fun awaitLatch(latch: CountDownLatch?, maxWaitMillis: Long): Boolean {
        if (latch == null) return true
        return try {
            latch.await(maxWaitMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun launchParallel(
        trigger: String,
        probeBluetooth: (() -> String)?,
        probeHotspot: (() -> String)?,
    ): Boolean {
        val latch = CountDownLatch(1)
        if (!inFlightLatch.compareAndSet(null, latch)) {
            return false
        }
        val btLatch = if (probeBluetooth != null) CountDownLatch(1).also { btInFlightLatch.set(it) } else null
        val hsLatch = if (probeHotspot != null) CountDownLatch(1).also { hotspotInFlightLatch.set(it) } else null
        executor.submit {
            val totalStart = nowMillis()
            val scope = listOfNotNull(
                probeBluetooth?.let { "蓝牙MAC七路" },
                probeHotspot?.let { "设备热点七路" },
            ).joinToString("+")
            log("启动预探测开始（来源=$trigger，并行项目=$scope，总时限=${totalTimeoutMillis}ms）")
            try {
                val btFuture = probeBluetooth?.let { task ->
                    executor.submit(Callable {
                        val t0 = nowMillis()
                        try {
                            val summary = runCatching { task() }.getOrElse { "异常(${it.javaClass.simpleName})" }
                            summary to (nowMillis() - t0).coerceAtLeast(0L)
                        } finally {
                            btInFlightLatch.compareAndSet(btLatch, null)
                            btLatch?.countDown()
                        }
                    })
                }
                val hotspotFuture = probeHotspot?.let { task ->
                    executor.submit(Callable {
                        val t0 = nowMillis()
                        try {
                            val summary = runCatching { task() }.getOrElse { "异常(${it.javaClass.simpleName})" }
                            summary to (nowMillis() - t0).coerceAtLeast(0L)
                        } finally {
                            hotspotInFlightLatch.compareAndSet(hsLatch, null)
                            hsLatch?.countDown()
                        }
                    })
                }
                val deadline = totalStart + totalTimeoutMillis
                val btResult = btFuture?.let { f ->
                    val remain = (deadline - nowMillis()).coerceAtLeast(1L)
                    runCatching { f.get(remain, TimeUnit.MILLISECONDS) }
                        .getOrElse {
                            f.cancel(true)
                            btInFlightLatch.compareAndSet(btLatch, null)
                            btLatch?.countDown()
                            "超时(>${totalTimeoutMillis}ms)" to (nowMillis() - totalStart).coerceAtLeast(0L)
                        }
                }
                val hotspotResult = hotspotFuture?.let { f ->
                    val remain = (deadline - nowMillis()).coerceAtLeast(1L)
                    runCatching { f.get(remain, TimeUnit.MILLISECONDS) }
                        .getOrElse {
                            f.cancel(true)
                            hotspotInFlightLatch.compareAndSet(hsLatch, null)
                            hsLatch?.countDown()
                            "超时(>${totalTimeoutMillis}ms)" to (nowMillis() - totalStart).coerceAtLeast(0L)
                        }
                }
                val totalElapsed = (nowMillis() - totalStart).coerceAtLeast(0L)
                val parts = listOfNotNull(
                    btResult?.let { "蓝牙MAC=${it.first}(${it.second}ms)" },
                    hotspotResult?.let { "设备热点=${it.first}(${it.second}ms)" },
                ).joinToString("，")
                log("启动预探测全部完成（来源=$trigger）：$parts，总耗时 ${totalElapsed} ms")
            } finally {
                if (btLatch != null) {
                    btInFlightLatch.compareAndSet(btLatch, null)
                    btLatch.countDown()
                }
                if (hsLatch != null) {
                    hotspotInFlightLatch.compareAndSet(hsLatch, null)
                    hsLatch.countDown()
                }
                inFlightLatch.compareAndSet(latch, null)
                latch.countDown()
            }
        }
        return true
    }

    companion object {
        const val DEFAULT_TOTAL_TIMEOUT_MS = 2_000L
    }
}
