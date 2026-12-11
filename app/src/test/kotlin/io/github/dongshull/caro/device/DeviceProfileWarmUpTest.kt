package io.github.dongshull.caro.device

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DeviceProfileWarmUpTest {

    @Test
    fun resetsWarmUpFlagOnFailureSoSamplingCanBeRetried() {
        val flag = AtomicBoolean(false)
        val attempts = AtomicInteger(0)
        val errors = mutableListOf<Throwable>()

        // 首次采样抛出异常：返回 false 且必须复位 flag，避免画像永久未采样
        val firstOk = DeviceProfile.runWarmUpOnce(flag = flag, onError = { errors += it }) {
            attempts.incrementAndGet()
            throw IllegalStateException("采样异常")
        }
        assertFalse(firstOk)
        assertFalse(flag.get(), "采样失败后 warmed 标记应复位为 false 以便重试")
        assertEquals(1, attempts.get())
        assertEquals(1, errors.size)

        // 第二次调用重试成功：返回 true 并保持 flag 为 true
        val secondOk = DeviceProfile.runWarmUpOnce(flag = flag, onError = { errors += it }) {
            attempts.incrementAndGet()
        }
        assertTrue(secondOk)
        assertTrue(flag.get())
        assertEquals(2, attempts.get())

        // 成功后再次调用应幂等跳过
        val thirdOk = DeviceProfile.runWarmUpOnce(flag = flag, onError = { errors += it }) {
            attempts.incrementAndGet()
        }
        assertFalse(thirdOk)
        assertEquals(2, attempts.get())
    }
}
