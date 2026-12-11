package com.shilapi.xcertplay.airplay

import java.io.Closeable
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The "CarPlayVideo Settings App" data stream (type 130, [VideoInCar.SETTINGS_CHANNEL_UUID]) the iPhone
 * opens once video in car is declared; it tears the session down when this stream is refused. Framing
 * as the iAP tunnel: ChaCha20-Poly1305 frames with a 2-byte little-endian length, carrying packages
 * with a 32-byte header (size, 12-byte type such as "sync"/"rply", 4-byte command, 8-byte sequence
 * number) and a body. Each "sync" is answered with an empty "rply", as AirPlay data streams expect;
 * the bodies are not needed to play.
 */
class VideoSettingsChannel(
    private val readKey: ByteArray,
    private val writeKey: ByteArray,
    private val expectedPeer: InetAddress,
    private val log: (String) -> Unit,
) : Closeable {
    private val closed = AtomicBoolean(false)
    private var server: ServerSocket? = null
    private var socket: Socket? = null
    private var readCounter = 0L
    private var writeCounter = 0L
    internal var acceptTimeoutMillis: Long = DEFAULT_ACCEPT_TIMEOUT_MS

    fun listen(bindAddress: InetAddress): Int {
        val bound = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(bindAddress, 0))
        }
        server = bound
        Thread({ accept(bound) }, "diplay-video-settings").apply { isDaemon = true }.start()
        return bound.localPort
    }

    private fun accept(bound: ServerSocket) {
        try {
            val accepted = bound.acceptFrom(
                expectedPeer,
                timeoutMillis = acceptTimeoutMillis,
                isCancelled = closed::get,
            ) { log("video settings channel rejected sender outside the control session") }
            runCatching { bound.close() }
            if (closed.get()) {
                runCatching { accepted.close() }
                return
            }
            socket = accepted
            runCatching { com.shilapi.xcertplay.network.TcpLiveness.configure(accepted, log) }
            log("video settings channel connected")
            run(accepted)
        } catch (error: Exception) {
            if (!closed.get()) log("video settings channel ended: ${error.message}")
        } finally {
            close()
        }
    }

    private fun run(sock: Socket) {
        val input = sock.getInputStream()
        val output = sock.getOutputStream()
        val buffer = ByteArray(READ_CHUNK_BYTES)
        val ciphertext = GrowableByteBuffer(READ_CHUNK_BYTES)
        val plaintext = GrowableByteBuffer(READ_CHUNK_BYTES)
        var pendingBodyRemaining = 0
        var pendingReplySeq: ByteArray? = null
        while (!closed.get()) {
            val read = input.read(buffer)
            if (read < 0) return
            ciphertext.append(buffer, 0, read)
            readCounter = decryptChaChaFrames(readKey, readCounter, ciphertext) { plain ->
                plaintext.append(plain)
                while (true) {
                    if (pendingBodyRemaining > 0) {
                        val skip = minOf(pendingBodyRemaining, plaintext.size)
                        if (skip == 0) break
                        plaintext.consume(skip)
                        pendingBodyRemaining -= skip
                        if (pendingBodyRemaining == 0) {
                            pendingReplySeq?.let { seq ->
                                pendingReplySeq = null
                                reply(output, seq)
                            }
                        }
                        continue
                    }
                    if (plaintext.size < HEADER) break
                    val size = plaintext.readU32Be(0)
                    if (size < HEADER || size > MAX_PACKAGE) throw IllegalStateException("bad package size $size")
                    val replySeq = if (plaintext.asciiTrimEndZero(4, 12) == "sync") {
                        plaintext.copyRange(20, 8)
                    } else {
                        null
                    }
                    plaintext.consume(HEADER)
                    val bodySize = size - HEADER
                    if (bodySize == 0) {
                        if (replySeq != null) reply(output, replySeq)
                    } else {
                        pendingBodyRemaining = bodySize
                        pendingReplySeq = replySeq
                    }
                }
            }
        }
    }

    private fun reply(output: OutputStream, seq: ByteArray) {
        val header = ByteArray(HEADER)
        header[3] = HEADER.toByte()
        "rply".toByteArray(Charsets.US_ASCII).copyInto(header, 4)
        seq.copyInto(header, 20)
        val aad = byteArrayOf((header.size and 0xff).toByte(), (header.size shr 8).toByte())
        val sealed = AirPlayCrypto.chachaSeal(writeKey, AirPlayCrypto.nonce64(writeCounter++), header, aad)
        output.write(aad + sealed)
        output.flush()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { socket?.close() }
        runCatching { server?.close() }
    }

    internal companion object {
        const val HEADER = 32
        const val MAX_PACKAGE = 1 * 1024 * 1024
        const val READ_CHUNK_BYTES = 16 * 1024
    }
}
