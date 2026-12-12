package com.shilapi.xcertplay.network

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Deduplicates discoveries through processing and admits failed entries after a cooldown. */
internal class BonjourDiscoveryQueue<T>(
    queueCapacity: Int = 16,
    private val seenCapacity: Int = 64,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private class Work<T>(val key: String, val value: T) {
        var retryAfterNanos: Long? = null
    }

    private val queue = LinkedBlockingQueue<Work<T>>(queueCapacity)
    private val seen = LinkedHashMap<String, Work<T>>()
    private var closed = false

    fun offer(key: String, value: T): Boolean = synchronized(seen) {
        if (closed) return false
        val previous = seen[key]
        if (previous != null) {
            val retryAfter = previous.retryAfterNanos ?: return false
            if (retryAfter - nanoTime() > 0) return false
        }

        val work = Work(key, value)
        if (!queue.offer(work)) return false
        seen.remove(key)
        if (seen.size == seenCapacity) {
            val oldest = seen.keys.iterator()
            oldest.next()
            oldest.remove()
        }
        seen[key] = work
        true
    }

    fun processNext(waitMillis: Long, handle: (T) -> Boolean) {
        val work = queue.poll(waitMillis, TimeUnit.MILLISECONDS) ?: return
        if (synchronized(seen) { seen[work.key] !== work }) return
        var succeeded = false
        try {
            succeeded = handle(work.value)
        } finally {
            if (!succeeded) synchronized(seen) {
                work.retryAfterNanos = nanoTime() + REDISCOVERY_BACKOFF_NANOS
            }
        }
    }

    fun forget(key: String) {
        synchronized(seen) { seen.remove(key) }
    }

    fun close() {
        synchronized(seen) {
            closed = true
            queue.clear()
            seen.clear()
        }
    }

    private companion object {
        val REDISCOVERY_BACKOFF_NANOS = TimeUnit.SECONDS.toNanos(5)
    }
}
