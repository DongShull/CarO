package io.github.dongshull.caro.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogoSettingsTapCounterTest {

    @Test
    fun triggersOnTenthTapAndResetsAfterwards() {
        val counter = LogoSettingsTapCounter(requiredTaps = 10, resetWindowMs = 2_000L)
        var now = 1_000L
        repeat(9) {
            assertFalse(counter.onTap(now))
            now += 300L
        }
        assertTrue(counter.onTap(now))

        // 触发后重新计数，再点 1 次不应触发。
        now += 200L
        assertFalse(counter.onTap(now))
    }

    @Test
    fun resetsCountWhenIdleGapExceedsWindow() {
        val counter = LogoSettingsTapCounter(requiredTaps = 10, resetWindowMs = 2_000L)
        var now = 1_000L
        repeat(8) {
            assertFalse(counter.onTap(now))
            now += 200L
        }
        // 超过 2 秒间隔后自动清零，需重新连点 10 次。
        now += 2_500L
        repeat(9) {
            assertFalse(counter.onTap(now))
            now += 200L
        }
        assertTrue(counter.onTap(now))
    }
}
