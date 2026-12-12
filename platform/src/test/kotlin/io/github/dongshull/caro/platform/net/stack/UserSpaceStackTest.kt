package io.github.dongshull.caro.platform.net.stack

import io.github.dongshull.caro.platform.net.InternetChecksum
import io.github.dongshull.caro.platform.net.Ipv4
import io.github.dongshull.caro.platform.net.TestFrames
import io.github.dongshull.caro.platform.net.putU16be
import io.github.dongshull.caro.platform.net.u16be
import io.github.dongshull.caro.platform.net.tcp.TcpConnection
import io.github.dongshull.caro.platform.net.tcp.TcpHeader
import io.github.dongshull.caro.platform.net.tcp.TcpState
import io.github.dongshull.caro.platform.net.tcp.TcpTuple
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 用户态协议栈的端到端测试。
 *
 * 模拟真实链路：手工构造手机发来的 IPv4+TCP 包，喂给 [UserSpaceStack]，
 * 再检查它吐出来的回包。这样能验证"手机连进来 → 握手 → 收发"整条路径，
 * 而且不需要网卡。
 */
class UserSpaceStackTest {

    private val carIp = byteArrayOf(192.toByte(), 168.toByte(), 66, 150.toByte())
    private val phoneIpBytes = byteArrayOf(192.toByte(), 168.toByte(), 66, 1)
    private val phoneIp = TcpTuple.bytesToInt(phoneIpBytes, 0)
    private val carIpInt = TcpTuple.bytesToInt(carIp, 0)

    private fun newStack(): UserSpaceStack = UserSpaceStack(
        carIp,
        UserSpaceStack.Options(sendBufferBytes = 8192, receiveBufferBytes = 8192),
    )

    /** 构造一个手机发来的 IPv4+TCP 包。 */
    private fun tcpPacket(
        sourcePort: Int,
        destinationPort: Int,
        seq: Int,
        ack: Int,
        flags: Int,
        payload: ByteArray = ByteArray(0),
        window: Int = 8192,
        mss: Int = 0,
    ): ByteArray {
        val withOptions = mss > 0 && flags and TcpHeader.FLAG_SYN != 0
        val tcpHeaderLength = if (withOptions) 28 else 20
        val tcpLength = tcpHeaderLength + payload.size
        val packet = ByteArray(Ipv4.MIN_HEADER_LENGTH + tcpLength)

        // IPv4 头。
        packet[0] = 0x45
        packet.putU16be(2, packet.size)
        packet.putU16be(6, 0x4000)
        packet[8] = 64
        packet[9] = Ipv4.PROTOCOL_TCP.toByte()
        System.arraycopy(phoneIpBytes, 0, packet, 12, 4)
        System.arraycopy(carIp, 0, packet, 16, 4)
        packet.putU16be(10, InternetChecksum.compute(packet, 0, 20))

        // TCP 头。
        val tcpOffset = Ipv4.MIN_HEADER_LENGTH
        TcpHeader.write(
            packet, tcpOffset, sourcePort, destinationPort, seq, ack, flags, window,
            mss = if (withOptions) mss else 0,
            windowScale = if (withOptions) 0 else -1,
        )
        if (payload.isNotEmpty()) System.arraycopy(payload, 0, packet, tcpOffset + tcpHeaderLength, payload.size)
        packet.putU16be(tcpOffset + 16, InternetChecksum.transport(packet, 0))
        return packet
    }

    /** 从栈吐出的包里解析出 TCP 头和数据。 */
    private class Parsed(val header: TcpHeader, val payload: ByteArray)

    private fun parse(packet: ByteArray): Parsed {
        val tcpOffset = Ipv4.headerLength(packet, 0)
        val tcpLength = Ipv4.totalLength(packet, 0) - tcpOffset
        val header = TcpHeader.parse(packet, tcpOffset, tcpLength)
        assertNotNull(header, "回包应有合法的 TCP 头")
        val payload = ByteArray(tcpLength - header.headerLength)
        System.arraycopy(packet, tcpOffset + header.headerLength, payload, 0, payload.size)
        return Parsed(header, payload)
    }

    /** 检查包里的校验和都对。 */
    private fun assertChecksumsValid(packet: ByteArray) {
        assertTrue(
            InternetChecksum.isValid(packet, 0, Ipv4.headerLength(packet, 0)),
            "IPv4 头校验和应正确",
        )
        val tcpOffset = Ipv4.headerLength(packet, 0)
        assertTrue(transportChecksumValid(packet, tcpOffset, 16), "TCP 校验和应正确")
    }

    /**
     * 校验 TCP/UDP 的校验和（带伪首部）。
     *
     * 不能用 InternetChecksum.isValid：那是普通校验和，不含伪首部，对 TCP/UDP 永远为 false。
     * 正确做法是清零字段后重算，应等于收到的值。
     */
    private fun transportChecksumValid(packet: ByteArray, transportOffset: Int, checksumFieldOffset: Int): Boolean {
        val at = transportOffset + checksumFieldOffset
        val received = packet.u16be(at)
        packet.putU16be(at, 0)
        val computed = InternetChecksum.transport(packet, 0)
        packet.putU16be(at, received)
        return received == computed
    }

    // ---------------------------------------------------------------- 监听与握手

    @Test
    fun `没有监听时收到 SYN 回 RST`() {
        val stack = newStack()
        val syn = tcpPacket(50000, 8000, 1000, 0, TcpHeader.FLAG_SYN)
        stack.onIpv4Packet(syn, 0, syn.size, 0)

        val out = stack.takeOutboundPackets()
        assertEquals(1, out.size)
        val parsed = parse(out[0])
        assertTrue(parsed.header.rst, "应回 RST")
        assertChecksumsValid(out[0])
    }

    @Test
    fun `监听端口收到 SYN 回 SYN+ACK`() {
        val stack = newStack()
        stack.listenTcp(8000)

        val syn = tcpPacket(50000, 8000, 1000, 0, TcpHeader.FLAG_SYN, mss = 1460)
        stack.onIpv4Packet(syn, 0, syn.size, 0)

        val out = stack.takeOutboundPackets()
        assertEquals(1, out.size)
        val parsed = parse(out[0])
        assertTrue(parsed.header.syn && parsed.header.ackFlag, "应回 SYN+ACK")
        assertEquals(8000, parsed.header.sourcePort)
        assertEquals(50000, parsed.header.destinationPort)
        assertEquals(1001, parsed.header.ack, "确认对方的 SYN")
        assertChecksumsValid(out[0])
    }

    @Test
    fun `完整握手后连接可被 accept`() {
        val stack = newStack()
        stack.listenTcp(8000)

        // 1. 手机发 SYN。
        val syn = tcpPacket(50000, 8000, 1000, 0, TcpHeader.FLAG_SYN, mss = 1460)
        stack.onIpv4Packet(syn, 0, syn.size, 0)
        val synAck = parse(stack.takeOutboundPackets().single())
        assertNull(stack.acceptTcp(), "握手没完成时不该能 accept")

        // 2. 手机回 ACK，确认我们的 SYN。
        val ack = tcpPacket(50000, 8000, 1001, synAck.header.seq + 1, TcpHeader.FLAG_ACK)
        stack.onIpv4Packet(ack, 0, ack.size, 10)

        val connection = stack.acceptTcp()
        assertNotNull(connection, "握手完成后应能 accept")
        assertEquals(TcpState.ESTABLISHED, connection.state)
        assertEquals(1, stack.connectionCount())
    }

    @Test
    fun `半开连接占用积压名额且 accept 后释放名额`() {
        val stack = UserSpaceStack(carIp, UserSpaceStack.Options(maxBacklog = 1))
        stack.listenTcp(8000)

        val firstSyn = tcpPacket(50000, 8000, 1000, 0, TcpHeader.FLAG_SYN)
        val secondSyn = tcpPacket(50001, 8000, 2000, 0, TcpHeader.FLAG_SYN)
        stack.onIpv4Packet(firstSyn, 0, firstSyn.size, 0)
        val firstSynAck = parse(stack.takeOutboundPackets().single()).header
        stack.onIpv4Packet(secondSyn, 0, secondSyn.size, 1)
        assertTrue(stack.takeOutboundPackets().isEmpty(), "半开连接应占用积压名额")

        val ack = tcpPacket(50000, 8000, 1001, firstSynAck.seq + 1, TcpHeader.FLAG_ACK)
        stack.onIpv4Packet(ack, 0, ack.size, 2)
        stack.onIpv4Packet(secondSyn, 0, secondSyn.size, 3)
        assertTrue(stack.takeOutboundPackets().isEmpty(), "已握手但未 accept 的连接应占用积压名额")
        assertEquals(50000, assertNotNull(stack.acceptTcp()).tuple.remotePort)

        val data = tcpPacket(50000, 8000, 1001, firstSynAck.seq + 1, TcpHeader.FLAG_ACK, byteArrayOf(1))
        stack.onIpv4Packet(data, 0, data.size, 4)
        stack.takeOutboundPackets()
        assertNull(stack.acceptTcp(), "已 accept 的连接收到数据后不能再次入队")

        stack.onIpv4Packet(secondSyn, 0, secondSyn.size, 5)
        val secondSynAck = parse(stack.takeOutboundPackets().single()).header
        val secondAck = tcpPacket(50001, 8000, 2001, secondSynAck.seq + 1, TcpHeader.FLAG_ACK)
        stack.onIpv4Packet(secondAck, 0, secondAck.size, 6)
        assertEquals(50001, assertNotNull(stack.acceptTcp()).tuple.remotePort)
    }

    // ---------------------------------------------------------------- 数据收发

    /** 把栈推进到有一条已建立的连接，返回它。 */
    private fun established(stack: UserSpaceStack, serverPort: Int = 8000, clientPort: Int = 50000): TcpConnection {
        stack.listenTcp(serverPort)
        val syn = tcpPacket(clientPort, serverPort, 1000, 0, TcpHeader.FLAG_SYN, mss = 1460)
        stack.onIpv4Packet(syn, 0, syn.size, 0)
        val synAck = parse(stack.takeOutboundPackets().single())
        val ack = tcpPacket(clientPort, serverPort, 1001, synAck.header.seq + 1, TcpHeader.FLAG_ACK)
        stack.onIpv4Packet(ack, 0, ack.size, 10)
        return stack.acceptTcp()!!
    }

    @Test
    fun `收到手机数据后能读到`() {
        val stack = newStack()
        val connection = established(stack)

        val data = byteArrayOf(11, 22, 33, 44)
        val packet = tcpPacket(50000, 8000, 1001, 1001, TcpHeader.FLAG_ACK, data)
        stack.onIpv4Packet(packet, 0, packet.size, 20)

        val buffer = ByteArray(16)
        assertEquals(4, connection.read(buffer))
        assertEquals(11, buffer[0].toInt())
        assertEquals(44, buffer[3].toInt())
    }

    @Test
    fun `上层读满队列后通告窗口重新打开`() {
        val stack = UserSpaceStack(carIp, UserSpaceStack.Options(receiveBufferBytes = 4))
        val connection = established(stack)
        val data = tcpPacket(50000, 8000, 1001, 0, TcpHeader.FLAG_ACK, ByteArray(8))
        stack.onIpv4Packet(data, 0, data.size, 20)
        assertEquals(4, connection.availableToRead())
        val ack = parse(stack.takeOutboundPackets().single()).header
        assertEquals(0, ack.window)
        assertEquals(1005, ack.ack)

        assertEquals(2, connection.read(ByteArray(2)))
        assertEquals(20L, stack.nextTimeoutMillis())
        stack.onTick(21)
        assertEquals(2, parse(stack.takeOutboundPackets().single()).header.window)
        assertEquals(2, connection.takeInbound().single().size)
        stack.onTick(22)
        assertEquals(4, parse(stack.takeOutboundPackets().single()).header.window)
    }

    @Test
    fun `收到的数据会回 ACK`() {
        val stack = newStack()
        established(stack)

        val data = byteArrayOf(1, 2, 3)
        val packet = tcpPacket(50000, 8000, 1001, 1001, TcpHeader.FLAG_ACK, data)
        stack.onIpv4Packet(packet, 0, packet.size, 20)

        val out = stack.takeOutboundPackets()
        assertEquals(1, out.size)
        val parsed = parse(out[0])
        assertTrue(parsed.header.ackFlag)
        assertEquals(1004, parsed.header.ack, "确认号 = 1001 + 3")
        assertChecksumsValid(out[0])
    }

    @Test
    fun `本机写数据后能发出合法包`() {
        val stack = newStack()
        val connection = established(stack)

        val payload = ByteArray(100) { it.toByte() }
        assertEquals(100, stack.writeTcp(connection.tuple, payload, 0, 100, 30))

        val out = stack.takeOutboundPackets()
        assertEquals(1, out.size)
        val parsed = parse(out[0])
        assertEquals(100, parsed.payload.size)
        assertEquals(0, parsed.payload[0].toInt())
        assertEquals(99, parsed.payload[99].toInt())
        assertChecksumsValid(out[0])
    }

    @Test
    fun `数据超过 MSS 会分成多个包`() {
        val stack = UserSpaceStack(
            carIp,
            UserSpaceStack.Options(sendBufferBytes = 8192, receiveBufferBytes = 8192, mss = 1000),
        )
        val connection = established(stack)

        stack.writeTcp(connection.tuple, ByteArray(2500), 0, 2500, 30)
        val out = stack.takeOutboundPackets()
        // MSS=1000：2500 → 1000 + 1000 + 500。
        assertEquals(3, out.size)
        assertEquals(1000, parse(out[0]).payload.size)
        assertEquals(1000, parse(out[1]).payload.size)
        assertEquals(500, parse(out[2]).payload.size)
        out.forEach { assertChecksumsValid(it) }
    }

    // ---------------------------------------------------------------- 挥手

    @Test
    fun `手机发 FIN 后连接进入 CLOSE_WAIT`() {
        val stack = newStack()
        val connection = established(stack)

        val fin = tcpPacket(50000, 8000, 1001, 1001, TcpHeader.FLAG_FIN or TcpHeader.FLAG_ACK)
        stack.onIpv4Packet(fin, 0, fin.size, 20)

        assertEquals(TcpState.CLOSE_WAIT, connection.state)
        val parsed = parse(stack.takeOutboundPackets().single())
        assertEquals(1002, parsed.header.ack, "FIN 占一个序号")
    }

    @Test
    fun `本机关闭后连接最终被回收`() {
        val stack = newStack()
        val connection = established(stack)

        stack.closeTcp(connection.tuple, 20)
        val localFin = parse(stack.takeOutboundPackets().single()).header
        val finAck = localFin.seq + 1

        // 手机确认 FIN。
        val ack = tcpPacket(50000, 8000, 1001, finAck, TcpHeader.FLAG_ACK)
        stack.onIpv4Packet(ack, 0, ack.size, 30)

        // 手机也发 FIN。
        val fin = tcpPacket(50000, 8000, 1001, finAck, TcpHeader.FLAG_FIN or TcpHeader.FLAG_ACK)
        stack.onIpv4Packet(fin, 0, fin.size, 40)

        // TIME_WAIT 到期后连接被回收。
        stack.onTick(40 + 60_000)
        assertEquals(0, stack.connectionCount(), "TIME_WAIT 到期后连接应被回收")
    }

    // ---------------------------------------------------------------- UDP

    @Test
    fun `绑定的 UDP 端口能收到数据报`() {
        val stack = newStack()
        stack.bindUdp(9000)
        assertEquals(9000, stack.boundUdpPort())

        val payload = byteArrayOf(7, 8, 9)
        val packet = udpPacket(payload)
        stack.onIpv4Packet(packet, 0, packet.size, 0)

        val datagrams = stack.takeDatagrams()
        assertEquals(1, datagrams.size)
        assertEquals(55000, datagrams[0].sourcePort)
        assertEquals(9000, datagrams[0].destinationPort)
        assertTrue(payload.contentEquals(datagrams[0].payload))
    }

    @Test
    fun `UDP 校验忽略 IPv4 载荷中的尾填充`() {
        val stack = newStack()
        stack.bindUdp(9000)
        val payload = byteArrayOf(1, 2, 3)
        val udp = udpPacket(payload)
        val padded = udp + byteArrayOf(0x55, 0x66)
        padded.putU16be(2, padded.size)
        padded.putU16be(10, 0)
        padded.putU16be(10, InternetChecksum.compute(padded, 0, Ipv4.MIN_HEADER_LENGTH))

        stack.onIpv4Packet(padded, 0, padded.size, 0)
        assertTrue(payload.contentEquals(stack.takeDatagrams().single().payload))

        padded[Ipv4.MIN_HEADER_LENGTH + 8] = 0x44
        stack.onIpv4Packet(padded, 0, padded.size, 1)
        assertTrue(stack.takeDatagrams().isEmpty())
    }

    private fun udpPacket(payload: ByteArray, sourcePort: Int = 55000): ByteArray {
        val udpLength = 8 + payload.size
        val packet = ByteArray(Ipv4.MIN_HEADER_LENGTH + udpLength)
        packet[0] = 0x45
        packet.putU16be(2, packet.size)
        packet[9] = Ipv4.PROTOCOL_UDP.toByte()
        packet[8] = 64
        System.arraycopy(phoneIpBytes, 0, packet, 12, 4)
        System.arraycopy(carIp, 0, packet, 16, 4)
        packet.putU16be(10, InternetChecksum.compute(packet, 0, 20))

        val udpOffset = Ipv4.MIN_HEADER_LENGTH
        packet.putU16be(udpOffset, sourcePort)
        packet.putU16be(udpOffset + 2, 9000)
        packet.putU16be(udpOffset + 4, udpLength)
        System.arraycopy(payload, 0, packet, udpOffset + 8, payload.size)
        packet.putU16be(udpOffset + 6, InternetChecksum.transport(packet, 0))

        return packet
    }

    @Test
    fun `收发队列限制包数和字节且取走后释放预算`() {
        val stack = newStack()
        stack.bindUdp(9000)
        val empty = udpPacket(ByteArray(0))
        repeat(300) { stack.onIpv4Packet(empty, 0, empty.size, 0) }
        assertEquals(256, stack.takeDatagrams().size)
        val large = udpPacket(ByteArray(60_000))
        repeat(16) { stack.onIpv4Packet(large, 0, large.size, 0) }
        assertEquals(8, stack.takeDatagrams().size)

        repeat(1100) { stack.sendUdp(phoneIp, 55000, 9000, ByteArray(0)) }
        assertEquals(1024, stack.takeOutboundPackets().size)
        val payload = ByteArray(60_000)
        repeat(40) { stack.sendUdp(phoneIp, 55000, 9000, payload) }
        assertEquals(34, stack.takeOutboundPackets().size)
    }

    @Test
    fun `关闭通知按四元组去重且满时丢弃最早通知`() {
        val stack = newStack()
        stack.listenTcp(8000)
        fun closeHalfOpen(port: Int) {
            val syn = tcpPacket(port, 8000, 1000, 0, TcpHeader.FLAG_SYN)
            stack.onIpv4Packet(syn, 0, syn.size, 0)
            val rst = tcpPacket(port, 8000, 1001, 0, TcpHeader.FLAG_RST)
            stack.onIpv4Packet(rst, 0, rst.size, 1)
        }
        repeat(258) { closeHalfOpen(50000 + it) }
        closeHalfOpen(50257)
        val closed = stack.takeClosedConnections()
        assertEquals((50002..50257).toList(), closed.map { it.tuple.remotePort })
        assertTrue(stack.takeClosedConnections().isEmpty())
    }

    @Test
    fun `RST 不回包且关闭端口回复按段序长度确认并限速`() {
        val stack = newStack()
        stack.listenTcp(8001)
        for (port in 8000..8001) {
            val rst = tcpPacket(50000, port, 1000, 0, TcpHeader.FLAG_RST or TcpHeader.FLAG_SYN)
            stack.onIpv4Packet(rst, 0, rst.size, 0)
        }
        assertEquals(0, stack.connectionCount())
        assertTrue(stack.takeOutboundPackets().isEmpty())

        val data = tcpPacket(50000, 8000, -3, 0, TcpHeader.FLAG_SYN or TcpHeader.FLAG_FIN, ByteArray(4))
        repeat(40) { stack.onIpv4Packet(data, 0, data.size, -1500) }
        val replies = stack.takeOutboundPackets()
        assertEquals(32, replies.size)
        assertTrue(replies.map { parse(it).header }.all { it.rst && it.ackFlag && it.ack == 3 })
        stack.onIpv4Packet(data, 0, data.size, -500)
        assertEquals(1, stack.takeOutboundPackets().size)
    }

    @Test
    fun `发 UDP 数据报产生合法包`() {
        val stack = newStack()
        stack.bindUdp(9000)
        stack.sendUdp(phoneIp, 55000, 9000, byteArrayOf(1, 2, 3))

        val out = stack.takeOutboundPackets()
        assertEquals(1, out.size)
        val packet = out[0]
        assertEquals(Ipv4.PROTOCOL_UDP, Ipv4.protocol(packet, 0))
        val udpOffset = Ipv4.headerLength(packet, 0)
        assertEquals(9000, packet[udpOffset].toInt() and 0xFF shl 8 or (packet[udpOffset + 1].toInt() and 0xFF))
        assertTrue(transportChecksumValid(packet, udpOffset, 6), "UDP 校验和应正确")
    }

    private fun udpPacket(sourcePort: Int, destinationPort: Int, payload: ByteArray): ByteArray {
        val udpLength = 8 + payload.size
        val packet = ByteArray(Ipv4.MIN_HEADER_LENGTH + udpLength)
        packet[0] = 0x45
        packet.putU16be(2, packet.size)
        packet[9] = Ipv4.PROTOCOL_UDP.toByte()
        packet[8] = 64
        System.arraycopy(phoneIpBytes, 0, packet, 12, 4)
        System.arraycopy(carIp, 0, packet, 16, 4)
        packet.putU16be(10, InternetChecksum.compute(packet, 0, 20))
        val udpOffset = Ipv4.MIN_HEADER_LENGTH
        packet.putU16be(udpOffset, sourcePort)
        packet.putU16be(udpOffset + 2, destinationPort)
        packet.putU16be(udpOffset + 4, udpLength)
        System.arraycopy(payload, 0, packet, udpOffset + 8, payload.size)
        packet.putU16be(udpOffset + 6, InternetChecksum.transport(packet, 0))
        return packet
    }

    @Test
    fun `解绑 UDP 端口后不再接收数据报并清理暂存包`() {
        val stack = newStack()
        stack.bindUdp(9000)
        stack.bindUdp(9001)

        // 先各收一包但不取走，再解绑 9000：9000 的暂存包应被清除，9001 保留。
        val p9000 = udpPacket(55000, 9000, byteArrayOf(1, 2))
        val p9001 = udpPacket(55001, 9001, byteArrayOf(3, 4))
        stack.onIpv4Packet(p9000, 0, p9000.size, 0)
        stack.onIpv4Packet(p9001, 0, p9001.size, 0)

        stack.unbindUdp(9000)
        val firstBatch = stack.takeDatagrams()
        assertEquals(1, firstBatch.size)
        assertEquals(9001, firstBatch[0].destinationPort)

        // 解绑后继续向 9000 发残留包，协议栈应直接丢弃不再入队。
        stack.onIpv4Packet(p9000, 0, p9000.size, 10)
        assertTrue(stack.takeDatagrams().isEmpty(), "已解绑端口的残留数据报不应再入队")

        stack.unbindUdp(9001)
        assertEquals(0, stack.boundUdpPort())
    }

    @Test
    fun `解绑后的临时 UDP 端口在回绕后可重新分配`() {
        val stack = newStack()
        val first = stack.bindUdp(0)
        stack.unbindUdp(first)

        // 49152..65535 共 16384 个临时端口，逐个绑定再解绑一圈后应能再次分配到 first。
        var reusedFirst = false
        repeat(16384) {
            val port = stack.bindUdp(0)
            if (port == first) reusedFirst = true
            stack.unbindUdp(port)
        }
        assertTrue(reusedFirst, "解绑后的临时端口应在回绕后可被回收复用")
    }

    // ---------------------------------------------------------------- 异常

    @Test
    fun `栈拒绝分片伪造地址和零端口并使用配置的网段`() {
        val stack = UserSpaceStack(carIp, prefixLength = 16)
        stack.listenTcp(8000)
        stack.bindUdp(9000)
        fun input(packet: ByteArray) = stack.onIpv4Packet(packet, 0, packet.size, 0)

        for (fragmentBits in listOf(0x2000, 1)) {
            val syn = TestFrames.tcpSyn(phoneIpBytes, carIp, 50000, 8000)
            syn.putU16be(6, fragmentBits)
            Ipv4.writeHeaderChecksum(syn, 0)
            input(syn)
            val udp = TestFrames.udp(phoneIpBytes, carIp, 50000, 9000, ByteArray(1))
            udp.putU16be(6, fragmentBits)
            Ipv4.writeHeaderChecksum(udp, 0)
            input(udp)
        }
        for (source in listOf(carIp, ByteArray(4), TestFrames.ip(224, 0, 0, 1),
            TestFrames.ip(255, 255, 255, 255), TestFrames.ip(192, 168, 255, 255),
            TestFrames.ip(192, 169, 66, 1))
        ) {
            input(TestFrames.tcpSyn(source, carIp, 50000, 8000))
            input(TestFrames.udp(source, carIp, 50000, 9000, ByteArray(1)))
        }
        input(TestFrames.tcpSyn(phoneIpBytes, phoneIpBytes, 50000, 8000))
        input(TestFrames.udp(phoneIpBytes, phoneIpBytes, 50000, 9000, ByteArray(1)))
        input(TestFrames.tcpSyn(phoneIpBytes, carIp, 0, 8000))
        input(TestFrames.tcpSyn(phoneIpBytes, carIp, 50000, 0))
        input(TestFrames.udp(phoneIpBytes, carIp, 0, 9000, ByteArray(1)))
        assertEquals(0, stack.connectionCount())
        assertTrue(stack.takeOutboundPackets().isEmpty())
        assertTrue(stack.takeDatagrams().isEmpty())

        val peer = TestFrames.ip(192, 168, 67, 1)
        input(TestFrames.tcpSyn(peer, carIp, 50000, 8000))
        input(TestFrames.udp(peer, carIp, 50000, 9000, ByteArray(1)))
        assertEquals(1, stack.connectionCount())
        assertEquals(1, stack.takeDatagrams().size)
    }

    @Test
    fun `校验和错误的包被丢弃`() {
        val stack = newStack()
        stack.listenTcp(8000)

        val syn = tcpPacket(50000, 8000, 1000, 0, TcpHeader.FLAG_SYN, mss = 1460)
        // 破坏 TCP 校验和。
        syn[syn.size - 1] = (syn[syn.size - 1].toInt() xor 0xFF).toByte()
        stack.onIpv4Packet(syn, 0, syn.size, 0)

        assertTrue(stack.takeOutboundPackets().isEmpty(), "校验和错的包不该有回应")
    }

    @Test
    fun `不同监听端口的半开连接共享总上限`() {
        val stack = UserSpaceStack(carIp, UserSpaceStack.Options(maxConnections = 2))
        for (port in 8000..8002) {
            stack.listenTcp(port)
            val syn = tcpPacket(50000, port, 1000, 0, TcpHeader.FLAG_SYN)
            stack.onIpv4Packet(syn, 0, syn.size, 0)
        }
        assertEquals(2, stack.connectionCount())
        assertEquals(2, stack.takeOutboundPackets().size)
        assertNull(stack.connectTcp(phoneIp, 9999, 1))
    }

    @Test
    fun `连接数上限生效`() {
        val stack = UserSpaceStack(carIp, UserSpaceStack.Options(maxConnections = 2))
        stack.listenTcp(8000)

        // 建两条连接。
        repeat(2) { index ->
            val clientPort = 50000 + index
            val syn = tcpPacket(clientPort, 8000, 1000, 0, TcpHeader.FLAG_SYN, mss = 1460)
            stack.onIpv4Packet(syn, 0, syn.size, 0)
            val synAck = parse(stack.takeOutboundPackets().single())
            val ack = tcpPacket(clientPort, 8000, 1001, synAck.header.seq + 1, TcpHeader.FLAG_ACK)
            stack.onIpv4Packet(ack, 0, ack.size, 10)
        }
        assertEquals(2, stack.connectionCount())

        // 主动连接应该被拒绝。
        assertNull(stack.connectTcp(phoneIp, 9999, 20), "连接数满了不该再建")
    }
}
