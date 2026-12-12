package io.github.dongshull.caro.platform.bluetooth

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RfcommWriteQueueTest {
    @Test
    fun copiesBuffersAndDrainsFullQueueOnClose() {
        val queue = RfcommWriteQueue(maxFrames = 2, maxBytes = 4)
        val bytes = byteArrayOf(1, 2)
        assertTrue(queue.offer(bytes))
        bytes[0] = 3
        assertTrue(queue.offer(bytes))
        assertFalse(queue.offer(byteArrayOf()))

        queue.close(drain = true)
        assertFalse(queue.offer(byteArrayOf(4)))
        assertContentEquals(byteArrayOf(1, 2), queue.take())
        assertContentEquals(byteArrayOf(3, 2), queue.take())
        assertNull(queue.take())
    }

    @Test
    fun boundsBytesAndDiscardsPendingWritesWhenAborted() {
        val queue = RfcommWriteQueue(maxFrames = 3, maxBytes = 3)
        assertFalse(queue.offer(ByteArray(4)))
        assertTrue(queue.offer(ByteArray(2)))
        assertFalse(queue.offer(ByteArray(2)))
        assertContentEquals(ByteArray(2), queue.take())
        assertTrue(queue.offer(ByteArray(3)))

        queue.close(drain = false)
        assertNull(queue.take())
    }
}
