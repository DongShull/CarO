package org.caro.receiver.protocolhost

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FusionListRequestsTest {
    private val tasks = mutableMapOf<Runnable, Long>()
    private val sent = mutableListOf<String>()
    private val requests = FusionListRequests(
        schedule = { action, delay -> tasks[action] = delay },
        cancel = { tasks.remove(it) },
        request = { sent += it },
    )

    private fun fire(delay: Long) {
        val task = tasks.keys.single()
        assertEquals(delay, tasks.remove(task))
        task.run()
    }

    @Test fun waitsForBothRepliesAndIgnoresDuplicatesAndFileSharing() {
        requests.onDeviceInfo()
        requests.onReplyQueued("1")
        requests.onReplyQueued("9")
        requests.onReplyQueued("1")
        assertEquals(6000L, tasks.values.single())
        assertFalse(requests.started)
        requests.onReplyQueued("2")
        requests.onReplyQueued("2")
        requests.onDeviceInfo()
        fire(250)
        assertTrue(requests.started)
        requests.onReplyQueued("1")
        fire(15000)
        requests.stop()
        assertEquals(2, sent.size)
        assertTrue(tasks.isEmpty())
    }

    @Test fun repliesCanPrecedeDeviceEvent() {
        requests.onReplyQueued("2")
        requests.onReplyQueued("1")
        assertTrue(tasks.isEmpty())
        requests.onDeviceInfo()
        fire(250)
        assertEquals(1, sent.size)
    }

    @Test fun missingNetworkFallsBackOnceWithBoundedRetries() {
        requests.onDeviceInfo()
        requests.onReplyQueued("1")
        fire(6000)
        requests.onReplyQueued("2")
        repeat(3) { fire(15000) }
        assertEquals(4, sent.size)
        assertTrue(tasks.isEmpty())
    }

    @Test fun stoppedAttemptCannotRequestEvenIfCallbackWasDequeued() {
        requests.onDeviceInfo()
        val stale = tasks.keys.single()
        requests.stop()
        stale.run()
        requests.onReplyQueued("1")
        requests.onReplyQueued("2")
        assertTrue(tasks.isEmpty())
        assertTrue(sent.isEmpty())
    }
}
