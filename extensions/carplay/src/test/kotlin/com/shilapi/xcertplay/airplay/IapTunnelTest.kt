package com.shilapi.xcertplay.airplay

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IapTunnelTest {
    private val key = ByteArray(32) { (it + 1).toByte() }
    private val loopback = InetAddress.getLoopbackAddress()

    @Test fun singleAcceptClosesListenersAndPreservesCounterAcrossMultipleFrames() {
        val received = CopyOnWriteArrayList<ByteArray>()
        val openCount = AtomicInteger()
        val closedErrors = CopyOnWriteArrayList<Throwable?>()
        val twoFrames = CountDownLatch(2)

        val tunnel = IapTunnel(key, expectedPeer = loopback, bindAddress = loopback)
        try {
            val port = tunnel.listen(
                object : IapTunnel.Listener {
                    override fun onOpen(remoteAddress: String?) {
                        openCount.incrementAndGet()
                    }

                    override fun onIap(bytes: ByteArray) {
                        received.add(bytes)
                        twoFrames.countDown()
                    }

                    override fun onClosed(cause: Throwable?) {
                        closedErrors.add(cause)
                    }
                },
            )

            Socket(loopback, port).use { first ->
                assertTrue(tunnel.awaitPeerConnection(2_000))
                val out = first.getOutputStream()
                out.write(sealCommFrame(key, counter = 0L, payload = "msg0".asciiBytes()))
                out.flush()

                // Listening socket(s) must close after first accept so a second connection cannot reset counters.
                assertTrue("second connection should be refused", waitUntilPortRefused(loopback, port))

                out.write(sealCommFrame(key, counter = 1L, payload = "msg1".asciiBytes()))
                out.flush()
                assertTrue("expected both iAP frames", twoFrames.await(2, TimeUnit.SECONDS))
            }

            // Even after EOF, reconnecting to replay counter-0 frame must be refused.
            assertTrue("reconnect after EOF should be refused", waitUntilPortRefused(loopback, port))
            assertEquals(1, openCount.get())
            assertEquals(2, received.size)
            assertArrayEquals("msg0".asciiBytes(), received[0])
            assertArrayEquals("msg1".asciiBytes(), received[1])
            assertTrue("closing secondary listener must not signal onClosed", closedErrors.isEmpty())
        } finally {
            tunnel.close()
        }
    }

    @Test fun closeClosesActivePeerSocket() {
        val tunnel = IapTunnel(key, expectedPeer = loopback, bindAddress = loopback)
        val port = tunnel.listen(object : IapTunnel.Listener {})
        Socket(loopback, port).use { client ->
            assertTrue(tunnel.awaitPeerConnection(2_000))
            tunnel.close()
            client.soTimeout = 2_000
            val eof = try {
                client.getInputStream().read() < 0
            } catch (_: Exception) {
                true
            }
            assertTrue("closing tunnel should close accepted client socket", eof)
        }
    }

    private fun waitUntilPortRefused(host: InetAddress, port: Int): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            try {
                Socket().use { probe ->
                    probe.connect(InetSocketAddress(host, port), 150)
                }
                Thread.sleep(20)
            } catch (_: Exception) {
                return true
            }
        }
        return false
    }

    private fun sealCommFrame(key: ByteArray, counter: Long, payload: ByteArray): ByteArray {
        val pkgSize = 32 + payload.size
        val pkg = ByteArray(pkgSize)
        pkg[0] = ((pkgSize ushr 24) and 0xff).toByte()
        pkg[1] = ((pkgSize ushr 16) and 0xff).toByte()
        pkg[2] = ((pkgSize ushr 8) and 0xff).toByte()
        pkg[3] = (pkgSize and 0xff).toByte()
        "comm".asciiBytes().copyInto(pkg, 16)
        payload.copyInto(pkg, 32)
        val aad = byteArrayOf((pkg.size and 0xff).toByte(), ((pkg.size ushr 8) and 0xff).toByte())
        val sealed = AirPlayCrypto.chachaSeal(key, AirPlayCrypto.nonce64(counter), pkg, aad)
        return aad + sealed
    }
}
