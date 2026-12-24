package org.caro.receiver.byd

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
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

    private class FakeStore(var recorded: Int? = null) : BydCallPopupLease.OriginalStore {
        override fun read(): Int? = recorded
        override fun write(value: Int) {
            recorded = value
        }

        override fun clear() {
            recorded = null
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

    @Test
    fun leftoverFromKilledHelperIsRestoredBeforeRetake() {
        var now = 1_000L
        val ops = FakeOps(mode = 1) // 上一个助手被 SIGKILL 后遗留的 MODE_IGNORED（appops 跨重启持久）
        val store = FakeStore(recorded = 3) // 被杀前按账记录的原始模式
        val events = mutableListOf<String>()
        val lease = BydCallPopupLease(ops, { now }, { events += it }, store)

        lease.accept("1 START")
        // 先按账还原遗留（3），再重新接管（1）。
        assertEquals(listOf(3, 1), ops.writes)
        assertEquals(1, ops.mode)
        assertEquals(listOf("HIDDEN"), events)
        assertEquals(3, store.recorded) // 重新接管后以真实原始值重新记账

        now += 2_000L
        lease.accept("2 STOP")
        assertEquals(3, ops.mode)
        assertEquals("RESTORED", events.last())
        assertNull(store.recorded) // 还原完成，账本作废
        assertTrue(lease.finished())
    }

    @Test
    fun staleLedgerIsClearedAndModeRetakenNormally() {
        val ops = FakeOps(mode = 0) // 模式已被外部改走，账本过时
        val store = FakeStore(recorded = 3)
        val events = mutableListOf<String>()
        val lease = BydCallPopupLease(ops, { 0L }, { events += it }, store)

        lease.accept("1 START")
        assertEquals(listOf(1), ops.writes) // 不按过时账动模式，直接以当前真实值接管
        assertEquals(listOf("HIDDEN"), events)
        assertEquals(0, store.recorded)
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
