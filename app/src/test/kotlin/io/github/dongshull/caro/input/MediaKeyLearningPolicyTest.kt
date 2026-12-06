package io.github.dongshull.caro.input

import io.github.dongshull.caro.platform.media.MediaKeyForwarder
import io.github.dongshull.caro.platform.media.WheelKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MediaKeyLearningPolicyTest {

    @Test
    fun capturesFirstValidKeyDownAndExpiresOnTimeout() {
        val policy = MediaKeyLearningPolicy(defaultTimeoutMs = 10_000L)
        assertFalse(policy.isActive(1_000L))

        val nextKey = WheelKey(keyCode = MediaKeyForwarder.KEYCODE_MEDIA_NEXT)
        val unknownKey = WheelKey(keyCode = 0)
        val voiceKey = WheelKey(keyCode = MediaKeyForwarder.KEYCODE_VOICE_ASSIST)

        policy.begin(nowMs = 1_000L)
        assertTrue(policy.isActive(5_000L))
        // 抬起事件和未知键不消费学习会话
        assertNull(policy.tryCapture(5_100L, nextKey, isDown = false))
        assertNull(policy.tryCapture(5_200L, unknownKey, isDown = true))
        assertTrue(policy.isActive(5_300L))

        // 捕获有效按下后自动结束学习
        assertEquals(nextKey, policy.tryCapture(5_400L, nextKey, isDown = true))
        assertFalse(policy.isActive(5_500L))

        // 超时自动结束
        policy.begin(nowMs = 20_000L, timeoutMs = 5_000L)
        assertTrue(policy.isActive(24_999L))
        assertFalse(policy.isActive(25_000L))
        assertNull(policy.tryCapture(25_001L, voiceKey, isDown = true))
    }
}
