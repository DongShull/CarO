package io.github.dongshull.caro.connection.stack

import io.github.dongshull.caro.core.session.SessionLogic
import io.github.dongshull.caro.core.session.SessionOutput
import io.github.dongshull.caro.platform.net.NtbOutLayout
import io.github.dongshull.caro.platform.net.NtbPort
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UsbSocketRunnerLifecycleTest {

    private class FakeSession : SessionLogic {
        val startCalls = AtomicInteger()
        override val nextTickAtMillis: Long? = null
        override var isEnded: Boolean = false

        override fun start(nowMillis: Long): List<SessionOutput> {
            startCalls.incrementAndGet()
            return emptyList()
        }

        override fun onListening(id: Int, port: Int, nowMillis: Long): List<SessionOutput> = emptyList()
        override fun onAccepted(id: Int, remoteHost: String, nowMillis: Long): List<SessionOutput> = emptyList()
        override fun onConnected(id: Int, nowMillis: Long): List<SessionOutput> = emptyList()
        override fun onData(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<SessionOutput> = emptyList()
        override fun onDatagram(id: Int, data: ByteArray, offset: Int, length: Int, nowMillis: Long): List<SessionOutput> = emptyList()
        override fun onClosed(id: Int, nowMillis: Long): List<SessionOutput> = emptyList()
        override fun onIoError(id: Int, message: String, nowMillis: Long): List<SessionOutput> = emptyList()
        override fun onTick(nowMillis: Long): List<SessionOutput> = emptyList()
        override fun stop(nowMillis: Long): List<SessionOutput> {
            isEnded = true
            return emptyList()
        }
    }

    private class IdleNtbPort : NtbPort {
        override val receiveSize: Int = 4096
        override val outLayout: NtbOutLayout = NtbOutLayout.DEFAULT
        override val maxOutBlockLength: Int = 4096
        override val zlpPacketSize: Int = 512

        override fun receive(buffer: ByteArray, timeoutMs: Int): Int {
            try {
                Thread.sleep(minOf(timeoutMs.toLong(), 10L))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            return 0
        }

        override fun send(buffer: ByteArray, length: Int, timeoutMs: Int): Boolean = true
    }

    private val carIp = byteArrayOf(192.toByte(), 168.toByte(), 66, 150.toByte())

    @Test
    fun startAfterCloseDoesNotThrowOrLaunchSession() {
        val session = FakeSession()
        val runner = UsbSocketRunner(
            session = session,
            events = {},
            link = IdleNtbPort(),
            carAddress = carIp,
            options = UsbSocketRunner.Options(stopGraceMillis = 500, usbReadTimeoutMillis = 20),
        )
        runner.close()
        assertTrue(runner.isTerminated)

        // 收尾先于 start 发生时，start() 必须安静返回而非抛 IllegalStateException。
        runner.start()
        assertTrue(runner.isTerminated)
        assertEquals(0, session.startCalls.get())
    }

    @Test
    fun callingStartTwiceWithoutCloseStillThrows() {
        val runner = UsbSocketRunner(
            session = FakeSession(),
            events = {},
            link = IdleNtbPort(),
            carAddress = carIp,
            options = UsbSocketRunner.Options(stopGraceMillis = 500, usbReadTimeoutMillis = 20),
        )
        try {
            runner.start()
            assertFailsWith<IllegalStateException> { runner.start() }
        } finally {
            runner.close()
        }
    }

    @Test
    fun concurrentStartAndCloseNeverThrowsOrHangs() {
        repeat(10) {
            val runner = UsbSocketRunner(
                session = FakeSession(),
                events = {},
                link = IdleNtbPort(),
                carAddress = carIp,
                options = UsbSocketRunner.Options(stopGraceMillis = 1_000, usbReadTimeoutMillis = 20),
            )
            val gate = CountDownLatch(1)
            val err = AtomicReference<Throwable?>(null)
            val done = AtomicBoolean(false)
            val tStart = Thread {
                gate.await()
                try {
                    runner.start()
                } catch (t: Throwable) {
                    err.compareAndSet(null, t)
                }
            }
            val tClose = Thread {
                gate.await()
                try {
                    runner.close()
                } catch (t: Throwable) {
                    err.compareAndSet(null, t)
                }
            }
            tStart.start()
            tClose.start()
            gate.countDown()
            tStart.join(3_000)
            tClose.join(3_000)
            runner.close()
            done.set(runner.awaitTermination(1_000))
            assertNull(err.get(), "并发 start/close 不应抛异常")
            assertTrue(done.get(), "并发 start/close 后应正常终止")
        }
    }
}
