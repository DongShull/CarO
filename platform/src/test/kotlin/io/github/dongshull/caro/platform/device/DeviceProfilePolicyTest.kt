package io.github.dongshull.caro.platform.device

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DeviceProfilePolicyTest {

    @Test
    fun whitelistClassifiesKnownChipsAndEnforces2GbRamFloor() {
        val sdm660 = DeviceProfilePolicy.classify(
            DeviceProfilePolicy.HardwareSample(
                socModel = "SDM660",
                cpuCores = 8,
                maxCpuFreqKhz = 2_200_000L,
                totalMemBytes = 4L * DeviceProfilePolicy.ONE_GIB_BYTES,
                gpuRenderer = "Adreno (TM) 512",
                hasHardware1080pAvc = true,
            ),
        )
        assertEquals(PerformanceTier.HIGH, sdm660.tier)
        assertEquals(DeviceProfilePolicy.ClassificationSource.WHITELIST, sdm660.source)
        assertFalse(sdm660.disableHeavyGpuEffects)

        val msm8953 = DeviceProfilePolicy.classify(
            DeviceProfilePolicy.HardwareSample(
                hardware = "msm8953",
                cpuCores = 8,
                maxCpuFreqKhz = 2_016_000L,
                totalMemBytes = 3L * DeviceProfilePolicy.ONE_GIB_BYTES,
                gpuRenderer = "Adreno (TM) 506",
            ),
        )
        assertEquals(PerformanceTier.MID, msm8953.tier)

        val rk3228 = DeviceProfilePolicy.classify(
            DeviceProfilePolicy.HardwareSample(
                hardware = "rk3228",
                cpuCores = 4,
                maxCpuFreqKhz = 1_200_000L,
                totalMemBytes = 2L * DeviceProfilePolicy.ONE_GIB_BYTES,
                gpuRenderer = "Mali-400 MP",
            ),
        )
        assertEquals(PerformanceTier.LOW, rk3228.tier)
        assertTrue(rk3228.disableHeavyGpuEffects)

        // 即使白名单命中高配芯片，总内存不足 2GB 仍强制走 LOW
        val lowRamFakeHigh = DeviceProfilePolicy.classify(
            DeviceProfilePolicy.HardwareSample(
                socModel = "SDM660",
                totalMemBytes = 1536L * 1024L * 1024L,
            ),
        )
        assertEquals(PerformanceTier.LOW, lowRamFakeHigh.tier)
        assertEquals(DeviceProfilePolicy.ClassificationSource.RAM_FLOOR_CAP, lowRamFakeHigh.source)
    }

    @Test
    fun heuristicFallbackNeverDefaultsUnknownChipToHigh() {
        val unknownMid = DeviceProfilePolicy.classify(
            DeviceProfilePolicy.HardwareSample(
                hardware = "custom_car_rom_xyz",
                cpuCores = 4,
                maxCpuFreqKhz = 1_600_000L,
                totalMemBytes = 3L * DeviceProfilePolicy.ONE_GIB_BYTES,
                hasHardware1080pAvc = true,
            ),
        )
        assertEquals(PerformanceTier.MID, unknownMid.tier)
        assertEquals(DeviceProfilePolicy.ClassificationSource.HEURISTIC, unknownMid.source)

        val unknownNo1080p = DeviceProfilePolicy.classify(
            DeviceProfilePolicy.HardwareSample(
                hardware = "custom_box",
                cpuCores = 4,
                maxCpuFreqKhz = 1_500_000L,
                totalMemBytes = 2L * DeviceProfilePolicy.ONE_GIB_BYTES,
                hasHardware1080pAvc = false,
            ),
        )
        assertEquals(PerformanceTier.LOW, unknownNo1080p.tier)

        val unknownStrong = DeviceProfilePolicy.classify(
            DeviceProfilePolicy.HardwareSample(
                hardware = "custom_flagship_soc",
                cpuCores = 8,
                maxCpuFreqKhz = 2_400_000L,
                totalMemBytes = 6L * DeviceProfilePolicy.ONE_GIB_BYTES,
                hasHardware1080pAvc = true,
            ),
        )
        assertEquals(PerformanceTier.HIGH, unknownStrong.tier)
    }

    @Test
    fun gpuGateAndMacMaskingWorkCorrectly() {
        assertTrue(DeviceProfilePolicy.isWeakGpu("Adreno (TM) 405"))
        assertTrue(DeviceProfilePolicy.isWeakGpu("Mali-450 MP"))
        assertFalse(DeviceProfilePolicy.isWeakGpu("Adreno (TM) 610"))
        assertEquals("AA:BB:••:••:EE:FF", DeviceProfilePolicy.maskMac("AA:BB:CC:DD:EE:FF"))
    }

    @Test
    fun dynamicTierControllerDropsImmediatelyAndRecoversWithHysteresis() {
        val ctrl = DynamicTierController(hardwareTier = PerformanceTier.HIGH, recoveryHoldMs = 30_000L)
        assertEquals(PerformanceTier.HIGH, ctrl.effectiveTier)

        // 严重内存压力立即直降到 LOW
        val drop = ctrl.onMemoryTrim(DynamicTierController.TRIM_RUNNING_CRITICAL, nowMs = 10_000L)
        assertTrue(drop.changed)
        assertEquals(PerformanceTier.LOW, ctrl.effectiveTier)
        assertTrue(ctrl.memoryPressureTrimmed)

        // 冷却期内绝不回升（滞回防抖）
        assertFalse(ctrl.onMemoryHealthy(nowMs = 25_000L).changed)
        assertEquals(PerformanceTier.LOW, ctrl.effectiveTier)

        // 冷却期过后首次健康检测开始累计窗口
        assertFalse(ctrl.onMemoryHealthy(nowMs = 45_000L).changed)
        assertEquals(PerformanceTier.LOW, ctrl.effectiveTier)

        // 满 30s 连续稳定后先缓升 1 档到 MID（绝不一步跳到 HIGH）
        val step1 = ctrl.onMemoryHealthy(nowMs = 75_000L)
        assertTrue(step1.changed)
        assertEquals(PerformanceTier.MID, ctrl.effectiveTier)
        assertTrue(ctrl.memoryPressureTrimmed)

        // 再满 30s 稳定才回到 HIGH 并解除内存收紧
        val step2 = ctrl.onMemoryHealthy(nowMs = 105_000L)
        assertTrue(step2.changed)
        assertEquals(PerformanceTier.HIGH, ctrl.effectiveTier)
        assertFalse(ctrl.memoryPressureTrimmed)
    }
}
