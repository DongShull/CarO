package io.github.dongshull.caro.platform.device

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DeviceProfilePolicyTest {

    @Test
    fun chipIdentityDoesNotAffectBenchmarkTier() {
        val sample = DeviceProfilePolicy.HardwareSample(socModel = "trinket")
        val conservative = DeviceProfilePolicy.classify(sample)
        assertEquals(PerformanceTier.LOW, conservative.tier)
        assertFalse(conservative.allow60Fps)
        assertEquals(conservative, DeviceProfilePolicy.classify(sample.copy(socModel = "sa8155")))
        val measured30 = DeviceProfilePolicy.classify(sample.copy(benchmarkTier = PerformanceTier.MID))
        assertEquals(PerformanceTier.MID, measured30.tier)
        assertFalse(measured30.allow60Fps)
    }

    @Test
    fun highRequiresBenchmarkAndStablePresentation() {
        val measured = DeviceProfilePolicy.HardwareSample(benchmarkTier = PerformanceTier.HIGH)
        val provisional = DeviceProfilePolicy.classify(measured)
        assertEquals(PerformanceTier.MID, provisional.tier)
        assertTrue(provisional.allow60Fps)

        val verified = measured.copy(runtimeCalibration = DeviceProfilePolicy.RuntimeCalibration.VERIFIED_60FPS)
        assertEquals(PerformanceTier.HIGH, DeviceProfilePolicy.classify(verified).tier)
        assertEquals(PerformanceTier.MID, DeviceProfilePolicy.classify(verified.copy(refreshRateHz = 50f)).tier)
        val demoted = DeviceProfilePolicy.classify(
            measured.copy(runtimeCalibration = DeviceProfilePolicy.RuntimeCalibration.DEMOTED_30FPS),
        )
        assertEquals(PerformanceTier.MID, demoted.tier)
        assertFalse(demoted.allow60Fps)
        assertEquals(PerformanceTier.LOW, DeviceProfilePolicy.classify(verified.copy(totalMemBytes = 1L)).tier)
    }

    @Test
    fun missingBenchmarkUsesHardwareAndPreservesPresentationCalibration() {
        val sample = DeviceProfilePolicy.HardwareSample(
            cpuCores = 8, maxCpuFreqKhz = 1_900_000L,
            totalMemBytes = 6 * DeviceProfilePolicy.ONE_GIB_BYTES,
            gpuRenderer = "Adreno (TM) 610", hardware1080pMaxFps = 120,
        )
        val estimated = DeviceProfilePolicy.classify(sample)
        assertEquals(PerformanceTier.MID, estimated.tier)
        assertTrue(estimated.allow60Fps)
        assertFalse(estimated.disableHeavyGpuEffects)

        val calibrated = sample.copy(runtimeCalibration = DeviceProfilePolicy.RuntimeCalibration.VERIFIED_60FPS)
        assertEquals(PerformanceTier.HIGH, DeviceProfilePolicy.classify(calibrated).tier)
        assertEquals(PerformanceTier.HIGH, DeviceProfilePolicy.classify(
            calibrated.copy(benchmarkTier = PerformanceTier.LOW),
        ).tier)
    }

    @Test
    fun manualOverrideTakesHighestPriorityAndSocNamesFormatInChinese() {
        val lowSample = DeviceProfilePolicy.HardwareSample(
            hardware = "rk3228",
            totalMemBytes = 1536L * 1024L * 1024L,
            gpuRenderer = "Mali-400 MP",
        )
        val forcedHigh = DeviceProfilePolicy.classify(lowSample, manualOverride = PerformanceTier.HIGH)
        assertEquals(PerformanceTier.HIGH, forcedHigh.tier)
        assertEquals(DeviceProfilePolicy.ClassificationSource.MANUAL_OVERRIDE, forcedHigh.source)
        assertTrue(forcedHigh.allow60Fps)

        val forcedLow = DeviceProfilePolicy.classify(
            DeviceProfilePolicy.HardwareSample(socModel = "sa8155", totalMemBytes = 8L * DeviceProfilePolicy.ONE_GIB_BYTES),
            manualOverride = PerformanceTier.LOW,
        )
        assertEquals(PerformanceTier.LOW, forcedLow.tier)
        assertEquals(DeviceProfilePolicy.ClassificationSource.MANUAL_OVERRIDE, forcedLow.source)
        assertFalse(forcedLow.allow60Fps)

        assertEquals(
            "高通骁龙 662 / SM6115（trinket，Adreno 610）",
            DeviceProfilePolicy.formatSocDisplayName(
                socModel = "trinket",
                hardware = "qcom",
                gpuRenderer = "Adreno (TM) 610",
                includeGpu = true,
            ),
        )
        assertEquals("高通骁龙 8155", DeviceProfilePolicy.formatSocDisplayName(socModel = "SA8155"))
        assertEquals("瑞芯微 RK3588", DeviceProfilePolicy.formatSocDisplayName(hardware = "rk3588"))
        assertEquals("custom_soc", DeviceProfilePolicy.formatSocDisplayName(socModel = "custom_soc"))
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
