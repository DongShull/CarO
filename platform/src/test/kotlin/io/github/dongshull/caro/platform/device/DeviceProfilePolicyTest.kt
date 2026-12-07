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
        assertTrue(msm8953.allow60Fps)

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
        assertFalse(rk3228.allow60Fps)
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
    fun midWhitelistCalibratesSnapdragon662TrinketToHighAndProtectsReal30FpsCaps() {
        // 实车复现：比亚迪 DiLink 3.0 骁龙 662（trinket），8核 2016MHz、7.4G 内存、Adreno 610、1080p 硬解、60Hz 屏
        val dilink662 = DeviceProfilePolicy.classify(
            DeviceProfilePolicy.HardwareSample(
                socModel = "trinket",
                hardware = "qcom",
                cpuCores = 8,
                maxCpuFreqKhz = 2_016_000L,
                bigCoreCount = 4,
                totalMemBytes = 7_945_000_000L, // ~7.4 GiB
                gpuRenderer = "Adreno (TM) 610",
                hasHardware1080pAvc = true,
                hasHardware1080p60Avc = true,
                hardware1080pMaxFps = 60,
                screenWidthPx = 1920,
                screenHeightPx = 990,
                refreshRateHz = 60f,
            ),
        )
        assertEquals(PerformanceTier.HIGH, dilink662.tier)
        assertEquals(DeviceProfilePolicy.ClassificationSource.HARDWARE_CALIBRATED, dilink662.source)
        assertTrue(dilink662.allow60Fps)
        assertEquals(93, dilink662.score)

        // 即使某 ROM 未上报 areSizeAndRateSupported(1080p60)，静态硬件证据（7.4G + 1080p硬解 + 60Hz + 非弱GPU + 93分）仍应校准升档 HIGH
        val dilink662NoRateFlag = DeviceProfilePolicy.classify(
            DeviceProfilePolicy.HardwareSample(
                socModel = "trinket",
                cpuCores = 8,
                maxCpuFreqKhz = 2_016_000L,
                totalMemBytes = 7_945_000_000L,
                gpuRenderer = "Adreno (TM) 610",
                hasHardware1080pAvc = true,
                hasHardware1080p60Avc = false,
                hardware1080pMaxFps = 0,
                screenWidthPx = 1920,
                screenHeightPx = 990,
                refreshRateHz = 60f,
            ),
        )
        assertEquals(PerformanceTier.HIGH, dilink662NoRateFlag.tier)
        assertEquals(DeviceProfilePolicy.ClassificationSource.HARDWARE_CALIBRATED, dilink662NoRateFlag.source)
        assertTrue(dilink662NoRateFlag.allow60Fps)

        // 若某台 3GB 中配车机硬件解码器明确上限仅 30fps，MID 档保守封顶 30fps
        val midCodec30Only = DeviceProfilePolicy.classify(
            DeviceProfilePolicy.HardwareSample(
                hardware = "mt8666",
                cpuCores = 4,
                maxCpuFreqKhz = 1_500_000L,
                totalMemBytes = 3L * DeviceProfilePolicy.ONE_GIB_BYTES,
                hasHardware1080pAvc = true,
                hasHardware1080p60Avc = false,
                hardware1080pMaxFps = 30,
                refreshRateHz = 60f,
            ),
        )
        assertEquals(PerformanceTier.MID, midCodec30Only.tier)
        assertFalse(midCodec30Only.allow60Fps)

        // 真实投屏实测 60fps 过载降级：即使原本可升档，也保护上限 30fps
        val demoted = DeviceProfilePolicy.classify(
            DeviceProfilePolicy.HardwareSample(
                socModel = "trinket",
                cpuCores = 8,
                maxCpuFreqKhz = 2_016_000L,
                totalMemBytes = 7_945_000_000L,
                gpuRenderer = "Adreno (TM) 610",
                hasHardware1080pAvc = true,
                hasHardware1080p60Avc = true,
                refreshRateHz = 60f,
                runtimeCalibration = DeviceProfilePolicy.RuntimeCalibration.DEMOTED_30FPS,
            ),
        )
        assertEquals(PerformanceTier.MID, demoted.tier)
        assertEquals(DeviceProfilePolicy.ClassificationSource.RUNTIME_CALIBRATED, demoted.source)
        assertFalse(demoted.allow60Fps)

        // 真实投屏实测 60fps 零压力：4GB 中配白名单机也可由实测校准升档 HIGH
        val verified60 = DeviceProfilePolicy.classify(
            DeviceProfilePolicy.HardwareSample(
                hardware = "msm8953",
                cpuCores = 4,
                maxCpuFreqKhz = 1_800_000L,
                totalMemBytes = 4L * DeviceProfilePolicy.ONE_GIB_BYTES,
                gpuRenderer = "Adreno (TM) 506",
                hasHardware1080pAvc = true,
                runtimeCalibration = DeviceProfilePolicy.RuntimeCalibration.VERIFIED_60FPS,
            ),
        )
        assertEquals(PerformanceTier.HIGH, verified60.tier)
        assertEquals(DeviceProfilePolicy.ClassificationSource.RUNTIME_CALIBRATED, verified60.source)
        assertTrue(verified60.allow60Fps)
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
