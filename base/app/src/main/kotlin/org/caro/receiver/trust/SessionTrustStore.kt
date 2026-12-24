package org.caro.receiver.trust

import org.caro.receiver.core.auth.LocalIdentity
import org.caro.receiver.core.auth.ServiceId
import org.caro.receiver.core.auth.TrustStore
import org.caro.receiver.core.auth.TrustedPeer

/** 每次连接独立记录本次认证的对端。有线、无线共享的持久化信任库不保存当前手机。 */
internal class SessionTrustStore(
    private val store: TrustStore,
    private val onNewPairing: (TrustedPeer) -> Unit,
) : TrustStore by store {
    @Volatile var sessionPeer: TrustedPeer? = null
        private set

    override fun findPeer(serviceId: ServiceId, authId: ByteArray): TrustedPeer? =
        store.findPeer(serviceId, authId).also { sessionPeer = it }

    override fun commitPairing(identity: LocalIdentity, peer: TrustedPeer) {
        store.commitPairing(identity, peer)
        onNewPairing(peer)
        sessionPeer = peer
    }
}
