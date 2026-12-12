package io.github.dongshull.caro.core.auth

import io.github.dongshull.caro.core.common.identity.AuthServiceIdentity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PendingIdentityReleaseTest {
    private val service = ServiceId.of(AuthServiceIdentity("org.example.auth", "EXAMPLE"))
    private val carId = "0123456789ABCDEF".toByteArray(Charsets.US_ASCII)

    private fun identity(seed: Int) = LocalIdentity(service, carId, ByteArray(32) { seed.toByte() })

    @Test
    fun pendingIdentityIsNotInSnapshotAndIsDroppedAfterRelease() {
        val store = InMemoryTrustStore()
        val first = store.getOrCreateLocalIdentity(service, carId) { identity(1) }
        assertTrue(store.snapshot().identities.isEmpty(), "未提交的身份不能进快照")
        assertTrue(store.releasePendingIdentity(service, carId))
        val second = store.getOrCreateLocalIdentity(service, carId) { identity(2) }
        assertNotEquals(first.publicKey.toList(), second.publicKey.toList(), "释放后应重新生成，而不是永久驻留")
    }

    @Test
    fun concurrentPairingSharesPendingIdentityUntilLastSessionReleases() {
        val store = InMemoryTrustStore()
        val a = store.getOrCreateLocalIdentity(service, carId) { identity(1) }
        val b = store.getOrCreateLocalIdentity(service, carId) { identity(2) }
        assertEquals(a.publicKey.toList(), b.publicKey.toList(), "并发配对共享同一身份")
        assertTrue(store.releasePendingIdentity(service, carId))
        val still = store.getOrCreateLocalIdentity(service, carId) { identity(3) }
        assertEquals(a.publicKey.toList(), still.publicKey.toList(), "还有一个会话没结束时不能释放")
        assertTrue(store.releasePendingIdentity(service, carId))
        assertTrue(store.releasePendingIdentity(service, carId))
        val fresh = store.getOrCreateLocalIdentity(service, carId) { identity(4) }
        assertNotEquals(a.publicKey.toList(), fresh.publicKey.toList())
        assertFalse(store.releasePendingIdentity(service, "none".toByteArray()))
    }
}
