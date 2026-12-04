package io.github.gcbond.openhc.tools.hotpatch

import io.github.gcbond.openhc.core.hotpatch.GrayConfig
import io.github.gcbond.openhc.core.hotpatch.HotPatchArchive
import io.github.gcbond.openhc.core.hotpatch.HotPatchCatalog
import io.github.gcbond.openhc.core.hotpatch.HotPatchCrypto
import io.github.gcbond.openhc.core.hotpatch.HotPatchDelta
import io.github.gcbond.openhc.core.hotpatch.HotPatchJson
import io.github.gcbond.openhc.core.hotpatch.HotPatchManifest
import io.github.gcbond.openhc.core.hotpatch.PatchArchiveManifest
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.system.exitProcess

/**
 * OpenHC 热更补丁命令行工具（供 GitHub Actions 流水线与开发机离线签名共用）：
 * - `keygen`：生成全新 Ed25519 公私钥对（Base64 输出，用于配置 Secrets 与壳内置公钥）；
 * - `pack`：将编译好的 `.dex` 与可选 `config/` 目录 JSON 打包为 `.hcp`（可选 AES-256-GCM 加密），并用 Ed25519 私钥签发单模块元数据 JSON；
 * - `diff`：对比旧版 `.hcp` 与新版 `.hcp`，生成 `.hcd` 二进制差分包并计算 SHA-256；
 * - `catalog`：将多个单模块元数据汇总生成 `patches-catalog.json`；
 * - `verify`：离线校验 `.hcp` 哈希 + Ed25519 签名 + 内存拆包（确保不含 `.so` 与路径穿越）。
 */
fun main(args: Array<String>) {
    if (args.isEmpty()) {
        usage()
        exitProcess(1)
    }
    val cmd = args[0]
    val opts = parseArgs(args.drop(1))
    when (cmd) {
        "keygen" -> cmdKeygen()
        "pubkey" -> cmdPubkey(opts)
        "pack" -> cmdPack(opts)
        "diff" -> cmdDiff(opts)
        "catalog" -> cmdCatalog(opts)
        "verify" -> cmdVerify(opts)
        else -> {
            System.err.println("未知命令：$cmd")
            usage()
            exitProcess(1)
        }
    }
}

private fun cmdKeygen() {
    val kp = HotPatchCrypto.generateEd25519KeyPair()
    println("HOTPATCH_ED25519_PRIV_B64=${kp.privateKeyBase64}")
    println("HOTPATCH_ED25519_PUB_B64=${kp.publicKeyBase64}")
}

private fun cmdPubkey(opts: Map<String, String>) {
    val privB64 = opts["priv-key-b64"] ?: System.getenv("HOTPATCH_ED25519_PRIV_B64")
        ?: throw IllegalArgumentException("缺少 --priv-key-b64 或环境变量 HOTPATCH_ED25519_PRIV_B64")
    val pub = HotPatchCrypto.publicKeyFromPrivate(HotPatchCrypto.decodeBase64(privB64.trim()))
    println(HotPatchCrypto.encodeBase64(pub))
}

private fun cmdPack(opts: Map<String, String>) {
    val module = req(opts, "module")
    val patchId = opts["patch-id"] ?: "$module-v${req(opts, "version")}"
    val version = req(opts, "version").toInt()
    val protoVersion = (opts["proto-version"] ?: "1").toInt()
    val shellMin = (opts["shell-min"] ?: "300").toInt()
    val shellMaxProto = (opts["shell-max-proto"] ?: protoVersion.toString()).toInt()
    val dexDir = File(req(opts, "dex-dir"))
    val outFile = File(req(opts, "out"))
    val metaOut = opts["meta-out"]?.let(::File)
    val providers = opts["providers"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
    val summary = opts["summary"].orEmpty()
    val keyId = opts["key-id"] ?: "k2026a"
    val privB64 = opts["priv-key-b64"] ?: System.getenv("HOTPATCH_ED25519_PRIV_B64")
    val shellSecret = opts["aes-secret"] ?: System.getenv("HOTPATCH_AES_SECRET")
    val salt = opts["salt"] ?: "v$version"

    val dexFiles = LinkedHashMap<String, ByteArray>()
    val foundDex = dexDir.listFiles()?.filter { it.isFile && it.name.endsWith(".dex", ignoreCase = true) }?.sortedBy { it.name }.orEmpty()
    require(foundDex.isNotEmpty()) { "在 ${dexDir.absolutePath} 中未找到任何 .dex 文件" }
    for (f in foundDex) dexFiles[f.name] = f.readBytes()

    val configFiles = LinkedHashMap<String, String>()
    opts["config-dir"]?.let(::File)?.takeIf { it.isDirectory }?.listFiles()
        ?.filter { it.isFile && it.name.endsWith(".json", ignoreCase = true) }
        ?.sortedBy { it.name }
        ?.forEach { configFiles[it.name] = it.readText(Charsets.UTF_8) }

    val archiveManifest = PatchArchiveManifest(
        module = module,
        patchVersion = version,
        moduleProtoVersion = protoVersion,
        shellMinVersion = shellMin,
        entryProviders = providers,
        summary = summary,
    )
    val encrypted = !shellSecret.isNullOrBlank()
    val aesKey = if (encrypted) HotPatchCrypto.deriveAesKey(shellSecret!!.toByteArray(Charsets.UTF_8), salt) else null
    val archiveBytes = HotPatchArchive.pack(
        manifest = archiveManifest,
        dexFiles = dexFiles,
        configFiles = configFiles,
        aesKey32 = aesKey,
    )
    outFile.parentFile?.mkdirs()
    outFile.writeBytes(archiveBytes)
    val sha256 = HotPatchCrypto.sha256Hex(archiveBytes)

    var manifest = HotPatchManifest(
        patchId = patchId,
        module = module,
        channel = opts["channel"] ?: "stable",
        patchVersion = version,
        patchType = HotPatchManifest.PATCH_TYPE_FULL,
        deltaBase = opts["delta-base"]?.toIntOrNull(),
        sha256 = sha256,
        sig = "",
        keyId = keyId,
        shellMinVersion = shellMin,
        shellMaxModuleProto = shellMaxProto,
        moduleProtoVersion = protoVersion,
        breakCache = "v$version",
        grayConfig = opts["gray-percent"]?.toIntOrNull()?.let { pct ->
            GrayConfig(
                enableGray = pct < 100,
                percent = pct.coerceIn(0, 100),
                whiteListBoard = opts["gray-boards"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty(),
            )
        },
        downloadUrl = opts["download-url"].orEmpty(),
        giteeUrl = opts["gitee-url"]?.takeIf { it.isNotBlank() },
        deltaDownloadUrl = opts["delta-download-url"]?.takeIf { it.isNotBlank() },
        deltaGiteeUrl = opts["delta-gitee-url"]?.takeIf { it.isNotBlank() },
        deltaSha256 = opts["delta-sha256"]?.takeIf { it.isNotBlank() },
        fileSizeBytes = archiveBytes.size.toLong(),
        encrypted = encrypted,
        encryptionSalt = if (encrypted) salt else null,
        summary = summary,
    )

    if (!privB64.isNullOrBlank()) {
        val privBytes = HotPatchCrypto.decodeBase64(privB64.trim())
        val sig = HotPatchCrypto.signManifest(manifest, privBytes)
        manifest = manifest.copy(sig = sig)
    }

    if (metaOut != null) {
        metaOut.parentFile?.mkdirs()
        metaOut.writeText(HotPatchJson.encodeManifest(manifest) + "\n", Charsets.UTF_8)
    }
    println("已生成补丁：${outFile.name}（${archiveBytes.size} 字节，SHA-256=$sha256，已签名=${manifest.sig.isNotEmpty()}，加密=$encrypted）")
}

private fun cmdDiff(opts: Map<String, String>) {
    val base = File(req(opts, "base")).readBytes()
    val target = File(req(opts, "target")).readBytes()
    val out = File(req(opts, "out"))
    val delta = HotPatchDelta.createDelta(base, target)
    // 立刻原地验证合并结果字节一致
    val verified = HotPatchDelta.applyDelta(base, delta)
    require(verified.contentEquals(target)) { "差分自检失败：合并结果与目标文件不一致" }
    out.parentFile?.mkdirs()
    out.writeBytes(delta)
    println("已生成差分包：${out.name}（${delta.size} 字节，原包 ${target.size} 字节，SHA-256=${HotPatchCrypto.sha256Hex(delta)}）")
}

private fun cmdCatalog(opts: Map<String, String>) {
    val metaFiles = req(opts, "metas").split(',').map { File(it.trim()) }.filter { it.isFile }
    val out = File(req(opts, "out"))
    val baseCatalog = opts["base-catalog"]?.let(::File)?.takeIf { it.isFile }?.let { file ->
        runCatching { HotPatchJson.parseCatalog(file.readText(Charsets.UTF_8)) }.getOrNull()
    }
    val byModule = LinkedHashMap<String, HotPatchManifest>()
    if (baseCatalog != null) {
        for (existing in baseCatalog.patches) {
            val prev = byModule[existing.module]
            if (prev == null || existing.patchVersion > prev.patchVersion) {
                byModule[existing.module] = existing
            }
        }
    }
    for (file in metaFiles) {
        val manifest = HotPatchJson.parseManifest(file.readText(Charsets.UTF_8))
        byModule[manifest.module] = manifest
    }
    val moduleOrder = mapOf("ui" to 0, "hicar" to 1, "carplay" to 2, "carlink" to 3)
    val patches = byModule.values.sortedWith(compareBy<HotPatchManifest>({ moduleOrder[it.module.lowercase()] ?: 10 }, { it.module }))
    val disabled = opts["disabled-modules"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
        ?: baseCatalog?.disabledModules.orEmpty()
    val revoked = opts["revoked-keys"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
        ?: baseCatalog?.revokedKeys.orEmpty()
    val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    val catalog = HotPatchCatalog(
        schemaVersion = 1,
        generatedAt = fmt.format(Date()),
        patches = patches,
        disabledModules = disabled,
        revokedKeys = revoked,
    )
    out.parentFile?.mkdirs()
    out.writeText(HotPatchJson.encodeCatalog(catalog), Charsets.UTF_8)
    val preserved = if (baseCatalog != null) "（合并线上既有模块清单）" else ""
    println("已生成清单：${out.absolutePath}（共 ${patches.size} 个模块补丁$preserved）")
}

private fun cmdVerify(opts: Map<String, String>) {
    val patchFile = File(req(opts, "patch"))
    val metaFile = File(req(opts, "meta"))
    val pubB64 = req(opts, "pub-key-b64")
    val manifest = HotPatchJson.parseManifest(metaFile.readText(Charsets.UTF_8))
    val bytes = patchFile.readBytes()
    val actualSha = HotPatchCrypto.sha256Hex(bytes)
    require(actualSha.equals(manifest.sha256, ignoreCase = true)) {
        "SHA-256 不匹配：期望 ${manifest.sha256}，实际 $actualSha"
    }
    val pubBytes = HotPatchCrypto.decodeBase64(pubB64.trim())
    val vr = HotPatchCrypto.verifyManifestSignature(manifest, mapOf(manifest.keyId to pubBytes))
    require(vr is HotPatchCrypto.VerifyResult.Valid) {
        "Ed25519 验签失败：${(vr as HotPatchCrypto.VerifyResult.Invalid).reason}"
    }
    val aesKey = if (manifest.encrypted) {
        val secret = req(opts, "aes-secret")
        HotPatchCrypto.deriveAesKey(secret.toByteArray(Charsets.UTF_8), manifest.encryptionSalt.orEmpty())
    } else {
        null
    }
    val unpacked = HotPatchArchive.unpackInMemory(bytes, expectedModule = manifest.module, aesKey32 = aesKey)
    println("校验通过：module=${unpacked.manifest.module} v${unpacked.manifest.patchVersion} dex=${unpacked.dexFiles.keys} providers=${unpacked.manifest.entryProviders}")
}

private fun parseArgs(args: List<String>): Map<String, String> {
    val map = LinkedHashMap<String, String>()
    var i = 0
    while (i < args.size) {
        val k = args[i]
        if (k.startsWith("--") && i + 1 < args.size) {
            map[k.removePrefix("--")] = args[i + 1]
            i += 2
        } else {
            i++
        }
    }
    return map
}

private fun req(opts: Map<String, String>, key: String): String =
    opts[key]?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("缺少必填参数 --$key")

private fun usage() {
    println(
        """
        OpenHC HotPatch CLI:
          keygen
          pubkey [--priv-key-b64 <b64>]
          pack --module <id> --version <int> --dex-dir <dir> --out <file.hcp> [--meta-out <meta.json>] [--providers <cls1,cls2>] [--key-id <id>] [--priv-key-b64 <b64>] [--download-url <url>] [--gitee-url <url>] [--summary <text>]
          diff --base <old.hcp> --target <new.hcp> --out <patch.hcd>
          catalog --metas <m1.json,m2.json> --out <patches-catalog.json>
          verify --patch <file.hcp> --meta <meta.json> --pub-key-b64 <b64>
        """.trimIndent(),
    )
}
