package io.github.dongshull.caro.platform.net.tcp

/**
 * 发送侧的待确认数据队列。
 *
 * TCP 发送侧要把"发出去但还没被确认"的字节留着，超时后原样重发。本类就是这个缓冲区：
 * ```
 * una（send unacknowledged）  ← 最老的未确认字节
 * nxt（send next）            ← 下一个要发的字节
 * end                         ← 已写入缓冲区的末尾
 * ```
 * `[una, nxt)` 已发出待确认，`[nxt, end)` 已排队待发送。末尾为 SYN/FIN 预留的序号不占数组空间。
 *
 * 确认推进环形缓冲的读起点，无需移动未确认数据。
 *
 * 线程：本类不做同步，由 [TcpConnection] 在自己的锁里调用。
 */
class SendBuffer(private val capacity: Int) {

    private val data = ByteArray(capacity)
    private var head = 0

    /** 缓冲里第一个字节的序号。 */
    var una: Int = 0
        private set

    /** 下一个要发送的字节序号。 */
    var nxt: Int = 0
        private set

    /** 已写入缓冲的末尾序号。 */
    var end: Int = 0
        private set

    private var reserved = 0

    /** 还没被确认的序号数（包括待发数据和 SYN/FIN）。 */
    val outstanding: Int get() = Seq.minus(end, una)

    internal val hasData: Boolean get() = outstanding > reserved

    /** 已发出但还没被确认的序号数。 */
    val inFlight: Int get() = Seq.minus(nxt, una)

    /** 还能再写多少字节。 */
    val writable: Int get() = if (reserved == 0) capacity - outstanding else 0

    /** 初始化起始序号（建连接时用）。 */
    fun reset(startSeq: Int) {
        head = 0
        una = startSeq
        nxt = startSeq
        end = startSeq
        reserved = 0
    }

    /**
     * 写入一段数据，返回实际写入的字节数（可能为 0，表示缓冲满）。
     *
     * 只写 `[nxt, end)` 之后的空闲部分：**已经发出但未确认的字节不能覆盖**。
     */
    fun write(source: ByteArray, offset: Int, length: Int): Int {
        val room = writable
        if (room <= 0 || length <= 0) return 0
        val count = minOf(room, length)
        val tail = indexAt(outstanding)
        val first = minOf(count, capacity - tail)
        System.arraycopy(source, offset, data, tail, first)
        if (first < count) System.arraycopy(source, offset + first, data, 0, count - first)
        end += count
        return count
    }

    /** 待发送的那一段（`[nxt, end)`）。 */
    fun pendingLength(): Int = maxOf(0, Seq.minus(end - reserved, nxt))

    /**
     * 把待发送的一段复制到 [out]，最多 [maxLength] 字节。返回复制长度（0 表示没有待发送数据）。
     *
     * 复制后**不推进 [nxt]**：推进由 [advanceSent] 在真正发出去之后做。
     */
    fun peekPending(out: ByteArray, outOffset: Int, maxLength: Int): Int {
        val count = minOf(pendingLength(), maxLength)
        if (count <= 0) return 0
        copyOut(indexAt(Seq.minus(nxt, una)), out, outOffset, count)
        return count
    }

    /** 复制最老的已发送载荷，保留 [nxt] 以便继续接收累计 ACK。 */
    fun peekUnacknowledged(maxLength: Int): ByteArray {
        val count = minOf(maxLength, inFlight, outstanding - reserved)
        return ByteArray(count).also { if (count > 0) copyOut(head, it, 0, count) }
    }

    private fun indexAt(distance: Int): Int {
        val untilWrap = capacity - head
        return if (distance < untilWrap) head + distance else distance - untilWrap
    }

    private fun copyOut(start: Int, out: ByteArray, offset: Int, count: Int) {
        val first = minOf(count, capacity - start)
        System.arraycopy(data, start, out, offset, first)
        if (first < count) System.arraycopy(data, 0, out, offset + first, count - first)
    }

    /** 已把 [count] 字节发出去，推进 [nxt]。 */
    fun advanceSent(count: Int) {
        if (count <= 0) return
        nxt += count
        if (Seq.after(nxt, end)) nxt = end
    }

    /**
     * 对端确认到 [ack]（不含）。返回是否推进了 [una]。
     *
     * 确认号超出 `[una, nxt]` 范围时按 RFC 793 处理：比 [nxt] 还新的是非法确认，忽略。
     */
    fun acknowledge(ack: Int): Boolean {
        if (!Seq.after(ack, una)) return false
        if (Seq.after(ack, nxt)) return false
        val acked = Seq.minus(ack, una)
        val dataBytes = outstanding - reserved
        val consumed = minOf(acked, dataBytes)
        if (consumed > 0) head = indexAt(consumed)
        reserved -= acked - consumed
        una = ack
        // nxt 不会早于 una。
        if (Seq.before(nxt, una)) nxt = una
        if (Seq.before(end, una)) end = una
        return true
    }

    /**
     * 重传准备：把 [nxt] 拉回到 [una]，下次 [peekPending] 会从最老的未确认字节开始重发。
     * 返回是否真的需要重传（有未确认数据）。
     */
    fun rewindForRetransmit(): Boolean {
        if (nxt == una) return false
        nxt = una
        return true
    }

    /** 重传时最多回到哪里（用于超时重传只重发最老的一段，而不是整个窗口）。 */
    fun rewindTo(target: Int): Boolean {
        if (!Seq.before(target, nxt) || Seq.before(target, una)) return false
        nxt = target
        return true
    }

    /** 清空（连接复位时用）。 */
    fun clear() {
        reset(0)
    }

    /**
     * 为不占缓冲空间的序号预留位置（**SYN 和 FIN 各占一个序号**）。
     *
     * 这类序号没有数据，但对方 ACK 时会算上它，所以 [end] 和 [nxt] 都必须跟着前进，
     * 否则 `acknowledge` 会认为对方的确认号"超出 nxt"而忽略掉，导致握手卡住或挥手永远等不到确认。
     */
    fun reserveSequence(count: Int) {
        if (count <= 0) return
        check(nxt == end)
        reserved += count
        nxt += count
        end += count
    }

    /** 调试用：当前缓冲内容的副本长度。 */
    fun snapshotLength(): Int = outstanding

    override fun toString(): String =
        "SendBuffer(una=${Seq.format(una)} nxt=${Seq.format(nxt)} end=${Seq.format(end)} " +
            "outstanding=$outstanding cap=$capacity)"
}
