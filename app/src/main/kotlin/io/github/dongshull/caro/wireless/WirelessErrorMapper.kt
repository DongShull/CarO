package io.github.dongshull.caro.wireless

/**
 * 全版本无线建热点 / Wi-Fi P2P 失败原因映射（0.3.52 改进 2）：
 * 将 `Location mode is not enabled`、`NEARBY_WIFI_DEVICES` 缺失、Android 13+ 受限设置 `SecurityException`、
 * 系统个人热点冲突等底层英文/系统原文统一翻译为车主可懂的中文分类与一键跳转动作。纯 JVM 可测。
 */
internal object WirelessErrorMapper {

    enum class Category {
        /** Android 8～12 系统定位总开关未打开（实锤：`Location mode is not enabled.`）。 */
        LOCATION_DISABLED,

        /** Android 13+ 缺少「附近的 Wi-Fi 设备」权限。 */
        NEARBY_WIFI_PERMISSION,

        /** 权限被系统策略或 Android 13+ 侧载「受限设置」拦截（SecurityException）。 */
        RESTRICTED_OR_SECURITY,

        /** 车机自带个人热点或已有 Wi-Fi 共享占用信道。 */
        HOTSPOT_CONFLICT,
    }

    enum class QuickAction {
        OPEN_LOCATION_SETTINGS,
        REQUEST_PERMISSIONS,
        OPEN_APP_DETAILS,
        OPEN_CARO_SETTINGS,
    }

    data class MappedError(
        val category: Category,
        val action: QuickAction,
    )

    /** 识别系统底层错误原文对应的标准化错误分类；无法归类时返回 null，交由默认通用文案处理。 */
    fun classify(detail: String?, sdkInt: Int): MappedError? {
        val raw = detail?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val lower = raw.lowercase()
        return when {
            "location mode is not enabled" in lower ||
                "location is disabled" in lower ||
                "location services" in lower ||
                "定位开关" in raw ||
                "未打开定位" in raw -> MappedError(
                category = Category.LOCATION_DISABLED,
                action = QuickAction.OPEN_LOCATION_SETTINGS,
            )

            "nearby_wifi_devices" in lower ||
                "nearby wifi" in lower -> MappedError(
                category = Category.NEARBY_WIFI_PERMISSION,
                action = QuickAction.REQUEST_PERMISSIONS,
            )

            "securityexception" in lower ||
                "permission denial" in lower ||
                "restricted" in lower ||
                "受限设置" in raw ||
                "not allowed" in lower ||
                ("requires" in lower && "permission" in lower) -> {
                if (sdkInt in 26..32 && "location" in lower) {
                    MappedError(
                        category = Category.LOCATION_DISABLED,
                        action = QuickAction.OPEN_LOCATION_SETTINGS,
                    )
                } else {
                    MappedError(
                        category = Category.RESTRICTED_OR_SECURITY,
                        action = QuickAction.OPEN_APP_DETAILS,
                    )
                }
            }

            "incompatible_mode" in lower ||
                "tethering" in lower ||
                "个人热点" in raw ||
                "already active" in lower ||
                "another app" in lower -> MappedError(
                category = Category.HOTSPOT_CONFLICT,
                action = QuickAction.OPEN_CARO_SETTINGS,
            )

            else -> null
        }
    }
}
