package io.github.dongshull.caro.byd

/**
 * 比亚迪车机投屏期间应用避让（停用/恢复）的纯规则层，无 Android 依赖，便于单元测试直接验证：
 * - 默认仅停用车机高德地图（[AMAP_PACKAGE]）；
 * - 硬编码禁止停用比亚迪原生语音（[FORBIDDEN_BYD_VOICE]），防止「你好小迪」不可用；
 * - 校验包名字符集（杜绝 shell 注入）并解析 `pm list packages` 输出，保证幂等停用与不误改车主原状态。
 */
internal object BydAppYieldPolicy {
    const val AMAP_PACKAGE = "com.autonavi.amapauto"
    const val FORBIDDEN_BYD_VOICE = "com.byd.autovoice"

    /** 默认停用清单：仅含车机高德。 */
    val DEFAULT_PACKAGES: List<String> = listOf(AMAP_PACKAGE)

    /** 严禁停用的核心系统包（硬拦截，任何配置均不可绕过）。 */
    val FORBIDDEN_PACKAGES: Set<String> = setOf(FORBIDDEN_BYD_VOICE)

    /** 本机网络 ADB 不可用或未授权时的静默退避时长（毫秒）。 */
    const val FAILURE_BACKOFF_MS = 30_000L

    private val SAFE_PACKAGE_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")

    /** 过滤包名清单：剔除非法字符、去重、并强制排除 [FORBIDDEN_PACKAGES]。 */
    fun sanitizePackages(raw: Collection<String>): List<String> {
        val result = LinkedHashSet<String>()
        for (item in raw) {
            val pkg = item.trim()
            if (pkg.isEmpty()) continue
            if (!SAFE_PACKAGE_REGEX.matches(pkg)) continue
            if (FORBIDDEN_PACKAGES.any { it.equals(pkg, ignoreCase = true) }) continue
            result.add(pkg)
        }
        return result.toList()
    }

    /** 解析逗号/空白分隔的包名配置；为空时返回 [DEFAULT_PACKAGES]。 */
    fun parsePackageList(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return DEFAULT_PACKAGES
        val parsed = sanitizePackages(raw.split(',', ';', '\n', ' ', '\t'))
        return parsed.ifEmpty { DEFAULT_PACKAGES }
    }

    /** 判断 `pm list packages` 或 `pm list packages -d` 输出中是否包含目标包名（精确整行匹配）。 */
    fun isPackageInPmList(pmOutput: String, pkg: String): Boolean {
        val target = "package:$pkg"
        return pmOutput.lineSequence().any { it.trim() == target }
    }

    /** 退避窗口内是否应跳过后台静默 ADB 重试。 */
    fun shouldSkipDueToBackoff(nowMs: Long, nextRetryAtMs: Long): Boolean = nowMs < nextRetryAtMs

    /** 单个包在投屏认证避让阶段的纯决策结果。 */
    enum class YieldAction {
        /** 执行 `pm disable-user --user 0`。 */
        DISABLE,
        /** 车机未安装该应用，跳过。 */
        SKIP_NOT_INSTALLED,
        /** 已由 CarO 停用，幂等保持。 */
        SKIP_ALREADY_DISABLED_BY_CARO,
        /** 非 CarO 停用（车主原状态即停用），保留原状。 */
        SKIP_DISABLED_BY_USER,
    }

    /** 单个包在恢复阶段的纯决策结果。 */
    enum class RestoreAction {
        /** 执行 `pm enable`。 */
        ENABLE,
        /** 车机未安装该应用，清理记录并跳过。 */
        SKIP_NOT_INSTALLED,
        /** 自动恢复模式下，非 CarO 停用，保留车主原始状态。 */
        SKIP_NOT_DISABLED_BY_CARO,
        /** 已经处于启用状态，清理记录即可。 */
        ALREADY_ENABLED,
    }

    /** 投屏认证阶段单包决策（纯 JVM，供单测直接覆盖）。 */
    fun decideYieldAction(
        pkg: String,
        allPackagesOut: String,
        disabledPackagesOut: String,
        recordedByCaro: Set<String>,
    ): YieldAction {
        if (!isPackageInPmList(allPackagesOut, pkg)) return YieldAction.SKIP_NOT_INSTALLED
        if (isPackageInPmList(disabledPackagesOut, pkg)) {
            return if (pkg in recordedByCaro) {
                YieldAction.SKIP_ALREADY_DISABLED_BY_CARO
            } else {
                YieldAction.SKIP_DISABLED_BY_USER
            }
        }
        return YieldAction.DISABLE
    }

    /**
     * 恢复阶段单包决策（纯 JVM，供单测直接覆盖）：
     * - [explicitUserIntent] 为 `true`（车主手动点击「恢复车机高德」按钮）时，覆盖来源判定：
     *   只要该包当前处于禁用态即执行 `pm enable`，避免外源/历史停用导致反复点击无效；
     * - [explicitUserIntent] 为 `false`（投屏结束/启动自动恢复）时，仅恢复 `recordedByCaro` 中的包。
     */
    fun decideRestoreAction(
        pkg: String,
        allPackagesOut: String,
        disabledPackagesOut: String,
        recordedByCaro: Set<String>,
        explicitUserIntent: Boolean,
    ): RestoreAction {
        if (!isPackageInPmList(allPackagesOut, pkg)) return RestoreAction.SKIP_NOT_INSTALLED
        val isDisabled = isPackageInPmList(disabledPackagesOut, pkg)
        if (!explicitUserIntent && pkg !in recordedByCaro) {
            return RestoreAction.SKIP_NOT_DISABLED_BY_CARO
        }
        if (!isDisabled) {
            return RestoreAction.ALREADY_ENABLED
        }
        return RestoreAction.ENABLE
    }
}
