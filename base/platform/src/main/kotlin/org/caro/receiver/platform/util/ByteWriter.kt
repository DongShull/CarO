package org.caro.receiver.platform.util

/** 平台自身用的最小顺序字节写入器。 */
class ByteWriter(initialCapacity: Int = 64) {
    private var buf = ByteArray(maxOf(initialCapacity, 16))

    var size: Int = 0
        private set

    fun u8(value: Int): ByteWriter {
        require(value in 0..0xFF) { "u8 越界: $value" }
        ensure(1)
        buf[size++] = value.toByte()
        return this
    }

    fun u16Le(value: Int): ByteWriter {
        require(value in 0..0xFFFF) { "u16 越界: $value" }
        ensure(2)
        buf[size++] = value.toByte()
        buf[size++] = (value ushr 8).toByte()
        return this
    }

    fun u32Le(value: Long): ByteWriter {
        require(value in 0..0xFFFF_FFFFL) { "u32 越界: $value" }
        ensure(4)
        buf[size++] = value.toByte()
        buf[size++] = (value ushr 8).toByte()
        buf[size++] = (value ushr 16).toByte()
        buf[size++] = (value ushr 24).toByte()
        return this
    }

    fun bytes(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): ByteWriter {
        require(offset >= 0 && length >= 0 && offset + length <= data.size) { "范围非法" }
        ensure(length)
        System.arraycopy(data, offset, buf, size, length)
        size += length
        return this
    }

    fun toByteArray(): ByteArray = buf.copyOf(size)

    private fun ensure(extra: Int) {
        val needed = size + extra
        if (needed <= buf.size) return
        var cap = buf.size
        while (cap < needed) {
            cap = if (cap > Int.MAX_VALUE / 2) needed else cap * 2
        }
        buf = buf.copyOf(cap)
    }
}
