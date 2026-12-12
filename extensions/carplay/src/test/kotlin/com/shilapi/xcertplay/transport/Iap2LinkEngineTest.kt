package com.shilapi.xcertplay.transport

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Iap2LinkEngineTest {
    @Test fun windowOfOneQueuesUntilPeerAcknowledges() {
        val sender = Iap2LinkEngine()
        val peer = Iap2LinkEngine(Iap2LinkConfig(maxOutgoing = 1))
        sender.start(wiredInitiator = true, nowMillis = 0)
        peer.start(wiredInitiator = true, nowMillis = 0)
        val senderSyn = sender.takeOutput()
        sender.feed(peer.takeOutput(), 0)
        peer.feed(senderSyn, 0)
        sender.feed(peer.takeOutput(), 0)
        peer.feed(sender.takeOutput(), 0)
        assertEquals(Iap2LinkEngine.State.NORMAL, sender.state())

        sender.sendControl(byteArrayOf(1), 1)
        val first = sender.takeOutput()
        assertTrue(first.isNotEmpty())
        sender.sendControl(byteArrayOf(2), 1)
        assertTrue(sender.takeOutput().isEmpty())

        peer.feed(first, 1)
        peer.advanceTime(501)
        sender.feed(peer.takeOutput(), 501)
        peer.feed(sender.takeOutput(), 501)

        val received = generateSequence { peer.pollEvent() }.filterIsInstance<Iap2LinkEngine.Event.Control>().toList()
        assertEquals(2, received.size)
        assertArrayEquals(byteArrayOf(1), received[0].bytes)
        assertArrayEquals(byteArrayOf(2), received[1].bytes)
    }
}
