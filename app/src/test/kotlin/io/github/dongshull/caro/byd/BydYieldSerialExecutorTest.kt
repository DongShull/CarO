package io.github.dongshull.caro.byd

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BydYieldSerialExecutorTest {

    @Test
    fun allTasksRunStrictlySeriallyWithZeroOverlap() {
        val executor = BydYieldSerialExecutor("test-byd-serial")
        val concurrent = AtomicInteger()
        val maxConcurrent = AtomicInteger()
        val normalTasks = 24
        val done = CountDownLatch(normalTasks)
        val priorityRan = AtomicInteger()

        repeat(normalTasks) { idx ->
            executor.executeNormal {
                val now = concurrent.incrementAndGet()
                maxConcurrent.accumulateAndGet(now, ::maxOf)
                Thread.sleep(2)
                concurrent.decrementAndGet()
                done.countDown()
            }
            if (idx % 4 == 0) {
                executor.executePriority {
                    val now = concurrent.incrementAndGet()
                    maxConcurrent.accumulateAndGet(now, ::maxOf)
                    Thread.sleep(2)
                    concurrent.decrementAndGet()
                    priorityRan.incrementAndGet()
                }
            }
        }

        assertTrue(done.await(5_000, TimeUnit.MILLISECONDS), "所有普通任务应在超时内执行完毕")
        assertTrue(priorityRan.get() >= 1, "高优先级退出恢复任务应至少执行一次")
        assertEquals(1, maxConcurrent.get(), "停用、恢复与退出恢复绝不能并发重叠执行")
    }

    @Test
    fun priorityExitRestoreRunsBeforeQueuedNormalDisablesAndInvalidatesStaleEpoch() {
        val executor = BydYieldSerialExecutor("test-byd-priority")
        val blockerEntered = CountDownLatch(1)
        val releaseBlocker = CountDownLatch(1)
        val allDone = CountDownLatch(3)
        val events = Collections.synchronizedList(ArrayList<String>())
        val disabled = Collections.synchronizedSet(LinkedHashSet<String>())
        disabled.add("com.autonavi.amapauto")

        // 先用一个在途任务占住唯一工作线程。
        executor.executeNormal {
            blockerEntered.countDown()
            check(releaseBlocker.await(5, TimeUnit.SECONDS))
            events.add("blocker-done")
        }
        try {
            assertTrue(blockerEntered.await(2_000, TimeUnit.MILLISECONDS))

            // 投屏认证入队一个停用任务（记录旧 epoch）。
            val capturedEpoch = executor.disableEpoch
            executor.executeNormal {
                if (executor.disableEpoch != capturedEpoch) {
                    events.add("stale-disable-cancelled")
                } else {
                    disabled.add("com.autonavi.amapauto")
                    events.add("stale-disable-ran")
                }
                allDone.countDown()
            }

            // 退出恢复的提交必须在唯一工作线程仍被占用时返回。
            val submitExit = FutureTask {
                executor.invalidatePendingDisables()
                executor.executePriority {
                    disabled.remove("com.autonavi.amapauto")
                    events.add("exit-restore")
                    allDone.countDown()
                }
            }
            Thread(submitExit, "test-byd-submit-exit").apply { isDaemon = true; start() }
            submitExit.get(5, TimeUnit.SECONDS)

            // 提交一个尾部标记任务确保前面全部执行完。
            executor.executeNormal {
                events.add("tail")
                allDone.countDown()
            }

        } finally {
            releaseBlocker.countDown()
        }
        assertTrue(allDone.await(3_000, TimeUnit.MILLISECONDS))

        assertEquals(
            listOf("blocker-done", "exit-restore", "stale-disable-cancelled", "tail"),
            events,
            "退出恢复应插队先于排队普通任务执行，且旧停用任务因 epoch 失效被取消",
        )
        assertFalse("com.autonavi.amapauto" in disabled, "退出恢复后绝不能被旧停用任务重新停用")
    }

    @Test
    fun secondExitRestoreWhileFirstIsRunningIsNotDroppedAndExceptionsDoNotKillWorker() {
        val executor = BydYieldSerialExecutor("test-byd-reexit")
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondRan = CountDownLatch(1)
        val afterCrashRan = CountDownLatch(1)

        // 第一个退出任务执行中抛出异常，同时第二个退出任务到达。
        executor.executePriority {
            firstEntered.countDown()
            releaseFirst.await(3_000, TimeUnit.MILLISECONDS)
            throw RuntimeException("simulated transient failure")
        }
        assertTrue(firstEntered.await(2_000, TimeUnit.MILLISECONDS))

        // 第一个在途时再触发一次退出恢复，不应像旧版 exitRestoreInFlight 那样被静默丢弃。
        executor.executePriority {
            secondRan.countDown()
        }
        releaseFirst.countDown()
        assertTrue(secondRan.await(2_000, TimeUnit.MILLISECONDS), "前次退出在途时新触发的退出恢复不应被静默丢弃")

        executor.executeNormal {
            afterCrashRan.countDown()
        }
        assertTrue(afterCrashRan.await(2_000, TimeUnit.MILLISECONDS), "单次任务抛异常不应杀死串行工作线程")
    }
}
