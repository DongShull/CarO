package io.github.dongshull.caro.core.session

import kotlinx.serialization.json.*
import kotlin.math.roundToInt

data class MirrorSize(val width: Int, val height: Int) {
    init { require(width > 0 && height > 0) }

    fun fit(bounds: MirrorSize): MirrorSize {
        val scale = minOf(1.0, bounds.width.toDouble() / width, bounds.height.toDouble() / height)
        return MirrorSize((width * scale).roundToInt().coerceAtLeast(1), (height * scale).roundToInt().coerceAtLeast(1))
    }

    companion object {
        fun read(data: JsonObject?, w: String = "width", h: String = "height"): MirrorSize? {
            fun dimension(key: String) = (data?.get(key) as? JsonPrimitive)?.content?.toIntOrNull()?.takeIf { it > 0 }
            return MirrorSize(dimension(w) ?: return null, dimension(h) ?: return null)
        }
    }
}

data class MirrorMessage(val code: Int, val data: JsonObject?) {
    companion object {
        fun parse(raw: String): MirrorMessage {
            val body = Json.parseToJsonElement(raw).jsonObject
            val code = body.getValue("stateCode").jsonPrimitive.content.toInt()
            val nested = body["stateData"]?.jsonPrimitive?.contentOrNull
            return MirrorMessage(code, nested?.takeIf { it.isNotBlank() }?.let { Json.parseToJsonElement(it).jsonObject })
        }

        fun reply(code: Int, size: MirrorSize? = null, phone: MirrorSize? = null): String {
            val inner = size?.let {
                buildJsonObject {
                    put("width", it.width)
                    put("height", it.height)
                    if (code == 6) {
                        requireNotNull(phone)
                        put("resolutionWidth", phone.width)
                        put("resolutionHeight", phone.height)
                    }
                }.toString()
            }.orEmpty()
            return buildJsonObject {
                put("stateCode", code)
                put("stateData", inner)
            }.toString()
        }
    }
}

/** 仅在本次握手实际选中桌面 3 时使用。尺寸为显示像素，手机原始分辨率与视频画布分开。 */
class MirrorWindow(private val screen: MirrorSize, private val bounds: MirrorSize, phone: MirrorSize?) {
    var resolution = phone
        private set
    var source = phone
        private set
    var fullscreen = false
        private set
    var allowEnter = true
        private set
    var allowExit = true
        private set
    var secure = false
        private set
    var waiting = false
        private set
    val display: MirrorSize get() = if (fullscreen) screen else (source ?: screen).fit(bounds)

    fun supplyResolution(size: MirrorSize): String? {
        resolution = size
        if (source == null) source = size
        return if (waiting) receive(MirrorMessage(6, null)) else null
    }

    fun receive(message: MirrorMessage): String? {
        val code = message.code
        when (code) {
            6 -> {
                waiting = resolution == null
                if (waiting) return null
                source = resolution
                fullscreen = false
            }
            1, 3 -> {
                source = MirrorSize.read(message.data) ?: return null
                fullscreen = false
                waiting = false
            }
            2 -> {
                fullscreen = true
                waiting = false
            }
            4 -> allowEnter = false
            5 -> allowEnter = true
            8 -> allowExit = false
            9 -> allowExit = true
            11 -> (message.data?.get("show") as? JsonPrimitive)?.booleanOrNull?.let { secure = it }
        }
        return if (code in listOf(1, 2, 3, 6)) MirrorMessage.reply(code, display, resolution) else null
    }
}
