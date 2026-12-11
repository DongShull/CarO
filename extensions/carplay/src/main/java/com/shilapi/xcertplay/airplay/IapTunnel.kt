package com.shilapi.xcertplay.airplay

import java.io.Closeable
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Receive-only iAP2-over-CarPlay DataStream tunnel (stream type 130).
 *
 * The TCP stream is NetSocketChaCha20Poly1305 framed, then carries APTransportPackage records.
 * iAP2 bodies (messageType "comm") are emitted verbatim for the wired iAP2 relay.
 */
class IapTunnel(
    private val readKey: ByteArray,
    private val expectedPeer: InetAddress,
    bindAddress: InetAddress = InetAddress.getByName("0.0.0.0"),
) : Closeable {
    interface Listener {
        fun onOpen(remoteAddress: String?) {}
        fun onIap(bytes: ByteArray) {}
        fun onDebug(message: String) {}
        fun onClosed(cause: Throwable?) {}
    }

    private val closed = AtomicBoolean(false)
    private val peerAccepted = AtomicBoolean(false)
    private val peerSocketAccepted = AtomicBoolean(false)
    private val stateLock = Any()
    private val bindAddress =
        if (bindAddress is Inet4Address) InetAddress.getByName("0.0.0.0") else bindAddress
    private val servers = mutableListOf<ServerSocket>()
    private val activeSockets = HashSet<Socket>()
    private val threads = mutableListOf<Thread>()
    private val peerConnected = CountDownLatch(1)
    @Volatile private var listener: Listener = object : Listener {}
    internal var acceptTimeoutMillis: Long = DEFAULT_ACCEPT_TIMEOUT_MS
    internal var maxRejectedAccepts: Int = DEFAULT_MAX_REJECTED_ACCEPTS

    fun listen(listener: Listener): Int {
        check(!closed.get()) { "IapTunnel is closed" }
        this.listener = listener
        val bound = bindAny()
        val boundServers = mutableListOf(bound)
        listener.onDebug("AirPlay iAP tunnel listener bound=${bound.localSocketAddress}")
        val secondaryAddress = if (bindAddress is java.net.Inet6Address) {
            InetAddress.getByName("0.0.0.0")
        } else {
            InetAddress.getByName("::")
        }
        val secondary = ServerSocket()
        runCatching {
            secondary.apply {
                reuseAddress = true
                bind(InetSocketAddress(secondaryAddress, bound.localPort))
            }
        }.onSuccess { secondaryServer ->
            boundServers += secondaryServer
            listener.onDebug(
                "AirPlay iAP tunnel secondary listener bound=" +
                    "${secondaryServer.localSocketAddress}",
            )
        }.onFailure { error ->
            safeClose(secondary)
            listener.onDebug(
                "AirPlay iAP tunnel secondary listener failed address=" +
                    "$secondaryAddress port=${bound.localPort}: ${error.message}",
            )
        }
        val spawned = synchronized(stateLock) {
            if (closed.get()) {
                boundServers.forEach(::safeClose)
                return bound.localPort
            }
            servers.addAll(boundServers)
            boundServers.map { server ->
                Thread({ accept(server) }, "airplay-iap-tunnel").apply {
                    isDaemon = true
                }.also { threads.add(it) }
            }
        }
        spawned.forEach(Thread::start)
        return bound.localPort
    }

    private fun bindAny(): ServerSocket =
        ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(bindAddress, 0))
        }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val socketsToClose: List<Socket>
        val serversToClose: List<ServerSocket>
        val threadsToInterrupt: List<Thread>
        synchronized(stateLock) {
            socketsToClose = activeSockets.toList()
            activeSockets.clear()
            serversToClose = servers.toList()
            servers.clear()
            threadsToInterrupt = threads.toList()
            threads.clear()
        }
        socketsToClose.forEach(::safeClose)
        serversToClose.forEach(::safeClose)
        threadsToInterrupt.forEach(Thread::interrupt)
        peerConnected.countDown()
    }

    /** Waits until the iPhone has connected to the advertised dataPort. */
    fun awaitPeerConnection(timeoutMillis: Long): Boolean {
        require(timeoutMillis >= 0) { "timeoutMillis must not be negative" }
        return try {
            peerConnected.await(timeoutMillis, TimeUnit.MILLISECONDS) && peerSocketAccepted.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun closeListeners() {
        val serversToClose = synchronized(stateLock) {
            servers.toList().also { servers.clear() }
        }
        serversToClose.forEach(::safeClose)
    }

    private fun failAccept(error: Exception) {
        if (!peerAccepted.compareAndSet(false, true)) return
        closeListeners()
        peerConnected.countDown()
        if (!closed.get()) listener.onClosed(error)
    }

    private fun accept(bound: ServerSocket) {
        listener.onDebug(
            "AirPlay iAP tunnel accepting local=${bound.localSocketAddress}",
        )
        val accepted = acceptPeer(bound) ?: return
        listener.onOpen(accepted.remoteSocketAddress?.toString())
        run(accepted)
    }

    private fun acceptPeer(bound: ServerSocket): Socket? {
        val deadlineNanos = System.nanoTime() + acceptTimeoutMillis * NANOS_PER_MILLISECOND
        var rejected = 0
        while (!closed.get() && !peerAccepted.get()) {
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0) {
                failAccept(SocketTimeoutException("AirPlay iAP tunnel accept timed out"))
                return null
            }
            val remainingMillis = ((remainingNanos + NANOS_PER_MILLISECOND - 1) / NANOS_PER_MILLISECOND)
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
                .coerceAtLeast(1)
            val candidate = try {
                bound.soTimeout = remainingMillis
                bound.accept()
            } catch (_: SocketTimeoutException) {
                continue
            } catch (error: Exception) {
                if (!closed.get() && !peerAccepted.get()) failAccept(error)
                return null
            }
            if (closed.get()) {
                safeClose(candidate)
                return null
            }
            if (candidate.inetAddress != expectedPeer) {
                safeClose(candidate)
                listener.onDebug("AirPlay iAP tunnel rejected sender outside the control session")
                if (++rejected >= maxRejectedAccepts) {
                    failAccept(SocketTimeoutException("AirPlay iAP tunnel accept rejected $rejected connections outside the control session"))
                    return null
                }
                continue
            }
            if (!peerAccepted.compareAndSet(false, true)) {
                safeClose(candidate)
                listener.onDebug("AirPlay iAP tunnel rejected extra connection after peer accepted")
                return null
            }
            val serversToClose: List<ServerSocket>
            val alreadyClosed = synchronized(stateLock) {
                if (closed.get()) {
                    serversToClose = emptyList()
                    true
                } else {
                    activeSockets.add(candidate)
                    serversToClose = servers.toList()
                    servers.clear()
                    false
                }
            }
            if (alreadyClosed) {
                safeClose(candidate)
                return null
            }
            serversToClose.forEach(::safeClose)
            runCatching { candidate.setSoLinger(true, 0) }
            runCatching { com.shilapi.xcertplay.network.TcpLiveness.configure(candidate) { listener.onDebug(it) } }
            peerSocketAccepted.set(true)
            peerConnected.countDown()
            return candidate
        }
        return null
    }

    private fun run(sock: Socket) {
        var readCounter = 0L
        val ciphertext = GrowableByteBuffer(READ_CHUNK_BYTES)
        val plaintext = GrowableByteBuffer(READ_CHUNK_BYTES)
        var failure: Throwable? = null
        var announcedData = false
        try {
            val input = sock.getInputStream()
            val buffer = ByteArray(READ_CHUNK_BYTES)
            while (!closed.get()) {
                val read = input.read(buffer)
                if (read < 0) {
                    listener.onDebug("AirPlay iAP tunnel peer EOF")
                    break
                }
                if (!announcedData) {
                    announcedData = true
                    listener.onDebug("AirPlay iAP tunnel received data")
                }
                ciphertext.append(buffer, 0, read)
                readCounter = decryptChaChaFrames(readKey, readCounter, ciphertext) { plain ->
                    plaintext.append(plain)
                    parsePackages(plaintext)
                }
            }
        } catch (error: Exception) {
            failure = error
        } finally {
            synchronized(stateLock) { activeSockets.remove(sock) }
            safeClose(sock)
            if (!closed.get() && failure != null) listener.onClosed(failure)
        }
    }

    private fun parsePackages(plaintext: GrowableByteBuffer) {
        while (plaintext.size >= PACKAGE_HEADER_LEN) {
            val size = plaintext.readU32Be(0)
            if (size < PACKAGE_HEADER_LEN || size > MAX_PACKAGE) throw IllegalStateException("bad package size $size")
            if (plaintext.size < size) break
            val messageType = plaintext.readU32Be(MESSAGE_TYPE_OFFSET)
            if (messageType == MSG_TYPE_COMM) {
                listener.onDebug(
                    "AirPlay iAP tunnel package type=comm body=${size - PACKAGE_HEADER_LEN}",
                )
                listener.onIap(plaintext.copyRange(PACKAGE_HEADER_LEN, size - PACKAGE_HEADER_LEN))
            }
            plaintext.consume(size)
        }
    }

    internal companion object {
        const val PACKAGE_HEADER_LEN = 32
        const val MESSAGE_TYPE_OFFSET = 16
        const val MSG_TYPE_COMM = 0x636f6d6d
        // Bounded to AirPlayIapTunnelStream.MAX_PENDING_BYTES (1 MiB); iAP2 frames are <= 64 KiB.
        const val MAX_PACKAGE = 1 * 1024 * 1024
        const val READ_CHUNK_BYTES = 16 * 1024
        const val NANOS_PER_MILLISECOND = 1_000_000L
    }
}
