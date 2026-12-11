package com.shilapi.xcertplay.airplay

import java.net.InetAddress
import java.util.concurrent.TimeUnit

/** Store of paired controllers keyed by identifier. */
class PairingStore(private val onSave: ((String, ByteArray) -> Unit)? = null) {
    private val entries = HashMap<String, ByteArray>()
    private val setupAttempts = HashMap<InetAddress, SetupAttempts>()

    @Synchronized
    fun save(identifier: String, longTermPublicKey: ByteArray): Boolean {
        val existing = entries[identifier]
        if (existing != null) return existing.contentEquals(longTermPublicKey)
        val copy = longTermPublicKey.copyOf()
        onSave?.invoke(identifier, copy.copyOf())
        entries[identifier] = copy
        return true
    }

    @Synchronized
    internal fun saveFirstPairing(identifier: String, longTermPublicKey: ByteArray): Boolean =
        entries.isEmpty() && save(identifier, longTermPublicKey)

    @Synchronized
    fun isEmpty(): Boolean = entries.isEmpty()

    @Synchronized
    fun contains(identifier: String): Boolean = entries.containsKey(identifier)

    @Synchronized
    fun get(identifier: String): ByteArray? = entries[identifier]?.copyOf()

    @Synchronized
    fun clear() = entries.clear()

    /** Charge each SRP start, including attempts abandoned before the proof arrives. */
    @Synchronized
    internal fun allowSetupAttempt(peer: InetAddress, now: Long = System.nanoTime()): Boolean {
        setupAttempts.entries.removeAll { now - it.value.startedAt >= ATTEMPT_WINDOW_NANOS }
        val attempts = setupAttempts[peer]
        if (attempts != null) {
            if (attempts.count >= MAX_ATTEMPTS_PER_PEER) return false
            attempts.count++
        } else {
            if (setupAttempts.size >= MAX_TRACKED_PEERS) return false
            setupAttempts[peer] = SetupAttempts(now, 1)
        }
        return true
    }

    private data class SetupAttempts(val startedAt: Long, var count: Int)

    private companion object {
        const val MAX_ATTEMPTS_PER_PEER = 5
        const val MAX_TRACKED_PEERS = 256
        val ATTEMPT_WINDOW_NANOS = TimeUnit.MINUTES.toNanos(1)
    }
}
