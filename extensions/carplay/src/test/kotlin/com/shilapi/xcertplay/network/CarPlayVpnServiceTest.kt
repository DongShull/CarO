package com.shilapi.xcertplay.network

import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayDisplayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayListenerIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.AirPlayTcpAccepted
import com.shilapi.xcertplay.airplay.PairingStore
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CarPlayVpnServiceTest {
    private val loopback = InetAddress.getByName("127.0.0.1")

    @Test fun socketAndRuntimeFailuresInConnectionSetupLeaveListenerRunning() {
        val accepted = AtomicInteger()
        val service = attach(object : AirPlaySessionListener {
            override fun onTcpAccepted(event: AirPlayTcpAccepted) {
                when (accepted.incrementAndGet()) {
                    1 -> throw SocketException("connection reset during setup")
                    2 -> error("connection callback failed")
                }
            }
        })

        try {
            repeat(2) { connect(service).use(::assertClosedByPeer) }
            connect(service).use(::assertOptionsResponds)
            assertEquals(3, accepted.get())
            assertTrue(service.isAttached())
        } finally {
            service.detach()
        }
    }

    @Test fun rejectsFifthSessionWhileFourConnectionsRemainOpen() {
        val service = attach(object : AirPlaySessionListener {})
        val clients = mutableListOf<Socket>()
        try {
            repeat(4) {
                val socket = connect(service)
                clients += socket
                assertOptionsResponds(socket)
            }
            connect(service).use(::assertClosedByPeer)
            assertTrue(service.isAttached())
        } finally {
            clients.forEach { it.close() }
            service.detach()
        }
    }

    private fun attach(listener: AirPlaySessionListener): CarPlayVpnService {
        val service = CarPlayVpnService()
        val result = service.attachWireless(
            bindAddress = loopback,
            config = AirPlayConfig(
                "Test", "00:00:00:00:00:01", "00:00:00:00:00:02", "1",
                AirPlayDisplayConfig(800, 480), port = 0,
            ),
            identity = AirPlayIdentity.generate(),
            pairings = PairingStore(),
            mfi = null,
            listener = listener,
            media = object : AirPlayMediaHandler {},
            listenerIdentity = AirPlayListenerIdentity(1),
        )
        assertEquals(CarPlayVpnService.AttachResult.Started, result)
        return service
    }

    private fun connect(service: CarPlayVpnService): Socket =
        Socket(loopback, checkNotNull(service.boundPort())).apply { soTimeout = 5_000 }

    private fun assertClosedByPeer(socket: Socket) {
        try {
            assertEquals(-1, socket.getInputStream().read())
        } catch (_: SocketException) {
            // SO_LINGER also allows a reset when the receiver closes immediately.
        }
    }

    private fun assertOptionsResponds(socket: Socket) {
        socket.getOutputStream().write("OPTIONS * RTSP/1.0\r\nCSeq: 1\r\n\r\n".toByteArray(Charsets.US_ASCII))
        val response = socket.getInputStream().bufferedReader(Charsets.US_ASCII).readLine()
        assertTrue("Expected a response from the accepted session: $response", response.startsWith("RTSP/1.0 "))
    }
}
