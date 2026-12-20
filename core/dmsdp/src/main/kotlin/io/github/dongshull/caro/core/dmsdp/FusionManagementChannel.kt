package io.github.dongshull.caro.core.dmsdp

import io.github.dongshull.caro.core.common.Base64
import io.github.dongshull.caro.core.common.MalformedMessageException
import io.github.dongshull.caro.core.common.codec.JsonCodec
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * 融合桌面专属的 `module=1 / type=17` 管理通道前置握手与端口解析（二轮探针）。
 *
 * 严格隔离在融合档（[DmsdpConfig.fusionManagement] == true），经典/镜像不启用本类，
 * 避免改变原有 type=17 行为。
 *
 * 华为 SDK 查证要点：
 * - 手机发 `type=17 cmdId="1"` 时，车机须回全：硬件信息 + `{"cmdId":"6"}` + 文件/壁纸 support +
 *   `{"cmdId":"10","isSupportBackEvent":true,"isSupportInCallEvent":true}`；
 *   缺失 `6`/`10` 时手机不开融合列表 socket、不进融合态、不发 532。
 * - 手机发 `type=17 cmdId="2"` 时，回网络信息 `{"cmdId":"2","version":"4.0","info":{"carIp":…,"phoneIp":…}}`。
 * - 手机发 `type=17 cmdId="3"` / `"4"` 时，解析融合应用列表 socket 端口并全文留痕。
 *
 * 未证实字段（硬件信息 JSON 结构、壁纸 support 确切 cmdId/键名）在代码与日志中显式标注推断，不编造事实。
 */
internal class FusionManagementChannel(
    private val config: DmsdpConfig,
) {
    private var activationRepliesSent = false
    private var networkReplied = false

    fun onManagement(
        payload: ByteArray,
        sendManagement: (ByteArray) -> Unit,
        out: DmsdpSession.Outputs,
    ) {
        val rawText = payload.decodeToString()
        val rawBase64 = Base64.encode(payload)
        val parsed = parseCommand(payload)
        val cmdId = parsed.cmdId
        val plugged = config.isDataTypePlugged(DmsdpSession.TYPE_APPS_LIST) &&
            config.isDataTypePlugged(DmsdpSession.TYPE_MANAGEMENT)

        config.traceHiCar(
            "融合 type=17 RECV cmdId=${cmdId ?: "-"} bytes=${payload.size} plug=$plugged " +
                "raw=$rawText base64=$rawBase64",
        )

        when (cmdId) {
            "1" -> {
                if (!plugged) {
                    config.traceHiCar("融合 type=17 cmdId=1 应答已阻断（规范页 528/17 插头拔出）")
                } else if (!activationRepliesSent) {
                    activationRepliesSent = true
                    sendActivationReplies(sendManagement)
                } else {
                    config.traceHiCar("融合 type=17 再次收到 cmdId=1（本会话已完成前置回包，不重复发）")
                }
                out.event(DmsdpEvent.FusionManagementMessage(cmdId, rawText, rawBase64))
            }

            "2" -> {
                if (!plugged) {
                    config.traceHiCar("融合 type=17 cmdId=2 应答已阻断（规范页 528/17 插头拔出）")
                } else if (!networkReplied) {
                    networkReplied = true
                    val reply = buildNetworkInfoReply()
                    config.traceHiCar("融合 type=17 TX cmdId=2 网络信息 payload=$reply")
                    sendManagement(reply.encodeToByteArray())
                } else {
                    config.traceHiCar("融合 type=17 再次收到 cmdId=2（本会话已回网络信息，不重复发）")
                }
                out.event(DmsdpEvent.FusionManagementMessage(cmdId, rawText, rawBase64))
            }

            "3", "4" -> {
                val port = extractPort(parsed.json)
                config.traceHiCar(
                    "融合 type=17 RECV 列表 socket 端口通告 cmdId=$cmdId port=${port ?: "未解析"} " +
                        "keys=${parsed.json?.keys ?: emptySet<String>()} raw=$rawText",
                )
                out.event(DmsdpEvent.FusionSocketPortAnnounced(cmdId, port, rawText, rawBase64))
            }

            else -> {
                out.event(DmsdpEvent.FusionManagementMessage(cmdId, rawText, rawBase64))
            }
        }
    }

    private fun sendActivationReplies(sendManagement: (ByteArray) -> Unit) {
        val hardwareInfo = buildHardwareInfoReply()
        val cmd6 = """{"cmdId":"6"}"""
        val fileSupport = """{"cmdId":"9"}"""
        val cmd10 = """{"cmdId":"10","isSupportBackEvent":true,"isSupportInCallEvent":true}"""

        config.traceHiCar("融合 type=17 TX[1/4] 硬件信息(字段为推断待实车核实) payload=$hardwareInfo")
        sendManagement(hardwareInfo.encodeToByteArray())

        config.traceHiCar("融合 type=17 TX[2/4] 融合能力确认 cmdId=6 payload=$cmd6")
        sendManagement(cmd6.encodeToByteArray())

        config.traceHiCar("融合 type=17 TX[3/4] 文件支持 cmdId=9（壁纸 support 确切 cmdId/字段未证实，暂不臆造独立 cmdId） payload=$fileSupport")
        sendManagement(fileSupport.encodeToByteArray())

        config.traceHiCar("融合 type=17 TX[4/4] 返回/通话事件能力 cmdId=10 payload=$cmd10")
        sendManagement(cmd10.encodeToByteArray())
    }

    /** 推断形态：沿用 type=17 JSON + version + info 结构回传车机屏幕/车型/IP 基础硬件信息，日志显式标注推断。 */
    private fun buildHardwareInfoReply(): String {
        val json = buildJsonObject {
            put("cmdId", "1")
            put("version", MANAGEMENT_VERSION)
            put("info", buildJsonObject {
                config.display?.let { d ->
                    put("width", d.width)
                    put("height", d.height)
                    put("dpi", d.dpi)
                    put("density", d.density)
                }
                put("modelId", config.host.fullModel)
                put("carBrand", config.host.brand)
                put("carIp", config.localIp)
                put("phoneIp", config.phoneIp)
            })
        }
        return JsonCodec.encodeToUtf8(json).decodeToString()
    }

    private fun buildNetworkInfoReply(): String {
        val json = buildJsonObject {
            put("cmdId", "2")
            put("version", NETWORK_INFO_VERSION)
            put("info", buildJsonObject {
                put("carIp", config.localIp)
                put("phoneIp", config.phoneIp)
            })
        }
        return JsonCodec.encodeToUtf8(json).decodeToString()
    }

    internal data class ParsedCommand(val cmdId: String?, val json: JsonObject?)

    companion object {
        private const val MANAGEMENT_VERSION = "2.0"
        private const val NETWORK_INFO_VERSION = "4.0"
        private val PORT_KEYS = listOf("port", "serverPort", "socketPort", "dataPort", "controlPort", "Port")

        internal fun parseCommand(payload: ByteArray): ParsedCommand {
            if (payload.size == 1) {
                val c = payload[0].toInt().toChar()
                if (c in '0'..'9') return ParsedCommand(c.toString(), null)
            }
            val text = payload.decodeToString().trim()
            if (text.length in 1..2 && text.all { it in '0'..'9' }) {
                return ParsedCommand(text, null)
            }
            val obj = try {
                JsonCodec.parseObject(text, "融合 type=17 管理消息")
            } catch (_: MalformedMessageException) {
                return ParsedCommand(null, null)
            }
            val cmdPrim = obj["cmdId"] as? JsonPrimitive ?: return ParsedCommand(null, obj)
            val cmd = when {
                cmdPrim.isString -> cmdPrim.content.trim().takeIf { it.isNotEmpty() }
                else -> cmdPrim.longOrNull?.toString()
            }
            return ParsedCommand(cmd, obj)
        }

        internal fun extractPort(json: JsonObject?): Int? {
            if (json == null) return null
            for (key in PORT_KEYS) {
                parseValidPort(json[key])?.let { return it }
            }
            val nested = json["info"] as? JsonObject ?: json["data"] as? JsonObject
            if (nested != null) {
                for (key in PORT_KEYS) {
                    parseValidPort(nested[key])?.let { return it }
                }
            }
            return null
        }

        private fun parseValidPort(element: JsonElement?): Int? {
            val prim = element as? JsonPrimitive ?: return null
            val value = if (prim.isString) prim.content.trim().toIntOrNull() else prim.intOrNull
            return value?.takeIf { it in 1..0xFFFF }
        }
    }
}
