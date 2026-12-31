package org.caro.receiver.vehicle.api

// ============================================================================================
// 第 1 组：识别与默认值（识别见 VehicleApi.kt 的 VehicleIdentity，这里是与车型有关的那几项设置）
// ============================================================================================

/** 既有「车型联动」开关：键名与偏好文件名不变，这里只描述它们的默认值来源。 */
enum class VehicleSetting {
    /** 投屏与融合桌面前台屏蔽车机原生来电浮窗。 */
    HIDE_CALL_POPUP,

    /** 车机仪表盘显示当前播放歌名。 */
    CLUSTER_SONG,

    /** 投屏认证期间停用车机自带导航应用。 */
    YIELD_NAV_APP_DURING_PROJECTION,

    /** 投屏结束 / 应用退出时恢复被停用的车机导航应用。 */
    RESTORE_NAV_APP_ON_PROJECTION_END,
}

/** 设置取值顺序：用户设置 > 车型默认 > 通用默认。纯逻辑，可在电脑上单测。 */
object VehicleSettingDefaults {
    /** 没有用户设置也没有车型默认时的取值（与偏好文件里写死的默认值一致）。 */
    fun genericDefault(setting: VehicleSetting): Boolean = when (setting) {
        VehicleSetting.HIDE_CALL_POPUP -> false
        VehicleSetting.CLUSTER_SONG -> false
        VehicleSetting.YIELD_NAV_APP_DURING_PROJECTION -> true
        VehicleSetting.RESTORE_NAV_APP_ON_PROJECTION_END -> true
    }

    /**
     * 算出最终生效的值。[userValue] 为 `null` 表示用户从没设置过（偏好文件里没有这个键）；
     * [vehicleDefault] 为 `null` 表示当前车型对此项没有默认。
     */
    fun resolve(setting: VehicleSetting, userValue: Boolean?, vehicleDefault: Boolean?): Boolean =
        userValue ?: vehicleDefault ?: genericDefault(setting)
}

// ============================================================================================
// 第 2 组：显示
// ============================================================================================

/** 四侧内边距（像素）。 */
data class VehicleInsets(
    val leftPx: Int = 0,
    val topPx: Int = 0,
    val rightPx: Int = 0,
    val bottomPx: Int = 0,
)

/** 像素尺寸。 */
data class VehicleSize(val widthPx: Int, val heightPx: Int)

/**
 * 镜像小窗的原厂几何默认值（全是与屏幕无关的常量，像素值由底座按密度换算）：
 * 边框、圆角、阴影、菜单自动隐藏时长，以及读不到系统栏时估算可用高度用的两个比例。
 */
data class MirrorFrameSpec(
    val horizontalBorderDp: Float,
    val topBorderDp: Float,
    val bottomBorderDp: Float,
    val cornerRadiusDp: Float,
    val innerCornerRadiusDp: Float,
    val shadowElevationDp: Float,
    val menuAutoHideMillis: Long,
    /** 读不到系统状态栏 / 导航栏时，可用高度 = 屏幕短边 × 本比例。 */
    val referenceHeightRatio: Double,
    /** 读到系统栏但算出的可用高度不到屏幕一半时，可用高度 = 屏幕短边 × 本比例。 */
    val fallbackSquareRatio: Double,
)

/** 通用安卓默认的镜像小窗几何（与既有底座数值一致）；车型可在 [VehicleDisplay.mirrorFrame] 覆盖。 */
val DefaultMirrorFrameSpec: MirrorFrameSpec = MirrorFrameSpec(
    horizontalBorderDp = 38f,
    topBorderDp = 32f,
    bottomBorderDp = 22f,
    cornerRadiusDp = 20f,
    innerCornerRadiusDp = 12f,
    shadowElevationDp = 3f,
    menuAutoHideMillis = 3_000L,
    referenceHeightRatio = 946.0 / 1080.0,
    fallbackSquareRatio = 0.75,
)

/** 显示相关的车型差异。每一项返回 `null`（或保持参数原值）表示走通用算法。 */
interface VehicleDisplay {
    /** 镜像小窗几何默认值；`null` = 用通用默认值。 */
    val mirrorFrame: MirrorFrameSpec? get() = null

    /**
     * 投屏画面的安全区（状态栏、导航栏、刘海以外的区域）。[statusBarPx]、[navigationBarPx] 是底座读到的系统栏高度
     * （读不到为 0）。返回 `null` = 车型不额外留安全区。
     */
    fun safeInsetsPx(
        screen: VehicleSize,
        density: Float,
        statusBarPx: Int,
        navigationBarPx: Int,
    ): VehicleInsets? = null

    /** 投屏协商用的 DPI：[defaultDpi] 是按通用规则算出的值，直接返回表示不干预。 */
    fun preferredDpi(screen: VehicleSize, defaultDpi: Int): Int = defaultDpi
}

// ============================================================================================
// 第 3 组：方控（只发中性按键事件；原始键码由底座全量记日志）
// ============================================================================================

/**
 * 中性方向盘键：与车型、协议无关。[androidKeyCode] 是它对应的标准安卓键码，只作为中性值使用，
 * 各协议手指自己再翻译成协议值（HiCar 509 / 550 / UIBC、CarPlay HID 等）。
 */
enum class NeutralKey(val androidKeyCode: Int) {
    PLAY_PAUSE(85),
    STOP(86),
    NEXT(87),
    PREVIOUS(88),
    REWIND(89),
    FAST_FORWARD(90),
    PLAY(126),
    PAUSE(127),
    VOICE_ASSISTANT(231),
    QUICK_ASSISTANT(219),
    ANSWER_CALL(5),
    END_CALL(6),
    HEADSET_HOOK(79),
}

/**
 * 厂商私有键码表（纯数据，由车型提供，底座照表翻译）。
 * 空表 = 这个车型没有私有键码，全部按标准安卓键码处理。
 */
data class VendorWheelKeys(
    /** 厂商私有键码 → 中性键。不在表里的键码原样交给标准处理。 */
    val normalized: Map<Int, NeutralKey> = emptyMap(),
    /** 厂商一次按键会先后下发的一组配对语音键码：窗口期内只转第一次，避免一次按键被当成两次。 */
    val pairedVoiceKeys: Set<Int> = emptySet(),
    /** [pairedVoiceKeys] 的去重窗口（毫秒）；0 = 不去重。 */
    val pairedVoiceDedupeMillis: Long = 0L,
    /** 「语音键仅响应长按」时仍要放行给原车的短按语音键码。 */
    val shortPressVoiceKeys: Set<Int> = emptySet(),
    /** 命中就直接放行原车、不消费、不发键的键码（例如全景影像键）。 */
    val passThroughKeys: Set<Int> = emptySet(),
    /** 日志用的键名（键码 → 名称），例如 `304 → "比亚迪语音键"`。 */
    val labels: Map<Int, String> = emptyMap(),
    /** 配对语音键去重命中时日志里的说明（沿用既有日志文案）。 */
    val pairedVoiceDedupeNote: String = "配对语音键去重，不重复转发",
    /** 命中直通键（例如全景影像键）时日志里的说明（沿用既有日志文案）。 */
    val passThroughNote: String = "判定=放行、未消费、未发媒体键",
) {
    /** 厂商私有键码 → 中性键；不是本车型的私有键返回 `null`。 */
    fun neutralOf(rawKeyCode: Int): NeutralKey? = normalized[rawKeyCode]

    /** 日志里的键名：有私有名用私有名，没有返回 `null`（由底座补标准键名）。 */
    fun labelOf(rawKeyCode: Int): String? = labels[rawKeyCode]

    /** 是不是语音类私有键（含长按、配对键）。 */
    fun isVoiceKey(rawKeyCode: Int): Boolean = normalized[rawKeyCode] == NeutralKey.VOICE_ASSISTANT
}

/** 厂商用系统广播代替按键事件的一路来源（例如挂断广播），以及它允许放行的原始键码。 */
data class VendorKeyBroadcast(
    /** 广播动作。 */
    val action: String,
    /** 放行的原始键码；广播里的键码不在名单里只记日志、不转发，避免被外部应用伪造注入任意键。 */
    val allowedRawKeys: Set<Int>,
    /** 广播里放键码的 extra 名；`null` = 广播不带键码，命中即视为 [fixedKey]。 */
    val keycodeExtra: String? = "keycode",
    /** 广播不带键码时固定的中性键。 */
    val fixedKey: NeutralKey? = null,
    /** 日志里这条广播的来源名（例如「BYD 挂断广播」）。 */
    val label: String = "车型广播",
)

/** 车型方控差异：底座只拿这里的数据做翻译，自己不内置任何厂商键码。 */
interface VehicleWheelKeys {
    /** 厂商私有键码表。 */
    val keys: VendorWheelKeys

    /** 要监听的厂商系统广播。 */
    val broadcasts: List<VendorKeyBroadcast> get() = emptyList()

    /**
     * 收到车型声明的系统广播时原样交给车型侧记观测日志（只记日志，不参与转发决策；通用底座不认识安卓 Intent 类型）。
     * [rawIntent] 是宿主收到的广播 Intent，由车型适配自行解析。默认不记。
     */
    fun onRawBroadcast(rawIntent: Any) {}

    /**
     * 厂商系统广播 → 中性键。不认识这个动作、或者键码不在放行名单里时返回 `null`（底座只记日志）。
     * 原始动作与键码由底座在调用前全量记日志，这里不重复记。
     */
    fun translateBroadcast(action: String, rawKeyCode: Int?): NeutralKey? {
        val source = broadcasts.firstOrNull { it.action == action } ?: return null
        val code = rawKeyCode ?: return source.fixedKey
        if (code !in source.allowedRawKeys) return null
        return keys.neutralOf(code)
    }
}

// ============================================================================================
// 第 4 组：无障碍保活
// ============================================================================================

/** 方向盘按键无障碍服务的真实绑定状态（Enabled 不等于 Bound）。 */
enum class AccessibilityBindState {
    /** 系统已完成绑定，可以正常拦截方向盘按键。 */
    BOUND,

    /** 系统启用名单里有本服务但尚未绑定（应用覆盖更新后常见的「假启用」）。 */
    ENABLED_NOT_BOUND,

    /** 系统未启用本无障碍服务。 */
    DISABLED,
}

/** 一次对账 / 自愈的结果。 */
data class AccessibilityReport(
    val atMillis: Long,
    /** 触发来源（启动 / 开机 / 前台服务 / 手动），只进日志。 */
    val source: String,
    val manual: Boolean,
    /** `null` = 只对账没动作；`true` = 自愈成功；`false` = 自愈失败。 */
    val healed: Boolean?,
    val message: String,
)

/**
 * 一个系统页面入口（纯数据）。底座按「动作 → 组件 → 数据」还原成安卓 Intent 逐个尝试。
 * 三个字段至少填一个。
 */
data class SystemEntry(
    val action: String? = null,
    val componentPackage: String? = null,
    val componentClass: String? = null,
    val dataUri: String? = null,
) {
    init {
        require(action != null || (componentPackage != null && componentClass != null) || dataUri != null) {
            "系统入口至少要有动作、组件或数据之一"
        }
    }
}

/** 无障碍保活的车型差异：真绑定状态、假绑定自愈、开关页入口。 */
interface AccessibilityKeepAlive {
    /** 无障碍开关页的入口候选，按车型优先级排序；最后一项由车型补上标准安卓入口。 */
    val settingsEntries: List<SystemEntry>

    /** 当前真实绑定状态。 */
    fun bindState(): AccessibilityBindState

    /** 车主是否已给本应用「写系统设置」权限（进程内自愈通道的前提）。 */
    fun writePermissionGranted(): Boolean

    /** 最近一次对账 / 自愈的结果；从没做过返回 `null`。 */
    fun lastReport(): AccessibilityReport?

    /** 触发一次对账（必要时自愈）。任意线程可调，内部转后台执行，不阻塞调用方。 */
    fun reconcile(source: String, manual: Boolean = false)

    /** 订阅对账结果；返回取消订阅的函数。 */
    fun addReportListener(listener: (AccessibilityReport) -> Unit): () -> Unit

    fun removeReportListener(listener: (AccessibilityReport) -> Unit)
}

// ============================================================================================
// 第 5 组：车辆信号（拿不到就报未知，不编造）
// ============================================================================================

/** 档位（中性枚举，不带任何协议含义）。 */
enum class Gear {
    PARK,
    REVERSE,
    NEUTRAL,
    DRIVE,

    /** 没读到、读数过期或车机返回了不认识的值。 */
    UNKNOWN,
}

/**
 * 车辆信号快照。每个字段都可以是「未知」：档位为 [Gear.UNKNOWN]、其余为 `null`。
 * [sampledAtMillis] 是采样时刻（与 [VehicleSignals.snapshot] 的 `nowMillis` 同一时基，单调时钟）；
 * 从没采到过为 `-1`。
 */
data class VehicleSignalsSnapshot(
    val gear: Gear = Gear.UNKNOWN,
    /** 档位的原始值（车机给的数字或布尔，转成文本），只进日志。 */
    val gearRaw: String = "?",
    val parkingBrake: Boolean? = null,
    val speedKmh: Int? = null,
    /** `true` = 夜间，`false` = 白天。 */
    val night: Boolean? = null,
    val sampledAtMillis: Long = -1L,
    /** 档位原始值的人读名称（例如 `P档`），只进日志；没有名称时为空串。 */
    val gearLabel: String = "",
    /** 读数来源（例如进程内反射、ADB 探针），只进日志。 */
    val source: String = "",
) {
    /**
     * 读数是不是还有效：采过样、没超过 [maxAgeMillis]、采样时刻不在未来。
     * 过期的读数一律当「没有读数」，不拿旧档位去报。
     */
    fun isFresh(nowMillis: Long, maxAgeMillis: Long): Boolean =
        sampledAtMillis >= 0 && nowMillis >= sampledAtMillis && nowMillis - sampledAtMillis < maxAgeMillis

    /**
     * 距采样不超过 [maxAgeMillis] 才算有效，否则按 [Gear.UNKNOWN]（档位未知就不报）。
     * 时钟倒退（采样时刻在未来）同样按未知处理。
     */
    fun gearAt(nowMillis: Long, maxAgeMillis: Long): Gear {
        if (sampledAtMillis < 0 || nowMillis < sampledAtMillis) return Gear.UNKNOWN
        return if (nowMillis - sampledAtMillis < maxAgeMillis) gear else Gear.UNKNOWN
    }

    /** 同 [gearAt] 的时效规则，用于其余信号：过期或从未采到返回 `null`。 */
    fun <T> fresh(value: T, nowMillis: Long, maxAgeMillis: Long): T? {
        if (sampledAtMillis < 0 || nowMillis < sampledAtMillis) return null
        return if (nowMillis - sampledAtMillis < maxAgeMillis) value else null
    }
}

/** 车辆信号的订阅方：每次读数推一次，读不到时说明原因。 */
interface VehicleSignalListener {
    /** 推来一次读数（信号源自己的线程上调用）。 */
    fun onSample(snapshot: VehicleSignalsSnapshot)

    /**
     * 信号源这一轮没读到（探针失败、没权限、ADB 没授权……）。[reason] 是车型侧给的说明，只进日志；
     * 之后车型侧还会按它自己的节奏重试。订阅方据此决定要不要先把「拿不到」如实报上去。
     */
    fun onUnavailable(reason: String) {}
}

/** 车辆信号源：档位 / 驻车 / 车速 / 昼夜的快照与订阅。 */
interface VehicleSignals {
    /** 这台车机能不能读到车辆信号（反射类存在、权限已授予等）。`false` 时快照恒为未知。 */
    val available: Boolean

    /** 当前快照（从没读到过时全是未知）。 */
    fun snapshot(): VehicleSignalsSnapshot

    /**
     * 订阅读数：每来一次读数回调一次 [VehicleSignalListener.onSample]；读不到回调 [VehicleSignalListener.onUnavailable]。
     * 不补推历史读数（订阅方从零开始，不拿上一次的旧档位）。返回取消订阅的函数，取消后不再回调。
     */
    fun subscribe(listener: VehicleSignalListener): () -> Unit

    /** 读不到信号的原因（信号源没建起来、探针连续失败等）；正常时为 `null`。底座只拿它记日志与标缺。 */
    fun unavailableReason(): String? = null

    /** 投屏已经开始出画面：读信号如果要向车主要授权，最早从这个时刻起才允许。 */
    fun onProjectionVisible() {}

    /**
     * 登记「现在可不可以为读信号向车主要授权」：信号源在要弹授权之前调用它，返回 false 就不弹。
     * 没登记时一律不弹。订阅方用它表达「协议正在用这个信号、且不是手动测试模式」这类条件。
     */
    fun setAuthorizationWanted(wanted: () -> Boolean) {}

    /**
     * 手机经协议下发的车辆数据报文里，车型相关而协议暂未解析的那些（车型侧只用来探测与记日志，不回应答）。
     * [label] 是协议给的说明（消息名与处置），[reply] 是协议已回的应答摘要；都可以为空。
     */
    fun onVehicleData(module: Long, type: Int, data: ByteArray, label: String, reply: String? = null) {}
}

// ============================================================================================
// 第 6 组：车辆输出（仪表歌名 / 通话浮窗屏蔽租约 / 应用让位；不支持就返回不支持）
// ============================================================================================

/** 一次车辆输出的结果。 */
sealed class OutputResult {
    /** 车机已接受（或已排进队列，稍后由车型侧写出去）。 */
    object Accepted : OutputResult()

    /** 这个车型 / 车机没有这项输出能力（如实标缺，不伪造成功）。 */
    data class Unsupported(val reason: String) : OutputResult()

    /** 有这项能力但这次没做成（ADB 没开、没授权、超时等），稍后可以重试。 */
    data class Failed(val reason: String) : OutputResult()
}

/** 仪表要显示的媒体卡片。 */
data class MediaCard(
    val title: String?,
    val artist: String? = null,
    val playing: Boolean,
    /** 当前播放到第几秒；`null` = 手机没给。 */
    val positionSec: Int? = null,
    /** 曲目总长（秒）；`null` = 手机没给。两个都有时车型侧自己换算成仪表要的进度。 */
    val durationSec: Int? = null,
)

/** 仪表歌名输出。 */
interface ClusterSongOutput {
    /** 在仪表上显示（或更新）[card]。 */
    fun show(card: MediaCard): OutputResult

    /** 清空仪表卡片。从未显示过（车型侧还没为它建后台资源）时什么都不做，也不为此去建。 */
    fun clear(): OutputResult
}

/**
 * 通话浮窗屏蔽租约：拿到租约期间车机原生来电浮窗被临时屏蔽，释放（或租约超时）后自动恢复。
 * 租约失联时由车型侧的看门狗兜底恢复，不依赖宿主一定来释放。
 */
interface CallPopupShield {
    /**
     * 申请（或续约）租约。[owner] 是租约归属（同一条投屏连接），[stillProjecting] 供车型侧在租约期间
     * 核对这条连接是否还在投屏；返回 `false` 时车型侧自行结束租约。
     */
    fun acquire(owner: Any, stillProjecting: () -> Boolean): OutputResult

    /** 释放 [owner] 的租约并恢复来电浮窗；不是当前租约归属时不动作。 */
    fun release(owner: Any)

    /** 当前是否有生效中的租约。 */
    val leased: Boolean

    /** 这台车机有没有这项能力（装了原车电话应用、系统版本够）；没有时底座不显示相关设置。 */
    val available: Boolean

    /**
     * 通话音频链路变了：[active] 为 true 表示 [sessionOwner] 这条投屏连接正在用手机的虚拟调制解调器通话，
     * [phoneAddress] 是手机的蓝牙地址；为 false 表示这条连接的通话结束。车型侧据此决定要不要让原车蓝牙 HFP 让位。
     */
    fun onCallLinkChanged(sessionOwner: Any, active: Boolean, phoneAddress: String?)

    /**
     * 底座登记「虚拟调制解调器通道现在通不通」的查询。车型侧在需要的时候（开关变化、通话链路变化）自己来问，
     * 登记本身不触发任何动作。
     */
    fun setCallLinkModeQuery(query: () -> Boolean) {}

    /**
     * 虚拟调制解调器通道的通断发生了变化（车主在规范页插拔这一项）。不通时原车蓝牙 HFP 立刻接回；
     * 通时按当前通话链路重新决定。
     */
    fun onCallLinkModeChanged(virtualModem: Boolean)

    /**
     * 投屏里的通话开始（[active] 为 true）或结束。[reason] 只进日志；[urgent] 为 true 时不做节流、立刻处理
     * （例如刚好捕获到原车来电弹窗即将弹出）。
     */
    fun onCallStateChanged(active: Boolean, reason: String, urgent: Boolean = false)
}

/** 应用让位（投屏认证期间临时停用车机自带导航等应用，结束后恢复）。 */
interface AppYieldOutput {
    /** 上次让位还没恢复（进程中途没了）时为 `true`，宿主启动时要触发一次 [recoverOnStartup]。 */
    val hasPendingRestore: Boolean

    /** 车机上装没装任一会让位的目标应用；没装时底座不显示相关设置。 */
    val isAnyTargetInstalled: Boolean

    /** 投屏开始认证：按用户设置停用目标应用。 */
    fun onProjectionAuthenticated(source: String, manual: Boolean = false)

    /** 投屏结束：没有任何协议在投屏时恢复。[anyProjectionActive] 返回此刻是否仍有协议在投屏。 */
    fun onProjectionEnded(source: String, anyProjectionActive: () -> Boolean)

    /** 应用或前台服务退出时的兜底恢复。 */
    fun onAppOrServiceExit(reason: String, anyProjectionActive: () -> Boolean)

    /** 立即恢复全部被停用的应用。 */
    fun restoreNow(onComplete: (OutputResult) -> Unit = {})

    /** 应用冷启动时的补恢复。 */
    fun recoverOnStartup(reason: String)
}

/** 车辆输出能力的三个插槽；为 `null` 表示这个车型 / 车机没有这项输出。 */
interface VehicleOutputs {
    val clusterSong: ClusterSongOutput?

    val callPopupShield: CallPopupShield?

    val appYield: AppYieldOutput?
}

// ============================================================================================
// 第 7 组：生命周期
// ============================================================================================

/** 生命周期相关的车型差异。 */
interface VehicleLifecycle {
    /** 车型私有的开机 / 点火广播动作（模块清单里声明，底座收到后回调 [onBootBroadcast]）。 */
    val bootActions: Set<String> get() = emptySet()

    /** 自启引导深链：车机禁止第三方应用开机自启时要车主去放行的那个页面；`null` = 没有车型专属入口。 */
    val autostartGuide: SystemEntry? get() = null

    /** 收到开机 / 点火广播后的钩子；[action] 是广播动作。 */
    fun onBootBroadcast(action: String) {}

    /** 点火（[on] 为 `true`）/ 熄火钩子。 */
    fun onIgnition(on: Boolean) {}
}

// ============================================================================================
// 第 8 组：网络
// ============================================================================================

/**
 * 网络相关的车型 ROM 差异。每一项保持默认返回值表示「这个车型没有额外规则」，宿主走通用状态机。
 */
interface VehicleNetwork {
    /**
     * 能否把车机当前已开热点的凭据原样交给手机复用。
     * 返回 `null` = 车型不干预，按底座的通用探测结论；`true` / `false` = 车型明确允许 / 禁止。
     */
    fun allowHotspotReuse(networkName: String?, secured: Boolean?): Boolean? = null

    /**
     * 投屏期间要不要暂停车机 WiFi 扫描的车型补充意见。
     * 返回 `null` = 不干预，只看用户设置；`true` / `false` = 车型要求始终暂停 / 从不暂停。
     */
    fun scanPauseWanted(userEnabled: Boolean): Boolean? = null
}
