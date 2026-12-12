package com.shilapi.xcertplay.hud

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NavigationOutputWorkerTest {
    @Test
    fun fullQueueDropsOldFramesAndKeepsAccepting() {
        val blocked = CountDownLatch(1)
        val latest = CountDownLatch(1)
        val originalFrames = AtomicInteger()
        val worker = NavigationOutputWorker("navigation-output-test") {}
        worker.start { check(blocked.await(5, TimeUnit.SECONDS)) }
        try {
            repeat(128) { worker.submit { originalFrames.incrementAndGet() } }
            worker.submit { latest.countDown() }
        } finally {
            blocked.countDown()
        }
        assertTrue(latest.await(5, TimeUnit.SECONDS))
        assertEquals(127, originalFrames.get())
        val next = CountDownLatch(1)
        worker.submit { next.countDown() }
        assertTrue(next.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun repeatedClearsCoalesceWhileWorkerIsBlocked() {
        val entered = CountDownLatch(1)
        val blocked = CountDownLatch(1)
        val clearCalls = AtomicInteger()
        val worker = NavigationOutputWorker("navigation-clear-test") { clearCalls.incrementAndGet() }
        worker.start {
            entered.countDown()
            check(blocked.await(5, TimeUnit.SECONDS))
        }
        val restarted = CountDownLatch(1)
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            repeat(256) { worker.clear() }
            worker.start { restarted.countDown() }
        } finally {
            blocked.countDown()
        }
        assertTrue(restarted.await(5, TimeUnit.SECONDS))
        assertEquals(2, clearCalls.get())
    }
}
