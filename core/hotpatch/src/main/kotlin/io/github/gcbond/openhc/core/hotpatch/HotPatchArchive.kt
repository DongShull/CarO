package io.github.gcbond.openhc.core.hotpatch

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.LinkedHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * `.hcp` 补丁包格式读写器（对应方案附录 B + §2.2/§7 强约束）：
 * - 头部带自定义 5 字节魔数 `OHCP\u0001` + 1 字节标志位（`0x00`=明文 ZIP，`0x01`=AES-256-GCM 加密 ZIP）；
 * - 强制禁止补丁包内携带任何 `.so` 原生库（§2.2 硬约束：所有原生能力归壳）；
 * - 强制拦截 `..` 路径穿越与超限解压（防 Zip Bomb）；
 * - 全程在内存中拆包，明文 Dex 与配置永不落地磁盘。
 */
object HotPatchArchive {
    private val MAGIC = byteArrayOf('O'.code.toByte(), 'H'.code.toByte(), 'C'.code.toByte(), 'P'.code.toByte(), 0x01)
    private const val FLAG_PLAIN: Byte = 0x00
    private const val FLAG_ENCRYPTED: Byte = 0x01
    private const val HEADER_BYTES = 6
    private const val MAX_UNCOMPRESSED_BYTES = 32 * 1024 * 1024

    /** 内存中解包完成的补丁内容（明文 Dex 字节数组直接供 `InMemoryDexClassLoader` 加载，不落盘）。 */
    class UnpackedPatch(
        val manifest: PatchArchiveManifest,
        val dexFiles: Map<String, ByteArray>,
        val configFiles: Map<String, String>,
        val resources: Map<String, ByteArray>,
    )

    /** 快速校验文件头部是否符合 OpenHC `.hcp` 补丁魔数。 */
    fun hasValidHeader(bytes: ByteArray): Boolean {
        if (bytes.size <= HEADER_BYTES) return false
        for (i in MAGIC.indices) {
            if (bytes[i] != MAGIC[i]) return false
        }
        val flag = bytes[MAGIC.size]
        return flag == FLAG_PLAIN || flag == FLAG_ENCRYPTED
    }

    /** 打包一个 `.hcp` 补丁包（开发机 CLI / CI 调用）；若传入 [aesKey32]，则对内部 ZIP 做 AES-256-GCM 加密。 */
    fun pack(
        manifest: PatchArchiveManifest,
        dexFiles: Map<String, ByteArray>,
        configFiles: Map<String, String> = emptyMap(),
        resources: Map<String, ByteArray> = emptyMap(),
        aesKey32: ByteArray? = null,
    ): ByteArray {
        val zipOutBytes = ByteArrayOutputStream()
        ZipOutputStream(zipOutBytes).use { zos ->
            writeZipEntry(zos, "manifest.json", HotPatchJson.encodeArchiveManifest(manifest).toByteArray(Charsets.UTF_8))
            for ((name, bytes) in dexFiles.entries.sortedBy { it.key }) {
                val safe = normalizeRelativePath(name)
                require(safe.endsWith(".dex", ignoreCase = true)) { "dex 目录只允许 .dex 文件：$safe" }
                writeZipEntry(zos, if (safe.startsWith("dex/")) safe else "dex/$safe", bytes)
            }
            for ((name, text) in configFiles.entries.sortedBy { it.key }) {
                val safe = normalizeRelativePath(name)
                writeZipEntry(zos, if (safe.startsWith("config/")) safe else "config/$safe", text.toByteArray(Charsets.UTF_8))
            }
            for ((name, bytes) in resources.entries.sortedBy { it.key }) {
                val safe = normalizeRelativePath(name)
                require(!safe.endsWith(".so", ignoreCase = true)) { "补丁禁止携带原生 .so 库：$safe" }
                writeZipEntry(zos, if (safe.startsWith("res/")) safe else "res/$safe", bytes)
            }
        }
        val zipBytes = zipOutBytes.toByteArray()
        val body = if (aesKey32 != null) {
            HotPatchCrypto.encryptAesGcm(zipBytes, aesKey32, aad = manifest.module.toByteArray(Charsets.UTF_8))
        } else {
            zipBytes
        }
        val result = ByteArray(HEADER_BYTES + body.size)
        System.arraycopy(MAGIC, 0, result, 0, MAGIC.size)
        result[MAGIC.size] = if (aesKey32 != null) FLAG_ENCRYPTED else FLAG_PLAIN
        System.arraycopy(body, 0, result, HEADER_BYTES, body.size)
        return result
    }

    /** 在内存中校验魔数、按需 AES-256-GCM 解密并拆包 `.hcp` 补丁。 */
    fun unpackInMemory(
        archiveBytes: ByteArray,
        expectedModule: String? = null,
        aesKey32: ByteArray? = null,
    ): UnpackedPatch {
        require(hasValidHeader(archiveBytes)) { "无效的 OpenHC 补丁包魔数" }
        val encrypted = archiveBytes[MAGIC.size] == FLAG_ENCRYPTED
        val payload = archiveBytes.copyOfRange(HEADER_BYTES, archiveBytes.size)
        val zipBytes = if (encrypted) {
            val key = aesKey32 ?: throw IllegalArgumentException("补丁已加密，但未提供解密密钥")
            val aad = expectedModule?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
            HotPatchCrypto.decryptAesGcm(payload, key, aad = aad)
        } else {
            payload
        }

        var manifest: PatchArchiveManifest? = null
        val dexMap = LinkedHashMap<String, ByteArray>()
        val cfgMap = LinkedHashMap<String, String>()
        val resMap = LinkedHashMap<String, ByteArray>()
        var totalBytes = 0

        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.isDirectory) {
                    zis.closeEntry()
                    continue
                }
                val name = normalizeRelativePath(entry.name)
                require(!name.endsWith(".so", ignoreCase = true)) {
                    "安全拦截：补丁包包含禁止的原生库文件 $name"
                }
                val entryBytes = readBounded(zis, MAX_UNCOMPRESSED_BYTES - totalBytes)
                totalBytes += entryBytes.size
                zis.closeEntry()

                when {
                    name == "manifest.json" -> {
                        manifest = HotPatchJson.parseArchiveManifest(String(entryBytes, Charsets.UTF_8))
                    }
                    name.startsWith("dex/") && name.endsWith(".dex", ignoreCase = true) -> {
                        dexMap[name] = entryBytes
                    }
                    name.startsWith("config/") -> {
                        cfgMap[name.removePrefix("config/")] = String(entryBytes, Charsets.UTF_8)
                    }
                    name.startsWith("res/") -> {
                        resMap[name.removePrefix("res/")] = entryBytes
                    }
                }
            }
        }
        val parsed = manifest ?: throw IllegalArgumentException("补丁包缺少 manifest.json")
        if (expectedModule != null && parsed.module != expectedModule) {
            throw IllegalArgumentException("补丁模块不匹配：期望 $expectedModule，实际 ${parsed.module}")
        }
        return UnpackedPatch(
            manifest = parsed,
            dexFiles = dexMap,
            configFiles = cfgMap,
            resources = resMap,
        )
    }

    private fun writeZipEntry(zos: ZipOutputStream, name: String, data: ByteArray) {
        val entry = ZipEntry(name).apply {
            // 固定时间戳，保证 CI 确定性可复现打包（相同输入产出相同 SHA-256）。
            time = 0L
        }
        zos.putNextEntry(entry)
        zos.write(data)
        zos.closeEntry()
    }

    private fun normalizeRelativePath(raw: String): String {
        val clean = raw.replace('\\', '/').trimStart('/')
        require(clean.isNotEmpty() && !clean.contains("..") && !clean.startsWith("/")) {
            "补丁路径非法（拦截路径穿越）：$raw"
        }
        return clean
    }

    private fun readBounded(zis: ZipInputStream, remainingLimit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var readTotal = 0
        while (true) {
            val n = zis.read(buf)
            if (n <= 0) break
            readTotal += n
            if (readTotal > remainingLimit) {
                throw IllegalArgumentException("补丁解压总大小超过上限（${MAX_UNCOMPRESSED_BYTES / (1024 * 1024)} MB）")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
