package org.caro.receiver.vehicle.api

/**
 * 车型插槽契约的总入口。
 *
 * 三层结构里只有这里是「底座 ↔ 车型」的编译期接口：
 * - 通用底座（原生安卓）不认车型：只拿着这里的接口干活，拿不到的能力一律按「不支持 / 未知」处理，绝不编造；
 * - 车型适配（魔改安卓车机，如比亚迪 DiLink）只实现这里的接口，不认识任何投屏协议；
 * - 底座与协议之间的数据中转（档位 → HiCar 506、歌名 → 仪表、方控 → 当前协议）全部在底座里完成。
 *
 * 本模块 100% 纯 JVM：凡是要传安卓对象的地方一律用基础类型或 `Any`，不引用安卓类。
 */

/** 车型指纹：识别车型用的只读信息，由底座采集后交给各车型判断。 */
data class VehicleFingerprint(
    val manufacturer: String = "",
    val brand: String = "",
    val model: String = "",
    val product: String = "",
    /**
     * 车型私有的系统入口里，本机实际能解析到的动作名。底座按各车型 [VehicleProvider.detectionEntryActions]
     * 声明的动作逐个解析，把解析得到的填进来；解析不到的不出现。
     */
    val resolvableEntryActions: Set<String> = emptySet(),
) {
    /** 厂商、品牌、型号、产品名拼在一起的检索文本（小写），给指纹关键字匹配用。 */
    val searchText: String get() = listOf(manufacturer, brand, model, product).joinToString(" ").lowercase()

    /** 只含大小写字母、数字、下划线与短横线的检索关键字是否出现在 [searchText] 里。 */
    fun containsKeyword(keyword: String): Boolean = keyword.isNotEmpty() && keyword.lowercase() in searchText
}

/** 车型的身份与默认值（第 1 组）。 */
interface VehicleIdentity {
    /** 车型 id，全应用唯一的小写标识（例如 `"byd"`、`"generic"`）。 */
    val id: String

    /** 车型展示名（例如「比亚迪 DiLink」），只用于日志与说明。 */
    val displayName: String

    /** 本机是不是这个车型（指纹匹配结果；被设置手动选中时恒为 true）。 */
    val detected: Boolean

    /**
     * 车型对某项设置的默认值；`null` 表示这个车型对此项没有默认，交给通用默认。
     * 生效顺序固定为：用户设置 > 车型默认 > 通用默认，见 [VehicleSettingDefaults.resolve]。
     */
    fun defaultOf(setting: VehicleSetting): Boolean?
}

/**
 * 底座提供给车型适配的运行环境。车型适配不自带钥匙、不直接拿宿主对象，需要的通道都从这里申请。
 * [applicationContext] 是宿主的安卓 `Application`（以 `Any` 传递，保持本模块纯 JVM）。
 */
interface VehicleHost {
    val applicationContext: Any

    /** 本机网络 ADB 通道：钥匙归底座保管，车型侧只拿到已认证的通道，不接触密钥。 */
    val adb: VehicleAdbChannel

    /** 车型适配要记日志时写入的通道（tag 与内容原样交给底座的日志系统，脱敏跟着诊断页开关走）。 */
    val log: VehicleLog
}

/** 底座日志通道（`tag` 不许带任何密钥或个人信息，内容由底座统一脱敏）。 */
fun interface VehicleLog {
    fun i(tag: String, message: String)
}

/** 一条已经握手认证好的本机 ADB shell 通道。 */
interface VehicleAdbShell {
    /** 跑一条 shell 命令，返回全部输出（阻塞，直到命令结束）。 */
    fun shell(command: String): String

    /**
     * 跑一条持续输出的 shell 命令，输出一块就交给 [onOutput] 一块（用于不停上报读数的探针）；
     * 命令结束或连接断开才返回。
     */
    fun stream(command: String, onOutput: (String) -> Unit)
}

/** 申请 ADB 通道的结果。 */
sealed class AdbChannelResult<out T> {
    /** 拿到通道并执行完了，[value] 是通道里的返回值。 */
    data class Ok<T>(val value: T) : AdbChannelResult<T>()

    /** 车机本机的网络 ADB 没开（端口连不上）。 */
    object AdbOff : AdbChannelResult<Nothing>()

    /** 车机没授权本应用调试（车主没点「允许」）。 */
    object NotApproved : AdbChannelResult<Nothing>()

    /** 车机只接受加密的「无线调试」，不支持。 */
    object TlsOnly : AdbChannelResult<Nothing>()

    /** 其他失败（超时、握手出错、执行异常）。 */
    data class Failed(val reason: String? = null) : AdbChannelResult<Nothing>()
}

/** 本机网络 ADB 通道（底座服务）：车型适配经它以 shell 身份跑命令，不接触 ADB 钥匙。 */
interface VehicleAdbChannel {
    /**
     * 在一条已认证的通道上执行 [block]。[ask] 为 true 时车机不认本应用的钥匙就弹「允许调试吗」等车主点；
     * 为 false 时绝不弹框（后台一律用 false）。
     */
    fun <T> run(ask: Boolean, block: (VehicleAdbShell) -> T): AdbChannelResult<T>
}

/** 车型的可插拔入口：由 `vehicles/<车型>` 模块实现，底座在运行时按指纹或设置挑选。 */
interface VehicleProvider {
    val id: String

    val displayName: String

    /** 车型私有的系统入口动作：底座解析后把能解析到的放进 [VehicleFingerprint.resolvableEntryActions]。 */
    val detectionEntryActions: Set<String> get() = emptySet()

    /** 本机是不是这个车型。 */
    fun matches(fingerprint: VehicleFingerprint): Boolean

    /** 创建车型适配实例；八组能力里拿不到的返回 `null`。 */
    fun create(host: VehicleHost): Vehicle
}

/**
 * 一个车型的适配实例：八组能力插槽。除身份外每一组都可以是 `null`——表示这个车型（或车机）没有这项能力，
 * 底座按「不支持」处理并在日志里写明，不拿别的值顶替。
 */
interface Vehicle {
    /** 第 1 组：识别与默认值。 */
    val identity: VehicleIdentity

    /** 第 2 组：显示（安全区 / 刘海 / DPI、镜像小窗几何默认值）。 */
    val display: VehicleDisplay?

    /** 第 3 组：方控（厂商私有键码与广播 → 中性按键）。 */
    val wheelKeys: VehicleWheelKeys?

    /** 第 4 组：无障碍保活（真绑定状态 / 自愈 / 设置入口）。 */
    val accessibility: AccessibilityKeepAlive?

    /** 第 5 组：车辆信号（档位 / 驻车 / 车速 / 昼夜）。 */
    val signals: VehicleSignals?

    /** 第 6 组：车辆输出（仪表歌名、通话浮窗屏蔽租约、应用让位）。 */
    val outputs: VehicleOutputs?

    /** 第 7 组：生命周期（开机广播、自启引导深链、点火熄火钩子）。 */
    val lifecycle: VehicleLifecycle?

    /** 第 8 组：网络（热点复用凭据、扫描暂停的车型差异）。 */
    val network: VehicleNetwork?
}

/** 通用安卓兜底的车型 id。 */
const val GENERIC_VEHICLE_ID = "generic"

/** 选中结果：[provider] 为 `null` 表示没有任何车型适配命中，走通用安卓兜底。 */
data class VehicleChoice(
    val id: String,
    val provider: VehicleProvider?,
    /** 选中依据，只进日志：「设置手动覆盖」「指纹匹配」「通用安卓兜底」等。 */
    val reason: String,
)

/**
 * 车型选择：运行时按指纹选车型，设置可以手动覆盖。
 *
 * 顺序固定：
 * 1. 设置里手动指定了车型、且这个车型模块编在包里 → 用它（即使指纹对不上）；
 * 2. 否则按 [providers] 的顺序找第一个指纹匹配的车型；
 * 3. 都没有 → 通用安卓兜底（[GENERIC_VEHICLE_ID]）。
 *
 * 手动指定的车型没编进包时（例如构建时换了 `-Pcaro.vehicle`）不报错，退回指纹，并在依据里写明。
 */
object VehicleSelector {
    const val REASON_OVERRIDE = "设置手动覆盖"
    const val REASON_OVERRIDE_MISSING = "设置手动覆盖的车型未编入，改按指纹"
    const val REASON_FINGERPRINT = "指纹匹配"
    const val REASON_GENERIC = "通用安卓兜底"

    /** 设置里「不手动指定」的取值。 */
    const val OVERRIDE_AUTO = ""

    fun pick(
        providers: List<VehicleProvider>,
        fingerprint: VehicleFingerprint,
        overrideId: String? = OVERRIDE_AUTO,
    ): VehicleChoice {
        val wanted = overrideId?.trim().orEmpty()
        if (wanted.isNotEmpty() && wanted != GENERIC_VEHICLE_ID) {
            val forced = providers.firstOrNull { it.id == wanted }
            if (forced != null) return VehicleChoice(forced.id, forced, REASON_OVERRIDE)
        }
        if (wanted == GENERIC_VEHICLE_ID) return VehicleChoice(GENERIC_VEHICLE_ID, null, REASON_OVERRIDE)
        // 手动指定的车型没编进包：退回指纹，依据里写明，方便从日志看出设置没生效。
        val matchedReason = if (wanted.isEmpty()) REASON_FINGERPRINT else REASON_OVERRIDE_MISSING
        for (provider in providers) {
            if (provider.matches(fingerprint)) return VehicleChoice(provider.id, provider, matchedReason)
        }
        val reason = if (wanted.isNotEmpty()) REASON_OVERRIDE_MISSING else REASON_GENERIC
        return VehicleChoice(GENERIC_VEHICLE_ID, null, reason)
    }
}
