package io.github.gcbond.openhc.core.hotpatch

import java.util.LinkedHashMap
import java.util.LinkedHashSet
import java.util.Locale

/**
 * 热更版本兼容矩阵、灰度策略、黑名单/全局总开关与模块依赖拓扑解析（纯 JVM 逻辑）：
 * 1. **双向版本兼容**：校验 `shellVersionCode >= shellMinVersion` 且 `moduleProtoVersion <= shellMaxModuleProto`；
 * 2. **安全熔断**：全局 `moduleDisable` > 单版本 `blacklisted` > 本地看门狗崩溃黑名单；
 * 3. **禁止普通降级**：仅应急救砖（`allowDowngrade = true`）允许回退低版本；
 * 4. **灰度放量**：Board 白名单优先，否则按设备指纹哈希稳定分桶（0～99）；
 * 5. **依赖串行拉取**：拓扑排序先装被依赖模块，缺失依赖或循环依赖拒绝启用。
 */
object HotPatchPolicy {

    /** 当前壳与本机环境事实。 */
    data class ShellEnvironment(
        val shellVersionCode: Int,
        val shellMaxModuleProto: Int,
        val boardId: String,
        val deviceFingerprintHash: String,
    ) {
        override fun hashCode(): Int {
            var r = shellVersionCode
            r = 31 * r + shellMaxModuleProto
            r = 31 * r + boardId.hashCode()
            r = 31 * r + deviceFingerprintHash.hashCode()
            return r
        }
    }

    sealed class Eligibility {
        object Eligible : Eligibility()
        class Blocked(val reason: String, val requiresShellUpgrade: Boolean = false, val mustDisableLocal: Boolean = false) : Eligibility()
    }

    fun evaluate(
        manifest: HotPatchManifest,
        catalog: HotPatchCatalog,
        env: ShellEnvironment,
        currentInstalledVersion: Int,
        localFailedVersions: Set<Int> = emptySet(),
        allowDowngrade: Boolean = false,
    ): Eligibility {
        if (manifest.moduleDisable || manifest.module in catalog.disabledModules) {
            return Eligibility.Blocked("远端已通过模块总开关紧急停用 ${manifest.module}", mustDisableLocal = true)
        }
        if (manifest.blacklisted) {
            return Eligibility.Blocked("补丁版本 v${manifest.patchVersion} 已被列入远端黑名单", mustDisableLocal = currentInstalledVersion == manifest.patchVersion)
        }
        if (manifest.patchVersion in localFailedVersions) {
            return Eligibility.Blocked("补丁版本 v${manifest.patchVersion} 在本机曾连续启动失败，已被看门狗拦截")
        }
        if (env.shellVersionCode < manifest.shellMinVersion) {
            return Eligibility.Blocked(
                "需要升级主壳版本（当前 ${env.shellVersionCode}，补丁最低要求 ${manifest.shellMinVersion}）",
                requiresShellUpgrade = true,
            )
        }
        if (manifest.moduleProtoVersion > env.shellMaxModuleProto) {
            return Eligibility.Blocked(
                "补丁协议契约版本过新（补丁 v${manifest.moduleProtoVersion} > 主壳支持上限 v${env.shellMaxModuleProto}），请先升级主壳",
                requiresShellUpgrade = true,
            )
        }
        if (!allowDowngrade && currentInstalledVersion > 0 && manifest.patchVersion <= currentInstalledVersion) {
            return Eligibility.Blocked("本地已是相同或更高版本（本地 v$currentInstalledVersion，远端 v${manifest.patchVersion}）")
        }
        val gray = manifest.grayConfig
        if (gray != null && gray.enableGray && !isEligibleForGray(gray, env.boardId, env.deviceFingerprintHash)) {
            return Eligibility.Blocked("当前车机不在本次灰度推送范围内（放量 ${gray.percent}%）")
        }
        return Eligibility.Eligible
    }

    /** 判断当前车机是否命中灰度规则：白名单优先，否则按指纹稳定分桶（0..99）。 */
    fun isEligibleForGray(gray: GrayConfig, boardId: String, deviceFingerprintHash: String): Boolean {
        if (!gray.enableGray) return true
        val normalizedBoard = boardId.trim().lowercase(Locale.ROOT)
        if (normalizedBoard.isNotEmpty() && gray.whiteListBoard.any { it.trim().lowercase(Locale.ROOT) == normalizedBoard }) {
            return true
        }
        if (gray.percent <= 0) return false
        if (gray.percent >= 100) return true
        val bucket = stableBucket100(deviceFingerprintHash)
        return bucket < gray.percent
    }

    /** 确定性 0..99 分桶（避免不同进程/重启之间灰度状态来回抖动）。 */
    fun stableBucket100(seed: String): Int {
        val hash = HotPatchCrypto.sha256Hex(seed.toByteArray(Charsets.UTF_8))
        val value = ((hash.substring(0, 8).toLong(16)) and 0x7FFF_FFFFL)
        return (value % 100L).toInt()
    }

    sealed class DependencyPlan {
        class Ready(val orderedModules: List<HotPatchManifest>) : DependencyPlan()
        class Missing(val reason: String) : DependencyPlan()
    }

    /**
     * 解析目标模块及其传递依赖的串行安装顺序（被依赖模块排在前面）；
     * 若依赖缺失、版本不满足或存在循环依赖，返回 [DependencyPlan.Missing]，禁止启用当前模块防崩溃。
     */
    fun resolveInstallOrder(
        targetModule: String,
        catalog: HotPatchCatalog,
        installedVersions: Map<String, Int>,
    ): DependencyPlan {
        val latestByModule = LinkedHashMap<String, HotPatchManifest>()
        for (p in catalog.patches) {
            if (p.blacklisted || p.moduleDisable || p.module in catalog.disabledModules) continue
            val existing = latestByModule[p.module]
            if (existing == null || p.patchVersion > existing.patchVersion) {
                latestByModule[p.module] = p
            }
        }
        val visiting = LinkedHashSet<String>()
        val visited = LinkedHashSet<String>()
        val result = ArrayList<HotPatchManifest>()

        fun dfs(module: String, requiredMinVersion: Int?): String? {
            if (module in visiting) return "检测到模块循环依赖：$module"
            if (module in visited) return null
            val manifest = latestByModule[module]
            val localVer = installedVersions[module] ?: 0
            if (manifest == null) {
                if (requiredMinVersion != null && localVer >= requiredMinVersion) {
                    visited.add(module)
                    return null
                }
                return "缺少必需依赖模块：$module（最低要求 v${requiredMinVersion ?: 1}）"
            }
            if (requiredMinVersion != null && maxOf(localVer, manifest.patchVersion) < requiredMinVersion) {
                return "依赖模块 $module 版本不足（需要 v$requiredMinVersion，可用最高 v${maxOf(localVer, manifest.patchVersion)}）"
            }
            visiting.add(module)
            for (dep in manifest.deps) {
                val err = dfs(dep.module, dep.minVersion)
                if (err != null) return err
            }
            visiting.remove(module)
            visited.add(module)
            if (manifest.patchVersion > localVer || module == targetModule) {
                result.add(manifest)
            }
            return null
        }

        val err = dfs(targetModule, null)
        return if (err != null) DependencyPlan.Missing(err) else DependencyPlan.Ready(result)
    }
}
