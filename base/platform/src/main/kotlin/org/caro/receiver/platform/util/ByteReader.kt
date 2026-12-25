package org.caro.receiver.platform.util

import org.caro.receiver.platform.MalformedMessageException

/** 平台自身用的最小顺序字节读取器（越界抛 [MalformedMessageException]）。 */
class ByteReader(
    private val data: ByteArray,
    offset: Int = 0,
    private val limit: Int = data.size,
) {
    init {
        require(offset in 0..limit && limit <= data.size) { "范围非法: offset=$offset limit=$limit size=${data.size}" }
    }

    var position: Int = offset
        private set

    val remaining: Int get() = limit - position

    fun u8(): Int {
        need(1)
        return data[position++].toInt() and 0xFF
    }

    fun u16Le(): Int {
        need(2)
        val v = (data[position].toInt() and 0xFF) or ((data[position + 1].toInt() and 0xFF) shl 8)
        position += 2
        return v
    }

    fun u32Le(): Long {
        need(4)
        var v = 0L
        for (i in 3 downTo 0) v = (v shl 8) or (data[position + i].toLong() and 0xFF)
        position += 4
        return v
    }

    fun bytes(count: Int): ByteArray {
        require(count >= 0) { "长度不能为负: $count" }
        need(count)
        val out = data.copyOfRange(position, position + count)
        position += count
        return out
    }

    fun skip(count: Int) {
        require(count >= 0) { "长度不能为负: $count" }
        need(count)
        position += count
    }

    private fun need(count: Int) {
        if (count > remaining) {
            throw MalformedMessageException("数据不够: 需要 $count 字节，只剩 $remaining 字节（位置 $position）")
        }
    }
}
