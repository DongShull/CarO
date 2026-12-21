package io.github.dongshull.caro.startup

import io.github.dongshull.caro.connection.BluetoothProbeSnapshot
import io.github.dongshull.caro.connection.BluetoothProbeStatus
import io.github.dongshull.caro.connection.BluetoothTrustTier
import io.github.dongshull.caro.diagnostics.DiagnosticsLogPipeline
import io.github.dongshull.caro.platform.wifi.CarHotspotPreparation
import io.github.dongshull.caro.platform.wifi.CarHotspotSettings
import io.github.dongshull.caro.platform.wifi.WifiBand
import io.github.dongshull.caro.wifi.HostHotspotPolicy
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

    @Test
    fun completionSummaryNeverIncludesPasswordEvenBeforeRedaction() {
        val logs = mutableListOf<String>()
        val coordinator = StartupPreProbeCoordinator(
            totalTimeoutMillis = 2_000L,
            log = { synchronized(logs) { logs += it } },
        )
        val btSnap = BluetoothProbeSnapshot(
            address = "8C:11:22:33:44:55",
            status = BluetoothProbeStatus.VERIFIED,
            score = 100,
            topTier = BluetoothTrustTier.T0,
        )
        val hotspotPrep = CarHotspotPreparation.Ready(
            settings = CarHotspotSettings("东叔 CarO 5G", "Key With Space!", WifiBand.GHZ_5),
            alreadyOn = true,
            strictOpen = false,
        )
        coordinator.ensureStarted(
            trigger = "首帧就绪",
            probeBluetooth = { btSnap.formatPreProbeSummary() },
            probeHotspot = { HostHotspotPolicy.formatPreparationSummary(hotspotPrep) },
        )
        assertTrue(coordinator.awaitInFlight(2_000L))
        val doneLine = synchronized(logs) { logs.first { "启动预探测全部完成" in it } }
        val parsed = DiagnosticsLogPipeline.parseLine(
            "12-14 00:40:00.000  1200  1201 I CarO-Diag: 决策记录：$doneLine",
            emptyList(),
        )

        val raw = parsed.formatted(redact = false)
        assertTrue("8C:11:22:33:44:55" in raw)
        assertTrue("东叔 CarO 5G" in raw)
        assertTrue("Key With Space!" in raw)

        val redacted = parsed.formatted(redact = true)
        assertFalse("8C:11:22:33:44:55" in redacted)
        assertFalse("东叔 CarO 5G" in redacted)
        assertFalse("Key With Space!" in redacted)
        assertTrue("8C:**:**:**:44:55" in redacted)
        assertTrue("""SSID="<已脱敏>"""" in redacted)
        assertTrue("""密码="<已脱敏>"""" in redacted)
    }

    @Test
    fun bluetoothAwaitDoesNotWaitForSlowHotspotProbe() {
        val coordinator = StartupPreProbeCoordinator(totalTimeoutMillis = 2_000L)
        val hotspotRelease = CountDownLatch(1)
        coordinator.ensureStarted(
            trigger = "启动L1",
            probeBluetooth = { "已验证(8C:11:**:**:**:55)" },
            probeHotspot = {
                hotspotRelease.await(1_500L, TimeUnit.MILLISECONDS)
                "就绪"
            },
        )
        val t0 = System.nanoTime()
        assertTrue(coordinator.awaitBluetoothInFlight(1_000L))
        val waitedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue(waitedMs < 400L, "蓝牙 MAC 等待不应被热点探测阻塞，实际等待=${waitedMs}ms")
        assertTrue(coordinator.isHotspotInFlight)
        hotspotRelease.countDown()
        assertTrue(coordinator.awaitHotspotInFlight(1_000L))
    }
}
