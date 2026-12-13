package io.github.dongshull.caro.platform.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CallMicGainTest {
    @Test
    fun boostsQuietSpeechTowardTargetAndLeavesSilenceAndNoiseAlone() {
        assertEquals(1.0, CallMicGain.gainFor(0, 0.0, 2.5))
        assertEquals(1.0, CallMicGain.gainFor(150, 120.0, 2.5))
        assertEquals(2.5, CallMicGain.gainFor(800, 500.0, 2.5))
        assertEquals(3_277.0 / 2_000.0, CallMicGain.gainFor(5_000, 2_000.0, 2.5))
        assertEquals(1.0, CallMicGain.gainFor(800, 500.0, 1.0))
    }

    @Test
    fun peakLimitTakesPriorityOverRmsForBothPolarities() {
        val samples = shortArrayOf(Short.MIN_VALUE, Short.MAX_VALUE, 100)
        CallMicGain(agcEnabled = true, aecEnabled = true).apply(samples, samples.size)
        assertEquals(-23_170, samples[0].toInt())
        assertTrue(samples[1] in 23_168..23_170)
    }

    @Test
    fun transientLimiterScalesWholeBlockWithoutFlatteningPeak() {
        val gain = CallMicGain(agcEnabled = false, aecEnabled = true)
        repeat(80) { gain.apply(ShortArray(960) { 800 }, 960) }
        val samples = shortArrayOf(30_000, 15_000, -20_000)
        gain.apply(samples, samples.size)
        assertEquals(23_170, samples[0].toInt())
        assertEquals(11_585, samples[1].toInt())
        assertEquals(-15_447, samples[2].toInt())
    }

    @Test
    fun aecUnavailableStillGetsBoundedSoftwareGain() {
        val noAec = CallMicGain(agcEnabled = false, aecEnabled = false)
        assertEquals(1.6, noAec.maxGain)
        repeat(80) { noAec.apply(ShortArray(960) { 800 }, 960) }
        assertTrue(noAec.gain > 1.5, "AEC 不可用也应有限补偿，实际=${noAec.gain}")
        assertEquals(1.0, CallMicGain(agcEnabled = true, aecEnabled = true).maxGain, "HAL AGC 已开时只限幅")
    }

    @Test
    fun gainFallsGraduallySoSpeechOnsetsAreNotSwallowed() {
        val gain = CallMicGain(agcEnabled = false, aecEnabled = true)
        // 安静人声连续多块，增益爬到上限。
        repeat(80) { gain.apply(ShortArray(960) { 800 }, 960) }
        assertEquals(2.5, gain.gain, 0.001)
        // 句间停顿：只降一小步，而不是瞬间掉回 1。
        gain.apply(ShortArray(960), 960)
        assertTrue(gain.gain > 2.4, "停顿一块后增益=${gain.gain}，不应瞬间归 1")
    }

    @Test
    fun measurementsDistinguishNegativeRailFromBipolarClipping() {
        val levels = MicPcmLevels()
        levels.add(shortArrayOf(Short.MIN_VALUE, Short.MIN_VALUE), 2)
        assertEquals(-32_768.0, levels.dc)
        assertEquals(32_768.0, levels.rms)
        assertEquals(levels.min, levels.max)

        levels.reset()
        levels.add(shortArrayOf(Short.MIN_VALUE, Short.MAX_VALUE), 2)
        assertEquals(-0.5, levels.dc)
        assertEquals(-32_768, levels.min)
        assertEquals(32_767, levels.max)
    }
}
