package io.github.dongshull.caro.core.common.adb

import io.github.dongshull.caro.core.common.MalformedMessageException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.KeyPairGenerator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AdbClientTest {
    private val nonRsaKeys = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()

    private fun client(bytes: ByteArray) =
        AdbClient(bytes.inputStream(), ByteArrayOutputStream(), nonRsaKeys, "test")

    @Test
    fun rejectsDamagedHandshakeAndNonRsaAuthentication() {
        val damaged = AdbMessage(AdbMessage.CNXN, 0, 0, byteArrayOf(1)).encode()
        damaged[AdbMessage.HEADER] = 2
        assertEquals(AdbClient.Access.FAILED, client(damaged).connect(false))
        val token = AdbMessage(AdbMessage.AUTH, AdbMessage.AUTH_TOKEN, 0, ByteArray(20)).encode()
        assertEquals(AdbClient.Access.FAILED, client(token).connect(false))
    }

    @Test
    fun handshakeAndShellStopAfterTooManyUnrelatedMessages() {
        val ping = AdbMessage(0x123, 0, 0).encode()
        val connected = AdbMessage(AdbMessage.CNXN, 0, 0).encode()
        val close = AdbMessage(AdbMessage.CLSE, 1, 1).encode()
        val traffic = ByteArrayOutputStream().apply { repeat(9000) { write(ping) } }.toByteArray()
        assertEquals(AdbClient.Access.FAILED, client(traffic + connected).connect(false))
        val shell = client(connected + traffic + close)
        assertEquals(AdbClient.Access.READY, shell.connect(false))
        assertTrue(assertFailsWith<IOException> { shell.shell("echo") }.message.orEmpty().contains("消息数"))
    }

    @Test
    fun limitsShellOutputAndRejectsBadHeaderOffsets() {
        val bytes = ByteArrayOutputStream().apply {
            write(AdbMessage(AdbMessage.CNXN, 0, 0).encode())
            val write = AdbMessage(AdbMessage.WRTE, 1, 1, ByteArray(AdbMessage.MAX_INCOMING_PAYLOAD)).encode()
            repeat(5) { write(write) }
        }.toByteArray()
        val shell = client(bytes)
        assertEquals(AdbClient.Access.READY, shell.connect(false))
        assertTrue(assertFailsWith<IOException> { shell.shell("echo") }.message.orEmpty().contains("4 MiB"))
        assertFailsWith<MalformedMessageException> { AdbMessage.parseHeader(bytes, -1) }
        assertFailsWith<MalformedMessageException> { AdbMessage.parseHeader(bytes, Int.MAX_VALUE) }
    }
}
