package org.caro.receiver.platform.media

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 导航增益：分贝换算、按 16 位小端采样放大、超范围夹住，以及它只作用于导航那一路。 */
class PcmGainTest {
    @Test fun callOverflowAndNearFullScale() {
        assertTrue(AudioUsage.CALL.softOverflow())
        assertTrue(!AudioUsage.RINGTONE.softOverflow())
        assertTrue(micGain(32000, 2f, true) < 1f)
        assertTrue(micGain(32000, 1f, false) < 1f)
    }

    @Test fun micWithoutEcho() {
        assertEquals(1f, micGain(100, 8f, echo = false))
        assertEquals(1f, micGain(100, 8f, echo = true, fallback = true))
        assertEquals(2f, micGain(100, 8f, echo = true, fallback = false))
    }
    @Test fun hardwareGainStillLimited() {
        for (echo in listOf(true, false)) {
            val bytes = pcm(-32768)
            PcmGain.apply(bytes, 0, 2, micGain(32768, 1f, echo), bytes)
            assertContentEquals(pcm(-16384), bytes)
        }
    }
    @Test fun echoSuppressionDucksFarEndEchoAndAllowsBargeIn() {
        // 远端静默时全双工透传
        assertEquals(1f, echoSuppressionScale(rawPeak = 1000, farEndPeak = 100, echoActive = true, fallback = false))
        // 远端在说话且麦克风只有残留回声时强抑制
        assertEquals(0.10f, echoSuppressionScale(rawPeak = 1500, farEndPeak = 8000, echoActive = true, fallback = false))
        assertEquals(0.04f, echoSuppressionScale(rawPeak = 1500, farEndPeak = 8000, echoActive = false, fallback = false))
        assertEquals(0.04f, echoSuppressionScale(rawPeak = 1500, farEndPeak = 8000, echoActive = true, fallback = true))
        // 车内人声大声插话超过双讲门槛时恢复 1.0
        assertEquals(1f, echoSuppressionScale(rawPeak = 6000, farEndPeak = 8000, echoActive = true, fallback = false))
        assertEquals(1f, echoSuppressionScale(rawPeak = 9000, farEndPeak = 8000, echoActive = false, fallback = true))
        // 通话强回声门控：即使麦克风被回声顶满（32768）也不放行，远端静默时仍透传
        assertEquals(0f, echoSuppressionScale(rawPeak = 32768, farEndPeak = 8000, echoActive = true, fallback = false, strictCall = true))
        assertEquals(0f, echoSuppressionScale(rawPeak = 6000, farEndPeak = 8000, echoActive = true, fallback = false, strictCall = true))
        assertEquals(1f, echoSuppressionScale(rawPeak = 32768, farEndPeak = 100, echoActive = true, fallback = false, strictCall = true))
    }

    private fun pcm(vararg samples: Int): ByteArray {
        val out = ByteArray(samples.size * 2)
        for ((i, sample) in samples.withIndex()) {
            out[i * 2] = (sample and 0xFF).toByte()
            out[i * 2 + 1] = ((sample shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun sampleAt(bytes: ByteArray, index: Int): Int =
        ((bytes[index * 2 + 1].toInt() shl 8) or (bytes[index * 2].toInt() and 0xFF)).toShort().toInt()

    @Test
    fun decibelsBecomeLinearFactors() {
        assertEquals(1f, PcmGain.linear(0))
        assertEquals(1.9953f, PcmGain.linear(6), 0.001f, "6dB 约 2 倍")
        assertEquals(3.9811f, PcmGain.linear(12), 0.001f, "12dB 约 4 倍")
        assertEquals(10f, PcmGain.linear(20), 0.001f)
    }

    @Test
    fun gainScalesEverySample() {
        val src = pcm(1000, -2000, 0, 7)
        val dst = ByteArray(src.size)
        PcmGain.apply(src, 0, src.size, 2f, dst)
        assertEquals(2000, sampleAt(dst, 0))
        assertEquals(-4000, sampleAt(dst, 1))
        assertEquals(0, sampleAt(dst, 2))
        assertEquals(14, sampleAt(dst, 3))
    }

    @Test
    fun samplesBeyondSixteenBitsAreClamped() {
        val src = pcm(30_000, -30_000)
        val dst = ByteArray(src.size)
        PcmGain.apply(src, 0, src.size, 2f, dst)
        assertEquals(PcmGain.MAX, sampleAt(dst, 0))
        assertEquals(PcmGain.MIN, sampleAt(dst, 1))
    }

    @Test
    fun unityGainCopiesTheBlock() {
        val src = pcm(123, -456, 789)
        val dst = ByteArray(src.size)
        PcmGain.apply(src, 0, src.size, 1f, dst)
        assertContentEquals(src, dst)
    }

    @Test
    fun offsetAndTrailingOddByteAreHandled() {
        val src = byteArrayOf(9, 9) + pcm(1000, 2000) + byteArrayOf(0x7F)
        val dst = ByteArray(5)
        PcmGain.apply(src, 2, 5, 2f, dst)
        assertEquals(2000, sampleAt(dst, 0))
        assertEquals(4000, sampleAt(dst, 1))
        assertEquals(0x7F, dst[4].toInt() and 0xFF)
    }

    @Test
    fun invalidRangesAreRejected() {
        assertFailsWith<IllegalArgumentException> { PcmGain.apply(ByteArray(4), 3, 4, 2f, ByteArray(4)) }
        assertFailsWith<IllegalArgumentException> { PcmGain.apply(ByteArray(4), 0, 4, 2f, ByteArray(2)) }
    }

    @Test
    fun onlyNavigationGetsTheGain() {
        val tuning = AudioTuning(navigationGainDb = 12)
        assertTrue(tuning.gainFor(AudioUsage.NAVIGATION) > 3.9f)
        assertEquals(1f, tuning.gainFor(AudioUsage.MEDIA), "音乐不加")
        assertEquals(1f, tuning.gainFor(AudioUsage.ASSISTANT), "提示与语音不加")
        assertEquals(1f, tuning.gainFor(AudioUsage.CALL))
        assertEquals(1f, tuning.gainFor(AudioUsage.RINGTONE))
        assertTrue("导航增益 +12dB" in tuning.toString())
    }

    @Test
    fun gainSurvivesWirelessCushionAndIsBounded() {
        val tuning = AudioTuning(navigationGainDb = 18)
        assertEquals(18, tuning.withCushion(300).navigationGainDb, "无线垫底不能把增益丢掉")
        assertFailsWith<IllegalArgumentException> { AudioTuning(navigationGainDb = -1) }
        assertFailsWith<IllegalArgumentException> { AudioTuning(navigationGainDb = AudioTuning.MAX_NAVIGATION_GAIN_DB + 1) }
    }
}
