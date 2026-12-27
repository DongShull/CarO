// Adapted from OpenHC v0.3.1 (GPL-3.0), modified for CarO on 2026-12-27.
package org.caro.receiver.core.session

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 已选手机桌面，宽高为手机上报的原始像素，供后续应答窗口尺寸使用。 */
internal class PhoneMirror(val width: Int, val height: Int) {
    init {
        require(width in PIXELS && height in PIXELS)
    }

    internal companion object {
        private val PIXELS = 1..65535

        // 桌面信息是嵌在车机信息中的 JSON 字符串。选择手机桌面 3，同时保留融合桌面 2。
        val DESKTOP_INFO = "DESKTOP_INFO_KEY" to """{"currentDesktop":3,"allDesktop":[3,2]}"""

        fun negotiate(data: JsonObject): PhoneMirror? {
            val params = data["deviceParams"] as? JsonObject
            fun field(name: String) = params?.get(name) ?: data[name]
            fun size(name: String) = (field(name) as? JsonPrimitive)?.content?.toIntOrNull()?.takeIf { it in PIXELS }

            val desktops = field("supportDesktops") as? JsonArray ?: return null
            val supported = desktops.mapNotNull { (it as? JsonPrimitive)?.content?.toIntOrNull() }
            if (3 !in supported || 2 !in supported) return null
            return PhoneMirror(size("deviceWidth") ?: return null, size("deviceHeight") ?: return null)
        }
    }
}
