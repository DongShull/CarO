package com.shilapi.xcertplay.network

import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BonjourDiscoveryQueueTest {
    @Test fun failedWorkCanBeRediscoveredAfterBackoff() {
        var now = 0L
        val queue = BonjourDiscoveryQueue<Int>(nanoTime = { now })
        assertTrue(queue.offer("peer", 1))
        queue.processNext(0) {
            assertEquals(1, it)
            assertFalse(queue.offer("peer", 2))
            false
        }
        assertFalse(queue.offer("peer", 2))
        now += TimeUnit.SECONDS.toNanos(5)
        assertTrue(queue.offer("peer", 2))
        queue.processNext(0) {
            assertEquals(2, it)
            true
        }
        assertFalse(queue.offer("peer", 3))
    }

    @Test fun fullQueueDoesNotMarkDroppedDiscoveryAsSeenAndOldKeysAreEvicted() {
        val queue = BonjourDiscoveryQueue<Int>(queueCapacity = 1, seenCapacity = 2)
        assertTrue(queue.offer("one", 1))
        assertFalse(queue.offer("two", 2))
        queue.processNext(0) { true }
        assertTrue(queue.offer("two", 2))
        queue.processNext(0) { true }
        assertTrue(queue.offer("three", 3))
        queue.processNext(0) { true }
        assertTrue(queue.offer("one", 1))
    }

    @Test fun staleFailureDoesNotApplyBackoffToRediscoveredInstance() {
        val queue = BonjourDiscoveryQueue<Int>()
        val processed = mutableListOf<Int>()
        assertTrue(queue.offer("peer", 1))
        queue.processNext(0) {
            processed += it
            queue.forget("peer")
            assertTrue(queue.offer("peer", 2))
            false
        }
        queue.processNext(0) {
            processed += it
            true
        }
        assertEquals(listOf(1, 2), processed)
        assertFalse(queue.offer("peer", 3))
    }
}
