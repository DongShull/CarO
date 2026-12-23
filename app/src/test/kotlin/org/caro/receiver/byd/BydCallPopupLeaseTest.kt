package org.caro.receiver.byd

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BydCallPopupLeaseTest {
    private class FakeOps(var mode: Int = 3) : BydCallPopupLease.Ops {
        val writes = mutableListOf<Int>()
        override fun query(): Int = mode
        override fun set(mode: Int) {
            writes += mode
            this.mode = mode
        }
    }

    @Test
    fun startPingStopRestoresOriginalMode() {
        var now = 1_000L
        val ops = FakeOps(mode = 3)
        val events = mutableListOf<String>()
        val lease = BydCallPopupLease(ops, { now }, { events += it })

        lease.accept("1 START")
        assertEquals(1, ops.mode)
        assertEquals(listOf("HIDDEN"), events)
        assertFalse(lease.finished())

        now += 2_000L
        lease.accept("2 PING")
        assertEquals(listOf("HIDDEN", "HIDDEN"), events)

        now += 1_000L
        lease.accept("3 STOP")
        assertEquals(3, ops.mode)
        assertEquals("RESTORED", events.last())
        assertTrue(lease.finished())
    }

    @Test
    fun missingHeartbeatAutoRestoresAfterTenSeconds() {
        var now = 1_000L
        val ops = FakeOps(mode = 0)
        val events = mutableListOf<String>()
        val lease = BydCallPopupLease(ops, { now }, { events += it })

        lease.accept("1 START")
        assertEquals(1, ops.mode)

        now += 9_999L
        lease.tick()
        assertFalse(lease.finished())

        now += 1L
        lease.tick()
        assertEquals(0, ops.mode)
        assertEquals("RESTORED", events.last())
        assertTrue(lease.finished())
    }

    @Test
    fun alreadyHiddenDoesNotModifyOrRestore() {
        val ops = FakeOps(mode = 1)
        val events = mutableListOf<String>()
        val lease = BydCallPopupLease(ops, { 0L }, { events += it })

        lease.accept("1 START")
        assertTrue(ops.writes.isEmpty())
        assertEquals(listOf("ALREADY_HIDDEN"), events)
        assertTrue(lease.finished())
    }

    @Test
    fun externalChangeStopsLeaseWithoutOverwriting() {
        var now = 0L
        val ops = FakeOps(mode = 3)
        val events = mutableListOf<String>()
        val lease = BydCallPopupLease(ops, { now }, { events += it })

        lease.accept("1 START")
        ops.mode = 0
        now += 2_500L
        lease.tick()
        assertEquals(0, ops.mode)
        assertEquals("EXTERNAL_CHANGE", events.last())
        assertTrue(lease.finished())
    }

    private class FakeHfpCall(private val currentState: Int) {
        @Suppress("unused")
        fun getState(): Int = currentState
    }

    @Test
    fun hfpCallTerminatedDetectionRecognizesState7Only() {
        assertTrue(BydCallPopupController.isHfpCallObjectTerminated(FakeHfpCall(BydCallPopupController.HFP_CALL_STATE_TERMINATED)))
        assertFalse(BydCallPopupController.isHfpCallObjectTerminated(FakeHfpCall(0))) // ACTIVE
        assertFalse(BydCallPopupController.isHfpCallObjectTerminated(FakeHfpCall(2))) // DIALING
        assertFalse(BydCallPopupController.isHfpCallObjectTerminated(FakeHfpCall(4))) // INCOMING
        assertFalse(BydCallPopupController.isHfpCallObjectTerminated(null))
        assertFalse(BydCallPopupController.isHfpCallObjectTerminated("unexpected"))
    }
}
