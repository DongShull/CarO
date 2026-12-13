package io.github.dongshull.caro.platform.net.tcp

/**
 * TCP 连接状态（RFC 793）。本栈只实现车机侧需要的子集。
 *
 * 车机主要是**服务端**（手机连进来）：LISTEN → SYN_RECEIVED → ESTABLISHED。
 * 车机主动连手机（投屏的 RTSP/视频/回控连接）走 SYN_SENT。
 */
enum class TcpState {
    /** 监听中，还没收到 SYN。 */
    LISTEN,

    /** 已发 SYN，等对方 SYN+ACK。 */
    SYN_SENT,

    /** 收到 SYN、回了 SYN+ACK，等对方的 ACK。 */
    SYN_RECEIVED,

    /** 连接已建立，可以收发。 */
    ESTABLISHED,

    /** 本机发了 FIN，等对方的 ACK。 */
    FIN_WAIT_1,

    /** 本机 FIN 已被确认，等对方的 FIN。 */
    FIN_WAIT_2,

    /** 对方先发了 FIN，本机已确认，但本机还没关（应用还要读完数据）。 */
    CLOSE_WAIT,

    /** 本机在 CLOSE_WAIT 之后也发了 FIN，等它被确认。 */
    LAST_ACK,

    /** 双方都发完 FIN，等 2MSL 超时后彻底关闭。 */
    TIME_WAIT,

    /** 连接已关闭。 */
    CLOSED;

    /** 是否还能收发数据。 */
    val canTransfer: Boolean get() = this == ESTABLISHED || this == CLOSE_WAIT
}

/** 一条 TCP 连接的四元组。地址用 Int 存（网络序 4 字节按大端读成一个 Int）。 */
data class TcpTuple(
    val localAddress: Int,
    val localPort: Int,
    val remoteAddress: Int,
    val remotePort: Int,
) {
    override fun toString(): String =
        "${TcpTuple.formatAddress(localAddress)}:$localPort→${TcpTuple.formatAddress(remoteAddress)}:$remotePort"

    companion object {
        fun formatAddress(address: Int): String =
            "${address ushr 24 and 0xFF}.${address ushr 16 and 0xFF}.${address ushr 8 and 0xFF}.${address and 0xFF}"

        fun bytesToInt(data: ByteArray, offset: Int): Int =
            ((data[offset].toInt() and 0xFF) shl 24) or
                ((data[offset + 1].toInt() and 0xFF) shl 16) or
                ((data[offset + 2].toInt() and 0xFF) shl 8) or
                (data[offset + 3].toInt() and 0xFF)
    }
}

/**
 * 一条 TCP 连接的状态机。
 *
 * 职责：
 * - 处理收到的段（握手、数据、ACK、FIN、RST）；
 * - 生成要回给对方的段（SYN+ACK、ACK、数据、FIN、RST）；
 * - 维护发送缓冲、接收缓冲、窗口、超时重传。
 *
 * **不做 I/O**：所有要发出去的段都写进待发列表，由上层（UserSpaceStack）加 IP 头、以太网头后发出。
 * 所以本类能在纯单元测试里跑完整握手和数据流，不需要真网卡。
 *
 * **序号规则（最容易出错的地方）**：
 * - SYN 和 FIN 各占一个序号，必须推进发送缓冲的 nxt/end（[SendBuffer.reserveSequence]）；
 * - 收到对方 SYN 后 `rcvNxt` 是 `seq + 1`，收到 FIN 后同理；
 * - 已发出的数据只有在被 ACK 之后才能从发送缓冲里丢掉。
 *
 * 线程：**不加锁**。所有方法由上层在同一线程上串行调用。
 */
class TcpConnection(
    val tuple: TcpTuple,
    /** 本机初始序号。生产用随机数，测试给固定值以便断言。 */
    private val iss: Int,
    private val options: Options = Options(),
) {

    class Options(
        val sendBufferBytes: Int = 64 * 1024,
        val receiveBufferBytes: Int = 64 * 1024,
        /** 本机通告的 MSS。以太网 MTU 1500 - IP 20 - TCP 20 = 1460。 */
        val mss: Int = 1460,
        val initialRtoMillis: Long = 1_000,
        val maxRtoMillis: Long = 8_000,
        val maxRetransmits: Int = 8,
        /** TIME_WAIT 保持时间。真实 TCP 是 2MSL=60 秒，这里够用即可。 */
        val timeWaitMillis: Long = 30_000,
        val ackDelayMillis: Long = 0,
        /** 半关闭后给对端或应用完成挥手的最长时间。 */
        val halfCloseTimeoutMillis: Long = 60_000,
    )

    var state: TcpState = TcpState.LISTEN
        private set

    private val sendBuffer = SendBuffer(options.sendBufferBytes)
    private val receiveBuffer = ReceiveBuffer(options.receiveBufferBytes)

    /** 对方通告的窗口（发送时不能超过它）。 */
    private var sendWindow: Int = 0

    /** 对方通告的窗口缩放因子。 */
    private var sendWindowScale: Int = 0
    private var windowSeq = 0
    private var windowAck = 0
    private var duplicateAcks = 0

    /** 对端最大段长。 */
    private var sendMss: Int = options.mss

    /** 上次收到对方数据的时间（毫秒）。 */
    var lastReceiveAtMillis: Long = 0
        private set

    private var retransmitAtMillis: Long? = null
    private var currentRto: Long = options.initialRtoMillis
    private var retransmitCount = 0
    private var rttSampleAt: Long? = null
    private var rttSampleEnd = 0
    private var smoothedRtt = 0L
    private var rttVariation = 0L
    private var persistAtMillis: Long? = null
    private var persistInterval = options.initialRtoMillis
    private var timeWaitUntilMillis: Long = 0
    private var halfCloseUntilMillis: Long = 0

    private var localFinSent = false
    private var localFinSeq = 0
    private var closeRequested = false

    private val out = ArrayList<OutgoingSegment>()
    private val inbound = ArrayDeque<ByteArray>()
    private var inboundBytes = 0
    private var inboundOffset = 0
    private var windowUpdatePending = false
    private var dataAckAt: Long? = null

    var finished = false
        private set

    var endReason: String = ""
        private set

    /** 本机是否已发出 FIN。 */
    val finSent: Boolean get() = localFinSent

    /** 是否是被动打开（从 LISTEN 收 SYN 进来的），用于决定要不要交给上层 accept。 */
    var listenedPassively: Boolean = false
        private set

    /** 此被动连接是否曾进入 accept 队列。 */
    internal var queuedForAccept = false

    /** 接收缓冲里已收到但还没被取走的字节数，用于计算通告窗口。 */
    fun bufferedForWindow(): Int = inboundBytes + receiveBuffer.bufferedBytes()

    // 乱序数据已经占据窗口内对应的序号，不能再从窗口右边界扣一次。
    internal fun receiveWindow(): Int = (options.receiveBufferBytes - inboundBytes -
        Seq.minus(receiveBuffer.rcvNxt, receiveBuffer.delivered)).coerceIn(0, 65535)

    /** 对端是否已发来 FIN。 */
    val peerFinReceived: Boolean get() = state == TcpState.CLOSE_WAIT || state == TcpState.LAST_ACK ||
        state == TcpState.TIME_WAIT || (state == TcpState.FIN_WAIT_1 && peerFinArrived) ||
        (state == TcpState.FIN_WAIT_2 && peerFinArrived)

    private var peerFinArrived = false

    // ------------------------------------------------------------------ 上层接口

    /** 开始监听，等对方发 SYN。 */
    fun listen() {
        check(state == TcpState.LISTEN) { "只能从 LISTEN 开始" }
        sendBuffer.reset(iss)
        receiveBuffer.reset(0)
    }

    /** 主动连接：立刻发 SYN。 */
    fun connect(nowMillis: Long) {
        check(state == TcpState.LISTEN) { "只能从 LISTEN 开始" }
        sendBuffer.reset(iss)
        receiveBuffer.reset(0)
        state = TcpState.SYN_SENT
        val seq = sendBuffer.nxt
        // SYN 占一个序号。
        sendBuffer.reserveSequence(1)
        out.add(OutgoingSegment(seq, 0, FLAG_SYN, EMPTY, 0))
        retransmitAtMillis = nowMillis + currentRto
    }

    /** 上层写数据。返回实际被接受的字节数（可能小于 [length]，表示缓冲满）。 */
    fun write(data: ByteArray, offset: Int, length: Int, nowMillis: Long): Int {
        if (!state.canTransfer || closeRequested || length <= 0) return 0
        val accepted = sendBuffer.write(data, offset, length)
        if (accepted > 0) flushData(nowMillis)
        return accepted
    }

    /** 上层读数据，返回读到的字节数（0 表示暂时没有）。 */
    fun read(out: ByteArray): Int {
        val previousWindow = receiveWindow()
        var written = 0
        while (written < out.size && inbound.isNotEmpty()) {
            val head = inbound.first()
            val count = minOf(head.size - inboundOffset, out.size - written)
            System.arraycopy(head, inboundOffset, out, written, count)
            written += count
            inboundOffset += count
            if (inboundOffset == head.size) {
                inbound.removeFirst()
                inboundOffset = 0
            }
        }
        inboundBytes -= written
        if (receiveWindow() > previousWindow) {
            windowUpdatePending = true
            if (previousWindow == 0) dataAckAt = null
        }
        return written
    }

    /** 还有多少连续数据可以交给上层。 */
    fun availableToRead(): Int = inboundBytes

    /**
     * 上层关闭写方向（发 FIN）。之后本机不再发数据，但仍可读。
     *
     * 握手还没完成时先记下，等 ESTABLISHED 再发。
     */
    fun close(nowMillis: Long) {
        closeRequested = true
        when (state) {
            TcpState.ESTABLISHED, TcpState.CLOSE_WAIT -> sendFin(nowMillis)
            else -> Unit
        }
    }

    /** 上层取走待发出的段。 */
    fun takeOutgoing(nowMillis: Long = lastReceiveAtMillis): List<OutgoingSegment> {
        val ackAt = dataAckAt
        if ((ackAt != null || windowUpdatePending) && !finished) {
            if (out.any { it.flags and FLAG_ACK != 0 && it.ack == receiveBuffer.rcvNxt }) {
                dataAckAt = null
                windowUpdatePending = false
            } else if (ackAt == null || nowMillis >= ackAt) {
                emitAck()
            }
        }
        if (out.isEmpty()) return emptyList()
        val copy = ArrayList(out)
        out.clear()
        return copy
    }

    /** 上层取走已收到的数据块。 */
    fun takeInbound(): List<ByteArray> {
        if (inbound.isEmpty()) return emptyList()
        val copy = ArrayList(inbound)
        if (inboundOffset > 0) copy[0] = copy[0].copyOfRange(inboundOffset, copy[0].size)
        val previousWindow = receiveWindow()
        inbound.clear()
        inboundBytes = 0
        inboundOffset = 0
        if (receiveWindow() > previousWindow) {
            windowUpdatePending = true
            if (previousWindow == 0) dataAckAt = null
        }
        return copy
    }

    // ------------------------------------------------------------------ 收包

    /**
     * 处理一个收到的 TCP 段。`segment[offset, offset+length)` 是传输层那一段。
     *
     * 返回是否应继续保留这条连接（false 表示可回收）。
     */
    fun onSegment(segment: ByteArray, offset: Int, length: Int, nowMillis: Long): Boolean {
        if (finished) return false
        val header = TcpHeader.parse(segment, offset, length) ?: return true
        lastReceiveAtMillis = nowMillis
        val payloadOffset = offset + header.headerLength
        val payloadLength = length - header.headerLength

        if (header.rst) return onReset(header, nowMillis)
        if (state != TcpState.LISTEN && state != TcpState.SYN_SENT) {
            val known = receiveBuffer.rcvNxt
            if (state == TcpState.SYN_RECEIVED && header.syn && !header.ackFlag && header.seq == known - 1) {
                out.add(OutgoingSegment(iss, known, FLAG_SYN or FLAG_ACK, EMPTY, 0))
                return true
            }
            if (header.syn || !isAcceptable(header.seq, payloadLength + header.sequenceLength)) {
                emitAck()
                return true
            }
            if (!header.ackFlag) return true
            receiveBuffer.expireOutOfOrder(nowMillis)
        }

        return when (state) {
            TcpState.LISTEN -> onListen(header, segment, payloadOffset, payloadLength, nowMillis)
            TcpState.SYN_SENT -> onSynSent(header, segment, payloadOffset, payloadLength, nowMillis)
            TcpState.SYN_RECEIVED -> onSynReceived(header, segment, payloadOffset, payloadLength, nowMillis)
            else -> onEstablished(header, segment, payloadOffset, payloadLength, nowMillis)
        }
    }

    private fun onReset(header: TcpHeader, now: Long): Boolean {
        val known = receiveBuffer.rcvNxt
        val accepted = when (state) {
            TcpState.LISTEN -> false
            TcpState.SYN_SENT -> header.ackFlag && header.ack == sendBuffer.nxt
            else -> {
                if (header.seq != known && Seq.inRange(header.seq, known, receiveWindow())) emitAck()
                header.seq == known
            }
        }
        if (accepted) end("收到 RST", now)
        return !accepted
    }

    private fun isAcceptable(seq: Int, length: Int): Boolean {
        val start = Seq.minus(seq, receiveBuffer.rcvNxt)
        val window = receiveWindow()
        if (window == 0) return length == 0 && start == 0
        if (length == 0) return start in 0 until window
        return start < window && start.toLong() + length > 0
    }

    /** LISTEN：只接受不带 ACK 的 SYN。 */
    private fun onListen(
        header: TcpHeader, segment: ByteArray, payloadOffset: Int, payloadLength: Int, now: Long,
    ): Boolean {
        if (!header.syn || header.ackFlag) {
            emitReset(header, payloadLength, now)
            return true
        }
        receiveBuffer.reset(header.seq + 1)
        adoptPeerParameters(header)
        state = TcpState.SYN_RECEIVED
        listenedPassively = true
        // SYN+ACK 的序号用我们的 iss（sendBuffer.nxt 就是 iss），占一个序号。
        val seq = sendBuffer.nxt
        sendBuffer.reserveSequence(1)
        out.add(OutgoingSegment(seq, receiveBuffer.rcvNxt, FLAG_SYN or FLAG_ACK, EMPTY, 0))
        retransmitAtMillis = now + currentRto
        return true
    }

    /** SYN_SENT：等 SYN+ACK。 */
    private fun onSynSent(
        header: TcpHeader, segment: ByteArray, payloadOffset: Int, payloadLength: Int, now: Long,
    ): Boolean {
        if (header.syn && header.ackFlag) {
            // 确认的必须是我们的 SYN（seq = iss，ack 应为 iss+1）。
            if (header.ack != sendBuffer.nxt) {
                emitReset(header, payloadLength, now)
                return false
            }
            sendBuffer.acknowledge(header.ack)
            receiveBuffer.reset(header.seq + 1)
            adoptPeerParameters(header)
            enterEstablished(now)
            emitAck()
            if (closeRequested) sendFin(now)
            return true
        }
        // 同时打开：简化处理为回 RST。
        if (header.syn) {
            emitReset(header, payloadLength, now)
            return false
        }
        return true
    }

    /** SYN_RECEIVED：等对方对我们 SYN+ACK 的 ACK。 */
    private fun onSynReceived(
        header: TcpHeader, segment: ByteArray, payloadOffset: Int, payloadLength: Int, now: Long,
    ): Boolean {
        if (header.ack != sendBuffer.nxt) return true
        sendBuffer.acknowledge(header.ack)
        updateSendWindow(header)
        enterEstablished(now)
        handlePayload(header, segment, payloadOffset, payloadLength, now)
        if (closeRequested) sendFin(now)
        return true
    }

    /** ESTABLISHED 及之后的所有状态。 */
    private fun onEstablished(
        header: TcpHeader, segment: ByteArray, payloadOffset: Int, payloadLength: Int, now: Long,
    ): Boolean {
        handleAck(header, payloadLength, now)
        if (finished) return false
        handlePayload(header, segment, payloadOffset, payloadLength, now)
        flushData(now)
        return !finished
    }

    private fun handlePayload(
        header: TcpHeader, segment: ByteArray, payloadOffset: Int, payloadLength: Int, now: Long,
    ) {
        val known = receiveBuffer.rcvNxt
        val window = receiveWindow()
        var inOrder = false
        val finInWindow = header.fin && Seq.inRange(header.seq + payloadLength, known, window)
        if (payloadLength > 0 && !peerFinArrived) {
            val skip = Seq.minus(known, header.seq).coerceIn(0, payloadLength)
            val length = minOf(payloadLength - skip, window - Seq.minus(header.seq + skip, known))
            val advanced = receiveBuffer.receive(header.seq + skip, segment, payloadOffset + skip, length, now)
            if (advanced > 0) {
                inOrder = header.seq == known && advanced == payloadLength
                deliverToApp()
            }
        }
        if (finInWindow && !peerFinArrived) {
            handleFin(header, payloadLength, now)
        } else if (inOrder && !header.fin) {
            if (receiveWindow() == 0 || (options.ackDelayMillis > 0 && dataAckAt != null)) {
                emitAck()
            } else if (dataAckAt == null) {
                dataAckAt = now + options.ackDelayMillis
            }
        } else if (header.fin || payloadLength > 0) {
            emitAck()
        }
    }

    /** 把接收缓冲里的连续数据取出来，放进等上层读取的队列。 */
    private fun deliverToApp() {
        val chunk = receiveBuffer.takeContiguous() ?: return
        inbound.addLast(chunk)
        inboundBytes += chunk.size
    }

    /** 处理 FIN。 */
    private fun handleFin(header: TcpHeader, payloadLength: Int, now: Long) {
        val finSeq = header.seq + payloadLength
        // 已经收过这个 FIN 了：只回 ACK。
        if (Seq.atOrAfter(receiveBuffer.rcvNxt, finSeq + 1)) {
            emitAck()
            return
        }
        // FIN 之前可能有数据，接收缓冲要能接上：把它推进到 finSeq。
        if (Seq.before(receiveBuffer.rcvNxt, finSeq)) {
            // 有数据空洞，先只回 ACK，等数据补齐后再处理 FIN（对方会重传 FIN）。
            emitAck()
            return
        }
        peerFinArrived = true
        receiveBuffer.reset(finSeq + 1)
        emitAck()

        when (state) {
            TcpState.ESTABLISHED -> {
                state = TcpState.CLOSE_WAIT
                halfCloseUntilMillis = now + options.halfCloseTimeoutMillis
            }
            TcpState.FIN_WAIT_2 -> {
                state = TcpState.TIME_WAIT
                timeWaitUntilMillis = now + options.timeWaitMillis
            }
            TcpState.LAST_ACK -> {
                state = TcpState.CLOSED
                end("挥手完成", now)
            }
            else -> Unit
        }
    }

    /** 处理 ACK：推进发送缓冲、更新窗口、停重传计时器。 */
    private fun handleAck(header: TcpHeader, payloadLength: Int, now: Long) {
        val ack = header.ack
        // 确认号必须在 [sndUna, sndNxt] 之间，否则忽略（旧的重复 ACK）。
        if (Seq.before(ack, sendBuffer.una) || Seq.after(ack, sendBuffer.nxt)) return

        val previousWindow = sendWindow
        val freshWindow = updateSendWindow(header)
        val advanced = sendBuffer.acknowledge(ack)
        if (advanced) {
            duplicateAcks = 0
            retransmitCount = 0
            val sentAt = rttSampleAt
            if (sentAt != null && Seq.atOrAfter(ack, rttSampleEnd)) {
                recordRtt((now - sentAt).coerceIn(1, options.maxRtoMillis))
                rttSampleAt = null
            }
            currentRto = (smoothedRtt + 4 * rttVariation)
                .coerceIn(options.initialRtoMillis, options.maxRtoMillis)
            if (sendBuffer.inFlight == 0) retransmitAtMillis = null else retransmitAtMillis = now + currentRto
        } else if (freshWindow && previousWindow == sendWindow && sendWindow > 0 &&
            sendBuffer.inFlight > 0 && sendBuffer.hasData && payloadLength == 0 && !header.fin
        ) {
            if (duplicateAcks < 3 && ++duplicateAcks == 3) {
                retransmitOldest()
                retransmitAtMillis = now + currentRto
            }
        } else if (duplicateAcks < 3) {
            duplicateAcks = 0
        }

        // FIN 被确认了？
        if (localFinSent && ack == sendBuffer.nxt && Seq.atOrAfter(ack, localFinSeq + 1)) {
            when (state) {
                TcpState.FIN_WAIT_1 -> {
                    if (peerFinArrived) {
                        state = TcpState.TIME_WAIT
                        timeWaitUntilMillis = now + options.timeWaitMillis
                    } else {
                        state = TcpState.FIN_WAIT_2
                        halfCloseUntilMillis = now + options.halfCloseTimeoutMillis
                    }
                }
                TcpState.LAST_ACK -> {
                    state = TcpState.CLOSED
                    end("挥手完成", now)
                }
                else -> Unit
            }
        }
    }

    private fun recordRtt(sample: Long) {
        if (smoothedRtt == 0L) {
            smoothedRtt = sample
            rttVariation = sample / 2
        } else {
            rttVariation = (3 * rttVariation + kotlin.math.abs(smoothedRtt - sample)) / 4
            smoothedRtt = (7 * smoothedRtt + sample) / 8
        }
    }

    private fun updateSendWindow(header: TcpHeader): Boolean {
        if (Seq.before(header.seq, windowSeq) ||
            (header.seq == windowSeq && Seq.before(header.ack, windowAck))
        ) return false
        windowSeq = header.seq
        windowAck = header.ack
        sendWindow = (header.window.toLong() shl sendWindowScale).coerceAtMost(MAX_SEND_WINDOW).toInt()
        return true
    }

    /** 记下对方的窗口、MSS、缩放因子。 */
    private fun adoptPeerParameters(header: TcpHeader) {
        windowSeq = header.seq
        windowAck = header.ack
        sendWindow = header.window
        sendWindowScale = header.windowScale ?: 0
        sendMss = (header.mss ?: DEFAULT_MSS).coerceIn(MIN_MSS, options.mss)
    }

    private fun enterEstablished(now: Long) {
        state = TcpState.ESTABLISHED
        retransmitAtMillis = null
        retransmitCount = 0
        currentRto = options.initialRtoMillis
    }

    // ------------------------------------------------------------------ 发包

    /** 发纯 ACK。 */
    private fun emitAck() {
        dataAckAt = null
        windowUpdatePending = false
        out.add(OutgoingSegment(sendBuffer.nxt, receiveBuffer.rcvNxt, FLAG_ACK, EMPTY, 0))
    }

    /** 发 RST。 */
    private fun emitReset(header: TcpHeader, payloadLength: Int, now: Long) {
        if (header.rst) return
        if (header.ackFlag) {
            out.add(OutgoingSegment(header.ack, 0, FLAG_RST, EMPTY, 0))
        } else {
            out.add(OutgoingSegment(0, header.seq + payloadLength + header.sequenceLength, FLAG_RST or FLAG_ACK, EMPTY, 0))
        }
        end("发出 RST", now)
    }

    /** 发 FIN（占一个序号）。 */
    private fun sendFin(now: Long) {
        if (localFinSent || sendBuffer.pendingLength() != 0) return
        localFinSent = true
        localFinSeq = sendBuffer.end
        sendBuffer.reserveSequence(1)
        out.add(OutgoingSegment(localFinSeq, receiveBuffer.rcvNxt, FLAG_FIN or FLAG_ACK, EMPTY, 0))
        when (state) {
            TcpState.ESTABLISHED -> state = TcpState.FIN_WAIT_1
            TcpState.CLOSE_WAIT -> state = TcpState.LAST_ACK
            else -> Unit
        }
        if (retransmitAtMillis == null) retransmitAtMillis = now + currentRto
    }

    /** 把待发数据按窗口和 MSS 切段发出。 */
    private fun flushData(now: Long) {
        if (sendWindow == 0 && sendBuffer.hasData) {
            if (persistAtMillis == null) persistAtMillis = now + persistInterval
            retransmitAtMillis = null
            return
        }
        if (persistAtMillis != null) {
            persistAtMillis = null
            persistInterval = options.initialRtoMillis
            if (sendBuffer.inFlight > 0 && retransmitAtMillis == null) retransmitAtMillis = now + currentRto
        }
        if (!state.canTransfer) return
        var guard = 0
        while (guard++ < 64) {
            val pending = sendBuffer.pendingLength()
            if (pending <= 0) break
            val windowLeft = sendWindow - sendBuffer.inFlight
            if (windowLeft <= 0) break
            val count = minOf(pending, windowLeft, sendMss)
            if (count <= 0) break

            val payload = ByteArray(count)
            val copied = sendBuffer.peekPending(payload, 0, count)
            if (copied <= 0) break
            out.add(
                OutgoingSegment(
                    sendBuffer.nxt,
                    receiveBuffer.rcvNxt,
                    FLAG_ACK or FLAG_PSH,
                    if (copied == count) payload else payload.copyOf(copied),
                    copied,
                ),
            )
            if (sendBuffer.inFlight == 0) {
                rttSampleAt = now
                rttSampleEnd = sendBuffer.nxt + copied
            }
            sendBuffer.advanceSent(copied)
            if (retransmitAtMillis == null) retransmitAtMillis = now + currentRto
        }
        if (closeRequested) sendFin(now)
    }

    // ------------------------------------------------------------------ 定时

    private fun isHalfClosed(): Boolean = state == TcpState.FIN_WAIT_2 || state == TcpState.CLOSE_WAIT

    /** 下次该被调用的时间（重传、半关闭及 TIME_WAIT 到期）。 */
    fun nextTimeoutMillis(): Long? {
        if (finished) return null
        if (windowUpdatePending && dataAckAt == null) return lastReceiveAtMillis
        val candidates = ArrayList<Long>(4)
        dataAckAt?.let { candidates.add(it) }
        retransmitAtMillis?.let { candidates.add(it) }
        persistAtMillis?.let { candidates.add(it) }
        if (state == TcpState.TIME_WAIT) candidates.add(timeWaitUntilMillis)
        if (isHalfClosed()) candidates.add(halfCloseUntilMillis)
        return candidates.minOrNull()
    }

    /** 定时推进：超时重传、TIME_WAIT 到期。返回是否继续保留。 */
    fun onTimeout(nowMillis: Long): Boolean {
        if (finished) return false
        receiveBuffer.expireOutOfOrder(nowMillis)

        if (state == TcpState.TIME_WAIT && nowMillis >= timeWaitUntilMillis) {
            end("TIME_WAIT 到期", nowMillis)
            return false
        }

        if (isHalfClosed() && nowMillis >= halfCloseUntilMillis) {
            end("$state 等待关闭超时", nowMillis)
            return false
        }

        persistAtMillis?.let {
            if (nowMillis >= it) probeZeroWindow(nowMillis)
            return true
        }

        val due = retransmitAtMillis ?: return true
        if (nowMillis < due) return true

        if (retransmitCount >= options.maxRetransmits) {
            end("重传超过 ${options.maxRetransmits} 次", nowMillis)
            return false
        }
        retransmitCount++
        currentRto = minOf(currentRto * 2, options.maxRtoMillis)

        when {
            state == TcpState.SYN_SENT ->
                out.add(OutgoingSegment(iss, 0, FLAG_SYN, EMPTY, 0))
            state == TcpState.SYN_RECEIVED ->
                out.add(OutgoingSegment(iss, receiveBuffer.rcvNxt, FLAG_SYN or FLAG_ACK, EMPTY, 0))
            sendBuffer.inFlight > 0 -> retransmitOldest()
        }
        retransmitAtMillis = nowMillis + currentRto
        return true
    }

    /** 有未确认数据时重探最老的字节，否则发送待发队列的首字节。 */
    private fun probeZeroWindow(now: Long) {
        rttSampleAt = null
        val seq = sendBuffer.una
        val payload = if (sendBuffer.inFlight > 0) {
            sendBuffer.peekUnacknowledged(1)
        } else {
            ByteArray(1).also {
                sendBuffer.peekPending(it, 0, 1)
                sendBuffer.advanceSent(1)
            }
        }
        out.add(OutgoingSegment(seq, receiveBuffer.rcvNxt, FLAG_ACK, payload, payload.size))
        persistInterval = minOf(persistInterval * 2, options.maxRtoMillis)
        persistAtMillis = now + persistInterval
    }

    /** 重传最老的一段未确认数据，只有到达 FIN 序号时才带上 FIN。 */
    private fun retransmitOldest() {
        rttSampleAt = null
        val seq = sendBuffer.una
        val payload = sendBuffer.peekUnacknowledged(sendMss)
        var flags = if (payload.isEmpty()) FLAG_ACK else FLAG_ACK or FLAG_PSH
        if (localFinSent && seq + payload.size == localFinSeq) flags = flags or FLAG_FIN
        out.add(OutgoingSegment(seq, receiveBuffer.rcvNxt, flags, payload, payload.size))
    }

    private fun end(reason: String, now: Long) {
        if (finished) return
        finished = true
        state = TcpState.CLOSED
        endReason = reason
        retransmitAtMillis = null
    }

    // ------------------------------------------------------------------ 内部类型

    /** 要发出去的一个 TCP 段（还没加 IP 头）。 */
    class OutgoingSegment(
        val seq: Int,
        val ack: Int,
        val flags: Int,
        val payload: ByteArray,
        val payloadLength: Int,
    ) {
        override fun toString(): String =
            "Seg(seq=${Seq.format(seq)} ack=${Seq.format(ack)} flags=0x${Integer.toHexString(flags)} len=$payloadLength)"
    }

    /** 调试用：当前发送缓冲状态。 */
    override fun toString(): String =
        "Tcp(${tuple} $state snd=${Seq.format(sendBuffer.una)}..${Seq.format(sendBuffer.nxt)} " +
            "rcv=${Seq.format(receiveBuffer.rcvNxt)})"

    companion object {
        const val FLAG_FIN = TcpHeader.FLAG_FIN
        const val FLAG_SYN = TcpHeader.FLAG_SYN
        const val FLAG_RST = TcpHeader.FLAG_RST
        const val FLAG_PSH = TcpHeader.FLAG_PSH
        const val FLAG_ACK = TcpHeader.FLAG_ACK

        /** 能接受的最小 MSS。 */
        const val MIN_MSS = 536

        /** 对方没报 MSS 时的默认值（RFC 1122 要求至少 536）。 */
        const val DEFAULT_MSS = 536

        private const val MAX_SEND_WINDOW = 65535L shl TcpHeader.MAX_WINDOW_SCALE
        private val EMPTY = ByteArray(0)
    }
}
