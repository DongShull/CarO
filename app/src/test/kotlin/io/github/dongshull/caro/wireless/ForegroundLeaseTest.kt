package io.github.dongshull.caro.wireless

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ForegroundLeaseTest {

    @Test
    fun serviceLostSynchronouslyClearsStateSoNewAcquireRestartsServiceAndStaleCallbackIsIgnored() {
        val lease = ForegroundLease()
        val gen1 = assertNotNull(lease.acquire())
        lease.serviceInForeground = true
        assertTrue(lease.wantsForeground)
        assertTrue(lease.serviceInForeground)

        // 主线程收到 onServiceDestroyed / onServiceStartFailed：立即同步清除标志并拿到 gen1。
        val lostGen = assertNotNull(lease.onServiceLost())
        assertEquals(gen1, lostGen)
        assertFalse(lease.wantsForeground)
        assertFalse(lease.serviceInForeground)

        // 排队的回调尚未在调度线程运行，新连接就发起 requestForeground()：必须重新拉起服务并递增代次。
        val gen2 = assertNotNull(lease.acquire())
        assertTrue(gen2 > gen1)
        assertTrue(lease.wantsForeground)

        // 随后排队的旧回调运行：因代次已过时被忽略，不会误杀新连接。
        assertFalse(lease.isCurrent(lostGen))
        assertTrue(lease.isCurrent(gen2))
    }

    @Test
    fun serviceLostWithoutNewAcquireRemainsCurrentSoActiveAttemptTearsDown() {
        val lease = ForegroundLease()
        val gen1 = assertNotNull(lease.acquire())
        lease.serviceInForeground = true

        val lostGen = assertNotNull(lease.onServiceLost())
        assertEquals(gen1, lostGen)
        assertTrue(lease.isCurrent(lostGen), "没有新请求接管时，服务丢失事件应对当前尝试生效")
    }

    @Test
    fun serviceLostAfterReleaseIsIgnoredImmediately() {
        val lease = ForegroundLease()
        assertNotNull(lease.acquire())
        assertTrue(lease.release())
        assertFalse(lease.release())
        assertNull(lease.onServiceLost())
    }

    @Test
    fun releaseBeforeQueuedServiceLostInvalidatesStaleCallback() {
        val lease = ForegroundLease()
        val gen1 = assertNotNull(lease.acquire())
        val lostGen = assertNotNull(lease.onServiceLost())
        assertEquals(gen1, lostGen)

        val gen2 = assertNotNull(lease.acquire())
        assertTrue(lease.release())
        assertFalse(lease.isCurrent(lostGen))
        assertFalse(lease.isCurrent(gen2))
    }

    @Test
    fun rollbackOnlyClearsMatchingGeneration() {
        val lease = ForegroundLease()
        val gen1 = assertNotNull(lease.acquire())
        lease.rollback(gen1)
        assertFalse(lease.wantsForeground)
        assertFalse(lease.isCurrent(gen1))

        val gen2 = assertNotNull(lease.acquire())
        lease.rollback(gen1)
        assertTrue(lease.wantsForeground, "旧代次 rollback 不能清掉新代次")
        assertTrue(lease.isCurrent(gen2))
    }

    @Test
    fun acquireWhileAlreadyHeldReturnsNull() {
        val lease = ForegroundLease()
        assertNotNull(lease.acquire())
        assertNull(lease.acquire())
    }
}
