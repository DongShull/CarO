package io.github.dongshull.caro.core.session

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** 2 为融合桌面。3 为镜像、1 为智慧/经典是推断，并非官方定义。
 * 比亚迪日志 [HICAR-MIRROR]: getDesktopByPriority:[3, 2]，无历史时 setCurrentDesktop(3)。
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

    fun select(available: List<Int>, remembered: Int?): Int? =
        remembered?.takeIf { it in available && it in priority } ?: priority.firstOrNull { it in available }

    fun decide(mirror: Boolean, phone: List<Int>, remembered: Int?): Decision {
        val common = phone.filter { it in priority }.distinct()
        if (!mirror) return Decision(common, null, "经典档")
        if (phone.size < 2) return Decision(common, null, "手机列表不足两个")
        if (common.size < 2) return Decision(common, null, "交集不足两个")
        val current = select(common, remembered)
        return Decision(common, current, if (current == remembered) "记忆命中" else "按优先级选择")
    }
}
