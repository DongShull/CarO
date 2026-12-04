package io.github.gcbond.openhc.core.hotpatch

import org.bouncycastle.math.ec.rfc8032.Ed25519
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 热更补丁安全与加解密原语（纯 JVM，API 23 兼容，完全不受车机 RTC 时钟错乱影响）：
 * - **Ed25519 签名/验签**：复用 `:core:auth` 同款轻量级 `rfc8032.Ed25519`，支持多公钥轮换（`keyId`）与云端吊销（`revokedKeys`）；
 * - **SHA-256 完整性校验**：流式校验大文件，防止下载中断或磁盘静默损坏；
 * - **AES-256-GCM 内存加解密**：使用系统原生硬件加速 `AES/GCM/NoPadding`，明文仅留内存字节数组不落盘。
 */
object HotPatchCrypto {
    private const val ED25519_KEY_BYTES = 32
    private const val ED25519_SIG_BYTES = 64
    private const val GCM_NONCE_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    private val B64_ENC = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray()
    private val B64_DEC = IntArray(128) { -1 }.apply {
        for (i in B64_ENC.indices) this[B64_ENC[i].code] = i
    }

    data class KeyPairBytes(
        val privateKey: ByteArray,
        val publicKey: ByteArray,
    ) {
        val privateKeyBase64: String get() = encodeBase64(privateKey)
        val publicKeyBase64: String get() = encodeBase64(publicKey)
    }

    /** 生成一对全新 Ed25519 密钥（32 字节私钥种子 + 32 字节公钥）。 */
    fun generateEd25519KeyPair(random: SecureRandom = SecureRandom()): KeyPairBytes {
        val seed = ByteArray(ED25519_KEY_BYTES).also { random.nextBytes(it) }
        val pub = publicKeyFromPrivate(seed)
        return KeyPairBytes(seed, pub)
    }

    /** 根据 32 字节 Ed25519 私钥种子推导对应 32 字节公钥。 */
    fun publicKeyFromPrivate(privateKeyBytes: ByteArray): ByteArray {
        require(privateKeyBytes.size == ED25519_KEY_BYTES) { "Ed25519 私钥必须为 32 字节" }
        val pub = ByteArray(ED25519_KEY_BYTES)
        Ed25519.generatePublicKey(privateKeyBytes, 0, pub, 0)
        return pub
    }

    /**
     * 规范化签名载荷：覆盖全部安全敏感元数据字段，防止中间人篡改版本号、哈希、兼容门槛、开关或加密盐。
     */
    fun canonicalSigningMessage(manifest: HotPatchManifest): ByteArray {
        val text = buildString {
            append("OHCP-SIG-V1\n")
            append("patchId=").append(manifest.patchId).append('\n')
            append("module=").append(manifest.module).append('\n')
            append("channel=").append(manifest.channel).append('\n')
            append("patchVersion=").append(manifest.patchVersion).append('\n')
            append("patchType=").append(manifest.patchType).append('\n')
            append("deltaBase=").append(manifest.deltaBase ?: "").append('\n')
            append("sha256=").append(manifest.sha256.lowercase()).append('\n')
            append("keyId=").append(manifest.keyId).append('\n')
            append("shellMinVersion=").append(manifest.shellMinVersion).append('\n')
            append("shellMaxModuleProto=").append(manifest.shellMaxModuleProto).append('\n')
            append("moduleProtoVersion=").append(manifest.moduleProtoVersion).append('\n')
            append("blacklisted=").append(manifest.blacklisted).append('\n')
            append("moduleDisable=").append(manifest.moduleDisable).append('\n')
            append("encrypted=").append(manifest.encrypted).append('\n')
            append("encryptionSalt=").append(manifest.encryptionSalt.orEmpty()).append('\n')
            append("deps=").append(
                manifest.deps.sortedBy { it.module }.joinToString(",") { "${it.module}:${it.minVersion}" },
            ).append('\n')
        }
        return text.toByteArray(Charsets.UTF_8)
    }

    /** 使用 32 字节 Ed25519 私钥为补丁元数据生成 Base64 签名。 */
    fun signManifest(manifest: HotPatchManifest, privateKeyBytes: ByteArray): String {
        require(privateKeyBytes.size == ED25519_KEY_BYTES) { "Ed25519 私钥必须为 32 字节" }
        val payload = canonicalSigningMessage(manifest)
        val sig = ByteArray(ED25519_SIG_BYTES)
        Ed25519.sign(privateKeyBytes, 0, payload, 0, payload.size, sig, 0)
        return encodeBase64(sig)
    }

    sealed class VerifyResult {
        object Valid : VerifyResult()
        class Invalid(val reason: String) : VerifyResult()
    }

    /**
     * 校验补丁元数据签名：检查 `keyId` 是否存在、是否被吊销、Ed25519 签名是否通过（无证书过期时间依赖，免疫车机 RTC 错乱）。
     */
    fun verifyManifestSignature(
        manifest: HotPatchManifest,
        trustedPublicKeys: Map<String, ByteArray>,
        extraRevokedKeys: Set<String> = emptySet(),
    ): VerifyResult {
        val keyId = manifest.keyId.trim()
        if (keyId.isEmpty()) return VerifyResult.Invalid("元数据缺少签名密钥编号 keyId")
        if (keyId in extraRevokedKeys || keyId in manifest.revokedKeys) {
            return VerifyResult.Invalid("签名密钥 $keyId 已被吊销")
        }
        val pubBytes = trustedPublicKeys[keyId]
            ?: return VerifyResult.Invalid("未找到对应的内置信任公钥（keyId=$keyId）")
        if (pubBytes.size != ED25519_KEY_BYTES) return VerifyResult.Invalid("内置公钥长度非法（keyId=$keyId）")
        if (manifest.sig.isBlank()) return VerifyResult.Invalid("补丁元数据缺少签名 sig")
        val sigBytes = try {
            decodeBase64(manifest.sig.trim())
        } catch (_: Exception) {
            return VerifyResult.Invalid("签名 Base64 解码失败")
        }
        if (sigBytes.size != ED25519_SIG_BYTES) return VerifyResult.Invalid("Ed25519 签名长度错误（${sigBytes.size} 字节）")
        val payload = canonicalSigningMessage(manifest)
        val ok = Ed25519.verify(sigBytes, 0, pubBytes, 0, payload, 0, payload.size)
        return if (ok) {
            VerifyResult.Valid
        } else {
            VerifyResult.Invalid("Ed25519 公钥验签失败（补丁元数据可能被篡改）")
        }
    }

    /** 计算字节数组的 SHA-256 小写十六进制摘要。 */
    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return toHex(digest)
    }

    /** 流式计算文件的 SHA-256 小写十六进制摘要，不把整文件加载到堆内存。 */
    fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return toHex(md.digest())
    }

    /**
     * 派生 32 字节 AES-256 补丁加解密密钥（对应三段分片拼接思想：壳密钥片 + 发布盐 + 可选设备硬件绑定因子）。
     */
    fun deriveAesKey(shellSecretFragment: ByteArray, releaseSalt: String, hardwareBinding: String = ""): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        md.update("OHCP-AES256-KEY-V1|".toByteArray(Charsets.UTF_8))
        md.update(shellSecretFragment)
        md.update('|'.code.toByte())
        md.update(releaseSalt.toByteArray(Charsets.UTF_8))
        if (hardwareBinding.isNotEmpty()) {
            md.update('|'.code.toByte())
            md.update(hardwareBinding.toByteArray(Charsets.UTF_8))
        }
        return md.digest()
    }

    /** 使用 AES-256-GCM 加密字节流，输出 `[12 字节随机 Nonce] + [密文 + 16 字节认证标签]`。 */
    fun encryptAesGcm(plaintext: ByteArray, key32: ByteArray, aad: ByteArray = ByteArray(0), random: SecureRandom = SecureRandom()): ByteArray {
        require(key32.size == 32) { "AES-256 密钥必须为 32 字节" }
        val nonce = ByteArray(GCM_NONCE_BYTES).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key32, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        val encrypted = cipher.doFinal(plaintext)
        val out = ByteArray(GCM_NONCE_BYTES + encrypted.size)
        System.arraycopy(nonce, 0, out, 0, GCM_NONCE_BYTES)
        System.arraycopy(encrypted, 0, out, GCM_NONCE_BYTES, encrypted.size)
        return out
    }

    /** 在内存中解密 AES-256-GCM 数据；密钥错或密文被改会抛出异常。 */
    fun decryptAesGcm(ciphertextWithNonce: ByteArray, key32: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray {
        require(key32.size == 32) { "AES-256 密钥必须为 32 字节" }
        require(ciphertextWithNonce.size > GCM_NONCE_BYTES + GCM_TAG_BITS / 8) { "密文长度不足" }
        val nonce = ciphertextWithNonce.copyOfRange(0, GCM_NONCE_BYTES)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key32, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        return cipher.doFinal(ciphertextWithNonce, GCM_NONCE_BYTES, ciphertextWithNonce.size - GCM_NONCE_BYTES)
    }

    /** 纯 Kotlin RFC 4648 Base64 编码（零 JDK 26+ 依赖，API 23 完全兼容）。 */
    fun encodeBase64(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val out = CharArray(((bytes.size + 2) / 3) * 4)
        var i = 0
        var o = 0
        while (i < bytes.size) {
            val b0 = bytes[i++].toInt() and 0xFF
            val has1 = i < bytes.size
            val b1 = if (has1) bytes[i++].toInt() and 0xFF else 0
            val has2 = i < bytes.size
            val b2 = if (has2) bytes[i++].toInt() and 0xFF else 0
            out[o++] = B64_ENC[b0 ushr 2]
            out[o++] = B64_ENC[((b0 and 0x03) shl 4) or (b1 ushr 4)]
            out[o++] = if (has1) B64_ENC[((b1 and 0x0F) shl 2) or (b2 ushr 6)] else '='
            out[o++] = if (has2) B64_ENC[b2 and 0x3F] else '='
        }
        return String(out)
    }

    /** 纯 Kotlin RFC 4648 Base64 解码（自动跳过空白字符）。 */
    fun decodeBase64(text: String): ByteArray {
        val clean = StringBuilder(text.length)
        for (ch in text) {
            if (!ch.isWhitespace()) clean.append(ch)
        }
        val n = clean.length
        require(n % 4 == 0) { "Base64 长度必须是 4 的倍数" }
        if (n == 0) return ByteArray(0)
        var pad = 0
        if (clean[n - 1] == '=') pad++
        if (n >= 2 && clean[n - 2] == '=') pad++
        val out = ByteArray((n / 4) * 3 - pad)
        var i = 0
        var o = 0
        while (i < n) {
            val c0 = b64Val(clean[i++])
            val c1 = b64Val(clean[i++])
            val ch2 = clean[i++]
            val ch3 = clean[i++]
            val c2 = if (ch2 == '=') 0 else b64Val(ch2)
            val c3 = if (ch3 == '=') 0 else b64Val(ch3)
            val triple = (c0 shl 18) or (c1 shl 12) or (c2 shl 6) or c3
            if (o < out.size) out[o++] = ((triple ushr 16) and 0xFF).toByte()
            if (o < out.size) out[o++] = ((triple ushr 8) and 0xFF).toByte()
            if (o < out.size) out[o++] = (triple and 0xFF).toByte()
        }
        return out
    }

    private fun b64Val(ch: Char): Int {
        val code = ch.code
        val v = if (code < 128) B64_DEC[code] else -1
        require(v >= 0) { "非法 Base64 字符：$ch" }
        return v
    }

    private fun toHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }
}
