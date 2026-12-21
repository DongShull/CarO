package io.github.dongshull.caro.platform.wifi

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DirectGroupStandbyTest {

    private class FakeHandle(val onStart: () -> Unit = {}, val onStop: () -> Unit = {}) : LocalHotspotHandle {
        var started = false
        var stopped = false
        override fun start() {
            started = true
            onStart()
        }

        override fun stop() {
            stopped = true
            onStop()
        }
    }

    private fun sampleGroup() = DirectGroup(
        localIp = "192.168.49.1",
        networkName = "DIRECT-CarO",
        ownerMac = "9a:bb:cc:dd:ee:ff",
        passphrase = "password123",
        frequencyMhz = 5745,
        interfaceName = "p2p0",
        macSource = DirectMacSource.INTERFACE,
        requestedMhz = 5745,
        frequencyReadBack = true,
    )

    @Test
    fun warmReadyIsHandedOverImmediatelyAndIdempotent() {
        var clock = 1_000L
        var created = 0
        var lastEvents: DirectGroupEvents? = null
        val logs = mutableListOf<String>()
        val standby = DirectGroupStandby(
            createOwner = { events, _ ->
                created++
                lastEvents = events
                FakeHandle()
            },
            nowMs = { clock },
            schedule = { _, _ -> },
            cancelScheduled = {},
            log = { logs += it },
        )

        assertTrue(standby.warm("ACL_CONNECTED"))
        assertFalse(standby.warm("重复触发"))
        assertEquals(1, created)

        clock += 420L
        val expected = sampleGroup()
        lastEvents!!.onReady(expected)

        var delivered: DirectGroup? = null
        val handle = standby.takeOrCreate(
            object : DirectGroupEvents {
                override fun onReady(group: DirectGroup) { delivered = group }
                override fun onFailed(message: String) {}
                override fun onLost(message: String) {}
            },
        ) { logs += it }
        handle.start()
        assertEquals(expected, delivered)
        assertEquals(1, created)
        assertTrue(logs.any { it.contains("直连组预热命中（已就绪") })
    }

    @Test
    fun failedWarmFallsBackToFreshCreate() {
        var created = 0
        var firstEvents: DirectGroupEvents? = null
        val standby = DirectGroupStandby(
            createOwner = { events, _ ->
                created++
                if (created == 1) firstEvents = events
                FakeHandle()
            },
            nowMs = { 1_000L },
            schedule = { _, _ -> },
            cancelScheduled = {},
        )

        assertTrue(standby.warm("ACL_CONNECTED"))
        firstEvents!!.onFailed("wifi off")

        val handle = standby.takeOrCreate(
            object : DirectGroupEvents {
                override fun onReady(group: DirectGroup) {}
                override fun onFailed(message: String) {}
                override fun onLost(message: String) {}
            },
        ) {}
        handle.start()
        assertEquals(2, created)
    }
}
