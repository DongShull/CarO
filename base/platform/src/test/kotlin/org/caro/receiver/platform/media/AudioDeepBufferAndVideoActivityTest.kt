package org.caro.receiver.platform.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 媒体深缓冲软化丢弃、运行时阈值平滑切换与视频活跃度滞回判定单测。 */
class AudioDeepBufferAndVideoActivityTest {
    @Test fun mediaFloodKeepsDrainingAndBoundsDropReports() {
        var now = 0L
        val q = AudioJitterQueue(10, 20, 100, burstSettleMillis = 60,
            steadyTrimEnabled = false, softOverflowDrop = AudioUsage.MEDIA.softOverflow()) { now }
        val gate = DropReportGate()
        repeat(10) { q.offer(ByteArray(10), 10) }
        var reports = 0
        repeat(15) {
            q.offer(ByteArray(10), 10)
            if (gate.accept(q.droppedFrames, 100, now)) reports++
            now += 50_000_000
            if (it > 0) assertFalse(q.isBurstSettling)
        }
        assertEquals(2, reports)
        assertEquals(10, q.take(0)?.frames)
    }

    @Test fun navigationOverflowKeepsAllButExcess() {
        val q = AudioJitterQueue(10, 20, 100, softOverflowDrop = AudioUsage.NAVIGATION.softOverflow())
        repeat(11) { q.offer(ByteArray(10), 10) }
        assertEquals(10L, q.droppedFrames)
        assertEquals(100L, q.bufferedFrames)
    }


    @Test
    fun firstPacketAfterLoweringMediaCeilingDoesNotDiscardBacklog() {
        val queue = AudioJitterQueue(100, 300, 9000, softOverflowDrop = true)
        repeat(40) { queue.offer(ByteArray(400), frames = 100) }
        queue.updateThresholds(320, 480, 2000)
        assertEquals(0L, queue.offer(ByteArray(400), frames = 100))
        assertEquals(4100L, queue.bufferedFrames)
    }

    @Test
    fun softOverflowDropsOnlyMinimumExcessAndUpdateThresholdsPreservesBufferedAudio() {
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
            totalDropped += queue.offer(ByteArray(400), frames = 100)
        }
        // 软化模式只丢弃超限的 200 帧压回 1000 帧，绝不一口气砍回 targetFrames(800)。
        assertEquals(200L, totalDropped)
        assertEquals(1_000L, queue.bufferedFrames)

        // 运行时从深缓冲切回较小同步上限（如 9000ms -> 2000ms）：不立即丢弃既有音频，交由自然播放/追赶消化。
        queue.updateThresholds(start = 320, target = 480, max = 600)
        assertEquals(320, queue.startFrames)
        assertEquals(480, queue.targetFrames)
        assertEquals(600, queue.maxFrames)
        assertEquals(1_000L, queue.bufferedFrames)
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
    }

    @Test
    fun justBelowNewCeilingStillGetsTransitionWindowAndReportsLargestDrop() {
        var now = 0L
        val queue = AudioJitterQueue(100, 300, 9000, softOverflowDrop = true) { now }
        repeat(23) { queue.offer(ByteArray(400), 100) }
        queue.updateThresholds(320, 480, 2380)
        repeat(10) { assertEquals(0L, queue.offer(ByteArray(400), 100)) }
        now = 3_000_000_000L
        assertEquals(0L, queue.offer(ByteArray(400), 100))
        repeat(11) { queue.take(0) }
        assertEquals(100L, queue.offer(ByteArray(400), 100))
        assertEquals(100L, queue.largestDropFrames)
    }
}
