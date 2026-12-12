package com.shilapi.xcertplay.orchestration

import android.content.ComponentName
import android.content.ServiceConnection
import android.os.IBinder
import com.shilapi.xcertplay.network.CarPlayVpnService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal class CarPlayVpnBinding(
    private val bind: (ServiceConnection) -> Boolean,
    private val unbind: (ServiceConnection) -> Unit,
    private val onDisconnected: () -> Unit,
) {
    private val lock = Any()
    private var attempt: Attempt? = null
    private var closed = false

    @Volatile var service: CarPlayVpnService? = null
        private set

    fun await(timeoutMillis: Long): CarPlayVpnService? {
        val waiting = synchronized(lock) {
            if (closed) return null
            service?.let { return it }
            attempt ?: Attempt().also { next ->
                attempt = next
                val bound = runCatching { bind(next) }.getOrDefault(false)
                if (!bound && attempt === next) reset(next)
            }
        }
        val completed = try {
            waiting.ready.await(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        }
        return synchronized(lock) {
            if (attempt !== waiting) return null
            val connected = service
            if (!completed && connected == null) reset(waiting)
            connected
        }
    }

    fun close(): CarPlayVpnService? = synchronized(lock) {
        closed = true
        service.also { attempt?.let(::reset) }
    }

    // Called with lock held. Invalidate any queued callback before unbinding.
    private fun reset(old: Attempt) {
        attempt = null
        service = null
        old.ready.countDown()
        runCatching { unbind(old) }
    }

    private inner class Attempt : ServiceConnection {
        val ready = CountDownLatch(1)

        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            synchronized(lock) {
                if (attempt !== this) return
                val connected = (binder as? CarPlayVpnService.LocalBinder)?.service
                if (connected == null) reset(this)
                else {
                    service = connected
                    ready.countDown()
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName) = disconnected()

        override fun onBindingDied(name: ComponentName) = disconnected()

        override fun onNullBinding(name: ComponentName) {
            synchronized(lock) {
                if (attempt === this) reset(this)
            }
        }

        private fun disconnected() {
            synchronized(lock) {
                if (attempt !== this) return
                reset(this)
            }
            onDisconnected()
        }
    }
}
