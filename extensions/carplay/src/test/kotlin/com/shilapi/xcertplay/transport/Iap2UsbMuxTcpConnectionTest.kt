package com.shilapi.xcertplay.transport

import java.nio.charset.StandardCharsets
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class Iap2UsbMuxTcpConnectionTest {
    private data class SentTcp(
        val sourcePort: Int,
        val destinationPort: Int,
        val sequence: Int,
        val acknowledgement: Int,
        val flags: Int,
        val payload: ByteArray,
    )

    private class FakeTransport : UsbMuxTcpTransport {
        val sent = mutableListOf<SentTcp>()
        val removed = mutableListOf<Iap2UsbMuxTcpConnection>()

        override fun sendTcp(
            sourcePort: Int,
            destinationPort: Int,
            sequence: Int,
            acknowledgement: Int,
            flags: Int,
            payload: ByteArray,
        ) {
            sent.add(SentTcp(sourcePort, destinationPort, sequence, acknowledgement, flags, payload.copyOf()))
        }

        override fun removeConnection(connection: Iap2UsbMuxTcpConnection) {
            removed.add(connection)
        }
    }

    @Test fun duplicateSynAckPreservesSequenceAndAcknowledgementNumbers() {
        val transport = FakeTransport()
        val conn = Iap2UsbMuxTcpConnection(transport, sourcePort = 1, destinationPort = Iap2UsbMuxHost.LOCKDOWN_PORT)
        conn.beginConnect()
        assertEquals(Iap2UsbMuxTcpConnection.TCP_SYN, transport.sent.last().flags)
        assertEquals(0, transport.sent.last().sequence)

        // Initial SYN-ACK establishes nextSeq=1, nextAck=101.
        conn.onPacket(Iap2UsbMuxTcpConnection.TCP_SYN or Iap2UsbMuxTcpConnection.TCP_ACK, sequence = 100, payload = ByteArray(0))
        assertTrue(conn.awaitConnected(100))
        assertEquals(1, transport.sent.last().sequence)
        assertEquals(101, transport.sent.last().acknowledgement)

        // Normal data advances nextAck to 106.
        conn.onPacket(Iap2UsbMuxTcpConnection.TCP_ACK, sequence = 101, payload = ascii("hello"))
        assertEquals(1, transport.sent.last().sequence)
        assertEquals(106, transport.sent.last().acknowledgement)

        // Duplicate SYN-ACK must NOT increment nextSequence or rewind nextAcknowledgement.
        conn.onPacket(Iap2UsbMuxTcpConnection.TCP_SYN or Iap2UsbMuxTcpConnection.TCP_ACK, sequence = 100, payload = ByteArray(0))
        assertEquals(Iap2UsbMuxTcpConnection.TCP_ACK, transport.sent.last().flags)
        assertEquals(1, transport.sent.last().sequence)
        assertEquals(106, transport.sent.last().acknowledgement)

        // Next outbound data must still use seq=1 (not corrupted to 2).
        conn.send(ascii("ping"))
        assertEquals(1, transport.sent.last().sequence)
        assertEquals(106, transport.sent.last().acknowledgement)
        assertArrayEquals(ascii("ping"), transport.sent.last().payload)

        assertArrayEquals(ascii("hello"), conn.recv(64, 100))
    }

    @Test fun synAckWithPiggybackedPayloadIsDeliveredOnceAndTrimsOverlapOnDuplicate() {
        val transport = FakeTransport()
        val conn = Iap2UsbMuxTcpConnection(transport, sourcePort = 2, destinationPort = 62078)
        conn.beginConnect()

        // Initial SYN-ACK carrying payload at seq+1 = 201..204.
        conn.onPacket(Iap2UsbMuxTcpConnection.TCP_SYN or Iap2UsbMuxTcpConnection.TCP_ACK, sequence = 200, payload = ascii("abc"))
        assertTrue(conn.awaitConnected(100))
        assertEquals(1, transport.sent.last().sequence)
        assertEquals(204, transport.sent.last().acknowledgement)

        // Duplicate SYN-ACK with same payload must be deduplicated.
        conn.onPacket(Iap2UsbMuxTcpConnection.TCP_SYN or Iap2UsbMuxTcpConnection.TCP_ACK, sequence = 200, payload = ascii("abc"))
        assertEquals(1, transport.sent.last().sequence)
        assertEquals(204, transport.sent.last().acknowledgement)

        // Duplicate SYN-ACK with extended payload trims already-received prefix.
        conn.onPacket(Iap2UsbMuxTcpConnection.TCP_SYN or Iap2UsbMuxTcpConnection.TCP_ACK, sequence = 200, payload = ascii("abcdef"))
        assertEquals(1, transport.sent.last().sequence)
        assertEquals(207, transport.sent.last().acknowledgement)

        assertArrayEquals(ascii("abcdef"), readAllAvailable(conn, 6))
    }

    @Test fun duplicateAndPartiallyOverlappingDataSegmentsDoNotCorruptStream() {
        val transport = FakeTransport()
        val conn = Iap2UsbMuxTcpConnection(transport, sourcePort = 3, destinationPort = 62078)
        conn.beginConnect()
        conn.onPacket(Iap2UsbMuxTcpConnection.TCP_SYN or Iap2UsbMuxTcpConnection.TCP_ACK, sequence = 500, payload = ByteArray(0))

        conn.onPacket(Iap2UsbMuxTcpConnection.TCP_ACK, sequence = 501, payload = ascii("hello"))
        assertEquals(506, transport.sent.last().acknowledgement)

        // Exact retransmission must be dropped, re-ACKing 506.
        conn.onPacket(Iap2UsbMuxTcpConnection.TCP_ACK, sequence = 501, payload = ascii("hello"))
        assertEquals(506, transport.sent.last().acknowledgement)

        // Completely stale older segment must also be dropped.
        conn.onPacket(Iap2UsbMuxTcpConnection.TCP_ACK, sequence = 490, payload = ascii("stale"))
        assertEquals(506, transport.sent.last().acknowledgement)

        // Partially overlapping retransmission ("lloWORLD" at 503..511) must trim "llo" and deliver "WORLD".
        conn.onPacket(Iap2UsbMuxTcpConnection.TCP_ACK, sequence = 503, payload = ascii("lloWORLD"))
        assertEquals(511, transport.sent.last().acknowledgement)

        assertArrayEquals(ascii("helloWORLD"), readAllAvailable(conn, 10))
        // No extra corrupted bytes queued.
        assertEquals(null, conn.recv(64, 20))
    }

    @Test fun outOfOrderSegmentsReassembleAcrossWraparoundAndWaitForPendingFin() {
        val transport = FakeTransport()
        val conn = Iap2UsbMuxTcpConnection(transport, sourcePort = 4, destinationPort = 62078)
        conn.beginConnect()
        // SYN at -4 (0xFFFFFFFC) -> nextAcknowledgement = -3 (0xFFFFFFFD).
        conn.onPacket(Iap2UsbMuxTcpConnection.TCP_SYN or Iap2UsbMuxTcpConnection.TCP_ACK, sequence = -4, payload = ByteArray(0))
        assertEquals(-3, transport.sent.last().acknowledgement)

        // Segment 2 arrives first (seq = 1..5), leaving a 4-byte gap (-3..1) across 32-bit wraparound.
        conn.onPacket(Iap2UsbMuxTcpConnection.TCP_ACK, sequence = 1, payload = ascii("DEFG"))
        assertEquals(-3, transport.sent.last().acknowledgement)

        // Duplicate out-of-order segment 2 is deduplicated cleanly.
        conn.onPacket(Iap2UsbMuxTcpConnection.TCP_ACK, sequence = 1, payload = ascii("DEFG"))
        assertEquals(-3, transport.sent.last().acknowledgement)

        // Out-of-order FIN at seq=5 must NOT close the stream before missing bytes arrive.
        conn.onPacket(Iap2UsbMuxTcpConnection.TCP_FIN or Iap2UsbMuxTcpConnection.TCP_ACK, sequence = 5, payload = ByteArray(0))
        assertEquals(-3, transport.sent.last().acknowledgement)
        assertTrue("connection must stay open until missing bytes before FIN arrive", transport.removed.isEmpty())

        // Missing segment 1 arrives (seq = -3..1) -> reassembles "ABCD" + "DEFG" and completes FIN at seq=5 (ACK=6).
        conn.onPacket(Iap2UsbMuxTcpConnection.TCP_ACK, sequence = -3, payload = ascii("ABCD"))
        assertEquals(6, transport.sent.last().acknowledgement)
        assertEquals(1, transport.removed.size)

        assertArrayEquals(ascii("ABCDDEFG"), readAllAvailable(conn, 8))
        // After draining stream, FIN produces EOF (empty array).
        assertArrayEquals(ByteArray(0), conn.recv(64, 100))
    }

    @Test fun excessiveGapAndOutOfOrderFloodResetConnection() {
        // Excessive sequence gap beyond MAX_RECEIVED_BYTES triggers RST + protocol failure.
        run {
            val transport = FakeTransport()
            val conn = Iap2UsbMuxTcpConnection(transport, sourcePort = 5, destinationPort = 62078)
            conn.beginConnect()
            conn.onPacket(Iap2UsbMuxTcpConnection.TCP_SYN or Iap2UsbMuxTcpConnection.TCP_ACK, sequence = 0, payload = ByteArray(0))

            conn.onPacket(Iap2UsbMuxTcpConnection.TCP_ACK, sequence = MAX_RECEIVED_BYTES + 100, payload = ascii("jump"))
            assertEquals(Iap2UsbMuxTcpConnection.TCP_RST or Iap2UsbMuxTcpConnection.TCP_ACK, transport.sent.last().flags)
            assertEquals(1, transport.removed.size)
            try {
                conn.recv(64, 100)
                fail("expected IphoneUsbException.Protocol on excessive gap")
            } catch (_: IphoneUsbException.Protocol) {
                // expected
            }
        }

        // More than MAX_OUT_OF_ORDER_SEGMENTS distinct gaps triggers RST + protocol failure.
        run {
            val transport = FakeTransport()
            val conn = Iap2UsbMuxTcpConnection(transport, sourcePort = 6, destinationPort = 62078)
            conn.beginConnect()
            conn.onPacket(Iap2UsbMuxTcpConnection.TCP_SYN or Iap2UsbMuxTcpConnection.TCP_ACK, sequence = 0, payload = ByteArray(0))

            for (index in 1..Iap2UsbMuxTcpConnection.MAX_OUT_OF_ORDER_SEGMENTS) {
                conn.onPacket(Iap2UsbMuxTcpConnection.TCP_ACK, sequence = 1 + index * 10, payload = ascii("x"))
            }
            assertTrue("within cap should not reset", transport.removed.isEmpty())

            // One more distinct gap exceeds cap -> RST.
            conn.onPacket(
                Iap2UsbMuxTcpConnection.TCP_ACK,
                sequence = 1 + (Iap2UsbMuxTcpConnection.MAX_OUT_OF_ORDER_SEGMENTS + 1) * 10,
                payload = ascii("y"),
            )
            assertEquals(Iap2UsbMuxTcpConnection.TCP_RST or Iap2UsbMuxTcpConnection.TCP_ACK, transport.sent.last().flags)
            assertEquals(1, transport.removed.size)
        }
    }

    private fun readAllAvailable(conn: Iap2UsbMuxTcpConnection, expectedBytes: Int): ByteArray {
        val out = ByteArray(expectedBytes)
        var offset = 0
        while (offset < expectedBytes) {
            val chunk = conn.recv(expectedBytes - offset, 200)
            assertTrue("unexpected timeout/EOF at offset=$offset", chunk != null && chunk.isNotEmpty())
            chunk!!.copyInto(out, offset)
            offset += chunk.size
        }
        return out
    }

    private fun ascii(text: String): ByteArray = text.toByteArray(StandardCharsets.US_ASCII)
}
