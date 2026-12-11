package com.shilapi.xcertplay.adb

import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalAdbTest {
    private val keyPair: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    @Test fun shellReassemblesMultiByteUtf8AcrossWrteBoundaries() {
        val utf8Bytes = "  你好CarO  \n".toByteArray(Charsets.UTF_8)
        // Split right in the middle of the first 3-byte UTF-8 character.
        val splitIndex = 3
        FakeAdbd { socket ->
            acceptCnxn(socket)
            val open = AdbPacket.read(socket.getInputStream())
            assertEquals(AdbPacket.OPEN, open.command)
            val local = open.arg0
            val remote = 77
            writePacket(socket, AdbPacket(AdbPacket.OKAY, remote, local, ByteArray(0)))
            writePacket(socket, AdbPacket(AdbPacket.WRTE, remote, local, utf8Bytes.copyOfRange(0, splitIndex)))
            assertEquals(AdbPacket.OKAY, AdbPacket.read(socket.getInputStream()).command)
            writePacket(socket, AdbPacket(AdbPacket.WRTE, remote, local, utf8Bytes.copyOfRange(splitIndex, utf8Bytes.size)))
            assertEquals(AdbPacket.OKAY, AdbPacket.read(socket.getInputStream()).command)
            writePacket(socket, AdbPacket(AdbPacket.CLSE, remote, local, ByteArray(0)))
        }.use { server ->
            LocalAdb(keyPair, "127.0.0.1", server.port).use { adb ->
                assertEquals(LocalAdb.Access.READY, adb.connect(mayAsk = false))
                assertEquals("你好CarO", adb.shell("echo hi", 2_000))
            }
        }
    }

    @Test fun shellRejectsOutputExceedingLimitAndClosesSocket() {
        val peerClosed = AtomicBoolean(false)
        FakeAdbd { socket ->
            acceptCnxn(socket)
            val open = AdbPacket.read(socket.getInputStream())
            val local = open.arg0
            val remote = 88
            writePacket(socket, AdbPacket(AdbPacket.OKAY, remote, local, ByteArray(0)))
            val chunk = ByteArray(64 * 1024) { 'A'.code.toByte() }
            try {
                // 17 * 64 KiB > 1 MiB (MAX_SHELL_OUTPUT_BYTES).
                repeat(17) {
                    writePacket(socket, AdbPacket(AdbPacket.WRTE, remote, local, chunk))
                    AdbPacket.read(socket.getInputStream())
                }
            } catch (_: Exception) {
                peerClosed.set(true)
            }
        }.use { server ->
            LocalAdb(keyPair, "127.0.0.1", server.port).use { adb ->
                assertEquals(LocalAdb.Access.READY, adb.connect(mayAsk = false))
                assertNull(adb.shell("cat /dev/zero", 3_000))
            }
        }
        assertTrue("oversized shell output should close the ADB socket", peerClosed.get())
    }

    @Test fun shellEnforcesTotalDeadlineAgainstContinuousDrip() {
        FakeAdbd { socket ->
            acceptCnxn(socket)
            val open = AdbPacket.read(socket.getInputStream())
            val local = open.arg0
            val remote = 99
            writePacket(socket, AdbPacket(AdbPacket.OKAY, remote, local, ByteArray(0)))
            try {
                repeat(100) {
                    writePacket(socket, AdbPacket(AdbPacket.WRTE, remote, local, byteArrayOf('x'.code.toByte())))
                    AdbPacket.read(socket.getInputStream())
                    Thread.sleep(40)
                }
            } catch (_: Exception) {
                // expected when client closes on total deadline
            }
        }.use { server ->
            LocalAdb(keyPair, "127.0.0.1", server.port).use { adb ->
                assertEquals(LocalAdb.Access.READY, adb.connect(mayAsk = false))
                val startedNs = System.nanoTime()
                val result = adb.shell("drip", readTimeoutMillis = 250)
                val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
                assertNull("dripping shell command should abort at total deadline", result)
                assertTrue("shell should terminate near 250ms deadline, took ${elapsedMs}ms", elapsedMs < 1_500L)
            }
        }
    }

    @Test fun shellRecoversAutomaticallyFromStaleSocketAfterPeerDisconnect() {
        val connections = AtomicInteger()
        val firstDropped = CountDownLatch(1)
        FakeAdbd { socket ->
            val connNumber = connections.incrementAndGet()
            acceptCnxn(socket)
            val open = AdbPacket.read(socket.getInputStream())
            assertEquals(AdbPacket.OPEN, open.command)
            val local = open.arg0
            val remote = 10 + connNumber
            writePacket(socket, AdbPacket(AdbPacket.OKAY, remote, local, ByteArray(0)))
            val body = if (connNumber == 1) "ok1\n" else "ok2\n"
            writePacket(socket, AdbPacket(AdbPacket.WRTE, remote, local, body.toByteArray()))
            assertEquals(AdbPacket.OKAY, AdbPacket.read(socket.getInputStream()).command)
            writePacket(socket, AdbPacket(AdbPacket.CLSE, remote, local, ByteArray(0)))
            assertEquals(AdbPacket.CLSE, AdbPacket.read(socket.getInputStream()).command)
            if (connNumber == 1) {
                // Close server side right after the first command to simulate adbd restart / idle close.
                socket.close()
                firstDropped.countDown()
            }
        }.use { server ->
            LocalAdb(keyPair, "127.0.0.1", server.port).use { adb ->
                assertEquals(LocalAdb.Access.READY, adb.connect(mayAsk = false))
                assertEquals("ok1", adb.shell("first", 2_000))
                assertTrue(firstDropped.await(2, TimeUnit.SECONDS))
                Thread.sleep(50) // allow TCP FIN to reach local socket

                // Reusing the stale socket must reconnect once and succeed on the very first command.
                assertEquals(LocalAdb.Access.READY, adb.connect(mayAsk = false))
                assertEquals("ok2", adb.shell("second", 2_000))
                assertEquals(2, connections.get())
            }
        }
    }

    @Test fun openShellRecoversAutomaticallyFromStaleSocketAfterPeerDisconnect() {
        val connections = AtomicInteger()
        val firstClosed = CountDownLatch(1)
        FakeAdbd { socket ->
            val connNumber = connections.incrementAndGet()
            acceptCnxn(socket)
            if (connNumber == 1) {
                socket.close()
                firstClosed.countDown()
                return@FakeAdbd
            }
            val open = AdbPacket.read(socket.getInputStream())
            assertEquals(AdbPacket.OPEN, open.command)
            val local = open.arg0
            val remote = 42
            writePacket(socket, AdbPacket(AdbPacket.OKAY, remote, local, ByteArray(0)))
            val req = AdbPacket.read(socket.getInputStream())
            assertEquals(AdbPacket.WRTE, req.command)
            writePacket(socket, AdbPacket(AdbPacket.OKAY, remote, local, ByteArray(0)))
            writePacket(socket, AdbPacket(AdbPacket.WRTE, remote, local, "pong\ndone\n".toByteArray()))
            assertEquals(AdbPacket.OKAY, AdbPacket.read(socket.getInputStream()).command)
        }.use { server ->
            LocalAdb(keyPair, "127.0.0.1", server.port).use { adb ->
                assertEquals(LocalAdb.Access.READY, adb.connect(mayAsk = false))
                assertTrue(firstClosed.await(2, TimeUnit.SECONDS))
                Thread.sleep(50)

                val interactive = adb.openShell("sh")
                assertNotNull("openShell should recover on stale socket", interactive)
                interactive!!.use {
                    assertEquals("pong", it.exchangeBounded("ping", 2_000))
                }
                assertEquals(2, connections.get())
            }
        }
    }

    @Test fun shellDoesNotRetryAfterCommandWasAcceptedOrOnTimeout() {
        // Mid-command disconnect after OKAY must NOT re-execute the command.
        run {
            val connections = AtomicInteger()
            FakeAdbd { socket ->
                connections.incrementAndGet()
                acceptCnxn(socket)
                // First command succeeds to leave an open reusable socket.
                val first = AdbPacket.read(socket.getInputStream())
                writePacket(socket, AdbPacket(AdbPacket.OKAY, 11, first.arg0, ByteArray(0)))
                writePacket(socket, AdbPacket(AdbPacket.WRTE, 11, first.arg0, "one".toByteArray()))
                AdbPacket.read(socket.getInputStream())
                writePacket(socket, AdbPacket(AdbPacket.CLSE, 11, first.arg0, ByteArray(0)))
                AdbPacket.read(socket.getInputStream())

                // Second command gets OKAY, then socket drops before CLSE -> must not retry.
                val second = AdbPacket.read(socket.getInputStream())
                writePacket(socket, AdbPacket(AdbPacket.OKAY, 12, second.arg0, ByteArray(0)))
                socket.close()
            }.use { server ->
                LocalAdb(keyPair, "127.0.0.1", server.port).use { adb ->
                    assertEquals("one", adb.shell("first", 2_000))
                    assertNull(adb.shell("non-idempotent", 2_000))
                    assertEquals("must not reconnect and re-run after OKAY", 1, connections.get())
                }
            }
        }

        // Timeout waiting for OPEN reply on a live socket must NOT retry.
        run {
            val connections = AtomicInteger()
            FakeAdbd { socket ->
                connections.incrementAndGet()
                acceptCnxn(socket)
                val first = AdbPacket.read(socket.getInputStream())
                writePacket(socket, AdbPacket(AdbPacket.OKAY, 21, first.arg0, ByteArray(0)))
                writePacket(socket, AdbPacket(AdbPacket.CLSE, 21, first.arg0, ByteArray(0)))
                AdbPacket.read(socket.getInputStream())

                // Receive second OPEN and intentionally stall past timeout.
                AdbPacket.read(socket.getInputStream())
                Thread.sleep(1_000)
            }.use { server ->
                LocalAdb(keyPair, "127.0.0.1", server.port).use { adb ->
                    assertEquals("", adb.shell("first", 2_000))
                    assertNull(adb.shell("slow-open", 200))
                    assertEquals("must not retry on timeout", 1, connections.get())
                }
            }
        }
    }

    private fun acceptCnxn(socket: Socket) {
        val cnxn = AdbPacket.read(socket.getInputStream())
        assertEquals(AdbPacket.CNXN, cnxn.command)
        writePacket(
            socket,
            AdbPacket(AdbPacket.CNXN, AdbPacket.VERSION, AdbPacket.MAX_PAYLOAD, "device::\u0000".toByteArray()),
        )
    }

    private fun writePacket(socket: Socket, packet: AdbPacket) {
        val out = socket.getOutputStream()
        out.write(packet.encode())
        out.flush()
    }

    private class FakeAdbd(
        private val handler: (Socket) -> Unit,
    ) : Closeable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val closed = AtomicBoolean(false)
        private val clientSockets = CopyOnWriteArrayList<Socket>()
        val port: Int = server.localPort

        private val acceptThread = Thread({
            while (!closed.get()) {
                val client = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                clientSockets.add(client)
                Thread({
                    try {
                        client.use(handler)
                    } catch (_: Exception) {
                    } finally {
                        clientSockets.remove(client)
                    }
                }, "fake-adbd-conn").apply { isDaemon = true; start() }
            }
        }, "fake-adbd-accept").apply { isDaemon = true; start() }

        override fun close() {
            closed.set(true)
            runCatching { server.close() }
            clientSockets.forEach { runCatching { it.close() } }
            acceptThread.join(1_000)
        }
    }
}
