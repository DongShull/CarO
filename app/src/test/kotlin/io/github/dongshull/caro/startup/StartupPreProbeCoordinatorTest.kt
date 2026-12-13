package io.github.dongshull.caro.startup

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StartupPreProbeCoordinatorTest {

    @Test
    fun runsBluetoothAndHotspotInParallelAndAllowsAwaitBeforeDecision() {
        val logs = mutableListOf<String>()
        val coordinator = StartupPreProbeCoordinator(
            totalTimeoutMillis = 2_000L,
            log = { synchronized(logs) { logs += it } },
        )
        val bothRunning = CountDownLatch(2)
        val btRan = AtomicBoolean(false)
        val hotspotRan = AtomicBoolean(false)

        val started = coordinator.ensureStarted(
            trigger = "首帧就绪",
            probeBluetooth = {
                bothRunning.countDown()
                assertTrue(bothRunning.await(1_000L, TimeUnit.MILLISECONDS), "蓝牙与热点预探测必须并行执行")
                btRan.set(true)
                "已验证(8C:11:**:**:**:55)"
            },
            probeHotspot = {
                bothRunning.countDown()
                assertTrue(bothRunning.await(1_000L, TimeUnit.MILLISECONDS), "蓝牙与热点预探测必须并行执行")
                hotspotRan.set(true)
                "就绪(CarO)"
            },
        )
        assertTrue(started)
        // 幂等：重复 ensureStarted 不应再次执行
        assertFalse(coordinator.ensureStarted("重复", { error("不应执行") }, { error("不应执行") }))

        assertTrue(coordinator.awaitInFlight(2_000L))
        assertTrue(btRan.get())
        assertTrue(hotspotRan.get())
        assertFalse(coordinator.isInFlight)
        synchronized(logs) {
            assertTrue(logs.any { "启动预探测开始" in it })
            assertTrue(logs.any { "启动预探测全部完成" in it && "总耗时" in it })
        }
    }

    @Test
    fun slowProbeRespectsTotalTimeoutAndLogsTimeout() {
        val logs = mutableListOf<String>()
        val coordinator = StartupPreProbeCoordinator(
            totalTimeoutMillis = 150L,
            log = { synchronized(logs) { logs += it } },
        )
        coordinator.ensureStarted(
            trigger = "测试超时",
            probeBluetooth = {
                Thread.sleep(600L)
                "太慢"
            },
            probeHotspot = { "就绪" },
        )
        assertTrue(coordinator.awaitInFlight(1_000L))
        synchronized(logs) {
            assertTrue(logs.any { "超时" in it }, "超出总时限的探测路应明确记超时：$logs")
        }
    }

    @Test
    fun refreshAsyncDeduplicatesOverlappingCalls() {
        val runs = AtomicInteger(0)
        val gate = CountDownLatch(1)
        val coordinator = StartupPreProbeCoordinator(totalTimeoutMillis = 2_000L)
        assertTrue(
            coordinator.refreshAsync(
                trigger = "蓝牙状态变化",
                probeBluetooth = {
                    runs.incrementAndGet()
                    gate.await(1_000L, TimeUnit.MILLISECONDS)
                    "ok"
                },
            ),
        )
        assertFalse(coordinator.refreshAsync(trigger = "重复变化", probeBluetooth = { runs.incrementAndGet(); "dup" }))
        gate.countDown()
        assertTrue(coordinator.awaitInFlight(2_000L))
        assertEquals(1, runs.get())
    }
}
