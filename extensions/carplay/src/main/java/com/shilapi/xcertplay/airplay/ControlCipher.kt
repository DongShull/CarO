package com.shilapi.xcertplay.airplay

/**
 * ChaCha20-Poly1305 framing for the CarPlay control channel.
 *
 * Each frame is [2-byte little-endian ciphertext length][ciphertext][16-byte tag]; the length
 * header is the AEAD associated data and each direction uses an 8-byte little-endian nonce
 * counter plus its own key.
 */
class ControlCipher(private val readKey: ByteArray, private val writeKey: ByteArray) {
    data class Decrypted(val data: ByteArray, val rest: ByteArray)

    private var readCounter = 0L
    private var writeCounter = 0L

    fun decrypt(buffer: ByteArray): Decrypted {
        val output = ArrayList<ByteArray>()
        var offset = 0
        while (buffer.size - offset >= HEADER_SIZE) {
            val length = readU16Le(buffer, offset)
            val frameEnd = offset + HEADER_SIZE + length + TAG_SIZE
            if (buffer.size < frameEnd) break
            val aad = buffer.copyOfRange(offset, offset + HEADER_SIZE)
            val ciphertextAndTag = buffer.copyOfRange(offset + HEADER_SIZE, frameEnd)
            output.add(AirPlayCrypto.chachaOpen(readKey, AirPlayCrypto.nonce64(readCounter), ciphertextAndTag, aad))
            readCounter++
            offset = frameEnd
        }
        return Decrypted(concatBytes(*output.toTypedArray()), buffer.copyOfRange(offset, buffer.size))
    }

    /** Decrypts all complete frames from [encrypted] in place without copying unconsumed tails. */
    internal fun decryptBuffered(encrypted: GrowableByteBuffer, onPlaintext: (ByteArray) -> Unit) {
        readCounter = decryptChaChaFrames(readKey, readCounter, encrypted, onPlaintext)
    }

    fun encrypt(plaintext: ByteArray): ByteArray {
        val output = ArrayList<ByteArray>()
        var offset = 0
        do {
            val chunk = plaintext.copyOfRange(offset, minOf(offset + MAX_PAYLOAD, plaintext.size))
            val header = byteArrayOf(chunk.size.toByte(), (chunk.size ushr 8).toByte())
            val ciphertextAndTag = AirPlayCrypto.chachaSeal(writeKey, AirPlayCrypto.nonce64(writeCounter), chunk, header)
            output.add(header)
            output.add(ciphertextAndTag)
            writeCounter++
            offset += MAX_PAYLOAD
        } while (offset < plaintext.size)
        return concatBytes(*output.toTypedArray())
    }

    private fun readU16Le(source: ByteArray, offset: Int): Int =
        (source[offset].toInt() and 0xff) or ((source[offset + 1].toInt() and 0xff) shl 8)

    private companion object {
        const val HEADER_SIZE = 2
        const val TAG_SIZE = 16
        const val MAX_PAYLOAD = 0x4000
    }
}

internal fun decryptChaChaFrames(
    readKey: ByteArray,
    initialCounter: Long,
    encrypted: GrowableByteBuffer,
    onPlaintext: (ByteArray) -> Unit,
): Long {
    var counter = initialCounter
    while (encrypted.size >= CHACHA_FRAME_HEADER_SIZE) {
        val length = encrypted.readU16Le(0)
        val frameLength = CHACHA_FRAME_HEADER_SIZE + length + CHACHA_FRAME_TAG_SIZE
        if (encrypted.size < frameLength) break
        val aad = encrypted.copyRange(0, CHACHA_FRAME_HEADER_SIZE)
        val ciphertextAndTag = encrypted.copyRange(CHACHA_FRAME_HEADER_SIZE, length + CHACHA_FRAME_TAG_SIZE)
        val plain = AirPlayCrypto.chachaOpen(readKey, AirPlayCrypto.nonce64(counter), ciphertextAndTag, aad)
        counter++
        encrypted.consume(frameLength)
        onPlaintext(plain)
    }
    return counter
}

private const val CHACHA_FRAME_HEADER_SIZE = 2
private const val CHACHA_FRAME_TAG_SIZE = 16
