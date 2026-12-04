package io.github.gcbond.openhc.core.hotpatch

import io.github.gcbond.openhc.core.common.MalformedMessageException
import io.github.gcbond.openhc.core.common.codec.JsonCodec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/**
 * 模块依赖声明（例：比亚迪车型适配模块依赖 `carplay` 最低版本 330）。
 */
data class ModuleDependency(
    val module: String,
    val minVersion: Int,
) {
    override fun hashCode(): Int = 31 * module.hashCode() + minVersion
}

/**
 * 灰度推送配置：支持按车型 Board 白名单与设备指纹百分比放量。
 */
data class GrayConfig(
    val enableGray: Boolean = false,
    val percent: Int = 100,
    val whiteListBoard: List<String> = emptyList(),
) {
    override fun hashCode(): Int {
        var r = if (enableGray) 1231 else 1237
        r = 31 * r + percent
        r = 31 * r + whiteListBoard.hashCode()
        return r
    }
}

/**
 * 远端补丁元数据（对应方案附录 A，并扩展下载源与可选加密元信息）。
 */
data class HotPatchManifest(
    val patchId: String,
    val module: String,
    val channel: String = "stable",
    val patchVersion: Int,
    val patchType: String = PATCH_TYPE_FULL,
    val deltaBase: Int? = null,
    val sha256: String,
    val sig: String,
    val keyId: String,
    val shellMinVersion: Int,
    val shellMaxModuleProto: Int,
    val moduleProtoVersion: Int,
    val deps: List<ModuleDependency> = emptyList(),
    val blacklisted: Boolean = false,
    val moduleDisable: Boolean = false,
    val revokedKeys: List<String> = emptyList(),
    val breakCache: String = "",
    val grayConfig: GrayConfig? = null,
    val downloadUrl: String = "",
    val giteeUrl: String? = null,
    val deltaDownloadUrl: String? = null,
    val deltaGiteeUrl: String? = null,
    val deltaSha256: String? = null,
    val fileSizeBytes: Long = 0L,
    val encrypted: Boolean = false,
    val encryptionSalt: String? = null,
    val summary: String = "",
) {
    override fun hashCode(): Int {
        var r = patchId.hashCode()
        r = 31 * r + module.hashCode()
        r = 31 * r + channel.hashCode()
        r = 31 * r + patchVersion
        r = 31 * r + patchType.hashCode()
        r = 31 * r + (deltaBase ?: 0)
        r = 31 * r + sha256.hashCode()
        r = 31 * r + sig.hashCode()
        r = 31 * r + keyId.hashCode()
        r = 31 * r + shellMinVersion
        r = 31 * r + shellMaxModuleProto
        r = 31 * r + moduleProtoVersion
        r = 31 * r + deps.hashCode()
        r = 31 * r + if (blacklisted) 1231 else 1237
        r = 31 * r + if (moduleDisable) 1231 else 1237
        r = 31 * r + revokedKeys.hashCode()
        r = 31 * r + breakCache.hashCode()
        r = 31 * r + (grayConfig?.hashCode() ?: 0)
        r = 31 * r + downloadUrl.hashCode()
        r = 31 * r + (giteeUrl?.hashCode() ?: 0)
        r = 31 * r + (deltaDownloadUrl?.hashCode() ?: 0)
        r = 31 * r + (deltaGiteeUrl?.hashCode() ?: 0)
        r = 31 * r + (deltaSha256?.hashCode() ?: 0)
        r = 31 * r + (fileSizeBytes xor (fileSizeBytes ushr 32)).toInt()
        r = 31 * r + if (encrypted) 1231 else 1237
        r = 31 * r + (encryptionSalt?.hashCode() ?: 0)
        r = 31 * r + summary.hashCode()
        return r
    }

    companion object {
        const val PATCH_TYPE_FULL = "full"
        const val PATCH_TYPE_DELTA = "delta"
    }
}

/**
 * 远端多模块补丁总清单（`patches-catalog.json`）。
 */
data class HotPatchCatalog(
    val schemaVersion: Int = 1,
    val generatedAt: String = "",
    val patches: List<HotPatchManifest> = emptyList(),
    val disabledModules: List<String> = emptyList(),
    val revokedKeys: List<String> = emptyList(),
) {
    override fun hashCode(): Int {
        var r = schemaVersion
        r = 31 * r + generatedAt.hashCode()
        r = 31 * r + patches.hashCode()
        r = 31 * r + disabledModules.hashCode()
        r = 31 * r + revokedKeys.hashCode()
        return r
    }
}

/**
 * 补丁包内部 `manifest.json`（对应方案附录 B）。
 */
data class PatchArchiveManifest(
    val module: String,
    val patchVersion: Int,
    val moduleProtoVersion: Int,
    val shellMinVersion: Int,
    val entryProviders: List<String> = emptyList(),
    val deps: List<ModuleDependency> = emptyList(),
    val summary: String = "",
) {
    override fun hashCode(): Int {
        var r = module.hashCode()
        r = 31 * r + patchVersion
        r = 31 * r + moduleProtoVersion
        r = 31 * r + shellMinVersion
        r = 31 * r + entryProviders.hashCode()
        r = 31 * r + deps.hashCode()
        r = 31 * r + summary.hashCode()
        return r
    }
}

/**
 * 纯 JVM JSON 编解码（与 `:core:dmsdp` 同源，无需序列化编译插件，API 23 完全兼容）。
 */
object HotPatchJson {

    fun parseCatalog(jsonText: String): HotPatchCatalog {
        val root = try {
            JsonCodec.parseObject(jsonText, "热更补丁清单")
        } catch (e: MalformedMessageException) {
            throw IllegalArgumentException("热更清单 JSON 格式非法：${e.message}", e)
        }
        val patches = (root["patches"] as? JsonArray).orEmpty().mapNotNull { elem ->
            (elem as? JsonObject)?.let(::parseManifestObject)
        }
        return HotPatchCatalog(
            schemaVersion = intOf(root, "schemaVersion") ?: 1,
            generatedAt = strOf(root, "generatedAt").orEmpty(),
            patches = patches,
            disabledModules = strListOf(root, "disabledModules"),
            revokedKeys = strListOf(root, "revokedKeys"),
        )
    }

    fun parseManifest(jsonText: String): HotPatchManifest {
        val obj = try {
            JsonCodec.parseObject(jsonText, "补丁元数据")
        } catch (e: MalformedMessageException) {
            throw IllegalArgumentException("补丁元数据 JSON 格式非法：${e.message}", e)
        }
        return parseManifestObject(obj)
    }

    fun encodeCatalog(catalog: HotPatchCatalog): String = buildString {
        append("{\n")
        append("  \"schemaVersion\": ").append(catalog.schemaVersion).append(",\n")
        append("  \"generatedAt\": ").append(quote(catalog.generatedAt)).append(",\n")
        append("  \"disabledModules\": ").append(encodeStrList(catalog.disabledModules)).append(",\n")
        append("  \"revokedKeys\": ").append(encodeStrList(catalog.revokedKeys)).append(",\n")
        append("  \"patches\": [")
        if (catalog.patches.isNotEmpty()) {
            append('\n')
            catalog.patches.forEachIndexed { idx, p ->
                append(encodeManifest(p, indent = "    "))
                if (idx < catalog.patches.lastIndex) append(',')
                append('\n')
            }
            append("  ")
        }
        append("]\n")
        append("}\n")
    }

    fun encodeManifest(m: HotPatchManifest, indent: String = ""): String = buildString {
        val p = "$indent  "
        append(indent).append("{\n")
        append(p).append("\"patchId\": ").append(quote(m.patchId)).append(",\n")
        append(p).append("\"module\": ").append(quote(m.module)).append(",\n")
        append(p).append("\"channel\": ").append(quote(m.channel)).append(",\n")
        append(p).append("\"patchVersion\": ").append(m.patchVersion).append(",\n")
        append(p).append("\"patchType\": ").append(quote(m.patchType)).append(",\n")
        if (m.deltaBase != null) append(p).append("\"deltaBase\": ").append(m.deltaBase).append(",\n")
        append(p).append("\"sha256\": ").append(quote(m.sha256)).append(",\n")
        append(p).append("\"sig\": ").append(quote(m.sig)).append(",\n")
        append(p).append("\"keyId\": ").append(quote(m.keyId)).append(",\n")
        append(p).append("\"shellMinVersion\": ").append(m.shellMinVersion).append(",\n")
        append(p).append("\"shellMaxModuleProto\": ").append(m.shellMaxModuleProto).append(",\n")
        append(p).append("\"moduleProtoVersion\": ").append(m.moduleProtoVersion).append(",\n")
        append(p).append("\"deps\": ").append(encodeDeps(m.deps)).append(",\n")
        append(p).append("\"blacklisted\": ").append(m.blacklisted).append(",\n")
        append(p).append("\"moduleDisable\": ").append(m.moduleDisable).append(",\n")
        append(p).append("\"revokedKeys\": ").append(encodeStrList(m.revokedKeys)).append(",\n")
        append(p).append("\"breakCache\": ").append(quote(m.breakCache)).append(",\n")
        m.grayConfig?.let { g ->
            append(p).append("\"grayConfig\": {")
                .append("\"enableGray\": ").append(g.enableGray)
                .append(", \"percent\": ").append(g.percent)
                .append(", \"whiteListBoard\": ").append(encodeStrList(g.whiteListBoard))
                .append("},\n")
        }
        append(p).append("\"downloadUrl\": ").append(quote(m.downloadUrl)).append(",\n")
        m.giteeUrl?.let { append(p).append("\"giteeUrl\": ").append(quote(it)).append(",\n") }
        m.deltaDownloadUrl?.let { append(p).append("\"deltaDownloadUrl\": ").append(quote(it)).append(",\n") }
        m.deltaGiteeUrl?.let { append(p).append("\"deltaGiteeUrl\": ").append(quote(it)).append(",\n") }
        m.deltaSha256?.let { append(p).append("\"deltaSha256\": ").append(quote(it)).append(",\n") }
        append(p).append("\"fileSizeBytes\": ").append(m.fileSizeBytes).append(",\n")
        append(p).append("\"encrypted\": ").append(m.encrypted).append(",\n")
        m.encryptionSalt?.let { append(p).append("\"encryptionSalt\": ").append(quote(it)).append(",\n") }
        append(p).append("\"summary\": ").append(quote(m.summary)).append('\n')
        append(indent).append('}')
    }

    fun parseArchiveManifest(jsonText: String): PatchArchiveManifest {
        val obj = try {
            JsonCodec.parseObject(jsonText, "补丁内部清单")
        } catch (e: MalformedMessageException) {
            throw IllegalArgumentException("补丁内部 manifest.json 格式非法：${e.message}", e)
        }
        val module = strOf(obj, "module")?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("补丁 manifest.json 缺少 module")
        val version = intOf(obj, "patchVersion")
            ?: throw IllegalArgumentException("补丁 manifest.json 缺少 patchVersion")
        val proto = intOf(obj, "moduleProtoVersion")
            ?: throw IllegalArgumentException("补丁 manifest.json 缺少 moduleProtoVersion")
        val minShell = intOf(obj, "shellMinVersion") ?: 1
        return PatchArchiveManifest(
            module = module,
            patchVersion = version,
            moduleProtoVersion = proto,
            shellMinVersion = minShell,
            entryProviders = strListOf(obj, "entryProviders"),
            deps = parseDeps(obj),
            summary = strOf(obj, "summary").orEmpty(),
        )
    }

    fun encodeArchiveManifest(m: PatchArchiveManifest): String = buildString {
        append("{\n")
        append("  \"module\": ").append(quote(m.module)).append(",\n")
        append("  \"patchVersion\": ").append(m.patchVersion).append(",\n")
        append("  \"moduleProtoVersion\": ").append(m.moduleProtoVersion).append(",\n")
        append("  \"shellMinVersion\": ").append(m.shellMinVersion).append(",\n")
        append("  \"entryProviders\": ").append(encodeStrList(m.entryProviders)).append(",\n")
        append("  \"deps\": ").append(encodeDeps(m.deps)).append(",\n")
        append("  \"summary\": ").append(quote(m.summary)).append('\n')
        append("}\n")
    }

    private fun parseManifestObject(obj: JsonObject): HotPatchManifest {
        val patchId = strOf(obj, "patchId")?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("补丁元数据缺少 patchId")
        val module = strOf(obj, "module")?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("补丁元数据缺少 module")
        val patchVersion = intOf(obj, "patchVersion")
            ?: throw IllegalArgumentException("补丁元数据缺少 patchVersion")
        val sha256 = strOf(obj, "sha256")?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("补丁元数据缺少 sha256")
        val grayObj = obj["grayConfig"] as? JsonObject
        val gray = grayObj?.let { g ->
            GrayConfig(
                enableGray = boolOf(g, "enableGray") ?: false,
                percent = (intOf(g, "percent") ?: 100).coerceIn(0, 100),
                whiteListBoard = strListOf(g, "whiteListBoard"),
            )
        }
        return HotPatchManifest(
            patchId = patchId,
            module = module,
            channel = strOf(obj, "channel") ?: "stable",
            patchVersion = patchVersion,
            patchType = strOf(obj, "patchType") ?: HotPatchManifest.PATCH_TYPE_FULL,
            deltaBase = intOf(obj, "deltaBase"),
            sha256 = sha256.lowercase(),
            sig = strOf(obj, "sig").orEmpty(),
            keyId = strOf(obj, "keyId").orEmpty(),
            shellMinVersion = intOf(obj, "shellMinVersion") ?: 1,
            shellMaxModuleProto = intOf(obj, "shellMaxModuleProto") ?: 1,
            moduleProtoVersion = intOf(obj, "moduleProtoVersion") ?: 1,
            deps = parseDeps(obj),
            blacklisted = boolOf(obj, "blacklisted") ?: false,
            moduleDisable = boolOf(obj, "moduleDisable") ?: false,
            revokedKeys = strListOf(obj, "revokedKeys"),
            breakCache = strOf(obj, "breakCache").orEmpty(),
            grayConfig = gray,
            downloadUrl = strOf(obj, "downloadUrl").orEmpty(),
            giteeUrl = strOf(obj, "giteeUrl")?.takeIf { it.isNotBlank() },
            deltaDownloadUrl = strOf(obj, "deltaDownloadUrl")?.takeIf { it.isNotBlank() },
            deltaGiteeUrl = strOf(obj, "deltaGiteeUrl")?.takeIf { it.isNotBlank() },
            deltaSha256 = strOf(obj, "deltaSha256")?.takeIf { it.isNotBlank() }?.lowercase(),
            fileSizeBytes = longOf(obj, "fileSizeBytes") ?: 0L,
            encrypted = boolOf(obj, "encrypted") ?: false,
            encryptionSalt = strOf(obj, "encryptionSalt")?.takeIf { it.isNotBlank() },
            summary = strOf(obj, "summary").orEmpty(),
        )
    }

    private fun parseDeps(obj: JsonObject): List<ModuleDependency> =
        (obj["deps"] as? JsonArray).orEmpty().mapNotNull { elem ->
            val dep = elem as? JsonObject ?: return@mapNotNull null
            val mod = strOf(dep, "module")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val min = intOf(dep, "minVersion") ?: 1
            ModuleDependency(mod, min)
        }

    private fun encodeDeps(deps: List<ModuleDependency>): String =
        deps.joinToString(prefix = "[", postfix = "]") {
            "{\"module\": ${quote(it.module)}, \"minVersion\": ${it.minVersion}}"
        }

    private fun encodeStrList(items: List<String>): String =
        items.joinToString(prefix = "[", postfix = "]") { quote(it) }

    internal fun strOf(obj: JsonObject, key: String): String? =
        (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    internal fun intOf(obj: JsonObject, key: String): Int? =
        (obj[key] as? JsonPrimitive)?.intOrNull

    internal fun longOf(obj: JsonObject, key: String): Long? =
        (obj[key] as? JsonPrimitive)?.longOrNull

    internal fun boolOf(obj: JsonObject, key: String): Boolean? =
        (obj[key] as? JsonPrimitive)?.booleanOrNull

    internal fun strListOf(obj: JsonObject, key: String): List<String> =
        (obj[key] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }

    internal fun quote(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (c in s) {
            when (c) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c.code < 0x20) {
                    sb.append("\\u")
                    val hex = c.code.toString(16).padStart(4, '0')
                    sb.append(hex)
                } else {
                    sb.append(c)
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }
}
