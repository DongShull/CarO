package io.github.gcbond.openhc.projection.api

/** 协议支持的物理传输方式。 */
enum class ProjectionTransport {
    WIRED,
    WIRELESS,
}

/**
 * 投屏协议的身份描述。
 *
 * [id] 为全应用唯一的小写标识（例如 `"hicar"`、`"android-auto"`、`"carplay"`）；
 * [builtIn] 为 true 表示内置核心协议（华为 HiCar），false 表示可随时按模块切割的外部扩展协议。
 */
data class ProjectionProtocol(
    val id: String,
    val displayName: String,
    val summary: String,
    val transports: Set<ProjectionTransport>,
    val builtIn: Boolean = false,
) {
    init {
        require(id.isNotBlank()) { "协议 id 不能为空" }
        require(displayName.isNotBlank()) { "协议名称不能为空" }
        require(transports.isNotEmpty()) { "协议至少声明一种传输方式" }
    }
}

/** 与具体协议无关的统一连接生命周期阶段。 */
enum class ProjectionPhase {
    IDLE,
    PREPARING,
    WAITING,
    PAIRING,
    CONNECTING,
    PROJECTING,
    STOPPING,
    ;

    val isActive: Boolean get() = this != IDLE
}

/**
 * 投屏画面视图状态：只包含渲染全屏投屏界面所需的通用字段，
 * 与华为 HiCar 或任何扩展协议的私有状态机解耦。
 */
data class ProjectionViewState(
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val firstFrame: Boolean = false,
    val decoderProblem: String? = null,
    val fullScreen: Boolean = true,
)

/**
 * 单个协议后端向宿主暴露的统一状态快照。
 */
data class ProjectionBackendState(
    val protocolId: String,
    val phase: ProjectionPhase = ProjectionPhase.IDLE,
    val attempt: Int = 0,
    val deviceName: String? = null,
    val statusDetail: String? = null,
    val view: ProjectionViewState = ProjectionViewState(),
) {
    val isActive: Boolean get() = phase.isActive
    val isProjecting: Boolean get() = phase == ProjectionPhase.PROJECTING
}
