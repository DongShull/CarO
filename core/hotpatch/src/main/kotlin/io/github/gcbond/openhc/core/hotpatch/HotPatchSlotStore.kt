package io.github.gcbond.openhc.core.hotpatch

import io.github.gcbond.openhc.core.common.codec.JsonCodec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * 模块化 A/B 双槽持久化存储 + 同目录原子写入 + 启动看门狗（纯 JVM 逻辑，完整单元测试覆盖）：
 * - **A/B 双槽**（`slot_a` / `slot_b`）：新补丁永远写入非活动槽，校验通过后再原子切换激活指针；
 * - **同目录临时文件规则（阻塞级）**：临时文件始终创建在目标槽同目录下（绝不跨分区使用 `/data/local/tmp`），写完 `fsync` 后原子 `renameTo`；
 * - **目标分区空间校验**：写入前校验目标私有目录所在分区剩余空间（至少为补丁体积 2 倍 + 4MB 安全余量）；
 * - **启动看门狗**：每次加载模块前 `beginLoad` 落盘 `+1`，加载成功后 `markHealthy` 清零；连续 2 次失败自动回滚到上一稳定槽（无备份则退回壳内置版）并拉黑故障版本；
 * - **卸载重装残留修复**：`verifyAndRepair` 启动时检查指针指向的 `.hcp` 文件是否存在且 SHA-256 吻合，缺失即自动清零。
 */
class HotPatchSlotStore(
    val rootDir: File,
    private val freeSpaceProvider: (File) -> Long = { dir -> dir.usableSpace },
) {
    enum class Slot(val dirName: String) {
        A("slot_a"),
        B("slot_b"),
        ;

        fun other(): Slot = if (this == A) B else A

        companion object {
            fun parse(raw: String?): Slot? = when (raw) {
                "A", "slot_a" -> A
                "B", "slot_b" -> B
                else -> null
            }
        }
    }

    data class SlotRecord(
        val patchId: String,
        val patchVersion: Int,
        val moduleProtoVersion: Int,
        val sha256: String,
        val encrypted: Boolean,
        val encryptionSalt: String?,
        val fileName: String = PATCH_FILE_NAME,
    ) {
        override fun hashCode(): Int {
            var r = patchId.hashCode()
            r = 31 * r + patchVersion
            r = 31 * r + moduleProtoVersion
            r = 31 * r + sha256.hashCode()
            r = 31 * r + if (encrypted) 1231 else 1237
            r = 31 * r + (encryptionSalt?.hashCode() ?: 0)
            r = 31 * r + fileName.hashCode()
            return r
        }
    }

    data class ModuleState(
        val module: String,
        val activeSlot: Slot? = null,
        val slotA: SlotRecord? = null,
        val slotB: SlotRecord? = null,
        val pendingSlot: Slot? = null,
        val consecutiveLoadFailures: Int = 0,
        val failedVersions: Set<Int> = emptySet(),
        val disabledByRemote: Boolean = false,
    ) {
        val activeRecord: SlotRecord?
            get() = when (activeSlot) {
                Slot.A -> slotA
                Slot.B -> slotB
                null -> null
            }

        val backupSlot: Slot?
            get() = activeSlot?.other()?.takeIf { recordOf(it) != null }

        fun recordOf(slot: Slot): SlotRecord? = if (slot == Slot.A) slotA else slotB

        override fun hashCode(): Int {
            var r = module.hashCode()
            r = 31 * r + (activeSlot?.ordinal ?: -1)
            r = 31 * r + (slotA?.hashCode() ?: 0)
            r = 31 * r + (slotB?.hashCode() ?: 0)
            r = 31 * r + (pendingSlot?.ordinal ?: -1)
            r = 31 * r + consecutiveLoadFailures
            r = 31 * r + failedVersions.hashCode()
            r = 31 * r + if (disabledByRemote) 1231 else 1237
            return r
        }
    }

    /** 分区空间检查结果。 */
    class InsufficientSpaceException(val availableBytes: Long, val requiredBytes: Long) :
        IOException("私有存储分区剩余空间不足（剩余 ${availableBytes / 1024} KB，至少需要 ${requiredBytes / 1024} KB）")

    fun moduleDir(module: String): File {
        require(MODULE_NAME_REGEX.matches(module)) { "非法模块名：$module" }
        return File(rootDir, module)
    }

    fun slotDir(module: String, slot: Slot): File = File(moduleDir(module), slot.dirName)

    fun slotPatchFile(module: String, slot: Slot, fileName: String = PATCH_FILE_NAME): File =
        File(slotDir(module, slot), fileName)

    /** 列出所有本地有状态的模块。 */
    @Synchronized
    fun listModules(): List<ModuleState> {
        if (!rootDir.isDirectory) return emptyList()
        val dirs = rootDir.listFiles() ?: return emptyList()
        val out = ArrayList<ModuleState>()
        for (d in dirs) {
            if (d.isDirectory && MODULE_NAME_REGEX.matches(d.name)) {
                out.add(readState(d.name))
            }
        }
        return out.sortedBy { it.module }
    }

    @Synchronized
    fun readState(module: String): ModuleState {
        val stateFile = File(moduleDir(module), STATE_FILE_NAME)
        if (!stateFile.isFile) return ModuleState(module)
        return try {
            parseModuleState(module, stateFile.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            ModuleState(module)
        }
    }

    /**
     * 启动时自检与残留修复：
     * 1. 若存在 [ModuleState.pendingSlot]（上次在投屏中后台下载完、等待冷启动切换），立即校验并切换为激活槽；
     * 2. 若当前激活槽文件丢失或 SHA-256 损坏（例如卸载重装残留指针），自动切回备槽或清空回退壳内置版。
     */
    @Synchronized
    fun verifyAndRepairAll(): List<String> {
        val notes = ArrayList<String>()
        for (state0 in listModules()) {
            var state = state0
            val pending = state.pendingSlot
            if (pending != null) {
                val rec = state.recordOf(pending)
                val file = rec?.let { slotPatchFile(state.module, pending, it.fileName) }
                if (rec != null && file != null && file.isFile && HotPatchCrypto.sha256Hex(file).equals(rec.sha256, ignoreCase = true)) {
                    state = state.copy(activeSlot = pending, pendingSlot = null, consecutiveLoadFailures = 0)
                    writeState(state)
                    notes += "模块 ${state.module} 冷启动生效：已切换至 ${pending.dirName}（v${rec.patchVersion}）"
                } else {
                    state = state.copy(pendingSlot = null)
                    writeState(state)
                    notes += "模块 ${state.module} 待切换槽 ${pending.dirName} 校验失效，已取消切换"
                }
            }
            val active = state.activeSlot ?: continue
            val rec = state.recordOf(active)
            val file = rec?.let { slotPatchFile(state.module, active, it.fileName) }
            val valid = rec != null && file != null && file.isFile &&
                HotPatchCrypto.sha256Hex(file).equals(rec.sha256, ignoreCase = true)
            if (!valid) {
                val backup = state.backupSlot
                val backupRec = backup?.let { state.recordOf(it) }
                val backupFile = backupRec?.let { slotPatchFile(state.module, backup, it.fileName) }
                val backupValid = backup != null && backupRec != null && backupFile != null && backupFile.isFile &&
                    HotPatchCrypto.sha256Hex(backupFile).equals(backupRec.sha256, ignoreCase = true)
                state = if (backupValid) {
                    notes += "模块 ${state.module} 激活槽 ${active.dirName} 文件缺失或损坏，已回退到备槽 ${backup!!.dirName}"
                    state.copy(activeSlot = backup, consecutiveLoadFailures = 0)
                } else {
                    notes += "模块 ${state.module} 本地补丁文件丢失，已重置为初始内置壳状态"
                    state.copy(activeSlot = null, slotA = null, slotB = null, pendingSlot = null, consecutiveLoadFailures = 0)
                }
                writeState(state)
            }
        }
        return notes
    }

    /**
     * 将已验签通过的补丁字节原子写入**非活动槽**：
     * - 写入前检查目标分区剩余空间；
     * - 临时文件放在目标槽同目录，写完 `fsync` 后原子 `renameTo`；
     * - [activateImmediately] 为 `true` 时立刻切激活指针，为 `false`（投屏进行中互斥）时标记为 `pendingSlot`，等下次冷启动自动生效。
     */
    @Synchronized
    fun stagePatch(
        manifest: HotPatchManifest,
        patchBytes: ByteArray,
        activateImmediately: Boolean,
    ): ModuleState {
        val actualSha = HotPatchCrypto.sha256Hex(patchBytes)
        require(actualSha.equals(manifest.sha256, ignoreCase = true)) {
            "写入前 SHA-256 校验失败（期望 ${manifest.sha256}，实际 $actualSha）"
        }
        require(HotPatchArchive.hasValidHeader(patchBytes)) { "补丁文件头魔数无效" }

        val state = readState(manifest.module)
        val targetSlot = state.activeSlot?.other() ?: Slot.A
        val targetDir = slotDir(manifest.module, targetSlot)
        if (!targetDir.isDirectory && !targetDir.mkdirs()) {
            throw IOException("无法创建槽位目录：${targetDir.absolutePath}")
        }
        val requiredSpace = patchBytes.size.toLong() * 2L + SPACE_SAFETY_MARGIN_BYTES
        val available = freeSpaceProvider(targetDir)
        if (available < requiredSpace) {
            throw InsufficientSpaceException(available, requiredSpace)
        }

        val targetFile = File(targetDir, PATCH_FILE_NAME)
        writeAtomicSameDir(targetFile, patchBytes)

        val record = SlotRecord(
            patchId = manifest.patchId,
            patchVersion = manifest.patchVersion,
            moduleProtoVersion = manifest.moduleProtoVersion,
            sha256 = actualSha,
            encrypted = manifest.encrypted,
            encryptionSalt = manifest.encryptionSalt,
        )
        val withSlot = if (targetSlot == Slot.A) state.copy(slotA = record) else state.copy(slotB = record)
        val updated = if (activateImmediately) {
            withSlot.copy(
                activeSlot = targetSlot,
                pendingSlot = null,
                consecutiveLoadFailures = 0,
                disabledByRemote = false,
            )
        } else {
            withSlot.copy(
                pendingSlot = targetSlot,
                disabledByRemote = false,
            )
        }
        writeState(updated)
        return updated
    }

    /**
     * 启动看门狗第一步：尝试加载当前激活槽前调用。
     * 若上次及本次已连续 2 次崩溃（`consecutiveLoadFailures >= WATCHDOG_MAX_FAILURES`），立即自动回滚并返回 `null`（或回滚后的稳定槽）！
     */
    data class WatchdogDecision(
        val slotToLoad: Slot?,
        val record: SlotRecord?,
        val rolledBackFromVersion: Int? = null,
        val note: String? = null,
    ) {
        override fun hashCode(): Int {
            var r = slotToLoad?.ordinal ?: -1
            r = 31 * r + (record?.hashCode() ?: 0)
            r = 31 * r + (rolledBackFromVersion ?: 0)
            r = 31 * r + (note?.hashCode() ?: 0)
            return r
        }
    }

    @Synchronized
    fun beginModuleLoad(module: String): WatchdogDecision {
        var state = readState(module)
        if (state.disabledByRemote) {
            return WatchdogDecision(null, null, note = "模块 $module 已被远端总开关停用")
        }
        val active = state.activeSlot ?: return WatchdogDecision(null, null)
        val rec = state.recordOf(active) ?: return WatchdogDecision(null, null)

        if (state.consecutiveLoadFailures >= WATCHDOG_MAX_FAILURES) {
            val failedVersion = rec.patchVersion
            val failedSet = state.failedVersions + failedVersion
            val backup = state.backupSlot
            val backupRec = backup?.let { state.recordOf(it) }?.takeIf { it.patchVersion !in failedSet }
            state = if (backup != null && backupRec != null) {
                state.copy(
                    activeSlot = backup,
                    consecutiveLoadFailures = 1,
                    failedVersions = failedSet,
                )
            } else {
                state.copy(
                    activeSlot = null,
                    consecutiveLoadFailures = 0,
                    failedVersions = failedSet,
                )
            }
            writeState(state)
            val note = if (backup != null && backupRec != null) {
                "看门狗触发：模块 $module v$failedVersion 连续启动崩溃，已自动回滚到 ${backup.dirName}（v${backupRec.patchVersion}）"
            } else {
                "看门狗触发：模块 $module v$failedVersion 连续启动崩溃，无可用旧槽，已回退至壳内置基础版"
            }
            return WatchdogDecision(
                slotToLoad = state.activeSlot,
                record = state.activeRecord,
                rolledBackFromVersion = failedVersion,
                note = note,
            )
        }

        // 先落盘失败计数 +1；若加载中途发生 Native/JVM 闪退，下次冷启动即可识别并自动回滚。
        state = state.copy(consecutiveLoadFailures = state.consecutiveLoadFailures + 1)
        writeState(state)
        return WatchdogDecision(slotToLoad = active, record = rec)
    }

    /** 启动看门狗第二步：模块成功初始化并稳定运行后清零连续崩溃计数。 */
    @Synchronized
    fun markModuleHealthy(module: String) {
        val state = readState(module)
        if (state.consecutiveLoadFailures != 0) {
            writeState(state.copy(consecutiveLoadFailures = 0))
        }
    }

    /** 远端总开关或黑名单要求立刻停用本地补丁。 */
    @Synchronized
    fun setRemoteDisabled(module: String, disabled: Boolean): ModuleState {
        val updated = readState(module).copy(disabledByRemote = disabled)
        writeState(updated)
        return updated
    }

    /** 手动切换到备槽（应急回滚上一版本）；无可用备槽返回 null。 */
    @Synchronized
    fun rollbackToBackupSlot(module: String): ModuleState? {
        val state = readState(module)
        val backup = state.backupSlot ?: return null
        val rec = state.recordOf(backup) ?: return null
        val file = slotPatchFile(module, backup, rec.fileName)
        if (!file.isFile) return null
        val updated = state.copy(activeSlot = backup, pendingSlot = null, consecutiveLoadFailures = 0, disabledByRemote = false)
        writeState(updated)
        return updated
    }

    /** 应急救砖：清空全部热更模块槽位与状态，恢复纯净内置壳。 */
    @Synchronized
    fun resetAllModules() {
        deleteRecursively(rootDir)
    }

    /** 读取当前激活槽的原始 `.hcp` 字节（用于差分基线或内存拆包）。 */
    @Synchronized
    fun readActivePatchBytes(module: String): Pair<SlotRecord, ByteArray>? {
        val state = readState(module)
        val slot = state.activeSlot ?: return null
        val rec = state.recordOf(slot) ?: return null
        val file = slotPatchFile(module, slot, rec.fileName)
        if (!file.isFile) return null
        return rec to file.readBytes()
    }

    private fun writeState(state: ModuleState) {
        val dir = moduleDir(state.module)
        if (!dir.isDirectory && !dir.mkdirs()) {
            throw IOException("无法创建模块目录：${dir.absolutePath}")
        }
        val json = encodeModuleState(state).toByteArray(Charsets.UTF_8)
        writeAtomicSameDir(File(dir, STATE_FILE_NAME), json)
    }

    /** 同目录临时文件 + fsync + 原子 renameTo，断电不损坏目标文件。 */
    private fun writeAtomicSameDir(target: File, data: ByteArray) {
        val parent = target.parentFile ?: throw IOException("目标路径缺少父目录：$target")
        if (!parent.isDirectory && !parent.mkdirs()) {
            throw IOException("无法创建目录：${parent.absolutePath}")
        }
        val tmp = File(parent, ".${target.name}.tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(data)
                fos.flush()
                fos.fd.sync()
            }
            if (target.exists() && !tmp.renameTo(target)) {
                // 某些文件系统不支持直接覆盖 rename，先删旧再同目录重命名
                target.delete()
                if (!tmp.renameTo(target)) {
                    throw IOException("原子重命名失败：${tmp.name} -> ${target.name}")
                }
            } else if (!target.exists() && !tmp.renameTo(target)) {
                throw IOException("原子重命名失败：${tmp.name} -> ${target.name}")
            }
        } catch (e: IOException) {
            tmp.delete()
            throw e
        }
    }

    private fun deleteRecursively(file: File) {
        if (!file.exists()) return
        if (file.isDirectory) {
            file.listFiles()?.forEach { deleteRecursively(it) }
        }
        file.delete()
    }

    private fun encodeModuleState(s: ModuleState): String = buildString {
        append("{\n")
        append("  \"module\": ").append(HotPatchJson.quote(s.module)).append(",\n")
        s.activeSlot?.let { append("  \"activeSlot\": ").append(HotPatchJson.quote(it.name)).append(",\n") }
        s.pendingSlot?.let { append("  \"pendingSlot\": ").append(HotPatchJson.quote(it.name)).append(",\n") }
        s.slotA?.let { append("  \"slotA\": ").append(encodeSlotRecord(it)).append(",\n") }
        s.slotB?.let { append("  \"slotB\": ").append(encodeSlotRecord(it)).append(",\n") }
        append("  \"consecutiveLoadFailures\": ").append(s.consecutiveLoadFailures).append(",\n")
        append("  \"failedVersions\": ").append(s.failedVersions.sorted().joinToString(prefix = "[", postfix = "]")).append(",\n")
        append("  \"disabledByRemote\": ").append(s.disabledByRemote).append('\n')
        append("}\n")
    }

    private fun encodeSlotRecord(r: SlotRecord): String = buildString {
        append("{")
        append("\"patchId\": ").append(HotPatchJson.quote(r.patchId))
        append(", \"patchVersion\": ").append(r.patchVersion)
        append(", \"moduleProtoVersion\": ").append(r.moduleProtoVersion)
        append(", \"sha256\": ").append(HotPatchJson.quote(r.sha256))
        append(", \"encrypted\": ").append(r.encrypted)
        r.encryptionSalt?.let { append(", \"encryptionSalt\": ").append(HotPatchJson.quote(it)) }
        append(", \"fileName\": ").append(HotPatchJson.quote(r.fileName))
        append("}")
    }

    private fun parseModuleState(module: String, jsonText: String): ModuleState {
        val obj = JsonCodec.parseObject(jsonText, "模块槽位状态")
        val failed = (obj["failedVersions"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.intOrNull }.toSet()
        return ModuleState(
            module = module,
            activeSlot = Slot.parse(HotPatchJson.strOf(obj, "activeSlot")),
            slotA = (obj["slotA"] as? JsonObject)?.let(::parseSlotRecord),
            slotB = (obj["slotB"] as? JsonObject)?.let(::parseSlotRecord),
            pendingSlot = Slot.parse(HotPatchJson.strOf(obj, "pendingSlot")),
            consecutiveLoadFailures = HotPatchJson.intOf(obj, "consecutiveLoadFailures") ?: 0,
            failedVersions = failed,
            disabledByRemote = HotPatchJson.boolOf(obj, "disabledByRemote") ?: false,
        )
    }

    private fun parseSlotRecord(obj: JsonObject): SlotRecord? {
        val id = HotPatchJson.strOf(obj, "patchId") ?: return null
        val ver = HotPatchJson.intOf(obj, "patchVersion") ?: return null
        val proto = HotPatchJson.intOf(obj, "moduleProtoVersion") ?: 1
        val sha = HotPatchJson.strOf(obj, "sha256") ?: return null
        return SlotRecord(
            patchId = id,
            patchVersion = ver,
            moduleProtoVersion = proto,
            sha256 = sha,
            encrypted = HotPatchJson.boolOf(obj, "encrypted") ?: false,
            encryptionSalt = HotPatchJson.strOf(obj, "encryptionSalt"),
            fileName = HotPatchJson.strOf(obj, "fileName") ?: PATCH_FILE_NAME,
        )
    }

    companion object {
        const val PATCH_FILE_NAME = "patch.hcp"
        const val STATE_FILE_NAME = "state.json"
        const val WATCHDOG_MAX_FAILURES = 2
        const val SPACE_SAFETY_MARGIN_BYTES = 4L * 1024L * 1024L
        private val MODULE_NAME_REGEX = Regex("^[a-z][a-z0-9_-]{0,31}$")
    }
}
