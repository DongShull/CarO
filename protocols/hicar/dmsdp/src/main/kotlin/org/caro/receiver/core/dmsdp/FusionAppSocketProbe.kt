package org.caro.receiver.core.dmsdp

import org.caro.receiver.core.common.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 融合桌面应用列表加密 TCP socket 探针解析器（`type=17 cmdId="5"` 通道，纯协议/解密观测，不持有 socket/线程）。
 *
 * 华为 SDK 精确字节查证（`SocketDataChannel` + `MsgCryptTool.decrypt`，2026-12-20）：
 * - 建连顺序：手机开服发 `{"cmdId":"5","port":手机端口}` → 车机绑源端口 30000–59999 回 `{"cmdId":"5","port":车机源端口}` → 连 `phoneIp:port`；
 * - 帧格式：`4B dataType + 4B len(≤10MB) + 12B IV + AES/GCM/NoPadding(128b tag)` 密文，密钥为认证 `sessionKey` 前 16 字节；
 * - 本探针默认以 `AES/GCM/NoPadding` 首选试解（保留 CTR/CBC 对照），并保证：
 *   1. 每批原始 TCP 字节必以 Base64 分片全文留痕；
 *   2. 明文全文分片记日志并做客观顶层结构观测，绝不猜未证实字段；
 *   3. 任何异常只记入报告，绝不向外抛异常影响投屏主流程。
 */
class FusionAppSocketProbe(
    sessionKeyPrefix16: ByteArray,
    private val modes: List<CipherMode> = CipherMode.DEFAULT_ORDER,
) {
    private val keyBytes: ByteArray = sessionKeyPrefix16.copyOf(KEY_BYTES)
    private val buffer = StreamBuffer()
    private var frameSeq = 0

    init {
        require(sessionKeyPrefix16.size >= KEY_BYTES) {
            "sessionKey 至少需要 $KEY_BYTES 字节，实际 ${sessionKeyPrefix16.size}"
        }
    }

    enum class CipherMode(val label: String) {
        AES_GCM_128("AES/GCM/NoPadding(12B-IV,128b-tag)"),
        AES_CTR_J0_ONE("AES/CTR/NoPadding(12B-IV+00000001)"),
        AES_CTR_J0_ZERO("AES/CTR/NoPadding(12B-IV+00000000)"),
        AES_CBC_ZERO_PAD("AES/CBC/PKCS5Padding(12B-IV+00000000)"),
        ;

        companion object {
            val DEFAULT_ORDER: List<CipherMode> = entries.toList()
        }
    }

    data class DecryptAttempt(
        val mode: CipherMode,
        val succeeded: Boolean,
        val looksLikeText: Boolean,
        val plaintextText: String?,
        val plaintextBase64: String?,
        val jsonObservation: String?,
        val error: String?,
    ) {
        // 保留数据类的值语义，避免生成 Android 6 不支持的静态 Boolean / Integer.hashCode。
        override fun hashCode(): Int = java.util.Objects.hash(
            mode, succeeded, looksLikeText, plaintextText, plaintextBase64, jsonObservation, error,
        )
    }

    data class FrameReport(
        val seq: Int,
        val frameType: Int,
        val frameLen: Int,
        val endian: String,
        val lenMeaning: String,
        val ivBase64: String,
        val ciphertextBytes: Int,
        val ciphertextBase64: String,
        val rawFrameBase64: String,
        val attempts: List<DecryptAttempt>,
    ) {
        override fun hashCode(): Int = java.util.Objects.hash(
            seq, frameType, frameLen, endian, lenMeaning, ivBase64, ciphertextBytes, ciphertextBase64, rawFrameBase64, attempts,
        )

        fun bestTextAttempt(): DecryptAttempt? =
            attempts.firstOrNull { it.succeeded && it.looksLikeText }
                ?: attempts.firstOrNull { it.succeeded }
    }

    data class FeedReport(
        val rawChunkBytes: Int,
        val rawChunkBase64: String,
        val frames: List<FrameReport>,
        val bufferedBytes: Int,
        val note: String? = null,
    ) {
        override fun hashCode(): Int = java.util.Objects.hash(rawChunkBytes, rawChunkBase64, frames, bufferedBytes, note)
    }

    fun feed(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): FeedReport {
        val slice = if (offset == 0 && length == data.size) data.copyOf() else data.copyOfRange(offset, offset + length)
        val rawB64 = Base64.encode(slice)
        if (slice.isEmpty()) {
            return FeedReport(0, "", emptyList(), buffer.size)
        }
        buffer.append(slice, 0, slice.size)
        val frames = ArrayList<FrameReport>(1)
        var note: String? = null

        while (buffer.size >= HEADER_BYTES) {
            val header = buffer.copy(0, HEADER_BYTES)
            val beType = readBe32(header, 0)
            val beLen = readBe32(header, 4)
            val leType = readLe32(header, 0)
            val leLen = readLe32(header, 4)

            val (frameType, frameLen, endian) = when {
                beLen in 1..MAX_FRAME_BYTES -> Triple(beType, beLen, "BE")
                leLen in 1..MAX_FRAME_BYTES -> Triple(leType, leLen, "LE")
                else -> {
                    note = "帧头长度异常(beType=$beType,beLen=$beLen,leType=$leType,leLen=$leLen,buffered=${buffer.size})，保留原始缓冲待 EOF"
                    break
                }
            }

            // 两种可能语义：len = 12B IV + 密文（总长 8 + len），或 len = 仅密文（总长 20 + len）。
            val lenIncludesIvTotal = if (frameLen > IV_BYTES) 8 + frameLen else -1
            val lenCipherOnlyTotal = HEADER_BYTES + frameLen

            if (lenIncludesIvTotal > 0 && buffer.size >= lenIncludesIvTotal) {
                val candFrame = buffer.copy(0, lenIncludesIvTotal)
                val iv = candFrame.copyOfRange(8, HEADER_BYTES)
                val ct = candFrame.copyOfRange(HEADER_BYTES, lenIncludesIvTotal)
                val attempts = tryDecryptAll(iv, ct)
                val confident = attempts.any {
                    it.succeeded && (it.mode == CipherMode.AES_GCM_128 || it.looksLikeText)
                }
                if (confident || buffer.size < lenCipherOnlyTotal) {
                    if (!confident && buffer.size < lenCipherOnlyTotal) {
                        // 还不确定 len 是否不含 IV，且密文可能还没收齐，先继续等更多字节。
                        break
                    }
                    buffer.consume(lenIncludesIvTotal)
                    frames += FrameReport(
                        seq = ++frameSeq,
                        frameType = frameType,
                        frameLen = frameLen,
                        endian = endian,
                        lenMeaning = "含12B_IV",
                        ivBase64 = Base64.encode(iv),
                        ciphertextBytes = ct.size,
                        ciphertextBase64 = Base64.encode(ct),
                        rawFrameBase64 = Base64.encode(candFrame),
                        attempts = attempts,
                    )
                    continue
                }
            }

            if (buffer.size < lenCipherOnlyTotal) break
            val frame = buffer.copy(0, lenCipherOnlyTotal)
            buffer.consume(lenCipherOnlyTotal)
            val iv = frame.copyOfRange(8, HEADER_BYTES)
            val ct = frame.copyOfRange(HEADER_BYTES, lenCipherOnlyTotal)
            val attempts = tryDecryptAll(iv, ct)
            frames += FrameReport(
                seq = ++frameSeq,
                frameType = frameType,
                frameLen = frameLen,
                endian = endian,
                lenMeaning = "仅密文",
                ivBase64 = Base64.encode(iv),
                ciphertextBytes = ct.size,
                ciphertextBase64 = Base64.encode(ct),
                rawFrameBase64 = Base64.encode(frame),
                attempts = attempts,
            )
        }

        return FeedReport(slice.size, rawB64, frames, buffer.size, note)
    }

    /** 连接关闭时把残留缓冲做一次兜底解析与试解（避免因 len 口径偏差丢掉最后一帧）。 */
    fun onEof(): FeedReport? {
        if (buffer.size == 0) return null
        val rem = buffer.copy(0, buffer.size)
        buffer.consume(buffer.size)
        val rawB64 = Base64.encode(rem)
        if (rem.size <= HEADER_BYTES) {
            return FeedReport(
                rawChunkBytes = 0,
                rawChunkBase64 = "",
                frames = emptyList(),
                bufferedBytes = 0,
                note = "EOF 残留不足帧头(${rem.size}B) rawBase64=$rawB64",
            )
        }
        val beType = readBe32(rem, 0)
        val beLen = readBe32(rem, 4)
        val leType = readLe32(rem, 0)
        val leLen = readLe32(rem, 4)
        val useLe = beLen !in 1..MAX_FRAME_BYTES && leLen in 1..MAX_FRAME_BYTES
        val frameType = if (useLe) leType else beType
        val frameLen = if (useLe) leLen else beLen
        val endian = if (useLe) "LE" else "BE"
        val iv = rem.copyOfRange(8, HEADER_BYTES)
        val ct = rem.copyOfRange(HEADER_BYTES, rem.size)
        val attempts = tryDecryptAll(iv, ct)
        val report = FrameReport(
            seq = ++frameSeq,
            frameType = frameType,
            frameLen = frameLen,
            endian = endian,
            lenMeaning = "EOF残留兜底(total=${rem.size}B)",
            ivBase64 = Base64.encode(iv),
            ciphertextBytes = ct.size,
            ciphertextBase64 = Base64.encode(ct),
            rawFrameBase64 = rawB64,
            attempts = attempts,
        )
        return FeedReport(0, "", listOf(report), 0, note = "EOF 触发残留帧兜底试解")
    }

    fun clear() {
        keyBytes.fill(0)
        if (buffer.size > 0) buffer.consume(buffer.size)
    }

    private fun tryDecryptAll(iv12: ByteArray, ciphertext: ByteArray): List<DecryptAttempt> =
        modes.map { mode -> tryDecrypt(mode, iv12, ciphertext) }

    private fun tryDecrypt(mode: CipherMode, iv12: ByteArray, ciphertext: ByteArray): DecryptAttempt {
        return try {
            val keySpec = SecretKeySpec(keyBytes, "AES")
            val cipher = when (mode) {
                CipherMode.AES_GCM_128 -> Cipher.getInstance("AES/GCM/NoPadding").apply {
                    init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(128, iv12))
                }
                CipherMode.AES_CTR_J0_ONE -> Cipher.getInstance("AES/CTR/NoPadding").apply {
                    val iv16 = ByteArray(16).also {
                        System.arraycopy(iv12, 0, it, 0, IV_BYTES)
                        it[15] = 1
                    }
                    init(Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(iv16))
                }
                CipherMode.AES_CTR_J0_ZERO -> Cipher.getInstance("AES/CTR/NoPadding").apply {
                    val iv16 = ByteArray(16).also { System.arraycopy(iv12, 0, it, 0, IV_BYTES) }
                    init(Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(iv16))
                }
                CipherMode.AES_CBC_ZERO_PAD -> Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
                    val iv16 = ByteArray(16).also { System.arraycopy(iv12, 0, it, 0, IV_BYTES) }
                    init(Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(iv16))
                }
            }
            val plain = cipher.doFinal(ciphertext)
            val text = plain.toString(Charsets.UTF_8)
            val readable = isReadableText(text)
            val obs = if (readable) observeJsonStructure(text) else null
            DecryptAttempt(
                mode = mode,
                succeeded = true,
                looksLikeText = readable,
                plaintextText = if (readable) text else null,
                plaintextBase64 = Base64.encode(plain),
                jsonObservation = obs,
                error = null,
            )
        } catch (e: Throwable) {
            DecryptAttempt(
                mode = mode,
                succeeded = false,
                looksLikeText = false,
                plaintextText = null,
                plaintextBase64 = null,
                jsonObservation = null,
                error = "${e.javaClass.simpleName}: ${e.message ?: "-"}",
            )
        }
    }

    companion object {
        const val KEY_BYTES = 16
        const val IV_BYTES = 12
        const val HEADER_BYTES = 20 // 4B type + 4B len + 12B IV
        private const val MAX_FRAME_BYTES = 16 * 1024 * 1024

        internal fun isReadableText(text: String): Boolean {
            if (text.isEmpty()) return false
            val bad = text.count { (it.code < 0x20 && it != '\r' && it != '\n' && it != '\t') || it == '\uFFFD' }
            return bad * 10 <= text.length
        }

        /** 客观观测明文 JSON 顶层结构与数组元素键名，绝不猜字段语义。 */
        internal fun observeJsonStructure(text: String): String {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return "空文本"
            if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
                return "非JSON文本(chars=${text.length})"
            }
            return runCatching {
                when (val elem = Json.parseToJsonElement(trimmed)) {
                    is JsonObject -> {
                        val summary = elem.entries.joinToString(",") { (k, v) ->
                            when (v) {
                                is JsonArray -> {
                                    val firstObj = v.firstOrNull() as? JsonObject
                                    val itemKeys = firstObj?.keys?.take(10)?.joinToString("/") ?: "-"
                                    "$k:array(${v.size},itemKeys=[$itemKeys])"
                                }
                                is JsonObject -> "$k:obj(${v.keys.take(10).joinToString("/")})"
                                else -> "$k:prim"
                            }
                        }
                        "JSON对象 chars=${text.length} keys=[$summary]"
                    }
                    is JsonArray -> {
                        val firstObj = elem.firstOrNull() as? JsonObject
                        val itemKeys = firstObj?.keys?.take(10)?.joinToString("/") ?: "-"
                        "JSON数组 chars=${text.length} size=${elem.size} itemKeys=[$itemKeys]"
                    }
                    else -> "JSON标量 chars=${text.length}"
                }
            }.getOrElse { "文本(JSON解析未通过:${it.javaClass.simpleName},chars=${text.length})" }
        }

        private fun readBe32(b: ByteArray, off: Int): Int =
            ((b[off].toInt() and 0xFF) shl 24) or
                ((b[off + 1].toInt() and 0xFF) shl 16) or
                ((b[off + 2].toInt() and 0xFF) shl 8) or
                (b[off + 3].toInt() and 0xFF)

        private fun readLe32(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or
                ((b[off + 1].toInt() and 0xFF) shl 8) or
                ((b[off + 2].toInt() and 0xFF) shl 16) or
                ((b[off + 3].toInt() and 0xFF) shl 24)
    }
}
