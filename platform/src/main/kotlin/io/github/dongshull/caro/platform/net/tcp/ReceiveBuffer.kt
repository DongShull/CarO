package io.github.dongshull.caro.platform.net.tcp

/**
 * 接收侧的乱序重组。
 *
 * TCP 段可能乱序到达、重复到达、部分重叠。本类维护一张**按序号排序、互不重叠**的区间表，
 * 把收到的数据整理成连续的一段交给上层。
 *
 * **关键设计：只有一个真相来源。**
 *
 * 表里存的永远是「已收到但还没被上层取走」的数据，按序号升序、互不重叠。
 * 两个序号都从这张表派生，不单独维护，所以不可能不一致：
 * ```
 * rcvNxt    = 表里第一个连续段的末尾（没有连续段时 = delivered）
 * delivered = 上层已经取走的位置（唯一的独立变量）
 * ```
 * 收到数据只是往表里插；[drain] 从 `delivered` 取走并推进 `delivered`；表头因此空出来就删掉。
 * `rcvNxt` 每次访问时按表算出来——**不会出现"推进了 ACK 指针但数据被删掉"或反之的情况**。
 *
 * 投屏场景窗口只有几十 KB，段数很少（通常 1～3 段），每次算 `rcvNxt` 的开销可以忽略。
 *
 * 线程：不做同步，由 TcpConnection 在锁里调用。
 */
class ReceiveBuffer(
    /** 最多缓存多少字节的数据。超出时丢弃新来的段，让对端超时重传。 */
    private val capacity: Int = DEFAULT_CAPACITY,
) {

    /** 一段数据。[seq] 是它第一个字节的序号。 */
    private class Segment(val seq: Int, val data: ByteArray, val receivedAt: Long) {
        val end: Int get() = seq + data.size
        val length: Int get() = data.size
    }

    /** 已收到但还没被取走的数据，按序号升序、互不重叠。 */
    private val segments = ArrayList<Segment>()

    /** 已经交给上层的序号。这是本类唯一独立维护的位置变量。 */
    var delivered: Int = 0
        private set

    /** 是否因为缓存不足丢过数据（上层据此决定要不要立刻发 ACK 通告窗口）。 */
    var overflowed = false
        private set

    /**
     * 下一个期望收到的序号，用来回 ACK。
     *
     * 从表派生：表里从 `delivered` 起连续的那一串的末尾；没有连续数据时就是 `delivered`。
     */
    val rcvNxt: Int
        get() = segments.firstOrNull()?.takeIf { it.seq == delivered }?.end ?: delivered

    fun reset(startSeq: Int) {
        delivered = startSeq
        segments.clear()
        overflowed = false
    }

    /** 已收到但还没被上层取走的字节数。 */
    fun bufferedBytes(): Int = segments.sumOf { it.length }

    /**
     * 收到一段数据，`data[offset, offset+length)` 的序号从 [seq] 开始（SYN/FIN 占用的序号已由调用方排除）。
     *
     * 返回**新变连续的字节数**，调用方据此决定是否立刻发 ACK。
     */
    fun receive(seq: Int, data: ByteArray, offset: Int, length: Int, now: Long = 0): Int {
        if (length <= 0) return 0
        val known = rcvNxt
        val start = Seq.minus(seq, delivered)
        val end = start.toLong() + length
        if (end <= Seq.minus(known, delivered)) return 0
        if (end > capacity) {
            overflowed = true
            return 0
        }

        val freshStart = maxOf(start, Seq.minus(known, delivered))
        val freshEnd = end.toInt()
        val freshSeq = delivered + freshStart
        val endSeq = delivered + freshEnd

        // 只取与新段相交或相邻的区间。计算新增字节时扣掉全部重叠。
        var first = 0
        while (first < segments.size && Seq.before(segments[first].end, freshSeq)) first++
        var last = first
        var added = freshEnd - freshStart
        var receivedAt = now
        while (last < segments.size && Seq.atOrBefore(segments[last].seq, endSeq)) {
            val existing = segments[last++]
            val overlap = Seq.minus(Seq.min(endSeq, existing.end), Seq.max(freshSeq, existing.seq))
            added -= maxOf(0, overlap)
            receivedAt = minOf(receivedAt, existing.receivedAt)
        }
        if (added == 0) return 0

        val contiguous = Seq.minus(known, delivered)
        val outOfOrderCount = segments.size - if (contiguous > 0) 1 else 0
        if (freshSeq != known &&
            (outOfOrderCount - (last - first) + 1 > MAX_OUT_OF_ORDER_SEGMENTS ||
                bufferedBytes() - contiguous + added > capacity / 2)
        ) {
            overflowed = true
            return 0
        }

        val mergedStart = if (first < last) Seq.min(freshSeq, segments[first].seq) else freshSeq
        val mergedEnd = if (first < last) Seq.max(endSeq, segments[last - 1].end) else endSeq
        val merged = ByteArray(Seq.minus(mergedEnd, mergedStart))
        var cursor = freshSeq
        for (index in first until last) {
            val existing = segments[index]
            val gapEnd = Seq.min(existing.seq, endSeq)
            if (Seq.before(cursor, gapEnd)) {
                System.arraycopy(data, offset + Seq.minus(cursor, seq), merged,
                    Seq.minus(cursor, mergedStart), Seq.minus(gapEnd, cursor))
            }
            System.arraycopy(existing.data, 0, merged, Seq.minus(existing.seq, mergedStart), existing.length)
            cursor = Seq.max(cursor, existing.end)
        }
        if (Seq.before(cursor, endSeq)) {
            System.arraycopy(data, offset + Seq.minus(cursor, seq), merged,
                Seq.minus(cursor, mergedStart), Seq.minus(endSeq, cursor))
        }
        segments.subList(first, last).clear()
        segments.add(first, Segment(mergedStart, merged, receivedAt))
        return Seq.minus(rcvNxt, known)
    }

    /** 将第一段连续数据的所有权交给应用队列。 */
    internal fun takeContiguous(): ByteArray? {
        val first = segments.firstOrNull() ?: return null
        if (first.seq != delivered) return null
        segments.removeAt(0)
        delivered = first.end
        return first.data
    }

    /** 只淘汰尚未累计确认的乱序数据。 */
    fun expireOutOfOrder(now: Long) {
        val known = rcvNxt
        segments.removeAll { Seq.after(it.seq, known) && now - it.receivedAt >= OUT_OF_ORDER_TIMEOUT_MILLIS }
    }

    /**
     * 取走从 [delivered] 开始连续的数据，写进 [out]，返回字节数。
     *
     * [maxLength] 不够时只取一部分，剩下的留在表里，下次接着取。
     */
    fun drain(out: ByteArray, outOffset: Int, maxLength: Int): Int {
        var written = 0
        while (written < maxLength && segments.isNotEmpty()) {
            val first = segments[0]
            // 表头必须接在 delivered 上；中间有空洞就停。
            if (Seq.after(first.seq, delivered)) break
            // 表头整段都在 delivered 之前（已经被取走），删掉。
            if (!Seq.after(first.end, delivered)) {
                segments.removeAt(0)
                continue
            }
            val skip = Seq.minus(delivered, first.seq)
            val available = first.length - skip
            val count = minOf(available, maxLength - written)
            System.arraycopy(first.data, skip, out, outOffset + written, count)
            written += count
            delivered += count
            if (count == available) {
                segments.removeAt(0)
            } else {
                // 只取走一部分：把剩下的裁成新段放回表头。
                val rest = ByteArray(available - count)
                System.arraycopy(first.data, skip + count, rest, 0, rest.size)
                segments[0] = Segment(delivered, rest, first.receivedAt)
            }
        }
        return written
    }

    /** 清空。 */
    fun clear() {
        segments.clear()
        overflowed = false
    }

    override fun toString(): String =
        "ReceiveBuffer(rcvNxt=${Seq.format(rcvNxt)} delivered=${Seq.format(delivered)} " +
            "${segments.size} 段 ${bufferedBytes()} 字节)"

    companion object {
        private const val MAX_OUT_OF_ORDER_SEGMENTS = 64
        private const val OUT_OF_ORDER_TIMEOUT_MILLIS = 30_000L

        /** 默认缓存上限：64KB，够覆盖常见的乱序深度。 */
        const val DEFAULT_CAPACITY = 64 * 1024
    }
}
