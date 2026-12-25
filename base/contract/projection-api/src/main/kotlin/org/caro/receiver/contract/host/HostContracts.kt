package org.caro.receiver.contract.host

/**
 * 协议宿主通用契约（纯 JVM、零安卓、零协议专属类型）：
 * base/app 只通过这里描述的连接状态、桌面模式、能力位、音频路由和宿主桥接与协议手指交互；
 * 协议手指实现 HostSessionController，经 ServiceLoader（ProjectionHostFactory）被底座发现。
 * 这里不出现任何具体协议的报文号、会话状态机或专属实现类型。
 */

/** 通用连接阶段。 */
enum class HostConnectionPhase {
    DISCONNECTED,
    DISCOVERING,
    AUTHENTICATING,
    CONNECTED,
    PROJECTING,
    STOPPING,
}

/** 通用连接状态快照（字段只用基础类型/枚举）。 */
data class HostConnectionState(
    val phase: HostConnectionPhase = HostConnectionPhase.DISCONNECTED,
    val detail: String = "",
    val error: String? = null,
    val attempt: Int = 0,
    val active: Boolean = phase != HostConnectionPhase.DISCONNECTED,
)

/** 通用桌面显示模式（经典/融合/镜像只作为桌面模式能力出现，细节由手指实现）。 */
enum class HostDesktopMode {
    CLASSIC,
    FUSION,
    MIRROR,
}

/** 通用按键事件（中性安卓键码/动作）。 */
data class HostKeyEvent(
    val keyCode: Int,
    val down: Boolean,
    val metaState: Long = 0L,
    val source: String = "",
)

/** 通用遥控/交互输入事件（触摸/按键/文本，供宿主→协议转发）。 */
sealed class HostInputEvent {
    data class Key(val event: HostKeyEvent) : HostInputEvent()
    data class Text(val text: String) : HostInputEvent()
    data class Touch(
        val action: String,
        val width: Int = 0,
        val height: Int = 0,
        val points: List<Pair<Int, Int>> = emptyList(),
    ) : HostInputEvent()
}

fun interface HostStateListener {
    fun onState(state: HostConnectionState)
}

/** 协议宿主会话控制器（连接/桌面模式/通用输入/能力位）。 */
interface HostSessionController {
    val protocolId: String
    val displayName: String
    fun state(): HostConnectionState
    fun addStateListener(listener: HostStateListener)
    fun removeStateListener(listener: HostStateListener)
    fun start()
    fun stop()
    fun requestDesktopMode(mode: HostDesktopMode)
    fun sendKeyEvent(event: HostKeyEvent)
    fun sendInput(event: HostInputEvent)
    fun capabilities(): Set<HostCapability> = emptySet()
}

/** 通用能力位（设置页按能力显隐，不直接引用协议私有注册表）。 */
enum class HostCapability {
    DESKTOP_CLASSIC,
    DESKTOP_FUSION,
    DESKTOP_MIRROR,
    NAVIGATION_MEDIA,
    CALL_AUDIO_ROUTE,
}

/** 通用音频路由：输出、麦克风与通话态通知。 */
interface HostAudioRoute {
    fun setOutputEnabled(enabled: Boolean)
    fun setMicrophoneEnabled(enabled: Boolean)
    fun setCallActive(active: Boolean)
    fun currentOutputEnabled(): Boolean = false
    fun currentMicrophoneEnabled(): Boolean = false
    fun currentCallActive(): Boolean = false
}

/** 宿主设置桥：协议手指读写设置的唯一通道（具体键名由底座持有，不暴露给契约）。 */
interface HostSettingsBridge {
    fun getBoolean(key: String, default: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
    fun getString(key: String, default: String? = null): String?
    fun putString(key: String, value: String)
}

/** 宿主诊断桥：协议手指写全量日志的唯一通道，tag 与内容原样交给底座统一脱敏。 */
interface HostDiagnosticsBridge {
    fun log(level: Int, tag: String, message: String)
    fun decision(tag: String, message: String)
}

/** 宿主身份桥：只返回脱敏后的身份标签，不暴露原始原料或密钥。 */
data class HostIdentityLabels(
    val shortId: String = "",
    val longId: String? = null,
    val vehicleId: String = "",
    val vehicleClass: String = "",
)

interface HostIdentityBridge {
    fun labels(): HostIdentityLabels
}

/** 通用车辆信号名（不含任何车型协议字段）。 */
enum class HostVehicleSignal {
    GEAR,
    PARKING,
    SPEED,
    DAY_NIGHT,
}

interface HostVehicleBridge {
    fun current(signal: HostVehicleSignal): String?
    fun subscribe(listener: (HostVehicleSignal, String?) -> Unit): () -> Unit
}

/** ServiceLoader 发现入口：每个编入的协议手指提供一个独立无参实现。 */
interface ProjectionHostFactory {
    fun protocolId(): String
    fun displayName(): String
    fun capabilities(): Set<HostCapability> = emptySet()
    /** [hostServices] 为宿主提供的桥接集合（具体实现类型由底座持有，手指只经通用接口访问）。 */
    fun create(hostServices: HostServices): HostSessionController
}

/** 宿主交给协议手指的桥接集合。 */
data class HostServices(
    val settings: HostSettingsBridge,
    val diagnostics: HostDiagnosticsBridge,
    val identity: HostIdentityBridge,
    val vehicle: HostVehicleBridge,
    val context: Any? = null,
)
