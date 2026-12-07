package io.github.dongshull.caro.platform.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CallVolumePolicyTest {

    @Test
    fun layer1CompensationRaisesLowCallStreamAndSkipsWhenAlreadyLoud() {
        // 实车场景：音乐 13/30，通话默认仅 8/30，用户通话基线 24 -> 补偿到 24
        assertEquals(
            24,
            CallVolumePolicy.computeInitialCallCompensation(
                musicVolume = 13,
                musicMax = 30,
                callVolume = 8,
                callMax = 30,
                configuredCallBaseline = 24,
            ),
        )
        // 通话档最大只有 15 格的小量程车机：钳位到 15
        assertEquals(
            15,
            CallVolumePolicy.computeInitialCallCompensation(
                musicVolume = 8,
                musicMax = 15,
                callVolume = 5,
                callMax = 15,
                configuredCallBaseline = 24,
            ),
        )
        // 通话档已达标时不干预
        assertNull(
            CallVolumePolicy.computeInitialCallCompensation(
                musicVolume = 13,
                musicMax = 30,
                callVolume = 24,
                callMax = 30,
                configuredCallBaseline = 24,
            ),
        )
    }

    @Test
    fun hangupLowStartAndSmoothClimbNeverOvershootAndStayContinuous() {
        // 音乐基线 13 -> 低起点先落到 10；音乐基线 2 -> 最低保护 0
        assertEquals(10, CallVolumePolicy.hangupLowStartVolume(musicBaseline = 13, musicMax = 30))
        assertEquals(0, CallVolumePolicy.hangupLowStartVolume(musicBaseline = 2, musicMax = 30))

        // 10 -> 13 平滑爬升：单调递增、终点精确为 13、绝不过冲
        val hangupSteps = CallVolumePolicy.buildRampSteps(startVolume = 10, targetVolume = 13, stepCount = 9, maxVolume = 30)
        assertTrue(hangupSteps.isNotEmpty())
        assertEquals(13, hangupSteps.last())
        assertTrue(hangupSteps.all { it in 10..13 })
        for (i in 1 until hangupSteps.size) {
            assertTrue(hangupSteps[i] >= hangupSteps[i - 1])
        }

        // 挂断播放器增益非零起步（不断声），终点精确 1.0
        assertTrue(CallVolumePolicy.hangupMediaGain(0f) > 0.5f)
        assertEquals(1.0f, CallVolumePolicy.hangupMediaGain(1f))
    }

    @Test
    fun callEntryUsesFrontFastBackSlowEaseOutAndDetectsManualOverride() {
        val g0 = CallVolumePolicy.callEntryGain(0f)
        val g30 = CallVolumePolicy.callEntryGain(0.3f)
        val g100 = CallVolumePolicy.callEntryGain(1f)
        assertEquals(CallVolumePolicy.CALL_ENTRY_INITIAL_GAIN, g0)
        assertEquals(1.0f, g100)
        // 前 30% 时间已完成超过 50% 的增益抬升（前快后缓，开头语音清晰可听）
        val progressAt30 = (g30 - g0) / (g100 - g0)
        assertTrue(progressAt30 > 0.5f)

        val callSteps = CallVolumePolicy.buildRampSteps(startVolume = 13, targetVolume = 24, stepCount = 10, maxVolume = 30)
        assertEquals(24, callSteps.last())
        assertTrue(callSteps.all { it in 13..24 })
        for (i in 1 until callSteps.size) {
            assertTrue(callSteps[i] >= callSteps[i - 1])
        }

        assertTrue(CallVolumePolicy.isManualIntervention(actualVolume = 18, lastWrittenVolume = 12))
        assertFalse(CallVolumePolicy.isManualIntervention(actualVolume = 12, lastWrittenVolume = 12))
    }
}
