package io.github.dongshull.caro.platform.net.tcp

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * TCP 状态机测试：用纯逻辑跑完整的握手、数据流、挥手。
 *
 * 测试里扮演"手机"这一侧：手工构造 TCP 段喂给 [TcpConnection]，再从它的待发列表里读回应。
 * 这样不需要网卡、不需要 socket，可以精确断言每个字段。
 */
class TcpConnectionTest {

    private val localIp = 0xC0A84296.toInt() // 192.168.66.150
    private val remoteIp = 0xC0A84201.toInt() // 192.168.66.1
    private val localPort = 8000
    private val remotePort = 50000

    private fun newConnection(iss: Int = 1000, ackDelayMillis: Long = 0): TcpConnection = TcpConnection(
        TcpTuple(localIp, localPort, remoteIp, remotePort),
        iss,
        TcpConnection.Options(sendBufferBytes = 8192, receiveBufferBytes = 8192, mss = 1460, ackDelayMillis = ackDelayMillis),
    )

    /** 构造一个 TCP 段（只有头，无选项）。 */
    private fun segment(
        seq: Int,
        ack: Int,
        flags: Int,
        payload: ByteArray = ByteArray(0),
        window: Int = 8192,
        sourcePort: Int = remotePort,
        destinationPort: Int = localPort,
    ): Pair<ByteArray, Int> {
        val buffer = ByteArray(20 + payload.size)
        TcpHeader.write(
            buffer, 0, sourcePort, destinationPort, seq, ack, flags, window,
        )
        if (payload.isNotEmpty()) System.arraycopy(payload, 0, buffer, 20, payload.size)
        return buffer to buffer.size
    }

    /** 构造带 MSS 选项的 SYN（头 20 + 选项 8 = 28 字节）。 */
    private fun synWithMss(seq: Int, mss: Int = 1460): Pair<ByteArray, Int> {
        val buffer = ByteArray(28)
        TcpHeader.write(buffer, 0, remotePort, localPort, seq, 0, TcpHeader.FLAG_SYN, 8192, mss = mss, windowScale = 0)
        return buffer to buffer.size
    }

    /** 取出唯一一个待发段，并断言它符合预期。 */
    private fun single(connection: TcpConnection): TcpConnection.OutgoingSegment {
        val segments = connection.takeOutgoing()
        assertEquals(1, segments.size, "应该正好有一个待发段")
        return segments[0]
    }

    // ---------------------------------------------------------------- 被动打开（车机监听）

    @Test
    fun `收到 SYN 回 SYN+ACK`() {
        val connection = newConnection(iss = 1000)
        connection.listen()

        val (syn, len) = synWithMss(seq = 5000)
        assertTrue(connection.onSegment(syn, 0, len, nowMillis = 0))

        assertEquals(TcpState.SYN_RECEIVED, connection.state)
        val reply = single(connection)
        assertEquals(TcpHeader.FLAG_SYN or TcpHeader.FLAG_ACK, reply.flags)
        assertEquals(1000, reply.seq, "SYN 的序号应是我们的 iss")
        assertEquals(5001, reply.ack, "应确认对方的 SYN（seq+1）")
    }

    @Test
    fun `握手完成进入 ESTABLISHED`() {
        val connection = newConnection(iss = 1000)
        connection.listen()
        val (syn, synLen) = synWithMss(seq = 5000)
        connection.onSegment(syn, 0, synLen, 0)
        connection.takeOutgoing()

        // 对方发 ACK 确认我们的 SYN+ACK（ack = iss+1 = 1001）。
        val (ack, ackLen) = segment(seq = 5001, ack = 1001, flags = TcpHeader.FLAG_ACK)
        connection.onSegment(ack, 0, ackLen, 10)

        assertEquals(TcpState.ESTABLISHED, connection.state)
        assertTrue(connection.state.canTransfer)
    }

    @Test
    fun `LISTEN 状态收到非 SYN 回 RST`() {
        val connection = newConnection()
        connection.listen()
        val (ack, len) = segment(seq = 5000, ack = 0, flags = TcpHeader.FLAG_ACK)
        connection.onSegment(ack, 0, len, 0)
        val reply = single(connection)
        assertTrue(reply.flags and TcpHeader.FLAG_RST != 0, "应回 RST")
    }

    // ---------------------------------------------------------------- 数据收发

    /** 把连接推进到 ESTABLISHED。 */
    private fun established(iss: Int = 1000, peerSeq: Int = 5000, ackDelayMillis: Long = 0): TcpConnection {
        val connection = newConnection(iss, ackDelayMillis)
        connection.listen()
        val (syn, synLen) = synWithMss(seq = peerSeq)
        connection.onSegment(syn, 0, synLen, 0)
        connection.takeOutgoing()
        val (ack, ackLen) = segment(seq = peerSeq + 1, ack = iss + 1, flags = TcpHeader.FLAG_ACK)
        connection.onSegment(ack, 0, ackLen, 10)
        connection.takeOutgoing()
        return connection
    }

    @Test
    fun `第三个重复 ACK 仅快重传一次且保留累计确认范围`() {
        val connection = established()
        val payload = ByteArray(1600) { it.toByte() }
        connection.write(payload, 0, payload.size, 20)
        val sent = connection.takeOutgoing()
        assertEquals(2, sent.size)
        val (duplicate, length) = segment(5001, 1001, TcpHeader.FLAG_ACK)
        repeat(2) {
            connection.onSegment(duplicate, 0, length, 30L + it)
            assertTrue(connection.takeOutgoing().isEmpty())
        }
        connection.onSegment(duplicate, 0, length, 32)
        val retransmit = single(connection)
        assertEquals(sent.first().seq, retransmit.seq)
        assertContentEquals(sent.first().payload, retransmit.payload)
        connection.onSegment(duplicate, 0, length, 33)
        assertTrue(connection.takeOutgoing().isEmpty())
        val (ack, ackLength) = segment(5001, 2601, TcpHeader.FLAG_ACK)
        connection.onSegment(ack, 0, ackLength, 34)
        assertNull(connection.nextTimeoutMillis())
    }

    @Test
    fun `延迟 ACK 在第二段或截止时发出`() {
        val connection = established(ackDelayMillis = 5)
        for (seq in 5001..5003) {
            val (data, length) = segment(seq, 1001, TcpHeader.FLAG_ACK, byteArrayOf(1))
            connection.onSegment(data, 0, length, 20L + seq - 5001)
            if (seq == 5002) assertEquals(5003, single(connection).ack)
            else assertTrue(connection.takeOutgoing().isEmpty())
        }
        assertEquals(27L, connection.nextTimeoutMillis())
        assertTrue(connection.takeOutgoing(26).isEmpty())
        assertEquals(5004, connection.takeOutgoing(27).single().ack)
    }

    @Test
    fun `同一发包批次的顺序数据只发最终累计 ACK`() {
        val connection = established()
        for (seq in 5001..5002) {
            val (data, length) = segment(seq, 1001, TcpHeader.FLAG_ACK, byteArrayOf(1))
            connection.onSegment(data, 0, length, 20)
        }
        assertEquals(5003, single(connection).ack)
    }

    @Test
    fun `收到数据交给上层并回 ACK`() {
        val connection = established()
        val data = byteArrayOf(1, 2, 3, 4, 5)
        val (seg, len) = segment(seq = 5001, ack = 1001, flags = TcpHeader.FLAG_ACK, payload = data)
        connection.onSegment(seg, 0, len, 20)

        // 数据交给上层。
        val inbound = connection.takeInbound()
        assertEquals(1, inbound.size)
        assertTrue(data.contentEquals(inbound[0]))

        // 回了 ACK，确认号是 5001+5。
        val reply = single(connection)
        assertEquals(TcpHeader.FLAG_ACK, reply.flags)
        assertEquals(5006, reply.ack)
    }

    @Test
    fun `乱序数据先缓存等补齐`() {
        val connection = established()
        // 先发 [5006,5011)。
        val (later, laterLen) = segment(5006, 1001, TcpHeader.FLAG_ACK, byteArrayOf(6, 7, 8, 9, 10))
        connection.onSegment(later, 0, laterLen, 20)
        assertTrue(connection.takeInbound().isEmpty(), "有空洞时不该交付")

        // 补上 [5001,5006)。
        val (first, firstLen) = segment(5001, 1001, TcpHeader.FLAG_ACK, byteArrayOf(1, 2, 3, 4, 5))
        connection.onSegment(first, 0, firstLen, 30)

        val inbound = connection.takeInbound()
        assertEquals(1, inbound.size)
        assertEquals(10, inbound[0].size, "两段连成一串共 10 字节")
        assertEquals(1, inbound[0][0].toInt())
        assertEquals(10, inbound[0][9].toInt())
    }

    @Test
    fun `写数据切成不超过 MSS 的段`() {
        val connection = established()
        val payload = ByteArray(3000) { (it % 100).toByte() }
        val accepted = connection.write(payload, 0, payload.size, nowMillis = 40)
        assertEquals(3000, accepted)

        val segments = connection.takeOutgoing()
        // 窗口 8192、MSS 1460：3000 字节切成 1460 + 1460 + 80。
        assertEquals(3, segments.size)
        assertEquals(1460, segments[0].payloadLength)
        assertEquals(1460, segments[1].payloadLength)
        assertEquals(80, segments[2].payloadLength)
        // 序号连续。
        assertEquals(1001, segments[0].seq)
        assertEquals(1001 + 1460, segments[1].seq)
        assertEquals(1001 + 2920, segments[2].seq)
    }

    @Test
    fun `对方窗口为 0 时不发数据`() {
        val connection = established()
        // 对方通告零窗口。
        val (zeroWin, zeroLen) = segment(5001, 1001, TcpHeader.FLAG_ACK, window = 0)
        connection.onSegment(zeroWin, 0, zeroLen, 20)
        connection.takeOutgoing()

        val accepted = connection.write(ByteArray(100), 0, 100, 30)
        assertEquals(100, accepted, "数据先进缓冲")
        assertTrue(connection.takeOutgoing().isEmpty(), "窗口为 0 时不发出去")
    }

    @Test
    fun `握手末 ACK 打开零窗口且过大缩放因子钳到十四`() {
        val connection = newConnection()
        connection.listen()
        val syn = ByteArray(28)
        TcpHeader.write(syn, 0, remotePort, localPort, 5000, 0, TcpHeader.FLAG_SYN, 0,
            mss = 1460, windowScale = 255)
        assertEquals(14, TcpHeader.parse(syn, 0, syn.size)?.windowScale)
        connection.onSegment(syn, 0, syn.size, 0)
        single(connection)
        val (ack, length) = segment(5001, 1001, TcpHeader.FLAG_ACK, window = 1)
        connection.onSegment(ack, 0, length, 1)
        connection.write(ByteArray(2000), 0, 2000, 2)
        assertEquals(2000, connection.takeOutgoing().sumOf { it.payloadLength })
    }

    @Test
    fun `零窗口定时重复探测同一个字节直到窗口打开`() {
        val connection = established()
        val (zeroWindow, zeroLength) = segment(5001, 1001, TcpHeader.FLAG_ACK, window = 0)
        connection.onSegment(zeroWindow, 0, zeroLength, 20)
        connection.write(byteArrayOf(1, 2, 3), 0, 3, 30)
        assertEquals(1030L, connection.nextTimeoutMillis())
        assertTrue(connection.onTimeout(1030))
        val probe = single(connection)
        assertEquals(1001, probe.seq)
        assertContentEquals(byteArrayOf(1), probe.payload)
        assertEquals(3030L, connection.nextTimeoutMillis())
        assertTrue(connection.onTimeout(3030))
        assertEquals(probe.seq, single(connection).seq)

        val (openWindow, openLength) = segment(5001, 1002, TcpHeader.FLAG_ACK, window = 2)
        connection.onSegment(openWindow, 0, openLength, 3040)
        val remaining = single(connection)
        assertEquals(1002, remaining.seq)
        assertContentEquals(byteArrayOf(2, 3), remaining.payload)
    }

    @Test
    fun `ACK 推进后可以继续发`() {
        val connection = established()
        connection.write(ByteArray(1000), 0, 1000, 40)
        val sent = connection.takeOutgoing()
        assertEquals(1, sent.size)

        // 对方确认了前 500 字节。
        val (ack, ackLen) = segment(5001, 1001 + 500, TcpHeader.FLAG_ACK)
        connection.onSegment(ack, 0, ackLen, 50)

        // 再写数据，能继续发。
        connection.write(ByteArray(100), 0, 100, 60)
        val more = connection.takeOutgoing()
        assertEquals(1, more.size)
        assertEquals(1001 + 1000, more[0].seq, "从上次发到的位置继续")
    }

    @Test
    fun `重复数据段不重复交付`() {
        val connection = established()
        val data = byteArrayOf(1, 2, 3)
        val (seg, len) = segment(5001, 1001, TcpHeader.FLAG_ACK, data)
        connection.onSegment(seg, 0, len, 20)
        assertEquals(1, connection.takeInbound().size)

        // 同一个段再来一次。
        connection.onSegment(seg, 0, len, 30)
        assertTrue(connection.takeInbound().isEmpty(), "重复段不该再交付")
    }

    // ---------------------------------------------------------------- 挥手

    @Test
    fun `对端先关进入 CLOSE_WAIT`() {
        val connection = established()
        val (fin, len) = segment(5001, 1001, TcpHeader.FLAG_FIN or TcpHeader.FLAG_ACK)
        connection.onSegment(fin, 0, len, 20)

        assertEquals(TcpState.CLOSE_WAIT, connection.state)
        assertTrue(connection.peerFinReceived)
        // 回 ACK。
        val reply = single(connection)
        assertEquals(TcpHeader.FLAG_ACK, reply.flags)
        assertEquals(5002, reply.ack, "FIN 占一个序号")
    }

    @Test
    fun `本机先关进入 FIN_WAIT_1 再 FIN_WAIT_2`() {
        val connection = established()
        connection.close(nowMillis = 20)
        assertEquals(TcpState.FIN_WAIT_1, connection.state)
        val fin = single(connection)
        assertTrue(fin.flags and TcpHeader.FLAG_FIN != 0)
        assertEquals(1001, fin.seq)

        // 对方确认 FIN。
        val (ack, ackLen) = segment(5001, 1002, TcpHeader.FLAG_ACK)
        connection.onSegment(ack, 0, ackLen, 30)
        assertEquals(TcpState.FIN_WAIT_2, connection.state)
    }

    @Test
    fun `双方挥手完成连接关闭`() {
        val connection = established()
        connection.close(20)
        connection.takeOutgoing()

        // 对方 ACK 我们的 FIN。
        val (ack, ackLen) = segment(5001, 1002, TcpHeader.FLAG_ACK)
        connection.onSegment(ack, 0, ackLen, 30)
        assertEquals(TcpState.FIN_WAIT_2, connection.state)

        // 对方也发 FIN。
        val (fin, finLen) = segment(5001, 1002, TcpHeader.FLAG_FIN or TcpHeader.FLAG_ACK)
        connection.onSegment(fin, 0, finLen, 40)
        assertEquals(TcpState.TIME_WAIT, connection.state)

        // TIME_WAIT 到期后关闭：onTimeout 返回 false 表示连接可以回收。
        assertFalse(connection.onTimeout(40 + 30_000), "TIME_WAIT 到期应返回 false")
        assertTrue(connection.finished)
    }

    @Test
    fun `CLOSE_WAIT 后本机关闭走 LAST_ACK`() {
        val connection = established()
        // 对方先关。
        val (fin, finLen) = segment(5001, 1001, TcpHeader.FLAG_FIN or TcpHeader.FLAG_ACK)
        connection.onSegment(fin, 0, finLen, 20)
        connection.takeOutgoing()
        assertEquals(TcpState.CLOSE_WAIT, connection.state)

        // 本机关闭。
        connection.close(30)
        assertEquals(TcpState.LAST_ACK, connection.state)
        val ourFin = single(connection)
        assertTrue(ourFin.flags and TcpHeader.FLAG_FIN != 0)

        // 对方确认。
        val (ack, ackLen) = segment(5002, 1002, TcpHeader.FLAG_ACK)
        connection.onSegment(ack, 0, ackLen, 40)
        assertTrue(connection.finished)
    }

    @Test
    fun `FIN 之前的数据不丢失`() {
        val connection = established()
        // 一个段同时带数据和 FIN。
        val data = byteArrayOf(7, 8, 9)
        val (seg, len) = segment(5001, 1001, TcpHeader.FLAG_FIN or TcpHeader.FLAG_ACK, data)
        connection.onSegment(seg, 0, len, 20)

        val inbound = connection.takeInbound()
        assertEquals(1, inbound.size, "FIN 前的数据要交付")
        assertTrue(data.contentEquals(inbound[0]))
        assertEquals(TcpState.CLOSE_WAIT, connection.state)
    }

    @Test
    fun `零窗口关闭后等数据全部发出再发 FIN`() {
        val connection = established()
        val (zeroWindow, zeroLength) = segment(5001, 1001, TcpHeader.FLAG_ACK, window = 0)
        connection.onSegment(zeroWindow, 0, zeroLength, 20)
        val data = byteArrayOf(1, 2, 3)
        assertEquals(data.size, connection.write(data, 0, data.size, 30))
        connection.close(40)
        assertTrue(connection.takeOutgoing().isEmpty())
        assertEquals(0, connection.write(byteArrayOf(4), 0, 1, 41))

        val (openWindow, openLength) = segment(5001, 1001, TcpHeader.FLAG_ACK, window = 2)
        connection.onSegment(openWindow, 0, openLength, 50)
        val first = single(connection)
        assertContentEquals(byteArrayOf(1, 2), first.payload)
        assertFalse(connection.finSent)

        val (ack, ackLength) = segment(5001, 1003, TcpHeader.FLAG_ACK, window = 2)
        connection.onSegment(ack, 0, ackLength, 60)
        val (last, fin) = connection.takeOutgoing()
        assertEquals(1003, last.seq)
        assertContentEquals(byteArrayOf(3), last.payload)
        assertEquals(1004, fin.seq)
        assertEquals(TcpHeader.FLAG_ACK or TcpHeader.FLAG_FIN, fin.flags)
        assertEquals(0, fin.payloadLength)
    }

    @Test
    fun `重传只在末段带 FIN 且仅 FIN 未确认时无载荷`() {
        val connection = established()
        val data = ByteArray(8192) { it.toByte() }
        assertEquals(data.size, connection.write(data, 0, data.size, 20))
        val sent = connection.takeOutgoing()
        connection.close(30)
        val fin = single(connection)

        assertTrue(connection.onTimeout(1020))
        val firstRetry = single(connection)
        assertContentEquals(sent.first().payload, firstRetry.payload)
        assertEquals(0, firstRetry.flags and TcpHeader.FLAG_FIN)

        // 重传最老一段后，仍要接受覆盖其他已发送段的累计 ACK。
        val (partialAck, partialLength) = segment(5001, sent.last().seq, TcpHeader.FLAG_ACK)
        connection.onSegment(partialAck, 0, partialLength, 1030)
        assertTrue(connection.onTimeout(2030))
        val lastRetry = single(connection)
        assertContentEquals(sent.last().payload, lastRetry.payload)
        assertTrue(lastRetry.flags and TcpHeader.FLAG_FIN != 0)

        // 对方已收到全部数据并发来自己的 FIN，但我们的 FIN 丢了。
        val (peerFin, peerFinLength) = segment(5001, fin.seq, TcpHeader.FLAG_ACK or TcpHeader.FLAG_FIN)
        connection.onSegment(peerFin, 0, peerFinLength, 2040)
        connection.takeOutgoing()
        assertTrue(connection.onTimeout(3040))
        val finRetry = single(connection)
        assertEquals(fin.seq, finRetry.seq)
        assertEquals(TcpHeader.FLAG_ACK or TcpHeader.FLAG_FIN, finRetry.flags)
        assertEquals(0, finRetry.payloadLength)

        val (finAck, finAckLength) = segment(5002, fin.seq + 1, TcpHeader.FLAG_ACK)
        connection.onSegment(finAck, 0, finAckLength, 3050)
        assertEquals(TcpState.TIME_WAIT, connection.state)
    }

    // ---------------------------------------------------------------- 重传

    @Test
    fun `超时后重传未确认数据`() {
        val connection = established()
        connection.write(byteArrayOf(1, 2, 3), 0, 3, nowMillis = 40)
        val first = single(connection)
        assertEquals(3, first.payloadLength)

        // 时间推进到 RTO 之后。
        assertTrue(connection.onTimeout(40 + 1_000))
        val retransmitted = single(connection)
        assertEquals(3, retransmitted.payloadLength)
        assertEquals(first.seq, retransmitted.seq, "重传用同一个序号")
        assertTrue(first.payload.contentEquals(retransmitted.payload))
    }

    @Test
    fun `重传多次后放弃`() {
        val connection = TcpConnection(
            TcpTuple(localIp, localPort, remoteIp, remotePort),
            1000,
            TcpConnection.Options(maxRetransmits = 2, initialRtoMillis = 100),
        )
        connection.listen()
        val (syn, len) = synWithMss(5000)
        connection.onSegment(syn, 0, len, 0)
        connection.takeOutgoing()
        val (ack, ackLen) = segment(5001, 1001, TcpHeader.FLAG_ACK)
        connection.onSegment(ack, 0, ackLen, 10)
        connection.takeOutgoing()

        connection.write(byteArrayOf(1), 0, 1, 20)
        connection.takeOutgoing()

        var now = 20L
        var alive = true
        var rounds = 0
        while (alive && rounds < 10) {
            now += 10_000
            alive = connection.onTimeout(now)
            connection.takeOutgoing()
            rounds++
        }
        assertFalse(alive, "超过重传次数后应放弃")
        assertTrue(connection.finished)
    }

    @Test
    fun `SYN 超时重传`() {
        val connection = newConnection(iss = 1000)
        connection.listen()
        connection.connect(nowMillis = 0)
        val syn = single(connection)
        assertEquals(TcpHeader.FLAG_SYN, syn.flags)

        assertTrue(connection.onTimeout(1_000))
        val retry = single(connection)
        assertEquals(TcpHeader.FLAG_SYN, retry.flags)
        assertEquals(1000, retry.seq)
    }

    // ---------------------------------------------------------------- 主动连接

    @Test
    fun `主动连接收到 SYN+ACK 后建立`() {
        val connection = newConnection(iss = 1000)
        connection.listen()
        connection.connect(nowMillis = 0)
        connection.takeOutgoing()
        assertEquals(TcpState.SYN_SENT, connection.state)

        val (synAck, len) = segment(seq = 5000, ack = 1001, flags = TcpHeader.FLAG_SYN or TcpHeader.FLAG_ACK)
        connection.onSegment(synAck, 0, len, 10)

        assertEquals(TcpState.ESTABLISHED, connection.state)
        val ack = single(connection)
        assertEquals(TcpHeader.FLAG_ACK, ack.flags)
        assertEquals(1001, ack.seq)
        assertEquals(5001, ack.ack)
    }

    @Test
    fun `窗口外的载荷和 FIN 不影响接收进度`() {
        val connection = established()
        val (far, farLength) = segment(1_005_001, 1001, TcpHeader.FLAG_ACK or TcpHeader.FLAG_FIN, ByteArray(8192))
        assertTrue(connection.onSegment(far, 0, farLength, 1))
        assertEquals(5001, single(connection).ack)
        assertEquals(TcpState.ESTABLISHED, connection.state)
        val (data, length) = segment(5000, 1001, TcpHeader.FLAG_ACK, byteArrayOf(9, 1, 2))
        connection.onSegment(data, 0, length, 2)
        assertEquals(5003, single(connection).ack)
        assertTrue(connection.takeInbound().single().contentEquals(byteArrayOf(1, 2)))
    }

    @Test
    fun `窗口内非精确 RST 回 challenge ACK 而窗口外静默忽略`() {
        val connection = established()
        val (far, farLength) = segment(1_005_001, 0, TcpHeader.FLAG_RST)
        assertTrue(connection.onSegment(far, 0, farLength, 1))
        assertTrue(connection.takeOutgoing().isEmpty())
        val (near, nearLength) = segment(5002, 0, TcpHeader.FLAG_RST)
        assertTrue(connection.onSegment(near, 0, nearLength, 2))
        assertEquals(5001, single(connection).ack)
        assertEquals(TcpState.ESTABLISHED, connection.state)
    }

    @Test
    fun `RST 直接结束连接`() {
        val connection = established()
        val (rst, len) = segment(5001, 1001, TcpHeader.FLAG_RST)
        assertFalse(connection.onSegment(rst, 0, len, 20))
        assertTrue(connection.finished)
        assertEquals(TcpState.CLOSED, connection.state)
    }

    // ---------------------------------------------------------------- 定时

    @Test
    fun `没有待确认数据时没有重传定时`() {
        val connection = established()
        assertNull(connection.nextTimeoutMillis(), "空闲连接不需要定时唤醒")
    }

    @Test
    fun `有待确认数据时有重传定时`() {
        val connection = established()
        connection.write(byteArrayOf(1), 0, 1, nowMillis = 40)
        connection.takeOutgoing()
        val next = connection.nextTimeoutMillis()
        assertNotNull(next)
        assertTrue(next > 40)
    }
}
