package com.shilapi.xcertplay.orchestration

import com.shilapi.xcertplay.iap2.session.Iap2Session
import java.util.concurrent.Executor

/** Owns the type-130 link from installation through worker shutdown. */
internal class WirelessTunnelControl(
    private val lock: Any,
    private val executor: Executor,
    private val isCurrent: (Int) -> Boolean,
    private val closeChannel: (Iap2Session) -> Unit,
) {
    @Volatile var channel: Iap2Session? = null
        private set

    fun start(link: Iap2Session, generation: Int, run: (() -> Boolean) -> Unit): Boolean {
        val installed = synchronized(lock) {
            if (!isCurrent(generation)) false
            else {
                val previous = channel
                // Revoke the previous worker's ownership before close wakes it.
                channel = link
                previous?.let(closeChannel)
                true
            }
        }
        if (!installed) {
            closeChannel(link)
            return false
        }

        fun ownsLink() = isCurrent(generation) && channel === link
        try {
            executor.execute {
                try {
                    if (ownsLink()) run(::ownsLink)
                } finally {
                    release(link)
                }
            }
        } catch (error: Throwable) {
            release(link)
            throw error
        }
        return true
    }

    fun close() = synchronized(lock) {
        val previous = channel
        channel = null
        previous?.let(closeChannel)
    }

    private fun release(link: Iap2Session) {
        closeChannel(link)
        synchronized(lock) {
            if (channel === link) channel = null
        }
    }
}
