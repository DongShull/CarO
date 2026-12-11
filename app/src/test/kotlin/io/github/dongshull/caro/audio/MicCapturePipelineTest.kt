package io.github.dongshull.caro.audio

import java.io.Closeable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MicCapturePipelineTest {

    private class FakeCloseable(
        val name: String,
        private val events: MutableList<String>,
        private val throwOnClose: Boolean = false,
    ) : Closeable {
        var closed = false
            private set

        override fun close() {
            closed = true
            events.add("close:$name")
            if (throwOnClose) throw IllegalStateException("close boom: $name")
        }
    }

    @Test
    fun captureConstructorExceptionClosesAndClearsEncoder() {
        val events = ArrayList<String>()
        val pipeline = MicCapturePipeline<FakeCloseable, FakeCloseable>()
        val encoders = ArrayList<FakeCloseable>()

        // 模拟手机反复发 Started 且每次 MicCapture 构造都抛异常：绝不能泄漏编码器。
        repeat(3) { i ->
            val ok = pipeline.start(
                createEncoder = { FakeCloseable("enc-$i", events).also { encoders.add(it) } },
                createCapture = { throw IllegalStateException("AudioRecord init failed") },
                startCapture = { true },
            )
            assertFalse(ok)
            assertNull(pipeline.capture)
            assertNull(pipeline.encoder)
        }
        assertTrue(encoders.all { it.closed }, "每次 MicCapture 构造失败后都必须关闭已建 AAC 编码器")
        assertEquals(listOf("close:enc-0", "close:enc-1", "close:enc-2"), events)
    }

    @Test
    fun captureStartFailureOrExceptionClosesBothCaptureAndEncoder() {
        val events = ArrayList<String>()
        val pipeline = MicCapturePipeline<FakeCloseable, FakeCloseable>()

        val enc1 = FakeCloseable("enc1", events)
        val cap1 = FakeCloseable("cap1", events)
        assertFalse(
            pipeline.start(
                createEncoder = { enc1 },
                createCapture = { cap1 },
                startCapture = { false },
            ),
        )
        assertTrue(cap1.closed)
        assertTrue(enc1.closed)
        assertNull(pipeline.capture)
        assertNull(pipeline.encoder)

        val enc2 = FakeCloseable("enc2", events)
        val cap2 = FakeCloseable("cap2", events)
        assertFalse(
            pipeline.start(
                createEncoder = { enc2 },
                createCapture = { cap2 },
                startCapture = { throw RuntimeException("start failed") },
            ),
        )
        assertTrue(cap2.closed)
        assertTrue(enc2.closed)
        assertNull(pipeline.capture)
        assertNull(pipeline.encoder)
    }

    @Test
    fun stopClosesCaptureBeforeEncoderAndStillClosesEncoderIfCaptureCloseThrows() {
        val events = ArrayList<String>()
        val pipeline = MicCapturePipeline<FakeCloseable, FakeCloseable>()
        val enc = FakeCloseable("enc", events)
        val cap = FakeCloseable("cap", events, throwOnClose = true)

        assertTrue(
            pipeline.start(
                createEncoder = { enc },
                createCapture = { cap },
                startCapture = { true },
            ),
        )

        var threw = false
        try {
            pipeline.stop()
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        assertTrue(cap.closed)
        assertTrue(enc.closed, "即使 capture.close() 抛异常，encoder 也必须在 finally 中关闭")
        assertEquals(listOf("close:cap", "close:enc"), events)
        assertNull(pipeline.capture)
        assertNull(pipeline.encoder)
    }

    @Test
    fun normalStartAndStopClosesInOrderAndFiresCallbacks() {
        val events = ArrayList<String>()
        val pipeline = MicCapturePipeline<FakeCloseable, FakeCloseable>()
        val enc = FakeCloseable("enc", events)
        val cap = FakeCloseable("cap", events)

        assertTrue(
            pipeline.start(
                createEncoder = { enc },
                createCapture = { cap },
                startCapture = { true },
            ),
        )
        pipeline.stop(
            beforeCloseEncoder = { events.add("stats:${it.name}") },
            afterStopCapture = { events.add("after-stop") },
        )
        assertEquals(listOf("close:cap", "stats:enc", "close:enc", "after-stop"), events)
        assertNull(pipeline.capture)
        assertNull(pipeline.encoder)
    }
}
