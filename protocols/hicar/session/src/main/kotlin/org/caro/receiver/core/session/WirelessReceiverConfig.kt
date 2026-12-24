package org.caro.receiver.core.session

import org.caro.receiver.core.auth.HiCarAuthConfig
import org.caro.receiver.core.auth.PinCodes
import org.caro.receiver.core.auth.TrustStore
import org.caro.receiver.core.common.identity.BluetoothAddress
import org.caro.receiver.core.common.identity.IdentityAssets
import org.caro.receiver.core.dmsdp.DmsdpConfig
import org.caro.receiver.core.dmsdp.ModemProbe
import org.caro.receiver.core.nearby.NearbySession
import org.caro.receiver.core.nearby.PairingQrCode
import java.security.SecureRandom
import java.util.TimeZone

/**
 * 一次无线投屏连接的本机配置。构造时就把 WiFi 阶段的配置试建一遍，参数不对立刻抛 [IllegalArgumentException]。
 */
class WirelessReceiverConfig(
    /** 身份资产（车型、品牌、名称、nearby 密钥材料、认证服务身份与外层版本）。 */
    val identity: IdentityAssets,
    /**
     * 车机经典蓝牙的公共地址 `AA:BB:CC:DD:EE:FF`，必须是真实地址：手机按二维码里的它连车机蓝牙，也用它和车型编号算
     * 「车机 ID」决定要不要输码；控制握手、认证、设备会话里的 deviceId 也由它推出，几处必须同源。
     */
    val bluetoothAddress: String,
    /** 声明给手机的显示能力。 */
    val display: DisplaySettings,
    /** 长期身份与已配对手机的存储，和有线共用同一份。 */
    val trustStore: TrustStore,
    /** 本机是否也支持 USB 连接：决定二维码的 `ability` 和认证应答里的连接能力。 */
    val supportsUsb: Boolean = true,
    /** 认证外层消息的 `version` 字段取值，默认取身份资产里的。 */
    val authEnvelopeVersion: String = identity.authEnvelopeVersion,
    /** 连接码、各层加密 IV 等的随机来源。测试里可以传确定序列。 */
    val random: SecureRandom = SecureRandom(),
    /** 墙上时间（毫秒），只用于投屏控制消息的 Date 头。 */
    val wallClock: () -> Long = { System.currentTimeMillis() },
    /** 投屏控制消息 Date 头用的时区。 */
    val timeZone: TimeZone = TimeZone.getDefault(),
    /** 固定的连接码（6 位数字）；null 表示每次会话随机生成。只在测试里指定。 */
    val pin: String? = null,
    /** 向手机声明可以接受触摸。 */
    val touchInput: Boolean = false,
    /** 向手机声明可以接受物理按键。 */
    val keyInput: Boolean = false,
    /** 向手机声明可以接受媒体键，规则与有线的 [ReceiverConfig.mediaKeyInput] 相同。 */
    val mediaKeyInput: Boolean = false,
    val timeouts: WirelessTimeouts = WirelessTimeouts(),
    /** WiFi 阶段是否声明扬声器，规则与有线的 [ReceiverConfig.audio] 相同；null（默认）不声明。 */
    val audio: AudioSettings? = null,
    /** WiFi 阶段是否声明车机麦克风，规则与有线的 [ReceiverConfig.mic] 相同；null（默认）不声明。 */
    val mic: MicSettings? = null,
    /** 是否向手机声明支持 HiCar 融合桌面（ENABLE_INTEGRATION=true），默认关。 */
    val fusionDesktop: Boolean = false,
    /** 每项 HiCar DATA TYPE 的插拔开关（true=连通，false=断开阻断发送）。 */
    val traceHiCar: (String) -> Unit = {},
    val isDataTypePlugged: (Int) -> Boolean = { true },
    val modemProbe: ModemProbe = ModemProbe.STOCK,
    /** 握手 InitialConfig 的 `isOnlyParkAllow` 声明：true="1"(仅停车可用)，false="0"(始终可用)，null=不写。 */
    val onlyParkAllow: Boolean? = null,
    /** 握手 InitialConfig 的 `DAY_NIGHT_MODE` 声明："day" / "night" / "pending" / "notsupport"；null=不写。 */
    val initialDayNightMode: String? = null,
    /** 502 熔断拔出时将 `CAR_BRAND` 声明为 `"notsupport"`。 */
    val brandDisabled: Boolean = false,
    val desktop: DesktopSession? = null,
    val hardwareProfile: DmsdpConfig.HardwareProfile = DmsdpConfig.HardwareProfile(),
    /**
     * 本次无线连接是否为用户手动触发的回连（写进认证外层信封 `is_manual_reconnect`）：
     * - true：用户手动点击回连 / 手动点开始并拨已配对手机；
     * - false：自动后台回连、蓝牙触发自动拨号、扫码配对。
     */
    val manualReconnect: Boolean = false,
) {
    /** 本机 deviceId（64 位大写十六进制），与有线同一算法。 */
    val deviceId: String

    init {
        require(BluetoothAddress.format(BluetoothAddress.parse(bluetoothAddress)) != BluetoothAddress.UNAVAILABLE) {
            "无线连接必须用车机真实的蓝牙地址"
        }
        deviceId = NearbySession.deviceId(identity.host, bluetoothAddress)
        require(authEnvelopeVersion.isNotEmpty()) { "authEnvelopeVersion 不能为空" }
        if (pin != null) require(PinCodes.isValid(pin)) { "连接码必须是 6 位数字" }
        // WiFi 阶段的配置在会话途中才建；这里先用占位地址试建一遍，把显示参数等错误提前到启动时。
        wifiPhaseConfig(ReceiverConfig.WILDCARD)
    }

    /** 二维码内容（[PairingQrCode]），字段来自身份资产、[bluetoothAddress] 和本次的连接码。 */
    fun qrCode(pinCode: String): String = PairingQrCode.build(identity.host, bluetoothAddress, pinCode, supportsUsb)

    /**
     * WiFi 阶段内嵌的有线编排器用的配置：本机地址是车机在 WiFi 上的地址。它的控制监听由 [ControlLink.wifi] 决定
     * （随机端口），这里的控制端口只为满足 [ReceiverConfig] 的取值检查，不会用到。
     */
    internal fun wifiPhaseConfig(localIp: String, softApConfig: String? = null): ReceiverConfig = ReceiverConfig(
        identity = identity,
        bluetoothAddress = bluetoothAddress,
        localIp = localIp,
        controlPort = UNUSED_CONTROL_PORT,
        display = display,
        authEnvelopeVersion = authEnvelopeVersion,
        trustStore = trustStore,
        controlBindHost = localIp,
        controlLocalFilter = false,
        random = random,
        wallClock = wallClock,
        timeZone = timeZone,
        touchInput = touchInput,
        keyInput = keyInput,
        mediaKeyInput = mediaKeyInput,
        audio = audio,
        mic = mic,
        traceHiCar = traceHiCar,
        modemProbe = modemProbe,
        isDataTypePlugged = isDataTypePlugged,
        onlyParkAllow = onlyParkAllow,
        initialDayNightMode = initialDayNightMode,
        brandDisabled = brandDisabled,
        fusionDesktop = fusionDesktop,
        desktop = desktop,
        hardwareProfile = hardwareProfile,
        supportsUsb = supportsUsb,
        softApConfig = softApConfig,
    )

    internal fun authConfig(pinCode: String): HiCarAuthConfig = HiCarAuthConfig(
        service = identity.authService,
        selfAuthId = deviceId,
        envelopeVersion = authEnvelopeVersion,
        pin = pinCode,
        usbConnection = false,
        // 按 BYD PhoneCar SDK NearbyConnectControl.getSendData：三档均发外层信封键，is_manual_reconnect 如实区分手动/自动回连。
        fusionEnvelopeFields = true,
        isManualReconnect = manualReconnect,
        traceEnvelope = traceHiCar,
    )

    /**
     * 认证握手应答里回给手机的车机信息：连接能力（经典/镜像按 supportsUsb 发 1/3；融合无线按原厂发 "1"）、
     * 完整车型编号、品牌，以及按 HiCar InitialConfig 规范声明的行车娱乐限制（`isOnlyParkAllow`）与初始深浅模式（`DAY_NIGHT_MODE`）。
     * 三档（经典/镜像/融合）统一补齐 `isSupportRoundCorner="1"`、10 个显示参数键（与 101 properties 同源同值）与
     * `ENABLE_INTEGRATION="true"`（不改变经典/镜像桌面协商与 DESKTOP_INFO_KEY 逻辑）。
     */
    internal fun authDeviceInfo(phone: org.caro.receiver.core.auth.PhoneHandshake? = null): Map<String, String> {
        val isFusion = desktop?.mode == DesktopMode.FUSION
        val ability = when {
            isFusion -> CONNECT_ABILITY_WIRELESS
            supportsUsb -> CONNECT_ABILITY_BOTH
            else -> CONNECT_ABILITY_WIRELESS
        }
        val dmsdpDisplay = wifiPhaseConfig(ReceiverConfig.WILDCARD).dmsdpDisplay()
        return linkedMapOf(
            "CONNECT_ABILITY_KEY" to ability,
            "CAR_MODE_ID" to identity.host.fullModel,
            "CAR_BRAND" to if (brandDisabled) ReceiverConfig.BRAND_NOT_SUPPORT else identity.host.brand,
        ).apply {
            onlyParkAllow?.let { put("isOnlyParkAllow", if (it) "1" else "0") }
            initialDayNightMode?.let { put("DAY_NIGHT_MODE", it) }
            ReceiverConfig.appendCarDetailKeys(this, dmsdpDisplay)
            if (phone != null) desktop?.declare(phone, this, traceHiCar)
            // 照原厂比亚迪 HiCarCarAdapter.withIsEnableIntegration(true) + CarAuthentication.setCarDetail：经典/镜像/融合三档常发 "true"。
            put("ENABLE_INTEGRATION", "true")
            ReceiverConfig.removeEmptyCarDetailEntries(this, traceHiCar)
            if (phone != null) {
                ReceiverConfig.traceCarDetail("无线蓝牙", desktop, this, traceHiCar)
                if (isFusion) {
                    traceHiCar(
                        "桌面 无线蓝牙/WiFi阶段两键核验：DESKTOP_INFO_KEY=${this["DESKTOP_INFO_KEY"] ?: "缺席"} " +
                            "ENABLE_INTEGRATION=${this["ENABLE_INTEGRATION"]?.let { "\"$it\"(String)" } ?: "无"}",
                    )
                }
            }
        }
    }

    override fun toString() = "WirelessReceiverConfig(画布=${display.width}x${display.height}@${display.fps})"

    private companion object {
        const val UNUSED_CONTROL_PORT = 65535
        const val CONNECT_ABILITY_WIRELESS = "1"
        const val CONNECT_ABILITY_BOTH = "3"
    }
}

/** 无线连接各步的超时（毫秒）。 */
class WirelessTimeouts(
    /** 认证子通道的端口回给手机之后，等手机连进来。超时就关监听、结束会话。 */
    val authChannelAcceptMillis: Long = 5_000,
    /** 一次认证的总时长，从认证子通道连上算起。 */
    val authMillis: Long = 120_000,
    /** 开热点，从认证通过、开始开热点时算起。 */
    val networkStartMillis: Long = 10_000,
    /** 从向手机要 MAC 起，到手机连上车机热点上的 TCP。手机连热点、拿地址可能要好几秒。 */
    val phoneJoinMillis: Long = 20_000,
    /**
     * 车机主动回连：手机同意开认证子通道后，车机去连它的时限。手机只等约 10 秒；按 SDP 查再连比按通道号直连慢，留到 9 秒。
     */
    val reconnectAuthConnectMillis: Long = 9_000,
    /** 车机主动回连：请手机开认证子通道之后，等手机应答（实测手机同意时 1 秒内回，要问用户时约 10 秒后回拒绝）。 */
    val reconnectAnswerMillis: Long = 20_000,
    /** 车机主动回连：手机暂时拒绝之后，控制通道留着等手机上的确认（原厂车机拨通后也是等 120 秒）。 */
    val reconnectConfirmMillis: Long = 120_000,
    /** 车机主动拨手机蓝牙控制服务（RFCOMM connect）的超时，防止个别车机蓝牙栈永久阻塞。 */
    val dialConnectMillis: Long = 8_000,
) {
    init {
        require(
            authChannelAcceptMillis > 0 && authMillis > 0 && networkStartMillis > 0 && phoneJoinMillis > 0 &&
                reconnectAuthConnectMillis > 0 && reconnectAnswerMillis > 0 && reconnectConfirmMillis > 0 &&
                dialConnectMillis > 0,
        ) {
            "超时必须为正"
        }
    }
}
