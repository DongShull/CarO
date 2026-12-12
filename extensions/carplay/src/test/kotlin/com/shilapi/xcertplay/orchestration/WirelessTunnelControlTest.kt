package com.shilapi.xcertplay.orchestration

import com.shilapi.xcertplay.iap2.session.Iap2Session
import com.shilapi.xcertplay.transport.BlockingDuplexByteStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import org.junit.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WirelessTunnelControlTest {
    @Test
    fun replacingTunnelUnblocksCurrentWorkerAndRunsReplacement() {
        val executor = Executors.newSingleThreadExecutor()
        val control = WirelessTunnelControl(Any(), executor, { true }, Iap2Session::close)
        val original = TestStream()
        val replacement = TestStream()
        val started = CountDownLatch(1)
        val replaced = CountDownLatch(1)
        try {
            assertTrue(control.start(Iap2Session.openTunnel(original), 1) { owns ->
                started.countDown()
                if (original.closed.await(5, TimeUnit.SECONDS) && !owns()) replaced.countDown()
            })
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val next = Iap2Session.openTunnel(replacement)
            val ran = CountDownLatch(1)
            assertTrue(control.start(next, 1) { owns ->
                if (owns() && control.channel === next) ran.countDown()
            })
            assertTrue(replaced.await(5, TimeUnit.SECONDS))
            assertTrue(ran.await(5, TimeUnit.SECONDS))
            assertTrue(replacement.closed.await(5, TimeUnit.SECONDS))
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertNull(control.channel)
        } finally {
            control.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun staleAndRejectedLinksCloseWithoutRunning() {
        val queued = ArrayDeque<Runnable>()
        var generation = 1
        val control = WirelessTunnelControl(Any(), { queued.add(it) }, { it == generation }, Iap2Session::close)
        val stale = TestStream()
        assertTrue(control.start(Iap2Session.openTunnel(stale), 1) { error("stale task ran") })
        generation++
        val late = TestStream()
        assertFalse(control.start(Iap2Session.openTunnel(late), 1) { error("late task ran") })
        assertTrue(late.closed.await(5, TimeUnit.SECONDS))
        queued.removeFirst().run()
        assertTrue(stale.closed.await(5, TimeUnit.SECONDS))
        assertNull(control.channel)

        val rejected = TestStream()
        val rejecting = WirelessTunnelControl(Any(), { throw RejectedExecutionException() }, { true }, Iap2Session::close)
        assertFailsWith<RejectedExecutionException> {
            rejecting.start(Iap2Session.openTunnel(rejected), 1) { error("rejected task ran") }
        }
        assertTrue(rejected.closed.await(5, TimeUnit.SECONDS))
        assertNull(rejecting.channel)
    }

    private class TestStream : BlockingDuplexByteStream {
        val closed = CountDownLatch(1)
        override fun send(data: ByteArray) {}
        override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? =
            if (closed.await(timeoutMillis, TimeUnit.MILLISECONDS)) ByteArray(0) else null

        override fun close() = closed.countDown()
    }
}
