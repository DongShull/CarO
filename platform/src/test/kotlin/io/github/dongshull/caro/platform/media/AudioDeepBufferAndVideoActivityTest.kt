package io.github.dongshull.caro.platform.media

import io.github.dongshull.caro.platform.device.PerformanceTier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 媒体深缓冲软化丢弃、运行时阈值切换与视频活跃度滞回判定单测。 */
class AudioDeepBufferAndVideoActivityTest {

    @Test
    fun softOverflowAndLowerThresholdDropOldestWholeChunks() {
        val queue = AudioJitterQueue(
            startFrames = 480,
            targetFrames = 800,
            maxFrames = 1_000,
            steadyTrimEnabled = false,
            softOverflowDrop = true,
        )
        // 连续入队 12 块各 100 帧（共 1200 帧，超出上限 1000 帧 200 帧）。
        var totalDropped = 0L
        repeat(12) {
            totalDropped += queue.offer(byteArrayOf(it.toByte()), frames = 100)
        }
        // 软化模式只丢弃超限的 200 帧压回 1000 帧，绝不一口气砍回 targetFrames(800)。
        assertEquals(200L, totalDropped)
        assertEquals(1_000L, queue.bufferedFrames)

        // 切换时只丢弃超出新上限的最旧数据，保留最新的六块。
        queue.updateThresholds(start = 320, target = 480, max = 600)
        assertEquals(320, queue.startFrames)
        assertEquals(480, queue.targetFrames)
        assertEquals(600, queue.maxFrames)
        assertEquals(600L, queue.bufferedFrames)
        assertEquals(600L, queue.droppedFrames)
        assertEquals(6, queue.take(0)?.data?.single()?.toInt())
        assertEquals(0L, queue.offer(ByteArray(400), frames = 100))
        assertEquals(100L, queue.offer(ByteArray(400), frames = 100))
    }

    @Test
    fun syncQueueTrimsOnlySustainedExcessInSmallSteps() {
        var now = 0L
        val tuning = AudioTuning.forTier(PerformanceTier.LOW)
        val queue = AudioJitterQueue(
            startFrames = 420,
            targetFrames = 640,
            maxFrames = 2_800,
            trimHoldMillis = tuning.trimHoldMillis.toLong(),
            trimSpacingMillis = 200,
            trimStepFrames = 20,
            steadyTrimEnabled = false,
            excessTrimFrames = tuning.excessTrimMillis,
            clockNanos = { now },
        )
        repeat(100) { queue.offer(byteArrayOf(it.toByte()), frames = 10) }
        assertEquals(0, queue.take(0)?.data?.single()?.toInt())
        now = 499_000_000L
        assertEquals(1, queue.take(0)?.data?.single()?.toInt())
        assertEquals(0L, queue.trimmedFrames)
        now = 500_000_000L
        assertEquals(2, queue.take(0)?.data?.single()?.toInt())
        assertEquals(20L, queue.trimmedFrames)
        assertEquals(5, queue.take(0)?.data?.single()?.toInt())
        assertEquals(20L, queue.trimmedFrames)
        assertEquals(0L, queue.droppedFrames)
        assertEquals(1.0, tuning.catchUpRateFor(AudioUsage.MEDIA, 1_000, 200))
        assertTrue(tuning.catchUpRateFor(AudioUsage.MEDIA, 1_000, 201) > 1.0)
        assertNull(AudioTuning.forTier(PerformanceTier.LOW, audioOnly = true).excessTrimMillis)
    }

    @Test
    fun updateThresholdsPreservesAboveSinceWhileStillAboveWatermark() {
        var now = 0L
        val queue = AudioJitterQueue(
            startFrames = 400,
            targetFrames = 600,
            maxFrames = 2_000,
            trimHoldMillis = 500,
            trimSpacingMillis = 100,
            trimStepFrames = 20,
            steadyTrimEnabled = false,
            excessTrimFrames = 200,
            clockNanos = { now },
        )
        repeat(100) { queue.offer(byteArrayOf(it.toByte()), frames = 10) }
        // 首次 take 后 buffered=990 > 600+200，开始记录 aboveSince=0。
        assertEquals(0, queue.take(0)?.data?.single()?.toInt())
        now = 300_000_000L
        // 期间反复动态调参（仍满足 buffered > target+excessTrim），不应把 aboveSince 清零推迟削峰。
        queue.updateThresholds(start = 400, target = 600, max = 1_800, excessTrim = 200)
        now = 500_000_000L
        assertEquals(1, queue.take(0)?.data?.single()?.toInt())
        assertEquals(20L, queue.trimmedFrames, "持续高于削峰水位期间调参不应重置 aboveSince 计时")
    }

    @Test
    fun audioOnlyDeepTuningCatchesUpOnlyAboveThreeSecondsUpToOnePointOneX() {
        val deep = AudioTuning(
            startMillis = 480,
            targetMillis = 800,
            maxMillis = 9_000,
            trackMillis = 200,
            startWindowMillis = 0,
            trimHoldMillis = 600_000,
            catchUpToleranceMillis = 2_200,
            lowLatency = false,
            maxCatchUpRate = 1.10,
        )
        val sr = 48_000
        // target(800ms) + 2200ms = 3000ms：超出 target 2000ms 时（总积压 2800ms）仍保持 1.0x 原速。
        assertEquals(1.0, deep.catchUpRateFor(AudioUsage.MEDIA, sr, AudioTuning.framesFor(sr, 2_000).toLong()))
        // 超出 target 2400ms（总积压 3200ms，高出容差 200ms）时加速至 1.10x 并受限于 maxCatchUpRate。
        assertEquals(1.10, deep.catchUpRateFor(AudioUsage.MEDIA, sr, AudioTuning.framesFor(sr, 2_400).toLong()))
        assertEquals(1.10, deep.catchUpRateFor(AudioUsage.MEDIA, sr, AudioTuning.framesFor(sr, 5_000).toLong()))
    }

    @Test
    fun videoActivityDetectorUsesHysteresisAndImmediatePause() {
        val detector = VideoActivityDetector(initialActive = true)
        assertTrue(detector.active)

        // 连续 4 秒低帧率不切，第 5 秒切至纯听歌深缓冲（false）。
        repeat(4) { assertNull(detector.onStats(1.0f)) }
        assertEquals(false, detector.onStats(0.0f))
        assertFalse(detector.active)

        // 中间滞回区间（6fps）不误切。
        repeat(5) { assertNull(detector.onStats(6.0f)) }
        assertFalse(detector.active)

        // 连续 2 秒高帧率（>=12fps）切回音画同步（true）。
        assertNull(detector.onStats(24.0f))
        assertEquals(true, detector.onStats(30.0f))
        assertTrue(detector.active)

        // 投屏暂停立即切深缓冲，重复暂停返回 null。
        assertEquals(false, detector.onPaused())
        assertNull(detector.onPaused())
    }

    @Test
    fun threadBoostSeparatesTopTierFromSecondaryTier() {
        assertTrue(ThreadBoost.isTopTierLabel("CarO-VideoDecoder"))
        assertTrue(ThreadBoost.isTopTierLabel("CarO-AudioPlayer-media"))
        assertTrue(ThreadBoost.isTopTierLabel("caro-usb-rx"))
        assertTrue(ThreadBoost.isTopTierLabel("socket-VIDEO"))
        assertFalse(ThreadBoost.isTopTierLabel("caro-usb-tx"))
        assertFalse(ThreadBoost.isTopTierLabel("socket-KEEPALIVE"))
        assertFalse(ThreadBoost.isTopTierLabel("socket-DMSDP_CONTROL"))
        assertFalse(ThreadBoost.isTopTierLabel("CarO-MicCapture"))
        // 精确白名单不再把含无关子串的杂项线程误判为高优
        assertFalse(ThreadBoost.isTopTierLabel("CarO-LogVideoHelper"))
    }

    @Test
    fun threadBoostRespectsLowTierVideoOnlyConstraint() {
        // LOW 档仅允许视频解码线程提权，避免低配车机 CPU 饥饿
        assertEquals(2, ThreadBoost.boostLevelFor("CarO-VideoDecoder", PerformanceTier.LOW))
        assertEquals(0, ThreadBoost.boostLevelFor("CarO-AudioPlayer-media", PerformanceTier.LOW))
        assertEquals(0, ThreadBoost.boostLevelFor("socket-KEEPALIVE", PerformanceTier.LOW))

        // MID / HIGH 档启用两级分层提权
        assertEquals(2, ThreadBoost.boostLevelFor("CarO-VideoDecoder", PerformanceTier.MID))
        assertEquals(2, ThreadBoost.boostLevelFor("CarO-AudioPlayer-media", PerformanceTier.MID))
        assertEquals(1, ThreadBoost.boostLevelFor("socket-KEEPALIVE", PerformanceTier.MID))
        assertEquals(1, ThreadBoost.boostLevelFor("CarO-MicCapture", PerformanceTier.HIGH))
    }

    @Test
    fun audioTuningForTierEnforcesLowCapAndMemoryTrim() {
        val lowVideo = AudioTuning.forTier(PerformanceTier.LOW, audioOnly = false)
        assertEquals(420, lowVideo.startMillis)
        assertEquals(640, lowVideo.targetMillis)
        assertEquals(2_800, lowVideo.maxMillis)

        // LOW 档纯音频深缓冲硬封顶 5,500ms（避免切回视频时积压过长整段丢弃）
        val lowAudioOnly = AudioTuning.forTier(PerformanceTier.LOW, audioOnly = true)
        assertTrue(lowAudioOnly.maxMillis <= 5_500)

        // 内存紧张时（memoryTrimmed=true）上限平滑收紧且不低于 target+600ms
        val highTrimmed = AudioTuning.forTier(PerformanceTier.HIGH, audioOnly = true, memoryTrimmed = true)
        assertTrue(highTrimmed.maxMillis < AudioTuning.forTier(PerformanceTier.HIGH, audioOnly = true).maxMillis)
        assertTrue(highTrimmed.maxMillis >= highTrimmed.targetMillis + 600)
    }

    @Test
    fun wiredVideoAudioTargetDropsWirelessPlayoutBuffer() {
        val wirelessHigh = AudioTuning.forTier(PerformanceTier.HIGH, wireless = true)
        val wiredHigh = AudioTuning.forTier(PerformanceTier.HIGH, wireless = false)
        assertEquals(380, wirelessHigh.targetMillis)
        assertEquals(120, wiredHigh.targetMillis, "有线没有 310ms 视频缓冲，音频目标要跟着减")
        assertTrue(wiredHigh.startMillis <= wiredHigh.targetMillis)
        assertEquals(330, AudioTuning.forTier(PerformanceTier.LOW, wireless = false).targetMillis)
    }
}
