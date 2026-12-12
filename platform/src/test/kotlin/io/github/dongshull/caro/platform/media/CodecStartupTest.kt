package io.github.dongshull.caro.platform.media

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CodecStartupTest {
    @Test
    fun hungStartupTimesOutAndLateResultIsReleasedWhileFallbackCanStart() {
        val allowReturn = CountDownLatch(1)
        val released = CountDownLatch(1)
        val lateCodec = Any()
        val fallback = Any()
        try {
            assertNull(awaitCodecStartup(
                timeoutMs = 50,
                start = {
                    check(allowReturn.await(5, TimeUnit.SECONDS))
                    lateCodec
                },
                discard = {
                    assertSame(lateCodec, it)
                    released.countDown()
                },
            ))
            assertSame(fallback, awaitCodecStartup(
                timeoutMs = 2_000,
                start = { fallback },
                discard = { error("成功接管的解码器不应该被启动线程释放") },
            ))
        } finally {
            allowReturn.countDown()
        }
        assertTrue(released.await(2, TimeUnit.SECONDS))
    }
}
