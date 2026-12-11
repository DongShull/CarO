package com.shilapi.xcertplay.adb

import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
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
