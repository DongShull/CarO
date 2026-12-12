package io.github.dongshull.caro.platform.device

import io.github.dongshull.caro.platform.device.DeviceProfilePolicy.RuntimeCalibration
import io.github.dongshull.caro.platform.media.VideoStats
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class VideoPerformanceCalibratorTest {
    private fun sample(input: Float, rendered: Float, replaced: Int = 0) = VideoStats(
        windowMs = 1000, inputFps = input, decodedFps = input, renderedFps = rendered,
        dropped = 0, avgDecodeLatencyMs = 5f, maxDecodeLatencyMs = 8f, pendingFrames = 0,
        totalInput = 60, totalDecoded = 60, totalDropped = 0, width = 1920, height = 990,
        codecName = "decoder", waitingForKeyFrame = false, replaced = replaced,
        avgDecodeToLatchMs = 8f, maxDecodeToLatchMs = 13f, maxArrivalJitterMs = 15f,
    )

    @Test
    fun demotionUsesPresentationAndRequiresCooldownBeforeRecovery() {
        val calibrator = VideoPerformanceCalibrator(verifySustainSeconds = 2, demoteSustainSeconds = 2)
        fun stats(sample: VideoStats, now: Long) =
            calibrator.onStats(sample, 60, false, true, now, RuntimeCalibration.NONE)?.calibration
        assertNull(stats(sample(60f, 50f), 1000))
        assertEquals(RuntimeCalibration.DEMOTED_30FPS, stats(sample(60f, 58f, replaced = 8), 2000))
        assertNull(stats(sample(30f, 30f), 3000))
        assertNull(stats(sample(30f, 30f), 62_000))
        assertEquals(RuntimeCalibration.NONE, stats(sample(30f, 30f), 63_000))
        assertNull(stats(sample(60f, 58f), 64_000))
        assertEquals(RuntimeCalibration.VERIFIED_60FPS, stats(sample(60f, 58f), 65_000))
    }

    @Test
    fun repeatedDemotionsStretchRecoveryCooldown() {
        val calibrator = VideoPerformanceCalibrator(verifySustainSeconds = 1, demoteSustainSeconds = 1)
        fun verdict(stats: VideoStats, now: Long, previous: RuntimeCalibration) =
            calibrator.onStats(stats, 60, false, true, now, previous)?.calibration

        assertEquals(RuntimeCalibration.DEMOTED_30FPS, verdict(sample(60f, 58f, replaced = 8), 1_000, RuntimeCalibration.NONE))
        // 第一次降档后 60s 允许 30fps 试跑恢复。
        assertEquals(RuntimeCalibration.NONE, verdict(sample(30f, 30f), 61_000, RuntimeCalibration.DEMOTED_30FPS))
        // 第二次降档：冷却拉长到 120s，60s 时不能恢复，120s 后才能。
        assertEquals(RuntimeCalibration.DEMOTED_30FPS, verdict(sample(60f, 58f, replaced = 8), 62_000, RuntimeCalibration.NONE))
        assertNull(verdict(sample(30f, 30f), 122_000, RuntimeCalibration.DEMOTED_30FPS))
        assertEquals(RuntimeCalibration.NONE, verdict(sample(30f, 30f), 182_100, RuntimeCalibration.DEMOTED_30FPS))
    }

    @Test
    fun manualModeCannotBeDemotedAndMissingRenderCallbacksCannotPromote() {
        val calibrator = VideoPerformanceCalibrator(verifySustainSeconds = 1, demoteSustainSeconds = 1)
        assertNull(calibrator.onStats(sample(60f, 34f), 60, false, false, 1000, RuntimeCalibration.NONE))
        assertNull(calibrator.onStats(sample(60f, -1f), 60, false, true, 2000, RuntimeCalibration.NONE))
    }
}
