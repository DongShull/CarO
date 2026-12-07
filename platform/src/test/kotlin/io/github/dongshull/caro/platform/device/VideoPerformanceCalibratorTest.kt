package io.github.dongshull.caro.platform.device

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class VideoPerformanceCalibratorTest {

    @Test
    fun verifies60FpsAfterFiveSustainedClean60FpsWindows() {
        val calibrator = VideoPerformanceCalibrator(verifySustainSeconds = 5, demoteSustainSeconds = 10)
        repeat(4) {
            assertNull(
                calibrator.onStats(
                    width = 1920,
                    height = 990,
                    inputFps = 60f,
                    decodedFps = 60f,
                    droppedInWindow = 0,
                    avgDecodeLatencyMs = 7.5f,
                    maxDecodeLatencyMs = 12f,
                    waitingForInput = 0,
                    maxArrivalJitterMs = 8f,
                    panoramaActive = false,
                ),
            )
        }
        val verdict = calibrator.onStats(
            width = 1920,
            height = 990,
            inputFps = 60f,
            decodedFps = 59.5f,
            droppedInWindow = 0,
            avgDecodeLatencyMs = 7.2f,
            maxDecodeLatencyMs = 11f,
            waitingForInput = 0,
            maxArrivalJitterMs = 8f,
            panoramaActive = false,
        )
        assertNotNull(verdict)
        assertEquals(DeviceProfilePolicy.RuntimeCalibration.VERIFIED_60FPS, verdict.calibration)

        // 同一结论不重复触发落盘
        assertNull(
            calibrator.onStats(
                width = 1920,
                height = 990,
                inputFps = 60f,
                decodedFps = 60f,
                droppedInWindow = 0,
                avgDecodeLatencyMs = 7.0f,
                maxDecodeLatencyMs = 11f,
                waitingForInput = 0,
                maxArrivalJitterMs = 8f,
                panoramaActive = false,
            ),
        )
    }

    @Test
    fun verifies60FpsHeadroomFromLowLatency30FpsDecode() {
        val calibrator = VideoPerformanceCalibrator(verifySustainSeconds = 5, demoteSustainSeconds = 10)
        var lastVerdict: VideoPerformanceCalibrator.Verdict? = null
        repeat(5) {
            lastVerdict = calibrator.onStats(
                width = 1920,
                height = 1080,
                inputFps = 30f,
                decodedFps = 30f,
                droppedInWindow = 0,
                avgDecodeLatencyMs = 6.4f,
                maxDecodeLatencyMs = 12.0f,
                waitingForInput = 0,
                maxArrivalJitterMs = 10f,
                panoramaActive = false,
            )
        }
        assertNotNull(lastVerdict)
        assertEquals(DeviceProfilePolicy.RuntimeCalibration.VERIFIED_60FPS, lastVerdict?.calibration)

        // 解码延迟过高（>12.5ms）的 30fps 绝不误判具备 60fps 余量
        calibrator.reset()
        repeat(8) {
            assertNull(
                calibrator.onStats(
                    width = 1920,
                    height = 1080,
                    inputFps = 30f,
                    decodedFps = 30f,
                    droppedInWindow = 0,
                    avgDecodeLatencyMs = 18.0f,
                    maxDecodeLatencyMs = 28.0f,
                    waitingForInput = 0,
                    maxArrivalJitterMs = 10f,
                    panoramaActive = false,
                ),
            )
        }
    }

    @Test
    fun demotesOnlyOnSustainedCleanNetworkDecodeOverload() {
        val calibrator = VideoPerformanceCalibrator(verifySustainSeconds = 5, demoteSustainSeconds = 6)

        // 网络高抖动导致的丢帧不能怪罪车机解码器
        repeat(10) {
            assertNull(
                calibrator.onStats(
                    width = 1920,
                    height = 1080,
                    inputFps = 55f,
                    decodedFps = 40f,
                    droppedInWindow = 12,
                    avgDecodeLatencyMs = 25f,
                    maxDecodeLatencyMs = 40f,
                    waitingForInput = 2,
                    maxArrivalJitterMs = 180f,
                    panoramaActive = false,
                ),
            )
        }

        // AVM 全景激活期间不误触发降级
        repeat(10) {
            assertNull(
                calibrator.onStats(
                    width = 1920,
                    height = 1080,
                    inputFps = 55f,
                    decodedFps = 38f,
                    droppedInWindow = 15,
                    avgDecodeLatencyMs = 32f,
                    maxDecodeLatencyMs = 45f,
                    waitingForInput = 3,
                    maxArrivalJitterMs = 15f,
                    panoramaActive = true,
                ),
            )
        }

        // 网络干净 + 非全景下连续 6 秒 60fps 高丢帧 -> 触发保护回落 30fps
        var demote: VideoPerformanceCalibrator.Verdict? = null
        repeat(6) {
            demote = calibrator.onStats(
                width = 1920,
                height = 1080,
                inputFps = 58f,
                decodedFps = 42f,
                droppedInWindow = 14,
                avgDecodeLatencyMs = 28f,
                maxDecodeLatencyMs = 42f,
                waitingForInput = 2,
                maxArrivalJitterMs = 12f,
                panoramaActive = false,
            )
        }
        assertNotNull(demote)
        assertEquals(DeviceProfilePolicy.RuntimeCalibration.DEMOTED_30FPS, demote?.calibration)
    }
}
