package io.github.gcbond.openhc.core.hotpatch

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.HashMap
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

/**
 * 纯 JVM 零原生依赖二进制差分生成与合并器（`.hcd` 格式，API 23 兼容）：
 * - 基于固定窗口滑动块哈希匹配（`COPY` 旧包区间 + `LITERAL` 新增字节），外层 zlib 压缩；
 * - 头部内嵌 `baseSha256`、`targetSha256`、`targetLength`，合并前后双向强校验；
 * - 任何基线不匹配或合并失败立即抛出异常，调用方自动无缝回退拉取全量 `.hcp` 补丁包。
 */
object HotPatchDelta {
    private val MAGIC = byteArrayOf('O'.code.toByte(), 'H'.code.toByte(), 'C'.code.toByte(), 'D'.code.toByte(), 0x01)
    private const val OP_COPY: Byte = 1
    private const val OP_LITERAL: Byte = 2
    private const val OP_EOF: Byte = 0
    private const val BLOCK_SIZE = 64
    private const val MAX_TARGET_BYTES = 32 * 1024 * 1024

    /** 计算从 [base] 到 [target] 的紧凑二进制差分包。 */
    fun createDelta(base: ByteArray, target: ByteArray): ByteArray {
        val baseIndex = buildBlockIndex(base)
        val rawOps = ByteArrayOutputStream()
        DataOutputStream(rawOps).use { dos ->
            val literal = ByteArrayOutputStream()
            fun flushLiteral() {
                if (literal.size() > 0) {
                    val bytes = literal.toByteArray()
                    dos.writeByte(OP_LITERAL.toInt())
                    dos.writeInt(bytes.size)
                    dos.write(bytes)
                    literal.reset()
                }
            }
            var pos = 0
            while (pos < target.size) {
                var bestBasePos = -1
                var bestLen = 0
                if (pos + BLOCK_SIZE <= target.size) {
                    val key = blockHash(target, pos)
                    val candidates = baseIndex[key]
                    if (candidates != null) {
                        for (c in candidates) {
                            if (matchesAt(base, c, target, pos, BLOCK_SIZE)) {
                                var len = BLOCK_SIZE
                                while (c + len < base.size && pos + len < target.size && base[c + len] == target[pos + len]) {
                                    len++
                                }
                                if (len > bestLen) {
                                    bestLen = len
                                    bestBasePos = c
                                    if (len >= 4096) break
                                }
                            }
                        }
                    }
                }
                if (bestBasePos >= 0 && bestLen >= BLOCK_SIZE) {
                    flushLiteral()
                    dos.writeByte(OP_COPY.toInt())
                    dos.writeInt(bestBasePos)
                    dos.writeInt(bestLen)
                    pos += bestLen
                } else {
                    literal.write(target[pos].toInt() and 0xFF)
                    pos++
                }
            }
            flushLiteral()
            dos.writeByte(OP_EOF.toInt())
        }

        val compressedOps = ByteArrayOutputStream()
        DeflaterOutputStream(compressedOps).use { it.write(rawOps.toByteArray()) }

        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { dos ->
            dos.write(MAGIC)
            dos.writeUTF(HotPatchCrypto.sha256Hex(base))
            dos.writeUTF(HotPatchCrypto.sha256Hex(target))
            dos.writeInt(target.size)
            val cBytes = compressedOps.toByteArray()
            dos.writeInt(cBytes.size)
            dos.write(cBytes)
        }
        return out.toByteArray()
    }

    /** 将差分包 [delta] 应用到旧版全量包 [base]，校验基线与目标 SHA-256 后返回新版完整字节。 */
    fun applyDelta(base: ByteArray, delta: ByteArray): ByteArray {
        val dis = DataInputStream(ByteArrayInputStream(delta))
        val magic = ByteArray(MAGIC.size)
        dis.readFully(magic)
        for (i in MAGIC.indices) {
            require(magic[i] == MAGIC[i]) { "无效的差分包魔数" }
        }
        val expectedBaseSha = dis.readUTF()
        val expectedTargetSha = dis.readUTF()
        val targetLen = dis.readInt()
        require(targetLen in 0..MAX_TARGET_BYTES) { "差分目标长度非法：$targetLen" }
        val actualBaseSha = HotPatchCrypto.sha256Hex(base)
        require(actualBaseSha.equals(expectedBaseSha, ignoreCase = true)) {
            "差分基线 SHA-256 不匹配（期望 $expectedBaseSha，实际 $actualBaseSha）"
        }
        val compressedLen = dis.readInt()
        require(compressedLen > 0 && compressedLen <= MAX_TARGET_BYTES) { "差分数据长度非法：$compressedLen" }
        val compressed = ByteArray(compressedLen)
        dis.readFully(compressed)

        val out = ByteArrayOutputStream(targetLen)
        DataInputStream(InflaterInputStream(ByteArrayInputStream(compressed))).use { ops ->
            while (true) {
                val op = ops.readByte()
                when (op) {
                    OP_EOF -> break
                    OP_COPY -> {
                        val offset = ops.readInt()
                        val len = ops.readInt()
                        require(offset >= 0 && len > 0 && offset + len <= base.size) {
                            "差分 COPY 区间越界（offset=$offset len=$len base=${base.size}）"
                        }
                        require(out.size() + len <= targetLen) { "差分合并超出目标长度" }
                        out.write(base, offset, len)
                    }
                    OP_LITERAL -> {
                        val len = ops.readInt()
                        require(len > 0 && out.size() + len <= targetLen) { "差分 LITERAL 长度非法：$len" }
                        val chunk = ByteArray(len)
                        ops.readFully(chunk)
                        out.write(chunk)
                    }
                    else -> throw IllegalArgumentException("未知差分指令：$op")
                }
            }
        }
        val result = out.toByteArray()
        require(result.size == targetLen) { "差分合并长度不一致（期望 $targetLen，实际 ${result.size}）" }
        val actualTargetSha = HotPatchCrypto.sha256Hex(result)
        require(actualTargetSha.equals(expectedTargetSha, ignoreCase = true)) {
            "差分合并后 SHA-256 校验失败（期望 $expectedTargetSha，实际 $actualTargetSha）"
        }
        return result
    }

    private fun buildBlockIndex(base: ByteArray): HashMap<Long, IntArray> {
        val buckets = HashMap<Long, ArrayList<Int>>()
        var i = 0
        while (i + BLOCK_SIZE <= base.size) {
            val h = blockHash(base, i)
            val list = buckets[h] ?: ArrayList<Int>(2).also { buckets[h] = it }
            if (list.size < 4) list.add(i)
            i += BLOCK_SIZE
        }
        val compact = HashMap<Long, IntArray>(buckets.size)
        for ((k, v) in buckets) {
            compact[k] = v.toIntArray()
        }
        return compact
    }

    private fun blockHash(data: ByteArray, offset: Int): Long {
        var h = -3750763034362895579L // FNV-1a 64-bit offset basis
        for (i in 0 until BLOCK_SIZE) {
            h = h xor (data[offset + i].toLong() and 0xFFL)
            h *= 1099511628211L
        }
        return h
    }

    private fun matchesAt(a: ByteArray, aOff: Int, b: ByteArray, bOff: Int, len: Int): Boolean {
        for (i in 0 until len) {
            if (a[aOff + i] != b[bOff + i]) return false
        }
        return true
    }
}
