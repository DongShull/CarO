package com.shilapi.xcertplay.airplay

/**
 * Geometrically growing byte buffer for reassembling framed network streams in O(N) total copy
 * work instead of copying the entire backlog on every socket read.
 */
internal class GrowableByteBuffer(
    private val initialCapacity: Int = DEFAULT_INITIAL_CAPACITY,
    private val maxRetainedCapacity: Int = maxOf(initialCapacity, DEFAULT_MAX_RETAINED_CAPACITY),
    private val maxCapacity: Int = DEFAULT_MAX_CAPACITY,
) {
    init {
        require(initialCapacity > 0) { "initialCapacity must be positive" }
        require(maxRetainedCapacity >= initialCapacity) { "maxRetainedCapacity must be >= initialCapacity" }
        require(maxCapacity >= initialCapacity) { "maxCapacity must be >= initialCapacity" }
    }

    private var buffer = ByteArray(initialCapacity)
    private var head = 0
    private var tail = 0

    val size: Int
        get() = tail - head

    /** Total bytes copied during compactions and reallocations, for tests and diagnostics. */
    internal var copiedBytes: Long = 0L
        private set

    fun append(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size - offset) {
        if (count <= 0) return
        require(offset >= 0 && offset <= bytes.size - count) {
            "invalid slice offset=$offset count=$count length=${bytes.size}"
        }
        ensureWritable(count)
        bytes.copyInto(buffer, tail, offset, offset + count)
        tail += count
    }

    fun consume(count: Int) {
        require(count in 0..size) { "invalid consume count $count for size $size" }
        head += count
        if (head == tail) {
            head = 0
            tail = 0
            if (buffer.size > maxRetainedCapacity) {
                buffer = ByteArray(initialCapacity)
            }
        }
    }

    fun clear() {
        head = 0
        tail = 0
        if (buffer.size > maxRetainedCapacity) {
            buffer = ByteArray(initialCapacity)
        }
    }

    fun readU16Le(offset: Int): Int {
        require(offset >= 0 && offset <= size - 2) { "u16 out of bounds offset=$offset size=$size" }
        val index = head + offset
        return (buffer[index].toInt() and 0xff) or ((buffer[index + 1].toInt() and 0xff) shl 8)
    }

    fun readU32Be(offset: Int): Int {
        require(offset >= 0 && offset <= size - 4) { "u32 out of bounds offset=$offset size=$size" }
        val index = head + offset
        return ((buffer[index].toInt() and 0xff) shl 24) or
            ((buffer[index + 1].toInt() and 0xff) shl 16) or
            ((buffer[index + 2].toInt() and 0xff) shl 8) or
            (buffer[index + 3].toInt() and 0xff)
    }

    fun copyRange(offset: Int, length: Int): ByteArray {
        require(offset >= 0 && length >= 0 && offset <= size - length) {
            "range out of bounds offset=$offset length=$length size=$size"
        }
        val start = head + offset
        return buffer.copyOfRange(start, start + length)
    }

    fun asciiTrimEndZero(offset: Int, length: Int): String {
        require(offset >= 0 && length >= 0 && offset <= size - length) {
            "ascii range out of bounds offset=$offset length=$length size=$size"
        }
        val start = head + offset
        var end = start + length
        while (end > start && buffer[end - 1] == 0.toByte()) end--
        return String(buffer, start, end - start, Charsets.US_ASCII)
    }

    private fun ensureWritable(count: Int) {
        if (count <= buffer.size - tail) return
        val currentSize = size
        if (count > maxCapacity - currentSize) {
            throw IllegalStateException("buffer capacity exceeded: size=$currentSize append=$count max=$maxCapacity")
        }
        val required = currentSize + count
        if (required <= buffer.size && (head >= currentSize || buffer.size >= maxCapacity)) {
            if (currentSize > 0) {
                buffer.copyInto(buffer, 0, head, tail)
                copiedBytes += currentSize
            }
            head = 0
            tail = currentSize
            return
        }
        var capacity = if (buffer.size <= maxCapacity / 2) buffer.size * 2 else maxCapacity
        while (capacity < required && capacity <= maxCapacity / 2) {
            capacity *= 2
        }
        capacity = minOf(maxCapacity, maxOf(required, capacity))
        val next = ByteArray(capacity)
        if (currentSize > 0) {
            buffer.copyInto(next, 0, head, tail)
            copiedBytes += currentSize
        }
        buffer = next
        head = 0
        tail = currentSize
    }

    private companion object {
        const val DEFAULT_INITIAL_CAPACITY = 16 * 1024
        const val DEFAULT_MAX_RETAINED_CAPACITY = 64 * 1024
        const val DEFAULT_MAX_CAPACITY = Int.MAX_VALUE - 8
    }
}
