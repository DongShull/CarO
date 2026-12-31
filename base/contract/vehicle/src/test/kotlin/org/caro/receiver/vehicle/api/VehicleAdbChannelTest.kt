package org.caro.receiver.vehicle.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** 契约里默认的 ADB 通道流程（静默检查、请求授权轮询、弹框回调与连接关闭）。纯 JVM，无安卓依赖。 */
class VehicleAdbChannelTest {

    private class FakeConnection(
        private val handshake: AdbHandshake,
        val label: String,
    ) : VehicleAdbConnection {
        var connectMayAsk: Boolean? = null
        var closed = false

        override fun connect(mayAsk: Boolean, handshakeTimeoutMillis: Int, commandTimeoutMillis: Int): AdbHandshake {
            connectMayAsk = mayAsk
            return handshake
        }

        override fun shell(command: String): String = "$label:$command"

        override fun stream(command: String, onOutput: (String) -> Unit) {
            onOutput("$label:$command\n")
        }

        override fun close() {
            closed = true
        }
    }

    private class FakeChannel(
        private val openable: Boolean = true,
        private val handshakes: MutableList<AdbHandshake> = mutableListOf(),
    ) : VehicleAdbChannel {
        val connections = mutableListOf<FakeConnection>()

        override fun open(connectTimeoutMillis: Int): VehicleAdbConnection? {
            if (!openable) return null
            val handshake = handshakes.removeFirstOrNull() ?: AdbHandshake.NOT_APPROVED
            return FakeConnection(handshake, "c${connections.size}").also { connections += it }
        }
    }

    @Test
    fun silentRunUsesSignedAttemptWithoutAskingAndClosesConnection() {
        val channel = FakeChannel(handshakes = mutableListOf(AdbHandshake.READY))
        var prompted = 0
        val result = channel.run(
            ask = false,
            onAuthorizationRequested = { prompted++ },
        ) { connection -> connection.shell("id") }

        assertEquals(AdbChannelResult.Ok("c0:id"), result)
        assertEquals(1, channel.connections.size)
        assertEquals(false, channel.connections[0].connectMayAsk)
        assertTrue(channel.connections[0].closed)
        assertEquals(0, prompted)
    }

    @Test
    fun silentRunNeverAsksWhenNotApproved() {
        val channel = FakeChannel(handshakes = mutableListOf(AdbHandshake.NOT_APPROVED))
        var prompted = 0
        val result = channel.run(
            ask = false,
            onAuthorizationRequested = { prompted++ },
        ) { connection -> connection.shell("id") }

        assertIs<AdbChannelResult.NotApproved>(result)
        assertEquals(0, prompted)
        assertEquals(1, channel.connections.size)
        assertTrue(channel.connections[0].closed)
    }

    @Test
    fun adbOffWhenLocalPortNotReachable() {
        val channel = FakeChannel(openable = false)
        val result = channel.run(ask = false) { connection -> connection.shell("id") }
        assertIs<AdbChannelResult.AdbOff>(result)
        assertTrue(channel.connections.isEmpty())
    }

    @Test
    fun askModePromptsOnceThenPollsUntilApprovedAndClosesEveryConnection() {
        val channel = FakeChannel(
            handshakes = mutableListOf(AdbHandshake.NOT_APPROVED, AdbHandshake.NOT_APPROVED, AdbHandshake.READY),
        )
        var prompted = 0
        val result = channel.run(
            ask = true,
            approvalTimeoutMillis = 2_000L,
            approvalPollMillis = 1L,
            onAuthorizationRequested = { prompted++ },
        ) { connection -> connection.shell("id") }

        assertEquals(AdbChannelResult.Ok("c2:id"), result)
        assertEquals(1, prompted)
        assertEquals(3, channel.connections.size)
        assertEquals(true, channel.connections[0].connectMayAsk)
        assertEquals(false, channel.connections[1].connectMayAsk)
        assertEquals(false, channel.connections[2].connectMayAsk)
        assertTrue(channel.connections.all { it.closed })
    }

    @Test
    fun askModeTimesOutAsNotApprovedWithoutLeavingPromptOpen() {
        val channel = FakeChannel(handshakes = mutableListOf(AdbHandshake.NOT_APPROVED))
        var prompted = 0
        val result = channel.run(
            ask = true,
            approvalTimeoutMillis = 0L,
            approvalPollMillis = 1L,
            onAuthorizationRequested = { prompted++ },
        ) { connection -> connection.shell("id") }

        assertIs<AdbChannelResult.NotApproved>(result)
        assertEquals(1, prompted)
        assertEquals(true, channel.connections.first().connectMayAsk)
        assertTrue(channel.connections.first().closed)
    }

    @Test
    fun handshakeFailuresMapToTlsOnlyAndFailed() {
        val tls = FakeChannel(handshakes = mutableListOf(AdbHandshake.TLS_ONLY))
        assertIs<AdbChannelResult.TlsOnly>(tls.run(ask = false) { it.shell("id") })
        assertTrue(tls.connections.all { it.closed })

        val failed = FakeChannel(handshakes = mutableListOf(AdbHandshake.FAILED))
        assertIs<AdbChannelResult.Failed>(failed.run(ask = false) { it.shell("id") })
        assertTrue(failed.connections.all { it.closed })
    }
}
