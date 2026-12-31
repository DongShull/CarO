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

    /**
     * 车型联动开关变了（车型自己的设置页改的）。底座负责把变化同步给各协议：
     * 例如「仪表歌名」变了要更新协议会话参数与扩展协议的同名开关。车型侧不直接碰任何协议。
     * [enabled] 是变动后的生效值（用户设置 > 车型默认 > 通用默认）。
     */
    fun onVehicleSettingChanged(setting: VehicleSetting, enabled: Boolean)
}

/** 底座日志通道（`tag` 不许带任何密钥或个人信息，内容由底座统一脱敏）。 */
fun interface VehicleLog {
    fun i(tag: String, message: String)
}

/** ADB 握手结果。 */
enum class AdbHandshake {
    /** 车机认这把钥匙，可以跑命令。 */
    READY,

    /** 车机不认这把钥匙：没请求授权，或者车主没点「允许」。 */
    NOT_APPROVED,

    /** 车机只接受加密的「无线调试」，不支持。 */
    TLS_ONLY,

    /** 对端不按协议回、连接断了。 */
    FAILED,
}

/**
 * 一条到车机本机网络 ADB 的连接（底座出钥匙并完成握手，车型侧看不到钥匙）。
 * 用完必须 [close]；连接与握手出故障时 [connect]、[shell] 会抛 `java.io.IOException`。
 */
interface VehicleAdbConnection {
    /**
     * 握手。[mayAsk] 为 true 时车机不认钥匙就弹出「允许调试吗」；[handshakeTimeoutMillis] 是等握手的读超时，
     * 握手成功后把读超时换成 [commandTimeoutMillis] 给后面的命令用。
     */
    fun connect(mayAsk: Boolean, handshakeTimeoutMillis: Int, commandTimeoutMillis: Int): AdbHandshake

    /** 跑一条 shell 命令，返回全部输出（阻塞，直到命令结束）。 */
    fun shell(command: String): String

    /**
     * 跑一条持续输出的 shell 命令，输出一块就交给 [onOutput] 一块（用于不停上报读数的探针）；
     * 命令结束或连接断开才返回。
     */
    fun stream(command: String, onOutput: (String) -> Unit)

    /** 关闭连接；正在进行的握手或命令会立刻以失败结束。 */
    fun close()
}

/** 申请 ADB 通道的结果（握手没成的几种）。钥匙读不了、命令执行中断线等异常不在这里，照常抛给调用方。 */
sealed class AdbChannelResult<out T> {
    /** 握手成功并且执行完了，[value] 是通道里的返回值。 */
    data class Ok<T>(val value: T) : AdbChannelResult<T>()

    /** 车机本机的网络 ADB 没开（端口连不上）。 */
    object AdbOff : AdbChannelResult<Nothing>()

    /** 车机没授权本应用调试（车主没点「允许」）。 */
    object NotApproved : AdbChannelResult<Nothing>()

    /** 车机只接受加密的「无线调试」，不支持。 */
    object TlsOnly : AdbChannelResult<Nothing>()

    /** 握手失败（对端不按协议回、超时）。 */
    data class Failed(val reason: String? = null) : AdbChannelResult<Nothing>()
}

/**
 * 本机网络 ADB 通道（底座服务）：钥匙归底座保管，车型适配经它以 shell 身份跑命令，不接触 ADB 钥匙。
 * 底座只需要实现 [open]；[run]（含请求授权与轮询）是这里写好的通用流程，各车型不用各写一遍。
 */
interface VehicleAdbChannel {
    /** 开一条连接（还没握手）。车机本机的网络 ADB 没开时返回 `null`；钥匙读不了等异常照常抛。 */
    fun open(connectTimeoutMillis: Int = DEFAULT_CONNECT_TIMEOUT_MILLIS): VehicleAdbConnection?

    /**
     * 在一条已认证的通道上执行 [block]，这是车型侧跑 ADB 命令的统一入口。
     *
     * [ask] 为 false：连一次、只用签名试，车机不认就返回 [AdbChannelResult.NotApproved]，绝不弹框。
     * [ask] 为 true：车机不认钥匙就请车机弹「允许调试吗」（先回调 [onAuthorizationRequested]，由调用方按自己的口径记日志），
     * 然后每 [approvalPollMillis] 另开一条连接试一次，直到车主点了允许或等满 [approvalTimeoutMillis]。
     * 原来那条连接一直留到最后才关（有的车机点了允许之后原来那条一直不放行，所以要重新连才认）。
     *
     * 执行中抛出的异常（钥匙读不了、命令断线、[block] 自己抛的）原样抛给调用方。
     */
    fun <T> run(
        ask: Boolean,
        connectTimeoutMillis: Int = DEFAULT_CONNECT_TIMEOUT_MILLIS,
        handshakeTimeoutMillis: Int = DEFAULT_HANDSHAKE_TIMEOUT_MILLIS,
        commandTimeoutMillis: Int = DEFAULT_COMMAND_TIMEOUT_MILLIS,
        approvalTimeoutMillis: Long = DEFAULT_APPROVAL_TIMEOUT_MILLIS,
        approvalPollMillis: Long = DEFAULT_APPROVAL_POLL_MILLIS,
        onAuthorizationRequested: () -> Unit = {},
        block: (VehicleAdbConnection) -> T,
    ): AdbChannelResult<T> {
        if (!ask) {
            val connection = open(connectTimeoutMillis) ?: return AdbChannelResult.AdbOff
            return try {
                attempt(connection, mayAsk = false, handshakeTimeoutMillis, commandTimeoutMillis, block)
            } finally {
                connection.close()
            }
        }
        val prompt = open(connectTimeoutMillis) ?: return AdbChannelResult.AdbOff
        try {
            val first = attempt(prompt, mayAsk = true, DEFAULT_OFFER_WAIT_MILLIS, commandTimeoutMillis, block)
            if (first !is AdbChannelResult.NotApproved) return first
            onAuthorizationRequested()
            val deadline = System.currentTimeMillis() + approvalTimeoutMillis
            while (System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(approvalPollMillis)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return AdbChannelResult.Failed()
                }
                val connection = open(connectTimeoutMillis) ?: return AdbChannelResult.AdbOff
                val poll = try {
                    attempt(connection, mayAsk = false, handshakeTimeoutMillis, commandTimeoutMillis, block)
                } finally {
                    connection.close()
                }
                if (poll !is AdbChannelResult.NotApproved) return poll
            }
            return AdbChannelResult.NotApproved
        } finally {
            prompt.close()
        }
    }

    private fun <T> attempt(
        connection: VehicleAdbConnection,
        mayAsk: Boolean,
        handshakeTimeoutMillis: Int,
        commandTimeoutMillis: Int,
        block: (VehicleAdbConnection) -> T,
    ): AdbChannelResult<T> = when (connection.connect(mayAsk, handshakeTimeoutMillis, commandTimeoutMillis)) {
        AdbHandshake.READY -> AdbChannelResult.Ok(block(connection))
        AdbHandshake.NOT_APPROVED -> AdbChannelResult.NotApproved
        AdbHandshake.TLS_ONLY -> AdbChannelResult.TlsOnly
        AdbHandshake.FAILED -> AdbChannelResult.Failed()
    }

    companion object {
        /** 连接车机 5555 端口的超时。 */
        const val DEFAULT_CONNECT_TIMEOUT_MILLIS = 2_000

        /** 等握手完成的读超时。 */
        const val DEFAULT_HANDSHAKE_TIMEOUT_MILLIS = 8_000

        /** 请求授权时，发出公钥后在原连接上等这么久（车机已经认这把钥匙时用得上）。 */
        const val DEFAULT_OFFER_WAIT_MILLIS = 3_000

        /** 等车主在车机上点「允许」的最长时间，以及每隔多久重新连一次看认不认。 */
        const val DEFAULT_APPROVAL_TIMEOUT_MILLIS = 60_000L
        const val DEFAULT_APPROVAL_POLL_MILLIS = 2_000L

        /** 握手成功后跑命令的读超时。 */
        const val DEFAULT_COMMAND_TIMEOUT_MILLIS = 20_000
    }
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

    /**
     * 车型身份分类标签（车型标识 + 主板/硬件/型号归类）：只用于上报目录、日志头与分类展示，
     * 不参与身份码哈希；`null` 表示当前车型未提供，底座按 generic 标签兜底，不影响身份码功能。
     */
    val identityProvider: VehicleIdentityProvider? get() = null

    /**
     * 某项车型联动开关当前生效值（用户设置 > 车型默认 > 通用默认）。偏好文件与键名由车型适配自己保管，
     * 通用底座不碰车型的键名；返回 `null` 表示当前车型不提供这项设置（按不支持处理）。
     */
    fun currentSetting(setting: VehicleSetting): Boolean? = null

    /**
     * 协议输出适配插槽（导航 HUD/仪表、媒体歌名、通话通道、扫描暂停等）。
     * `null` 表示当前车型没有这些输出能力，宿主按不支持处理，不伪造成功。
     */
    val protocolOutputs: VehicleProtocolOutputs? get() = null

    /**
     * 手动切换车型或退出当前车型时释放适配自己持有的后台资源（控制器、探针、常驻监听等）。
     * 默认不做任何事；实现必须幂等、不得阻塞主线程。
     */
    fun teardown() {}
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
