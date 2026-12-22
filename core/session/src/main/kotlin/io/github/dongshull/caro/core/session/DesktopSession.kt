package io.github.dongshull.caro.core.session

import io.github.dongshull.caro.core.auth.PhoneHandshake
import io.github.dongshull.caro.core.common.identity.BluetoothAddress
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** 每次连接独立持有。协议线程协商，调度线程在投屏开始后才提交最后一次握手的选择。 */
class DesktopSession(
    val mode: DesktopMode,
    private val read: (String) -> Int?,
    private val write: (String, Int) -> Unit,
    val enableIntegration: Boolean = false,
    private val fusionOnly: Boolean = false,
    fusionDpi: Int = DEFAULT_FUSION_DPI,
) {
    companion object {
        const val DEFAULT_FUSION_DPI = 170
    }

    /** 连接级快照，仅给融合档的 carDetail 和设备信息 101 使用。 */
    val fusionDpi = fusionDpi.coerceIn(120, 640)

    @Volatile private var mac: String? = null
    /** 沿用握手取得并校验的手机地址；缺失时不能复用另一台手机的列表。 */
    val pairedPhoneAddress: String? get() = mac
    @Volatile private var pending: Int? = null
    @Volatile var integrationDeclared: Boolean = false
        private set

    val mirrorActive: Boolean get() = pending == DesktopMode.MIRROR.desktopId
    /** 手机宣告的能力、车机声明的选择与实际列表交付是三个独立信号。 */
    @Volatile var phoneLauncherSupport: Boolean? = null
        private set
    val fusionActive: Boolean get() = pending == DesktopMode.FUSION.desktopId
    val activeDesktop: Int? get() = pending

    /** 在 DeviceSessionReady 固定本次实际入口。之后从融合页进入 HiCar 不改变返回目标。 */
    val entryMode: DesktopMode by lazy {
        when {
            mode == DesktopMode.FUSION && fusionActive -> DesktopMode.FUSION
            mode == DesktopMode.MIRROR && mirrorActive -> DesktopMode.MIRROR
            else -> DesktopMode.CLASSIC
        }
    }
    @Volatile var resolution: MirrorSize? = null
        private set

    internal fun inspectDevice(device: JsonObject, trace: (String) -> Unit) {
        if (!mirrorActive) return
        val fields = device["properties"] as? JsonObject
        val size = MirrorSize.read(device, "deviceWidth", "deviceHeight")
            ?: MirrorSize.read(fields, "deviceWidth", "deviceHeight")
        if (size != null) resolution = size
        trace("546 设备信息 101 手机分辨率=$size")
    }

    fun onPhoneAddress(address: String) {
        mac = runCatching { BluetoothAddress.format(BluetoothAddress.parse(address)) }.getOrNull()
            ?.takeUnless { it == BluetoothAddress.UNAVAILABLE || it == "00:00:00:00:00:00" }
    }

    internal fun declare(phone: PhoneHandshake, info: MutableMap<String, String>, trace: (String) -> Unit) {
        val params = phone.data["deviceParams"] as? JsonObject
        phoneLauncherSupport = (phone.data["_launcher"] as? JsonPrimitive)?.booleanOrNull
            ?: (phone.envelope["_launcher"] as? JsonPrimitive)?.booleanOrNull
        val safeDataKeys = phone.data.keys - "deviceId"
        val safeOuterKeys = phone.envelope.keys - "data"
        trace(
            "桌面 raw deviceParams=${params?.let { JsonObject(it - "deviceId") }} " +
                "oper1._launcher(outer=${phone.envelope["_launcher"] ?: "无"},data=${phone.data["_launcher"] ?: "无"}) " +
                "custom_ability(outer=${phone.envelope["custom_ability"] ?: "无"},data=${phone.data["custom_ability"] ?: "无"}) " +
                "outerKeys=$safeOuterKeys dataKeys=$safeDataKeys",
        )
        // 单桌面不运行多桌面回调，CarInfo 保留空 DESKTOP_INFO_KEY。
        if (mode == DesktopMode.FUSION && enableIntegration && fusionOnly) {
            val list = DesktopNegotiation.parse(params)
            val supported = phoneLauncherSupport == true && (list.isEmpty() || mode.desktopId in list)
            pending = mode.desktopId.takeIf { supported }
            integrationDeclared = supported
            if (supported) {
                info["DESKTOP_INFO_KEY"] = ""
            }
            // 三档无条件常发 ENABLE_INTEGRATION="true"（照原厂写死）。
            info["ENABLE_INTEGRATION"] = "true"
            trace("桌面 translated mode=fusion phoneList=$list 单桌面=true current=$pending enableIntegration=$supported ENABLE_INTEGRATION=true")
            return
        }
        val address = mac
        val remembered = if (mode != DesktopMode.CLASSIC && address != null) read(address) else null
        trace("桌面记忆 read mac=$address mode=${mode.key}(${mode.label}) remembered=$remembered enableIntegration=$enableIntegration")
        val list = DesktopNegotiation.parse(params)
        val decision = DesktopNegotiation.decide(mode, list, remembered)
        pending = decision.current
        resolution = MirrorSize.read(phone.data, "deviceWidth", "deviceHeight")
            ?: MirrorSize.read(params, "deviceWidth", "deviceHeight")
        if (mirrorActive) trace("546 握手手机分辨率=$resolution")
        decision.appendTo(info)
        integrationDeclared = fusionActive && enableIntegration
        // 三档（经典/镜像/融合）无条件常发 ENABLE_INTEGRATION="true"（照原厂写死），不改变经典/镜像 DESKTOP_INFO_KEY 协商。
        info["ENABLE_INTEGRATION"] = "true"
        val hasDesktopKey = "DESKTOP_INFO_KEY" in info
        val integrationRaw = info["ENABLE_INTEGRATION"]
        trace(
            "桌面 translated mode=${mode.key} phoneList=$list 交集=${decision.intersection} " +
                "current=$pending 声明=${pending != null} enableIntegration=$integrationDeclared " +
                "两键核验(DESKTOP_INFO_KEY=$hasDesktopKey,ENABLE_INTEGRATION=${integrationRaw?.let { "\"$it\"(String)" } ?: "无"}) " +
                "原因=${decision.reason}",
        )
        trace("桌面 send oper_type=1 待封装 data=" + JsonObject(info.mapValues { JsonPrimitive(it.value) }))
    }

    fun onVideoStarted(trace: (String) -> Unit) {
        val address = mac
        val current = pending
        trace("投屏已开始（仅记录车机选择，未确认桌面，手机_launcher=$phoneLauncherSupport mode=${mode.key} current=$current integration=$integrationDeclared）")
        if (address != null && current != null && !(fusionActive && fusionOnly && enableIntegration)) {
            write(address, current)
            trace("桌面记忆 write mac=$address current=$current")
        } else {
            trace("桌面记忆跳过写入 mac=$address current=$current（缺地址或未声明）")
        }
    }
}
