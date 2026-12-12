package io.github.dongshull.caro.adb

import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuthPromptCancellationTest {

    @Test
    fun cancellingDuringBlockingSocketIoDoesNotPoisonNextAttemptOnReusedWorkerThread() {
        val cancellation = AuthPromptCancellation()
        val authWorker = Executors.newSingleThreadExecutor { r ->
            Thread(r, "Test-AdbAuth").apply { isDaemon = true }
        }
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val acceptThread = Thread {
            runCatching {
                val peer = server.accept()
                // 模拟车机 adbd 保持连接但暂不回包（阻塞握手/等待弹窗）
                runCatching { peer.getInputStream().read() }
                runCatching { peer.close() }
            }
        }.apply {
            isDaemon = true
            start()
        }

        try {
            val attempt1BlockedInRead = CountDownLatch(1)
            val attempt1Finished = CountDownLatch(1)
            val attempt1Error = AtomicReference<Throwable?>()
            val gen1 = cancellation.nextGenerationAndCancel()

            authWorker.execute {
                try {
                    val socket = Socket(InetAddress.getLoopbackAddress(), server.localPort)
                    try {
                        assertTrue(cancellation.attachSocketIfCurrent(gen1, socket))
                        attempt1BlockedInRead.countDown()
                        // 阻塞在不可中断的 socket read 上，直到新代次关闭该 socket
                        try {
                            socket.getInputStream().read()
                        } catch (_: IOException) {
                            // 预期由取消关闭 socket 触发
                        }
                    } finally {
                        cancellation.detachSocket(socket)
                        runCatching { socket.close() }
                    }
                } catch (t: Throwable) {
                    attempt1Error.set(t)
                } finally {
                    attempt1Finished.countDown()
                }
            }

            assertTrue(attempt1BlockedInRead.await(3, TimeUnit.SECONDS), "旧尝试应已进入 socket 阻塞读取")

            // 模拟用户点击「重新弹窗 / 重配钥匙」：递增代次并关闭旧弹窗 socket
            val gen2 = cancellation.nextGenerationAndCancel()
            assertTrue(attempt1Finished.await(3, TimeUnit.SECONDS), "关闭旧 socket 后旧尝试应立即退出")
            assertNull(attempt1Error.get())

            val workerInterruptedAtStart = AtomicBoolean(true)
            val pollWaitCompleted = AtomicBoolean(false)
            val attempt2Done = CountDownLatch(1)

            authWorker.execute {
                try {
                    // 复用的单线程工作线程不能残留中断标志，否则首次轮询等待会立即失败并误触发自动重配钥匙
                    workerInterruptedAtStart.set(Thread.currentThread().isInterrupted)
                    pollWaitCompleted.set(cancellation.awaitPollInterval(gen2, 80L))
                } finally {
                    attempt2Done.countDown()
                }
            }

            assertTrue(attempt2Done.await(3, TimeUnit.SECONDS))
            assertFalse(workerInterruptedAtStart.get(), "取消旧 socket 尝试不应给复用线程留下中断标志")
            assertTrue(pollWaitCompleted.get(), "新代次的轮询等待应正常完成而非立即返回失败")
        } finally {
            runCatching { server.close() }
            authWorker.shutdownNow()
            acceptThread.join(1_000L)
        }
    }

    @Test
    fun cancellingDuringPollWaitWakesUpImmediatelyWithoutInterruptingThread() {
        val cancellation = AuthPromptCancellation()
        val gen1 = cancellation.nextGenerationAndCancel()
        val waitResult = AtomicBoolean(true)
        val threadInterruptedAfterWait = AtomicBoolean(true)
        val done = CountDownLatch(1)

        val worker = Thread {
            waitResult.set(cancellation.awaitPollInterval(gen1, 30_000L))
            threadInterruptedAfterWait.set(Thread.currentThread().isInterrupted)
            done.countDown()
        }.apply {
            isDaemon = true
            start()
        }

        try {
            val readyDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (worker.state != Thread.State.TIMED_WAITING && worker.isAlive && System.nanoTime() < readyDeadline) {
                Thread.sleep(5)
            }
            assertTrue(worker.state == Thread.State.TIMED_WAITING, "取消前工作线程应已进入轮询等待")
            cancellation.nextGenerationAndCancel()

            // 轮询本身还要等 30 秒。五秒仅用于检测取消有没有唤醒等待。
            assertTrue(done.await(5, TimeUnit.SECONDS), "取消应在轮询到期前唤醒等待")
            assertFalse(waitResult.get(), "被新代次取消的等待应返回 false")
            assertFalse(threadInterruptedAfterWait.get(), "取消不应依赖或残留线程中断标志")
        } finally {
            if (done.count != 0L) worker.interrupt()
            worker.join(1_000L)
        }
    }

    @Test
    fun attachSocketWithStaleGenerationClosesSocketImmediately() {
        val cancellation = AuthPromptCancellation()
        val gen1 = cancellation.nextGenerationAndCancel()
        cancellation.nextGenerationAndCancel()

        val closed = AtomicBoolean(false)
        val fakeSocket = Closeable { closed.set(true) }

        assertFalse(cancellation.attachSocketIfCurrent(gen1, fakeSocket))
        assertTrue(closed.get(), "过时代次挂接的 socket 应立即关闭避免泄漏")
    }
}
