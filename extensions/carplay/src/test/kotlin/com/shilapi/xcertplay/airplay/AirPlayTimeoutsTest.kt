package com.shilapi.xcertplay.airplay

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AirPlayTimeoutsTest {
    private val loopback = InetAddress.getLoopbackAddress()

    @Test fun preAuthIdleControlConnectionClosesAfterTimeout() {
        val ended = CountDownLatch(1)
        val (client, server) = loopbackSocketPair()
        val session = newSession(server, onEnded = { ended.countDown() }).apply {
            preAuthTimeoutMillis = 200L
        }
        try {
            session.start()
            assertTrue("idle pre-auth session should close after timeout", ended.await(2, TimeUnit.SECONDS))
            assertTrue(session.isClosed)
        } finally {
            session.close()
            safeClose(client)
        }
    }

    @Test fun preAuthSlowlorisDripClosesAtTotalDeadline() {
        val ended = CountDownLatch(1)
        val (client, server) = loopbackSocketPair()
        val session = newSession(server, onEnded = { ended.countDown() }).apply {
            preAuthTimeoutMillis = 300L
        }
        try {
            session.start()
            val out = client.getOutputStream()
            val dripper = Thread {
                try {
                    while (!session.isClosed) {
                        out.write('G'.code)
                        out.flush()
                        Thread.sleep(40)
                    }
                } catch (_: Exception) {
                }
            }.apply { isDaemon = true; start() }
            assertTrue("dripping pre-auth peer must still hit total deadline", ended.await(2, TimeUnit.SECONDS))
            assertTrue(session.isClosed)
            dripper.join(1_000)
        } finally {
            session.close()
            safeClose(client)
        }
    }

    @Test fun verifiedControlConnectionClearsPreAuthTimeout() {
        val ended = CountDownLatch(1)
        val pairings = PairingStore()
        val controller = AirPlayCrypto.ed25519Generate()
        pairings.save("controller", controller.publicKey)
        val (client, server) = loopbackSocketPair()
        val session = newSession(server, pairings = pairings, onEnded = { ended.countDown() }).apply {
            preAuthTimeoutMillis = 250L
        }
        try {
            session.start()
            client.soTimeout = 2_000
            val out = client.getOutputStream()
            val input = client.getInputStream()

            // Perform real /pair-verify M1 + M3 over TCP so runControl installs cipher.
            val ephemeral = AirPlayCrypto.x25519Generate()
            val m1Body = pairingTlv(1, Tlv8Item(3, ephemeral.publicKey))
            out.write(rtspRequest("POST", "/pair-verify", 1, m1Body))
            out.flush()
            val m2 = readRtspBody(input)
            val serverPublicKey = checkNotNull(Tlv8Codec.decode(m2)[3])

            val id = "controller".asciiBytes()
            val shared = AirPlayCrypto.x25519Shared(ephemeral.privateKey, serverPublicKey)
            val verifyKey = AirPlayCrypto.hkdfSha512(
                shared,
                "Pair-Verify-Encrypt-Salt".asciiBytes(),
                "Pair-Verify-Encrypt-Info".asciiBytes(),
            )
            val signature = AirPlayCrypto.ed25519Sign(controller.privateKey, ephemeral.publicKey + id + serverPublicKey)
            val proof = Tlv8Codec.encode(listOf(Tlv8Item(1, id), Tlv8Item(10, signature)))
            val sealed = AirPlayCrypto.chachaSeal(verifyKey, AirPlayCrypto.nonceLabel("PV-Msg03"), proof)
            val m3Body = pairingTlv(3, Tlv8Item(5, sealed))
            out.write(rtspRequest("POST", "/pair-verify", 2, m3Body))
            out.flush()
            val m4 = readRtspBody(input)
            assertNull(Tlv8Codec.decode(m4)[7])

            // Stay legitimately idle longer than preAuthTimeoutMillis; verified session must stay open.
            assertFalse("verified session must not time out while idle", ended.await(450, TimeUnit.MILLISECONDS))
            assertFalse(session.isClosed)
        } finally {
            session.close()
            safeClose(client)
        }
    }

    @Test fun acceptFromEnforcesDeadlineAndRejectedConnectionLimit() {
        // Deadline with no connections.
        ServerSocket(0, 5, loopback).use { server ->
            try {
                server.acceptFrom(loopback, timeoutMillis = 120L)
                fail("expected SocketTimeoutException on idle acceptFrom")
            } catch (_: SocketTimeoutException) {
                // expected
            }
        }

        // Flood of wrong-IP connections hits maxRejected instead of looping forever.
        val unexpectedPeer = InetAddress.getByName("192.0.2.1")
        ServerSocket(0, 16, loopback).use { server ->
            val rejected = AtomicInteger()
            val port = server.localPort
            val flood = Thread {
                repeat(5) {
                    runCatching { Socket(loopback, port).use {} }
                }
            }.apply { isDaemon = true; start() }
            try {
                server.acceptFrom(
                    expected = unexpectedPeer,
                    timeoutMillis = 5_000L,
                    maxRejected = 3,
                    onRejected = { rejected.incrementAndGet() },
                )
                fail("expected SocketTimeoutException after maxRejected connections")
            } catch (_: SocketTimeoutException) {
                assertEquals(3, rejected.get())
            } finally {
                flood.join(1_000)
            }
        }
    }

    @Test fun screenStreamAndIapTunnelEnforceAcceptTimeout() {
        val key = ByteArray(32) { (it + 3).toByte() }

        val screenClosed = CountDownLatch(1)
        val screenError = AtomicReference<Throwable?>()
        val screen = ScreenStream(key, loopback).apply { acceptTimeoutMillis = 150L }
        try {
            screen.listen(
                object : ScreenStream.Listener {
                    override fun onClosed(cause: Throwable?) {
                        screenError.set(cause)
                        screenClosed.countDown()
                    }
                },
            )
            assertTrue("ScreenStream should time out accept", screenClosed.await(2, TimeUnit.SECONDS))
            assertTrue(screenError.get() is SocketTimeoutException)
        } finally {
            screen.close()
        }

        val tunnelClosed = CountDownLatch(1)
        val tunnelError = AtomicReference<Throwable?>()
        val tunnel = IapTunnel(key, expectedPeer = loopback, bindAddress = loopback).apply {
            acceptTimeoutMillis = 150L
        }
        try {
            tunnel.listen(
                object : IapTunnel.Listener {
                    override fun onClosed(cause: Throwable?) {
                        tunnelError.set(cause)
                        tunnelClosed.countDown()
                    }
                },
            )
            assertFalse("awaitPeerConnection should return false on accept timeout", tunnel.awaitPeerConnection(2_000))
            assertTrue("IapTunnel should report accept timeout", tunnelClosed.await(2, TimeUnit.SECONDS))
            assertTrue(tunnelError.get() is SocketTimeoutException)
        } finally {
            tunnel.close()
        }
    }

    @Test fun eventAcceptTimeoutClosesSession() {
        val ended = CountDownLatch(1)
        val (client, server) = loopbackSocketPair()
        val session = newVerifiedSession(server, onEnded = { ended.countDown() }).apply {
            acceptTimeoutMillis = 150L
        }
        try {
            val setupBody = BplistCodec.encode(mapOf("deviceID" to "AA:BB:CC:DD:EE:FF"))
            val response = session.handle(
                RtspMessage.Request("SETUP", "/session", "RTSP/1.0", emptyMap(), setupBody),
                encrypted = true,
            )
            assertEquals(200, response.status ?: 200)
            assertTrue("unconnected eventPort should time out and close session", ended.await(2, TimeUnit.SECONDS))
            assertTrue(session.isClosed)
        } finally {
            session.close()
            safeClose(client)
        }
    }

    @Test fun eventChannelAsyncWriterDeliversAndDoesNotBlockCallerWhenPeerStalls() {
        val ended = CountDownLatch(1)
        val (ctrlClient, ctrlServer) = loopbackSocketPair()
        val session = newVerifiedSession(ctrlServer, onEnded = { ended.countDown() }).apply {
            eventWriteTimeoutMillis = 250L
        }
        try {
            val setupBody = BplistCodec.encode(mapOf("deviceID" to "AA:BB:CC:DD:EE:FF"))
            val response = session.handle(
                RtspMessage.Request("SETUP", "/session", "RTSP/1.0", emptyMap(), setupBody),
                encrypted = true,
            )
            val eventPort = ((BplistCodec.decode(response.body) as Map<*, *>)["eventPort"] as Number).toInt()
            val shared = checkNotNull(session.sharedSecret)
            val serverWriteKey = AirPlayCrypto.hkdfSha512(
                shared,
                "Events-Salt".asciiBytes(),
                "Events-Write-Encryption-Key".asciiBytes(),
                32,
            )
            val clientReadCipher = ControlCipher(serverWriteKey, ByteArray(32))

            Socket().use { eventClient ->
                eventClient.receiveBufferSize = 4096
                eventClient.connect(InetSocketAddress(loopback, eventPort), 2_000)
                eventClient.soTimeout = 2_000

                // Wait for async EventWriter to become ready and deliver one normal command.
                var queued = false
                val readyDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (!queued && System.nanoTime() < readyDeadline) {
                    queued = session.sendCommand(mapOf("type" to "ping"))
                    if (!queued) Thread.sleep(10)
                }
                assertTrue("command should enqueue once event channel is ready", queued)

                val rxBuf = GrowableByteBuffer()
                val plainBuf = ControlFrameBuffer()
                val tmp = ByteArray(4096)
                var receivedRequest: RtspMessage.Request? = null
                while (receivedRequest == null) {
                    val n = eventClient.getInputStream().read(tmp)
                    assertTrue(n > 0)
                    rxBuf.append(tmp, 0, n)
                    clientReadCipher.decryptBuffered(rxBuf) { plainBuf.append(it) }
                    receivedRequest = plainBuf.drain().firstOrNull()
                }
                assertEquals("POST", receivedRequest.method)
                assertEquals("/command", receivedRequest.path)
                val decoded = BplistCodec.decode(receivedRequest.body) as Map<*, *>
                assertEquals("ping", decoded["type"])

                // Stop reading from eventClient and flood large commands; caller must NEVER block.
                val bigPayload = ByteArray(128 * 1024) { 0x33 }
                var dropped = false
                val callStart = System.nanoTime()
                for (i in 0 until 80) {
                    val singleStart = System.nanoTime()
                    val ok = session.sendCommand(mapOf("type" to "flood", "data" to bigPayload))
                    val singleMillis = (System.nanoTime() - singleStart) / 1_000_000L
                    assertTrue("sendCommand must stay non-blocking, took ${singleMillis}ms", singleMillis < 500L)
                    if (!ok) {
                        dropped = true
                        break
                    }
                }
                val totalCallMillis = (System.nanoTime() - callStart) / 1_000_000L
                assertTrue("flood enqueue loop must return quickly, took ${totalCallMillis}ms", totalCallMillis < 2_000L)
                assertTrue("bounded queue should shed load when peer stops reading", dropped)

                // Watchdog must close the stalled event socket and end the session cleanly.
                assertTrue("stalled event write should time out and end session", ended.await(5, TimeUnit.SECONDS))
                assertTrue(session.isClosed)
            }
        } finally {
            session.close()
            safeClose(ctrlClient)
        }
    }

    private fun loopbackSocketPair(): Pair<Socket, Socket> {
        ServerSocket(0, 1, loopback).use { server ->
            val client = Socket(loopback, server.localPort)
            val accepted = server.accept()
            return client to accepted
        }
    }

    private fun newSession(
        socket: Socket,
        pairings: PairingStore = PairingStore(),
        onEnded: () -> Unit = {},
    ): AirPlaySession = AirPlaySession(
        socket = socket,
        config = AirPlayConfig(
            "Test",
            "00:00:00:00:00:01",
            "00:00:00:00:00:02",
            "1",
            AirPlayDisplayConfig(800, 480),
        ),
        identity = AirPlayIdentity.generate(),
        pairings = pairings,
        mfi = null,
        listener = object : AirPlaySessionListener {
            override fun onSessionEnded(session: AirPlaySession) = onEnded()
        },
        media = object : AirPlayMediaHandler {},
    )

    private fun newVerifiedSession(
        socket: Socket,
        onEnded: () -> Unit = {},
    ): AirPlaySession {
        val pairings = PairingStore()
        val session = newSession(socket, pairings = pairings, onEnded = onEnded)
        val id = "controller".asciiBytes()
        val controller = AirPlayCrypto.ed25519Generate()
        pairings.save("controller", controller.publicKey)
        val ephemeral = AirPlayCrypto.x25519Generate()
        val start = session.handle(
            RtspMessage.Request("POST", "/pair-verify", "RTSP/1.0", emptyMap(), pairingTlv(1, Tlv8Item(3, ephemeral.publicKey))),
            encrypted = false,
        )
        val serverPublicKey = checkNotNull(Tlv8Codec.decode(start.body)[3])
        val shared = AirPlayCrypto.x25519Shared(ephemeral.privateKey, serverPublicKey)
        val key = AirPlayCrypto.hkdfSha512(
            shared,
            "Pair-Verify-Encrypt-Salt".asciiBytes(),
            "Pair-Verify-Encrypt-Info".asciiBytes(),
        )
        val signature = AirPlayCrypto.ed25519Sign(controller.privateKey, ephemeral.publicKey + id + serverPublicKey)
        val proof = Tlv8Codec.encode(listOf(Tlv8Item(1, id), Tlv8Item(10, signature)))
        val sealed = AirPlayCrypto.chachaSeal(key, AirPlayCrypto.nonceLabel("PV-Msg03"), proof)
        session.handle(
            RtspMessage.Request("POST", "/pair-verify", "RTSP/1.0", emptyMap(), pairingTlv(3, Tlv8Item(5, sealed))),
            encrypted = false,
        )
        val keys = checkNotNull(session.pairVerify.controlKeys)
        session.cipher = ControlCipher(keys.readKey, keys.writeKey)
        return session
    }

    private fun rtspRequest(method: String, path: String, cseq: Int, body: ByteArray): ByteArray {
        val head = "$method $path RTSP/1.0\r\nCSeq: $cseq\r\nContent-Length: ${body.size}\r\n\r\n"
        return head.toByteArray(Charsets.US_ASCII) + body
    }

    private fun readRtspBody(input: java.io.InputStream): ByteArray {
        val buf = ControlFrameBuffer()
        val tmp = ByteArray(4096)
        while (true) {
            val n = input.read(tmp)
            assertTrue("unexpected EOF reading RTSP response", n > 0)
            buf.append(tmp, n)
            val msgs = buf.drain()
            if (msgs.isNotEmpty()) return msgs.first().body
        }
    }
}
