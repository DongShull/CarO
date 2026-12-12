package io.github.dongshull.caro.platform.bluetooth

import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** 单写线程的有界队列，关闭状态与入队共用一把锁。 */
internal class RfcommWriteQueue(
    private val maxFrames: Int = 64,
    private val maxBytes: Int = 256 * 1024,
) {
    private val lock = ReentrantLock()
    private val ready = lock.newCondition()
    private val frames = ArrayDeque<ByteArray>()
    private var queuedBytes = 0
    private var closed = false

    /** 队列满时返回 false，以便调用方记录丢包。 */
    fun offer(bytes: ByteArray): Boolean = lock.withLock {
        if (closed) return true
        if (frames.size >= maxFrames || bytes.size > maxBytes - queuedBytes) return false
        frames.addLast(bytes.copyOf())
        queuedBytes += bytes.size
        ready.signal()
        true
    }

    fun close(drain: Boolean) = lock.withLock {
        closed = true
        if (!drain) {
            frames.clear()
            queuedBytes = 0
        }
        ready.signal()
    }

    /** 返回 null 表示关闭且无待写数据。 */
    fun take(): ByteArray? = lock.withLock {
        while (frames.isEmpty() && !closed) ready.await()
        val bytes = frames.pollFirst() ?: return null
        queuedBytes -= bytes.size
        bytes
    }
}
