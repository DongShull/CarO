package org.caro.receiver.core.session

import org.caro.receiver.core.dmsdp.IndependentArea
import org.caro.receiver.core.dmsdp.IndependentLayout
import org.caro.receiver.core.dmsdp.MirrorConfig

import org.caro.receiver.core.auth.PhoneHandshake
import org.caro.receiver.core.common.identity.BluetoothAddress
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
    private val independentLayout: IndependentLayout = IndependentLayout.STANDARD,
    private val independentArea: IndependentArea? = null,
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
    @Volatile private var phone: PhoneMirror? = null

    internal fun mirrorConfig(display: DisplaySettings): MirrorConfig? = phone?.let {
        MirrorConfig(display.width, display.height, it.width, it.height, independentLayout, independentArea)
    }

    internal fun inspectDevice(device: JsonObject, trace: (String) -> Unit) {
        if (mac == null) {
            (device["bluetoothMac"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }?.let { onPhoneAddress(it) }
        }
    }

    fun onPhoneAddress(address: String) {
        mac = runCatching { BluetoothAddress.format(BluetoothAddress.parse(address)) }.getOrNull()
            ?.takeUnless { it == BluetoothAddress.UNAVAILABLE || it == "00:00:00:00:00:00" }
    }

    internal fun declare(phone: PhoneHandshake, info: MutableMap<String, String>, trace: (String) -> Unit) {
        if (mode == DesktopMode.MIRROR) {
            this.phone = PhoneMirror.negotiate(phone.data)
            pending = mode.desktopId.takeIf { this.phone != null }
            info.remove("DESKTOP_INFO_KEY")
            if (mirrorActive) info += PhoneMirror.DESKTOP_INFO
            info["ENABLE_INTEGRATION"] = "true"
            trace("手机镜像协商成功=$mirrorActive")
            return
        }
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
        // 单桌面（未注册多桌面回调 / showDesktopSetting=false）：
        // 查证自 BYD PhoneCar SDK classes4.dex `CarInfo.setCarDetail`（对 TextUtils.isEmpty(value) 直接 return）与
        // `DesktopInfoAdapter.setDesktopInfo`：原厂绝不向线上发送空串 `"DESKTOP_INFO_KEY":""`，单桌面时该键缺席不发。
        if (mode == DesktopMode.FUSION && enableIntegration && fusionOnly) {
            val list = DesktopNegotiation.parse(params)
            val supported = phoneLauncherSupport == true && (list.isEmpty() || mode.desktopId in list)
            pending = mode.desktopId.takeIf { supported }
            integrationDeclared = supported
            info.remove("DESKTOP_INFO_KEY")
            // 三档无条件常发 ENABLE_INTEGRATION="true"（照原厂写死）。
            info["ENABLE_INTEGRATION"] = "true"
            val desktopKeySource = if (supported) "单桌面模式(fusionOnly=true)按原厂规范不发" else "单桌面模式手机不支持不发"
            trace(
                "桌面 translated mode=${mode.key} phoneList=$list 单桌面=true currentDesktop=${pending ?: "无"} " +
                    "enableIntegration=$supported DESKTOP_INFO_KEY=缺席 来源=$desktopKeySource ENABLE_INTEGRATION=true",
            )
            trace("桌面 send oper_type=1 待封装 data=" + JsonObject(info.mapValues { JsonPrimitive(it.value) }))
            return
        }
        val address = mac
        val remembered = if (mode != DesktopMode.CLASSIC && address != null) read(address) else null
        trace("桌面记忆 read mac=$address mode=${mode.key}(${mode.label}) remembered=$remembered enableIntegration=$enableIntegration")
        val list = DesktopNegotiation.parse(params)
        val decision = DesktopNegotiation.decide(mode, list, remembered)
        pending = decision.current
        decision.appendTo(info)
        integrationDeclared = fusionActive && enableIntegration
        // 三档（经典/镜像/融合）无条件常发 ENABLE_INTEGRATION="true"（照原厂写死），不改变经典/镜像 DESKTOP_INFO_KEY 协商。
        info["ENABLE_INTEGRATION"] = "true"
        val desktopKeyVal = info["DESKTOP_INFO_KEY"]
        val desktopKeySource = when {
            desktopKeyVal != null -> "多桌面协商(${decision.reason})"
            mode == DesktopMode.CLASSIC -> "经典档不发"
            else -> "协商未命中不发(${decision.reason})"
        }
        val integrationRaw = info["ENABLE_INTEGRATION"]
        trace(
            "桌面 translated mode=${mode.key} phoneList=$list 交集=${decision.intersection} " +
                "currentDesktop=${pending ?: "无"} 声明=${pending != null} enableIntegration=$integrationDeclared " +
                "DESKTOP_INFO_KEY=${desktopKeyVal ?: "缺席"} 来源=$desktopKeySource " +
                "ENABLE_INTEGRATION=${integrationRaw?.let { "\"$it\"(String)" } ?: "无"} 原因=${decision.reason}",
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
