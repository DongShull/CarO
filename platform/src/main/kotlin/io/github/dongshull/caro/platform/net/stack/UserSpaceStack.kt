package io.github.dongshull.caro.platform.net.stack

import io.github.dongshull.caro.core.common.MalformedMessageException
import io.github.dongshull.caro.platform.net.InternetChecksum
import io.github.dongshull.caro.platform.net.Ipv4
import io.github.dongshull.caro.platform.net.putU16be
import io.github.dongshull.caro.platform.net.tcp.TcpConnection
import io.github.dongshull.caro.platform.net.tcp.TcpHeader
import io.github.dongshull.caro.platform.net.tcp.TcpState
import io.github.dongshull.caro.platform.net.tcp.TcpTuple
import io.github.dongshull.caro.platform.net.u16be
import java.util.Random

/**
 * 用户态 TCP/UDP 协议栈。
 *
 * ## 为什么需要它
 *
 * 普通安卓应用没有 `CAP_NET_ADMIN`，**不能给网卡配 IP 地址**（`ip addr add` 会 Permission denied，
 * 在 rk3399 上实测确认）。而 HiCar 协议要求车机在 USB 网卡上有 `192.168.66.150` 这个地址，
 * 手机才会把 TCP 连过来。
 *
 * 官方做法是用 `VpnService` 建一块 TUN 网卡（地址由自己定，绕开权限限制），
 * 但部分安卓 4 车机的系统里没有可用的 VPN 授权页、或 libcore 里没有 `Os` 接口，这条路走不通。
 *
 * 本类的思路是**彻底绕开内核网络栈**：
 * ```
 * USB 网卡 → 原始以太网帧 → 本类解析 ARP/IP → 自己实现 TCP 状态机 → 数据交给协议层
 * ```
 * 我们在用户态假装自己是一台主机，ARP 自己答、TCP 握手自己完成。
 * 内核完全不知情，也就不需要任何特权。
 *
 * ## 分层
 * - [EthernetEndpoint] 负责 ARP 应答、MAC 学习、IPv4 校验；
 * - 本类负责把 IPv4 包分派到 TCP/UDP、维护连接表、加 IP 头后交回去发；
 * - [TcpConnection] 负责单条连接的状态机。
 *
 * ## 线程
 * **单线程**。所有方法必须由同一个线程串行调用（USB 收发的线程）。内部不加锁。
 */
class UserSpaceStack(
    /** 车机的 IPv4 地址（4 字节），例如 192.168.66.150。 */
    carAddress: ByteArray,
    private val options: Options = Options(),
    prefixLength: Int = Ipv4.DEFAULT_WIRED_PREFIX_LENGTH,
) {

    class Options(
        /** 一条连接发送缓冲的默认大小。 */
        val sendBufferBytes: Int = 64 * 1024,
        /** 一条连接接收缓冲的默认大小。 */
        val receiveBufferBytes: Int = 64 * 1024,
        /** 本机通告的 MSS。 */
        val mss: Int = 1460,
        /** 最多同时存在的连接数（防止手机开太多把内存吃光）。 */
        val maxConnections: Int = 64,
        /** 监听积压上限。 */
        val maxBacklog: Int = 16,
        val ackDelayMillis: Long = 0,
    )

    /** 监听中的端口。 */
    private class Listener(val port: Int, val backlog: Int) {
        /** 半开连接及已经完成握手、等上层接走的连接。 */
        val pending = ArrayDeque<TcpConnection>()
    }

    /** 一条 UDP 绑定的端口。 */
    private class UdpBinding(val port: Int)

    /** 收到的 UDP 数据报。 */
    class Datagram(
        val sourceAddress: Int,
        val sourcePort: Int,
        val destinationPort: Int,
        val payload: ByteArray,
    )

    private val carAddressInt = Ipv4.addressValue(carAddress, 0)
    private val subnet = Ipv4.WiredSubnet(carAddressInt, prefixLength)

    /** 所有 TCP 连接，键是四元组。 */
    private val connections = LinkedHashMap<TcpTuple, TcpConnection>()

    /** 监听端口 → 监听器。 */
    private val listeners = LinkedHashMap<Int, Listener>()

    /** UDP 绑定端口 → 绑定。 */
    private val udpBindings = LinkedHashMap<Int, UdpBinding>()

    /** 收到但还没被上层取走的 UDP 数据报。 */
    private val inboundDatagrams = ArrayList<Datagram>()
    private var inboundDatagramBytes = 0

    /** 待发出的 IPv4 包（已含 IP 头，还没加以太网头）。 */
    private val outboundPackets = ArrayList<ByteArray>()
    private var outboundPacketBytes = 0

    /** 已经建立、等上层接走的连接（服务端被动打开完成的）。 */
    private val acceptQueue = ArrayList<TcpConnection>()

    /** 随机数发生器，用来产生初始序号（ISS）。 */
    private val random = Random()

    /** 同一四元组只保留最近一次关闭通知。 */
    private val closeReasons = LinkedHashMap<TcpTuple, String>()

    private var resetBudgetStartedAt = 0L
    private var resetsInBudget = 0

    /** 自动分配临时端口的游标。 */
    private var ephemeralPort = 49152

    // ------------------------------------------------------------------ 上层接口

    /**
     * 在 [port] 上监听 TCP，返回实际监听的端口。
     *
     * [port] 为 0 时由本栈分配一个临时端口（与内核 `bind(0)` 的语义一致）：
     * 会话里的 AUTH / DMSDP / 麦克风监听都是这么开的，必须把实际端口回报给会话。
     */
    fun listenTcp(port: Int): Int {
        require(port in 0..65535) { "端口非法: $port" }
        val actual = if (port == 0) allocateEphemeralPort() else port
        if (!listeners.containsKey(actual)) listeners[actual] = Listener(actual, options.maxBacklog)
        return actual
    }

    /** 停止监听。已建立的连接不受影响。 */
    fun stopListening(port: Int) {
        listeners.remove(port)
    }

    /** 绑一个 UDP 端口，收到的数据报通过 [takeDatagrams] 取。返回实际绑上的端口。 */
    fun bindUdp(port: Int): Int {
        require(port in 0..65535) { "端口非法: $port" }
        val actual = if (port == 0) allocateEphemeralPort() else port
        udpBindings[actual] = UdpBinding(actual)
        return actual
    }

    /** 解除一个 UDP 端口绑定：丢弃已暂存的该端口数据报，后续包不再入队，临时端口可回收复用。 */
    fun unbindUdp(port: Int) {
        udpBindings.remove(port)
        val queued = inboundDatagrams.iterator()
        while (queued.hasNext()) {
            val datagram = queued.next()
            if (datagram.destinationPort == port) {
                inboundDatagramBytes -= datagram.payload.size
                queued.remove()
            }
        }
    }

    /** 实际绑上的 UDP 端口（`bindUdp(0)` 时由本栈分配）。 */
    fun boundUdpPort(): Int = udpBindings.keys.lastOrNull() ?: 0

    /**
     * 主动连接对方 [address]:[port]。
     *
     * 返回新连接；连不上（连接数满）时返回 null。连接是异步建立的，用 [stateOf] 查状态。
     */
    fun connectTcp(address: Int, port: Int, nowMillis: Long): TcpConnection? {
        if (connections.size >= options.maxConnections) return null
        val localPort = allocateEphemeralPort()
        val tuple = TcpTuple(carAddressInt, localPort, address, port)
        val connection = TcpConnection(tuple, random.nextInt(), connectionOptions())
        connection.listen()
        connection.connect(nowMillis)
        connections[tuple] = connection
        return connection
    }

    /**
     * 往一条连接里写数据。
     *
     * 数据先进连接的发送缓冲，然后立刻被切成段搬进本栈的待发队列（[takeOutboundPackets] 取）。
     * 返回实际被接受的字节数（发送缓冲满时会小于 [length]）。
     */
    fun writeTcp(tuple: TcpTuple, data: ByteArray, offset: Int, length: Int, nowMillis: Long): Int {
        val connection = connections[tuple] ?: return 0
        val accepted = connection.write(data, offset, length, nowMillis)
        if (accepted > 0) flushConnection(connection, nowMillis)
        return accepted
    }

    /** 上层关闭一条连接的写方向（发 FIN）。 */
    fun closeTcp(tuple: TcpTuple, nowMillis: Long) {
        val connection = connections[tuple] ?: return
        connection.close(nowMillis)
        flushConnection(connection, nowMillis)
    }

    /** 取走一个已经完成握手的入向连接（没有时返回 null）。 */
    fun acceptTcp(): TcpConnection? {
        if (acceptQueue.isEmpty()) return null
        val connection = acceptQueue.removeAt(0)
        listeners[connection.tuple.localPort]?.pending?.remove(connection)
        return connection
    }

    /** 取走收到的 UDP 数据报。 */
    fun takeDatagrams(): List<Datagram> {
        if (inboundDatagrams.isEmpty()) return emptyList()
        val copy = ArrayList(inboundDatagrams)
        inboundDatagrams.clear()
        inboundDatagramBytes = 0
        return copy
    }

    /** 取走待发出的 IPv4 包。 */
    fun takeOutboundPackets(): List<ByteArray> {
        if (outboundPackets.isEmpty()) return emptyList()
        val copy = ArrayList(outboundPackets)
        outboundPackets.clear()
        outboundPacketBytes = 0
        return copy
    }

    /** 一条已经关闭的连接：四元组 + 为什么关（排查「连上一会儿自己断」时唯一能看的东西）。 */
    class ClosedConnection(val tuple: TcpTuple, val reason: String)

    /**
     * 取走已关闭的连接（上层据此通知应用"对端关了"）。
     *
     * 带上 [TcpConnection.endReason]：RST、重传耗尽、挥手完成、TIME_WAIT 到期，四种原因的处理完全不同，
     * 只记「关了一条」等于没记。
     */
    fun takeClosedConnections(): List<ClosedConnection> {
        if (closeReasons.isEmpty()) return emptyList()
        val copy = closeReasons.map { (tuple, reason) -> ClosedConnection(tuple, reason) }
        closeReasons.clear()
        return copy
    }

    /** 按四元组取连接（用于读写数据）。 */
    fun connectionByTuple(tuple: TcpTuple): TcpConnection? = connections[tuple]

    /** 查一条连接的状态。 */
    fun stateOf(tuple: TcpTuple): TcpState? = connections[tuple]?.state

    /** 当前连接数。 */
    fun connectionCount(): Int = connections.size

    // ------------------------------------------------------------------ 收包

    /**
     * 处理一个从手机收到的 IPv4 包。`packet[offset, offset+length)` 是完整的 IPv4 包。
     *
     * 直接调用时也检查包边界、分片和链路地址。
     */
    fun onIpv4Packet(packet: ByteArray, offset: Int, length: Int, nowMillis: Long) {
        if (offset < 0 || length < Ipv4.MIN_HEADER_LENGTH || offset > packet.size - length) return
        val totalLength = try {
            Ipv4.checkedTotalLength(packet, offset, length)
        } catch (e: MalformedMessageException) {
            return
        }
        if (Ipv4.isFragment(packet, offset) || Ipv4.addressValue(packet, Ipv4.destinationAt(offset)) != carAddressInt) return
        val sourceAddress = Ipv4.addressValue(packet, Ipv4.sourceAt(offset))
        if (!subnet.containsPeer(sourceAddress)) return

        when (Ipv4.protocol(packet, offset)) {
            Ipv4.PROTOCOL_TCP -> onTcpSegment(packet, offset, totalLength, sourceAddress, nowMillis)
            Ipv4.PROTOCOL_UDP -> onUdpDatagram(packet, offset, totalLength, sourceAddress)
            else -> Unit // ICMP 等不需要处理。
        }
    }

    private fun onTcpSegment(packet: ByteArray, ipOffset: Int, ipLength: Int, sourceAddress: Int, now: Long) {
        val headerLength = Ipv4.headerLength(packet, ipOffset)
        val segmentOffset = ipOffset + headerLength
        val segmentLength = ipLength - headerLength
        if (segmentLength < TcpHeader.MIN_HEADER_LENGTH) return

        // 校验和不对的段直接丢（可能被篡改或传输损坏）。
        // 注意 TCP 用的是**带伪首部**的校验和，不能直接用 isValid（那是普通校验和）。
        if (!tcpChecksumValid(packet, ipOffset, segmentOffset, segmentLength)) return

        val header = TcpHeader.parse(packet, segmentOffset, segmentLength) ?: return
        if (header.sourcePort == 0 || header.destinationPort == 0) return
        val tuple = TcpTuple(carAddressInt, header.destinationPort, sourceAddress, header.sourcePort)

        val existing = connections[tuple]
        if (existing != null) {
            if (!existing.onSegment(packet, segmentOffset, segmentLength, now)) {
                removeConnection(existing)
            }
            flushConnection(existing, now)
            return
        }

        if (header.rst) return
        val payloadLength = segmentLength - header.headerLength

        // 没有这条连接：可能是新连接（SYN），也可能是对已关闭连接的重传。
        val listener = listeners[header.destinationPort]
        if (listener == null) {
            // 没有监听：回 RST 让对面别再等。
            sendReset(tuple, header, payloadLength, now)
            return
        }
        if (!header.syn || header.ackFlag) {
            // 不是 SYN：没有对应连接，回 RST。
            sendReset(tuple, header, payloadLength, now)
            return
        }
        if (connections.size >= options.maxConnections || listener.pending.size >= listener.backlog) return

        // 新连接：建状态机，喂这个 SYN。
        val connection = TcpConnection(tuple, random.nextInt(), connectionOptions())
        connection.listen()
        connections[tuple] = connection
        if (!connection.onSegment(packet, segmentOffset, segmentLength, now)) {
            removeConnection(connection)
            return
        }
        listener.pending.add(connection)
        flushConnection(connection, now)
    }

    private fun onUdpDatagram(packet: ByteArray, ipOffset: Int, ipLength: Int, sourceAddress: Int) {
        val headerLength = Ipv4.headerLength(packet, ipOffset)
        val offset = ipOffset + headerLength
        val total = ipLength - headerLength
        if (total < 8) return

        val sourcePort = packet.u16be(offset)
        val destinationPort = packet.u16be(offset + 2)
        if (sourcePort == 0 || destinationPort == 0) return
        val udpLength = packet.u16be(offset + 4)
        if (udpLength < 8 || udpLength > total) return
        if (!udpChecksumValid(packet, ipOffset, offset)) return
        if (!udpBindings.containsKey(destinationPort)) return

        val payloadLength = udpLength - 8
        if (inboundDatagrams.size >= MAX_INBOUND_DATAGRAMS ||
            payloadLength > MAX_INBOUND_DATAGRAM_BYTES - inboundDatagramBytes
        ) return
        val payload = ByteArray(payloadLength)
        inboundDatagramBytes += payloadLength
        System.arraycopy(packet, offset + 8, payload, 0, payload.size)
        inboundDatagrams.add(
            Datagram(
                sourceAddress = sourceAddress,
                sourcePort = sourcePort,
                destinationPort = destinationPort,
                payload = payload,
            ),
        )
    }

    // ------------------------------------------------------------------ 发包

    /** 把一条连接产生的待发段全部包成 IP 包排进待发队列。 */
    private fun flushConnection(connection: TcpConnection, now: Long) {
        val segments = connection.takeOutgoing(now)
        if (segments.isEmpty()) {
            maybeAccept(connection)
            return
        }
        for (segment in segments) {
            if (segment.flags and TcpHeader.FLAG_RST != 0 && !allowReset(now)) continue
            enqueueTcpPacket(connection.tuple, segment)
        }
        maybeAccept(connection)
    }

    /** 连接刚完成握手就交给上层的 accept 队列。 */
    private fun maybeAccept(connection: TcpConnection) {
        if (connection.state != TcpState.ESTABLISHED) return
        if (connection.queuedForAccept) return
        // 只把被动打开（监听侧）的连接交给 accept；主动连接的由调用方自己持有。
        if (connection.tuple.localPort !in listeners) return
        if (!connection.listenedPassively) return
        connection.queuedForAccept = true
        acceptQueue.add(connection)
    }

    /** 超出预算时丢弃新包，TCP 未确认数据由发送缓冲负责重传。 */
    private fun canQueuePacket(length: Int): Boolean =
        outboundPackets.size < MAX_OUTBOUND_PACKETS && length <= MAX_OUTBOUND_PACKET_BYTES - outboundPacketBytes

    private fun queuePacket(packet: ByteArray) {
        outboundPackets.add(packet)
        outboundPacketBytes += packet.size
    }

    /** 构造并排队一个完整的 IPv4+TCP 包。 */
    private fun enqueueTcpPacket(tuple: TcpTuple, segment: TcpConnection.OutgoingSegment) {
        val headerLength = if (segment.flags and TcpHeader.FLAG_SYN != 0) 28 else 20
        val totalLength = headerLength + segment.payloadLength
        val packetLength = Ipv4.MIN_HEADER_LENGTH + totalLength
        if (!canQueuePacket(packetLength)) return
        val packet = ByteArray(packetLength)
        // IPv4 的总长度字段是「头 + 载荷」，不是只有载荷。
        writeIpv4Header(
            packet, 0, Ipv4.MIN_HEADER_LENGTH + totalLength,
            Ipv4.PROTOCOL_TCP, tuple.localAddress, tuple.remoteAddress,
        )

        val tcpOffset = Ipv4.MIN_HEADER_LENGTH
        TcpHeader.write(
            packet, tcpOffset,
            sourcePort = tuple.localPort,
            destinationPort = tuple.remotePort,
            seq = segment.seq,
            ack = segment.ack,
            flags = segment.flags,
            window = receiveWindowFor(tuple),
            mss = if (segment.flags and TcpHeader.FLAG_SYN != 0) options.mss else 0,
            windowScale = if (segment.flags and TcpHeader.FLAG_SYN != 0) 0 else -1,
        )
        if (segment.payloadLength > 0) {
            System.arraycopy(segment.payload, 0, packet, tcpOffset + headerLength, segment.payloadLength)
        }
        // 算 TCP 校验和。
        packet.putU16be(tcpOffset + 16, InternetChecksum.transport(packet, 0))
        queuePacket(packet)
    }

    /** 这条连接该通告的接收窗口。 */
    private fun receiveWindowFor(tuple: TcpTuple): Int {
        return connections[tuple]?.receiveWindow() ?: options.receiveBufferBytes.coerceIn(0, 65535)
    }

    private fun allowReset(now: Long): Boolean {
        if (resetsInBudget == 0 || now - resetBudgetStartedAt >= RESET_BUDGET_MILLIS) {
            resetBudgetStartedAt = now
            resetsInBudget = 0
        }
        if (resetsInBudget >= MAX_RESETS_PER_BUDGET) return false
        resetsInBudget++
        return true
    }

    /** 发一个 RST。 */
    private fun sendReset(tuple: TcpTuple, header: TcpHeader, payloadLength: Int, now: Long) {
        if (header.rst || !allowReset(now)) return
        val segment = if (header.ackFlag) {
            TcpConnection.OutgoingSegment(header.ack, 0, TcpHeader.FLAG_RST, EMPTY, 0)
        } else {
            TcpConnection.OutgoingSegment(
                0,
                header.seq + payloadLength + header.sequenceLength,
                TcpHeader.FLAG_RST or TcpHeader.FLAG_ACK,
                EMPTY,
                0,
            )
        }
        enqueueTcpPacket(tuple, segment)
    }

    /** 经一条已绑定的 UDP 端口发数据报。 */
    fun sendUdp(destinationAddress: Int, destinationPort: Int, sourcePort: Int, payload: ByteArray) {
        if (payload.size > 65535 - Ipv4.MIN_HEADER_LENGTH - 8) return
        val total = 8 + payload.size
        val packetLength = Ipv4.MIN_HEADER_LENGTH + total
        if (!canQueuePacket(packetLength)) return
        val packet = ByteArray(packetLength)
        writeIpv4Header(packet, 0, Ipv4.MIN_HEADER_LENGTH + total, Ipv4.PROTOCOL_UDP, carAddressInt, destinationAddress)
        val offset = Ipv4.MIN_HEADER_LENGTH
        packet.putU16be(offset, sourcePort)
        packet.putU16be(offset + 2, destinationPort)
        packet.putU16be(offset + 4, total)
        packet.putU16be(offset + 6, 0)
        System.arraycopy(payload, 0, packet, offset + 8, payload.size)
        val checksum = InternetChecksum.transport(packet, 0)
        packet.putU16be(offset + 6, if (checksum == 0) 0xFFFF else checksum)
        queuePacket(packet)
    }

    /** 写 IPv4 头（20 字节，无选项）并算头校验和。 */
    private fun writeIpv4Header(
        packet: ByteArray, offset: Int, totalLength: Int, protocol: Int, source: Int, destination: Int,
    ) {
        packet[offset] = 0x45 // 版本 4，头长 5×4=20
        packet[offset + 1] = 0
        packet.putU16be(offset + 2, totalLength)
        packet.putU16be(offset + 4, 0) // 标识
        packet.putU16be(offset + 6, 0x4000) // 不分片
        packet[offset + 8] = 64 // TTL
        packet[offset + 9] = protocol.toByte()
        packet.putU16be(offset + 10, 0) // 校验和先填 0
        putInt(packet, offset + 12, source)
        putInt(packet, offset + 16, destination)
        packet.putU16be(offset + 10, InternetChecksum.compute(packet, offset, Ipv4.MIN_HEADER_LENGTH))
    }

    // ------------------------------------------------------------------ 定时

    /** 所有连接里最早的超时时刻。上层用它决定多久调一次 [onTick]。 */
    fun nextTimeoutMillis(): Long? = connections.values.mapNotNull { it.nextTimeoutMillis() }.minOrNull()

    /** 定时推进：超时重传、TIME_WAIT 到期。 */
    fun onTick(nowMillis: Long) {
        if (connections.isEmpty()) return
        val dead = ArrayList<TcpConnection>()
        for (connection in connections.values) {
            if (!connection.onTimeout(nowMillis)) {
                dead.add(connection)
            } else {
                flushConnection(connection, nowMillis)
            }
        }
        for (connection in dead) removeConnection(connection)
    }

    private fun removeConnection(connection: TcpConnection) {
        val tuple = connection.tuple
        connections.remove(tuple)
        listeners[tuple.localPort]?.pending?.remove(connection)
        acceptQueue.remove(connection)
        closeReasons.remove(tuple)
        if (closeReasons.size >= MAX_CLOSED_NOTIFICATIONS) closeReasons.remove(closeReasons.keys.first())
        closeReasons[tuple] = connection.endReason
    }

    // ------------------------------------------------------------------ 工具

    /**
     * 校验 TCP 段的校验和。
     *
     * TCP 的校验和覆盖**伪首部**（源/目的地址、协议号、长度），所以不能用普通校验和函数。
     * [InternetChecksum.transport] 算的是"校验和字段为 0 时应该填的值"；
     * 把字段清零重算一遍，结果应正好等于收到的值。
     */
    private fun tcpChecksumValid(packet: ByteArray, ipOffset: Int, segmentOffset: Int, segmentLength: Int): Boolean {
        val checksumAt = segmentOffset + 16
        if (checksumAt + 2 > segmentOffset + segmentLength) return false
        val received = packet.u16be(checksumAt)
        packet.putU16be(checksumAt, 0)
        val computed = InternetChecksum.transport(packet, ipOffset)
        packet.putU16be(checksumAt, received)
        return received == computed
    }

    /** 校验 UDP 校验和（同样带伪首部）。校验和为 0 表示发送方没算，按 RFC 768 视为不校验。 */
    private fun udpChecksumValid(packet: ByteArray, ipOffset: Int, offset: Int): Boolean {
        val received = packet.u16be(offset + 6)
        if (received == 0) return true
        val computed = InternetChecksum.transport(packet, ipOffset)
        return received == (if (computed == 0) 0xFFFF else computed)
    }

    private fun connectionOptions(): TcpConnection.Options = TcpConnection.Options(
        sendBufferBytes = options.sendBufferBytes,
        receiveBufferBytes = options.receiveBufferBytes,
        mss = options.mss,
        ackDelayMillis = options.ackDelayMillis,
    )

    private fun allocateEphemeralPort(): Int {
        var attempts = 0
        while (attempts < 1000) {
            val port = ephemeralPort
            ephemeralPort = if (ephemeralPort >= 65535) 49152 else ephemeralPort + 1
            // 已被连接、监听或 UDP 绑定占用的端口不能再用（否则会串到别人的监听上）。
            val used = connections.keys.any { it.localPort == port } ||
                listeners.containsKey(port) ||
                udpBindings.containsKey(port)
            if (!used) return port
            attempts++
        }
        return ephemeralPort
    }

    private fun putInt(data: ByteArray, offset: Int, value: Int) {
        data[offset] = (value ushr 24).toByte()
        data[offset + 1] = (value ushr 16).toByte()
        data[offset + 2] = (value ushr 8).toByte()
        data[offset + 3] = value.toByte()
    }

    companion object {
        private const val MAX_INBOUND_DATAGRAMS = 256
        private const val MAX_INBOUND_DATAGRAM_BYTES = 512 * 1024
        private const val MAX_OUTBOUND_PACKETS = 1024
        private const val MAX_OUTBOUND_PACKET_BYTES = 2 * 1024 * 1024
        private const val MAX_CLOSED_NOTIFICATIONS = 256
        private const val MAX_RESETS_PER_BUDGET = 32
        private const val RESET_BUDGET_MILLIS = 1_000L
        private val EMPTY = ByteArray(0)
    }
}
