package io.github.dongshull.caro.core.dmsdp

import io.github.dongshull.caro.core.common.MalformedMessageException
import io.github.dongshull.caro.core.common.codec.JsonCodec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 设备消息 module 3 / type -1：数据开头是 EA 编码的命令号，后面是命令体。
 *
 * | 命令 | 命令体 | 处理 |
 * |---|---|---|
 * | 101 设备信息 | UTF-8 JSON 对象 | 第一次收到时回本机 101，之后只更新 |
 * | 102 服务信息 | UTF-8 JSON 对象 | 记录，不回 |
 * | 103 服务状态 | BE32 有符号动作 ‖ 服务 JSON | 不回 |
 * | 104 服务请求 | BE32 服务类型掩码 | 对掩码命中的本机服务逐条回 102 |
 * | 105 断开类型 | BE32 有符号整数 | 不回 |
 *
 * 本机 101 每条连接只发一次，避免双方互相回 101 形成回声（本地约束，不是手机规范）。
 *
 * 扬声器服务的属性 2102 由 [speakerProfile] 给出：声明 PCM 还是 AAC 要看连上的是哪台手机（见 [DmsdpConfig.Speaker]）。
 */
internal class DeviceMessageHandler(
    private val config: DmsdpConfig,
    private val speakerProfile: () -> String = { config.speaker?.audioProfile ?: "" },
) {
    private var peerDeviceId: String? = null
    private var localInfoSent = false

    /** [reply] 收到的是待发的设备记录数据（EA 命令 + 命令体，不含 `$` 头）。 */
    fun handle(data: ByteArray, reply: (ByteArray) -> Unit, emit: (DmsdpEvent) -> Unit) {
        if (data.isEmpty()) throw MalformedMessageException("设备命令为空")
        val command = Ea.decodeComplete(data, 0, "设备命令")
        val body = data.copyOfRange(command.next, data.size)
        when (command.value) {
            CMD_DEVICE_INFO -> onDeviceInfo(body, reply, emit)
            CMD_SERVICE_INFO -> {
                val service = parseService(body)
                emit(DmsdpEvent.PeerServiceInfo(service.type, service.id, service.json))
            }
            CMD_SERVICE_STATUS -> {
                if (body.size <= 4) throw MalformedMessageException("服务状态 103 缺少动作或服务 JSON")
                val action = readS32Be(body, 0)
                val service = parseService(body.copyOfRange(4, body.size))
                if (!service.json.containsKey("deviceName")) throw MalformedMessageException("服务状态 103 缺少 deviceName")
                emit(DmsdpEvent.ServiceStatusChanged(action, service.type, service.id, service.json))
            }
            CMD_SERVICE_REQUEST -> {
                if (body.size != 4) throw MalformedMessageException("服务请求 104 必须是 4 字节掩码")
                val mask = readS32Be(body, 0).toLong() and 0xFFFF_FFFFL
                val answered = ArrayList<String>()
                for (service in localServices()) {
                    if (mask and service.serviceType.toLong() != 0L) {
                        reply(command(CMD_SERVICE_INFO, serviceObject(service)))
                        answered += service.serviceId
                    }
                }
                emit(DmsdpEvent.ServicesRequested(mask, answered))
            }
            CMD_DISCONNECT_TYPE -> {
                if (body.size != 4) throw MalformedMessageException("断开类型 105 必须是 4 字节整数")
                emit(DmsdpEvent.DisconnectTypeNotified(readS32Be(body, 0)))
            }
            else -> emit(DmsdpEvent.UnsupportedDeviceCommand(MODULE_DEVICE, command.value, body))
        }
    }

    private fun onDeviceInfo(body: ByteArray, reply: (ByteArray) -> Unit, emit: (DmsdpEvent) -> Unit) {
        val device = parseObject(body, "设备信息 101")
        config.traceHiCar("101 RX payload=$device")
        val deviceId = requireIdentity(device, "deviceId")
        val deviceType = (device["deviceType"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
            ?: throw MalformedMessageException("设备信息 101 缺少整数 deviceType")
        val properties = device["properties"]
        if (properties != null && properties !is JsonObject) throw MalformedMessageException("设备信息 101 的 properties 不是对象")
        val known = peerDeviceId
        if (known != null && known != deviceId) throw MalformedMessageException("同一连接里手机的设备 ID 变了")
        peerDeviceId = deviceId
        if (!localInfoSent) {
            val local = localDeviceObject()
            val props = local["properties"] as JsonObject
            val sanitizedProps = sanitizePropertiesForLog(props)
            val omittedNotes = buildList {
                if ("1020" !in props) add("1020=absent(codecConfigureFlag=${config.codecConfigureFlag ?: "null"},SDK规则<=0不发)")
                if ("2015" !in props) add("2015=absent(无相机形态:5017=${props["5017"] ?: "absent"},cameraCustomDefine=null)")
                if ("2028" !in props) add("2028=absent(无活跃SoftAp真实配置)")
            }
            val omittedText = if (omittedNotes.isEmpty()) "" else " omitted=[${omittedNotes.joinToString(", ")}]"
            config.traceHiCar(
                "101 TX 2003=${config.host.fullModel} fusionProps=${config.fusionManagement} " +
                    "1011(DPI)=${props["1011"] ?: "absent"} properties=$sanitizedProps$omittedText " +
                    "dayNightInfo/steeringWheelPos 未声明，线协议位置待核实 fields=${local.keys}",
            )
            reply(command(CMD_DEVICE_INFO, local))
            localInfoSent = true
        }
        emit(DmsdpEvent.PeerDeviceInfo(deviceId, deviceType, device))
    }

    /** 本机设备信息 101：字段顺序与取值都是线上格式的一部分。 */
    fun localDeviceObject(): JsonObject = buildJsonObject {
        put("deviceId", config.deviceId)
        put("deviceName", config.host.deviceName)
        put("deviceType", DEVICE_TYPE_CAR)
        put("bluetoothMac", config.bluetoothMac)
        put("btName", config.host.deviceName)
        put("localIp", config.localIp)
        put("remoteIp", config.phoneIp)
        put("port", -1)
        put("businessId", BUSINESS_ID)
        put("properties", buildJsonObject {
            config.display?.let { d ->
                put("1005", d.videoWidth)
                put("1006", d.videoHeight)
                put("1012", d.width)
                put("1013", d.height)
                put("1011", d.dpi)
                put("1015", d.fps)
                put("1014", d.codec)
                if (config.fusionManagement) {
                    val bitrate = (d.bitrate ?: FUSION_DEFAULT_BITRATE_BPS)
                        .coerceIn(FUSION_MIN_BITRATE_LEGAL_BPS, FUSION_MAX_BITRATE_LEGAL_BPS)
                    val minBitrate = (bitrate / 3)
                        .coerceAtLeast(FUSION_MIN_BITRATE_LEGAL_BPS)
                        .coerceAtMost(bitrate)
                    // 1016 仅显式配置且合法（30..600）时发，未配则缺席；1020 原厂 0 永远过滤故缺席。
                    d.gop?.takeIf { it in FUSION_GOP_MIN..FUSION_GOP_MAX }?.let { put("1016", it) }
                    put("1017", bitrate)
                    // 1018/1019 为物理屏宽/高（mm），按原厂 CarInfoUtils 公式由真实屏寸计算，算不出则缺席。
                    physicalSizeMm(d.width, d.height, config.hardwareProfile.screenSize)?.let { (physW, physH) ->
                        put("1018", physW)
                        put("1019", physH)
                    }
                    // 1028=最大码率，1029=最小码率（合法均 >0，绝不填 0）。
                    put("1028", bitrate)
                    put("1029", minBitrate)
                } else {
                    d.gop?.let { put("1016", it) }
                    d.bitrate?.let { put("1017", it) }
                }
                // 1020（DISPLAY_CONFIG_FLAG_INT / codecConfigureFlag）：照原厂 DmsdpAdapter.addInitProperty 仅 >0 时发；原厂 BYD 值为 0 故缺席。
                config.codecConfigureFlag?.takeIf { it > 0 }?.let { put("1020", it) }
            }
            config.supportUsb?.let { put("5007", it) }
            config.allowMediaButton?.let { put("5042", it) }
            config.abandonAudioFocus?.let { put("5044", it) }
            val ignoreCamera = config.ignoreAndroidCamera ?: if (config.fusionManagement) true else null
            ignoreCamera?.let { put("5017", it) }
            // 2015（CAMERA_CUSTOM_ON_DEVICE）：无相机形态按原厂 HiCarCarAdapter 走 5017=true + cameraCustomDefine=null（缺席）。
            config.cameraCustomDefine?.takeIf { it.isNotEmpty() }?.let { put("2015", it) }
            // 2028（SOFT_AP_CONFIG）：仅在拿到本机真实 SoftAp 配置时发（JSON 字符串），拿不到则缺席（绝不编造 SSID/密码）。
            config.softApConfig?.takeIf { it.isNotEmpty() }?.let { put("2028", it) }
            if (config.fusionManagement) {
                put("1033", FUSION_PROP_1033)
                put("2027", FUSION_PROP_2027_CHANNELS)
                // 2023/2022 为 String(JSON) 音频能力，原厂恒发（2xxx 类型必须为 String，绝不填整数）。
                put("2023", FUSION_PROP_2023_SPEAKER_CAP)
                put("2022", FUSION_PROP_2022_MIC_CAP)
                put("1046", FUSION_PROP_1046_AUDIO)
            }
            put("2003", config.host.fullModel)
        })
    }

    /** 本机声明的服务：显示在前，扬声器其次，麦克风再次，其余按配置顺序。 */
    fun localServices(): List<DmsdpConfig.Service> {
        val list = ArrayList<DmsdpConfig.Service>()
        config.display?.let { d ->
            list += DmsdpConfig.Service(
                serviceType = DmsdpConfig.SERVICE_TYPE_DISPLAY,
                serviceId = DmsdpConfig.DISPLAY_SERVICE_ID,
                properties = buildJsonObject {
                    put("4001", d.density)
                    put("1009", d.width)
                    put("1010", d.height)
                },
            )
        }
        if (config.speaker != null) {
            list += DmsdpConfig.Service(
                serviceType = DmsdpConfig.SERVICE_TYPE_SPEAKER,
                serviceId = DmsdpConfig.SPEAKER_SERVICE_ID,
                // 键的顺序是线上格式的一部分；2102 是字符串，里面的 JSON 序列化后带转义引号。
                properties = buildJsonObject {
                    put("2005", "")
                    put("2004", "")
                    put("2003", "")
                    put("2102", speakerProfile())
                },
            )
        }
        config.mic?.let { mic ->
            list += DmsdpConfig.Service(
                serviceType = DmsdpConfig.SERVICE_TYPE_MIC,
                serviceId = DmsdpConfig.MIC_SERVICE_ID,
                // 与扬声器同样的三个空串属性；2102 只在给了能力时才挂（不挂时手机按自己的默认参数要）。
                properties = buildJsonObject {
                    put("2005", "")
                    put("2004", "")
                    put("2003", "")
                    mic.profile?.let { put("2102", it.json) }
                },
            )
        }
        list += config.additionalServices
        return list
    }

    fun serviceObject(service: DmsdpConfig.Service): JsonObject = buildJsonObject {
        put("deviceId", config.deviceId)
        put("deviceName", config.host.deviceName)
        put("serviceType", service.serviceType)
        put("serviceId", service.serviceId)
        put("properties", service.properties)
        put("status", service.status)
    }

    private class ParsedService(val type: Long, val id: String, val json: JsonObject)

    private fun parseService(body: ByteArray): ParsedService {
        val service = parseObject(body, "服务 JSON")
        requireIdentity(service, "deviceId")
        val id = requireIdentity(service, "serviceId")
        val type = (service["serviceType"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
            ?: throw MalformedMessageException("服务 JSON 缺少整数 serviceType")
        for (field in listOf("properties", "status")) {
            val value = service[field]
            if (value != null && value !is JsonObject) throw MalformedMessageException("服务 JSON 的 $field 不是对象")
        }
        return ParsedService(type, id, service)
    }

    companion object {
        const val MODULE_DEVICE = 3L
        const val MODULE_DISPLAY = 5L
        const val TYPE_DEVICE_DATA = -1
        const val CMD_DEVICE_INFO = 101
        const val CMD_SERVICE_INFO = 102
        const val CMD_SERVICE_STATUS = 103
        const val CMD_SERVICE_REQUEST = 104
        const val CMD_DISCONNECT_TYPE = 105

        /** module 5 里手机交付 HiSight 端口的命令号：`EA(101) ‖ EA(端口)`。 */
        const val CMD_DISPLAY_PORT = 101

        /** 车机在设备信息里的角色。 */
        const val DEVICE_TYPE_CAR = 4

        /** 设备信息里的业务号（不是业务 20）。 */
        const val BUSINESS_ID = 1
        private const val FUSION_DEFAULT_BITRATE_BPS = 12_000_000
        private const val FUSION_MIN_BITRATE_LEGAL_BPS = 500_000
        private const val FUSION_MAX_BITRATE_LEGAL_BPS = 20_000_000
        private const val FUSION_GOP_MIN = 30
        private const val FUSION_GOP_MAX = 600
        private const val FUSION_PROP_1033 = -30
        private const val FUSION_PROP_2027_CHANNELS = "[149, 153, 157, 161, 165]"
        private const val FUSION_PROP_2023_SPEAKER_CAP = """{"extendInfo":{"default_audio_format":"1"},"profiles":[]}"""
        private const val FUSION_PROP_2022_MIC_CAP = """{"profiles":[],"extendInfo":{"MIC":"1",}}"""
        private const val FUSION_PROP_1046_AUDIO = 20
        private const val MM_PER_INCH = 25.4

        /** 日志打印 101 properties 时对 2028（SoftApConfig，含 SSID/密码）脱敏仅记长度，其余键全量保留。 */
        internal fun sanitizePropertiesForLog(props: JsonObject): JsonObject {
            val raw2028 = props["2028"] ?: return props
            val len = (raw2028 as? JsonPrimitive)?.content?.length ?: raw2028.toString().length
            return buildJsonObject {
                for ((k, v) in props) {
                    if (k == "2028") put(k, "<redacted len=$len>") else put(k, v)
                }
            }
        }

        /** 按原厂 CarInfoUtils 公式由像素宽高与对角屏尺寸（英寸）计算物理屏宽高（mm）；算不出返回 null（对应键缺席）。 */
        internal fun physicalSizeMm(widthPx: Int, heightPx: Int, screenSizeInchText: String): Pair<Int, Int>? {
            val inches = screenSizeInchText.trim().toDoubleOrNull()?.takeIf { it > 0.0 } ?: return null
            if (widthPx <= 0 || heightPx <= 0) return null
            val diagPx = hypot(widthPx.toDouble(), heightPx.toDouble())
            if (diagPx <= 0.0) return null
            val physW = (widthPx.toDouble() / diagPx * inches * MM_PER_INCH).roundToInt()
            val physH = (heightPx.toDouble() / diagPx * inches * MM_PER_INCH).roundToInt()
            if (physW <= 0 || physH <= 0) return null
            return physW to physH
        }

        fun command(command: Int, json: JsonObject): ByteArray = Ea.encode(command) + JsonCodec.encodeToUtf8(json)

        /** 严格 UTF-8 解码后解析成 JSON 对象；报错不带 JSON 原文（手机标识、名称、地址），见 [JsonCodec]。 */
        fun parseObject(body: ByteArray, what: String): JsonObject =
            JsonCodec.parseObject(strictUtf8(body, what = what), what)

        private fun requireIdentity(json: JsonObject, field: String): String {
            val value = json[field] as? JsonPrimitive
            if (value == null || !value.isString || value.content.isEmpty()) {
                throw MalformedMessageException("JSON 缺少有效的 $field")
            }
            return value.content
        }

        /**
         * module 5 / type -1：`EA(101) ‖ EA(端口)`，必须正好用完。命令不是 101 返回 null
         * （交给调用方按未支持处理）；端口编码不对抛 [MalformedMessageException]。
         */
        fun parseDisplayPort(data: ByteArray): Int? {
            if (data.isEmpty()) throw MalformedMessageException("显示消息为空")
            val command = Ea.decodeComplete(data, 0, "显示命令")
            if (command.value != CMD_DISPLAY_PORT) return null
            val port = Ea.decodeComplete(data, command.next, "显示端口")
            if (port.next != data.size || port.value !in 1..0xFFFF) {
                throw MalformedMessageException("显示端口 EA 有多余数据或超出范围")
            }
            return port.value
        }
    }
}
