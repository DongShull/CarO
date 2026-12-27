package org.caro.receiver.core.session

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** HiCar 桌面三态档位：经典默认不声明，融合声明 currentDesktop=2，镜像声明 currentDesktop=3。 */
enum class DesktopMode(val key: String, val label: String, val desktopId: Int?) {
    CLASSIC("classic", "经典", null),
    FUSION("fusion", "融合", 2),
    MIRROR("mirror", "镜像", 3);

    companion object {
        fun fromKey(key: String?): DesktopMode? = entries.firstOrNull { it.key == key }
    }
}

/** 1=智慧经典、2=融合桌面、3=镜像。
 * 融合档声明三种可用桌面，交集保留手机顺序。镜像沿用已验证的 [3, 2]。
 * 用户主动选择的档位为权威，禁止历史记忆把用户选择顶回。
 */
internal object DesktopNegotiation {
    private val priority = listOf(3, 2)

    fun parse(params: JsonObject?): List<Int> =
        (params?.get("supportDesktops") as? JsonArray).orEmpty().mapNotNull {
            (it as? JsonPrimitive)?.takeUnless { value -> value.isString }?.intOrNull
        }

    data class Decision(val intersection: List<Int>, val current: Int?, val reason: String) {
        fun appendTo(info: MutableMap<String, String>) {
            if (current != null) {
                info["DESKTOP_INFO_KEY"] =
                    """{"currentDesktop":$current,"allDesktop":[${intersection.joinToString(",")}]}"""
            }
        }
    }

    /** 用户目标档位 [preferred] 优先于 [remembered]，仅当未指定目标或目标不在交集内时才回退记忆与默认优先级。 */
    fun select(available: List<Int>, preferred: Int?, remembered: Int? = null): Int? =
        preferred?.takeIf { it in available && it in priority }
            ?: remembered?.takeIf { it in available && it in priority }
            ?: priority.firstOrNull { it in available }

    fun decide(mode: DesktopMode, phone: List<Int>, remembered: Int?): Decision {
        val supported = if (mode == DesktopMode.FUSION) priority + 1 else priority
        val common = if (mode == DesktopMode.MIRROR) priority.filter { it in phone }
            else phone.filter { it in supported }.distinct()
        if (mode == DesktopMode.CLASSIC) return Decision(common, null, "经典档")
        if (phone.size < 2) return Decision(common, null, "手机列表不足两个")
        if (common.size < 2) return Decision(common, null, "交集不足两个")
        val preferred = mode.desktopId
        if (preferred !in common) return Decision(common, null, "手机不支持所选桌面")
        val current = select(common, preferred, remembered)
        val reason = when {
            current == preferred && remembered != null && remembered != current ->
                "用户选择${mode.label}（覆盖记忆=$remembered）"
            current == preferred -> "用户选择${mode.label}"
            current == remembered -> "记忆回退"
            else -> "按优先级选择"
        }
        return Decision(common, current, reason)
    }
}
