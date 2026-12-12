package com.shilapi.xcertplay.airplay

import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicLong

/** 每次绑定生成独立身份，防止旧 accept 和旧清理作用于新 listener。 */
class AirPlayListenerIdentity(val generation: Int) {
    val id: Long = nextId.incrementAndGet()
    private companion object { val nextId = AtomicLong() }
}

data class AirPlayTcpAccepted(
    val listener: AirPlayListenerIdentity,
    val internal: Boolean,
    val acceptedAtNanos: Long,
)

internal fun isInternalAirPlayPeer(peer: InetAddress, local: InetAddress): Boolean =
    peer.isLoopbackAddress || peer == local ||
        runCatching { NetworkInterface.getByInetAddress(peer) != null }.getOrDefault(true)

internal const val DEFAULT_ACCEPT_TIMEOUT_MS = 30_000L
internal const val DEFAULT_MAX_REJECTED_ACCEPTS = 64

/**
 * Accepts until a connection comes from [expected], the control-session peer; others are closed unread.
 * Bounded by a total deadline ([timeoutMillis]), a rejected-connection cap ([maxRejected]), and
 * optional [isCancelled] check so a stalled peer or wrong-IP flood cannot pin an accept thread forever.
 * Java reports an IPv4-mapped peer as its IPv4 address and ignores the scope of a link-local one,
 * so a plain address comparison covers the hotspot, Wi-Fi Direct and USB NCM paths.
 */
internal fun ServerSocket.acceptFrom(
    expected: InetAddress,
    timeoutMillis: Long = DEFAULT_ACCEPT_TIMEOUT_MS,
    maxRejected: Int = DEFAULT_MAX_REJECTED_ACCEPTS,
    isCancelled: () -> Boolean = { false },
    onRejected: (InetAddress?) -> Unit = {},
): Socket {
    require(timeoutMillis > 0) { "timeoutMillis must be positive" }
    require(maxRejected > 0) { "maxRejected must be positive" }
    val deadlineNanos = System.nanoTime() + timeoutMillis * 1_000_000L
    var rejected = 0
    while (true) {
        if (isCancelled()) throw SocketException("accept cancelled")
        val remainingNanos = deadlineNanos - System.nanoTime()
        if (remainingNanos <= 0) {
            throw SocketTimeoutException("accept timed out waiting for expected peer")
        }
        val remainingMillis = ((remainingNanos + 999_999L) / 1_000_000L)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
            .coerceAtLeast(1)
        soTimeout = remainingMillis
        val socket = accept()
        if (isCancelled()) {
            runCatching { socket.close() }
            throw SocketException("accept cancelled")
        }
        if (socket.inetAddress == expected) return socket
        runCatching { socket.close() }
        onRejected(socket.inetAddress)
        if (++rejected >= maxRejected) {
            throw SocketTimeoutException("accept rejected $rejected connections outside the control session")
        }
    }
}
