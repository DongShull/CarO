package com.shilapi.xcertplay.orchestration

import android.content.ComponentName
import android.content.ServiceConnection
import com.shilapi.xcertplay.network.CarPlayVpnService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame

class CarPlayVpnBindingTest {
    @Test
    fun rebindAfterFailureTimeoutAndDisconnectWaitsForTheCurrentConnection() {
        val callbacks = LinkedBlockingQueue<ServiceConnection>()
        val unbound = mutableListOf<ServiceConnection>()
        var calls = 0
        var disconnects = 0
        val binding = CarPlayVpnBinding(
            bind = {
                callbacks.add(it)
                ++calls != 1
            },
            unbind = { unbound.add(it) },
            onDisconnected = { disconnects++ },
        )
        val thread = Executors.newSingleThreadExecutor()
        val name = ComponentName("test", "vpn")
        val service = CarPlayVpnService()
        try {
            assertNull(binding.await(0))
            val refused = callbacks.remove()
            assertNull(binding.await(0))
            val timedOut = callbacks.remove()

            val pending = thread.submit<CarPlayVpnService?> { binding.await(5_000) }
            val connected = checkNotNull(callbacks.poll(5, TimeUnit.SECONDS))
            timedOut.onServiceConnected(name, service.LocalBinder())
            assertNull(binding.service)
            assertFalse(pending.isDone)
            connected.onServiceConnected(name, service.LocalBinder())
            assertSame(service, pending.get(5, TimeUnit.SECONDS))

            connected.onServiceDisconnected(name)
            assertEquals(1, disconnects)
            val reconnecting = thread.submit<CarPlayVpnService?> { binding.await(5_000) }
            val reconnected = checkNotNull(callbacks.poll(5, TimeUnit.SECONDS))
            connected.onServiceDisconnected(name)
            assertEquals(1, disconnects)
            assertFalse(reconnecting.isDone)
            reconnected.onServiceConnected(name, service.LocalBinder())
            assertSame(service, reconnecting.get(5, TimeUnit.SECONDS))

            assertSame(service, binding.close())
            assertNull(binding.await(0))
            assertEquals(listOf(refused, timedOut, connected, reconnected), unbound)
        } finally {
            binding.close()
            thread.shutdownNow()
        }
    }
}
