package io.github.dongshull.caro.projection.api

/** 协议支持的物理传输方式。 */
enum class ProjectionTransport {
    WIRED,
    WIRELESS,
}

/**
 * 协议专属诊断日志接口描述（为华为 HiCar、苹果 CarPlay、后续 ICCOA CarLink 等所有协议预留统一日志通道）：
 * - [channelId]：日志通道唯一标识（通常与协议 id 一致，如 `"hicar"`、`"carplay"`、`"carlink"`）；
 * - [badge]：日志行与诊断筛选按钮上的简称标识（如 `"HiCar"`、`"CarPlay"`、`"CarLink"`）；
 * - [tagPrefixes]：归属该协议的日志标签前缀（大小写不敏感匹配，宿主自动将匹配日志归入对应协议通道并打上 `[badge]` 标识）。
 */
data class ProjectionLogProfile(
    val channelId: String,
    val badge: String,
    val tagPrefixes: Set<String> = emptySet(),
) {
    init {
        require(channelId.isNotBlank()) { "日志通道 id 不能为空" }
        require(badge.isNotBlank()) { "日志标识不能为空" }
    }

    override fun hashCode(): Int {
        var result = channelId.hashCode()
        result = 31 * result + badge.hashCode()
        result = 31 * result + tagPrefixes.hashCode()
        return result
    }
}

/**
 * 投屏协议的身份描述。
 *
 * [id] 为全应用唯一的小写标识（例如 `"hicar"`、`"carplay"`、`"carlink"`）；
 * [builtIn] 为 true 表示内置核心协议（华为 HiCar），false 表示可随时按模块切割的外部扩展协议。
 */
data class ProjectionProtocol(
    val id: String,
    val displayName: String,
    val summary: String,
    val transports: Set<ProjectionTransport>,
    val builtIn: Boolean = false,
    val logProfile: ProjectionLogProfile? = null,
) {
    init {
        require(id.isNotBlank()) { "协议 id 不能为空" }
        require(displayName.isNotBlank()) { "协议名称不能为空" }
        require(transports.isNotEmpty()) { "协议至少声明一种传输方式" }
    }

    /** 若协议未单独指定 [logProfile]，按协议 id 自动生成默认日志配置，新协议接入零漏配。 */
    fun effectiveLogProfile(): ProjectionLogProfile =
        logProfile ?: ProjectionLogProfile(
            channelId = id,
            badge = displayName,
            tagPrefixes = setOf("CarO-$id"),
        )

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + displayName.hashCode()
        result = 31 * result + summary.hashCode()
        result = 31 * result + transports.hashCode()
        result = 31 * result + if (builtIn) 1231 else 1237
        result = 31 * result + (logProfile?.hashCode() ?: 0)
        return result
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
) {
    override fun hashCode(): Int {
        var result = videoWidth
        result = 31 * result + videoHeight
        result = 31 * result + if (firstFrame) 1231 else 1237
        result = 31 * result + (decoderProblem?.hashCode() ?: 0)
        result = 31 * result + if (fullScreen) 1231 else 1237
        return result
    }
}

/** 协议可选连接模式项（例如无线车机热点、无线 Wi-Fi 直连、有线 USB）。 */
data class ProjectionModeOption(
    val id: String,
    val label: String,
    val description: String = "",
    val transport: ProjectionTransport = ProjectionTransport.WIRELESS,
) {
    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + label.hashCode()
        result = 31 * result + description.hashCode()
        result = 31 * result + transport.hashCode()
        return result
    }
}

/** 扩展协议暴露给宿主设置页的通用布尔开关项（宿主无需依赖具体扩展模块即可渲染与切换）。 */
data class ProjectionToggleOption(
    val id: String,
    val title: String,
    val summary: String,
    val description: String = "",
    val checked: Boolean = false,
    val note: String? = null,
    val noteWarn: Boolean = false,
    val group: String = GROUP_GENERAL,
) {
    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + title.hashCode()
        result = 31 * result + summary.hashCode()
        result = 31 * result + description.hashCode()
        result = 31 * result + if (checked) 1231 else 1237
        result = 31 * result + (note?.hashCode() ?: 0)
        result = 31 * result + if (noteWarn) 1231 else 1237
        result = 31 * result + group.hashCode()
        return result
    }

    companion object {
        const val GROUP_GENERAL = "general"
        const val GROUP_BYD = "byd"
    }
}

/**
 * HiCar 与 CarPlay 共用的统一投屏 Wi-Fi 频段偏好（改进 8）：
 * - [AUTO]：自动（5 GHz 可用且链路健康时优先 5 GHz，不支持或连接劣化时自动回退 2.4 GHz）；
 * - [BAND_2_4_GHZ]：强制 2.4 GHz；
 * - [BAND_5_GHZ]：优先 5 GHz（硬件不支持或固件拒绝时仍自动回退 2.4 GHz 并记日志）。
 */
object ProjectionWifiBand {
    const val AUTO = 0
    const val BAND_2_4_GHZ = 2
    const val BAND_5_GHZ = 5

    fun sanitize(value: Int): Int = when (value) {
        BAND_2_4_GHZ -> BAND_2_4_GHZ
        BAND_5_GHZ -> BAND_5_GHZ
        else -> AUTO
    }
}

/**
 * 宿主从通用设置读取后下发给任意协议后端的统一画面、音频、昼夜、蓝牙目标、Wi-Fi 频段与按键参数（HiCar 与所有扩展协议共用一套设置）。
 */
data class ProjectionSessionOptions(
    val widthPx: Int = 1280,
    val heightPx: Int = 720,
    val dpi: Int = 160,
    val fps: Int = 60,
    val fullScreen: Boolean = true,
    val audioOutputEnabled: Boolean = true,
    val micEnabled: Boolean = true,
    val mediaKeysEnabled: Boolean = true,
    val nightMode: Boolean = false,
    val dropCarBluetoothMusic: Boolean = false,
    val dropCarBluetoothCall: Boolean = true,
    val bydClusterSong: Boolean = false,
    val preferredBluetoothAddress: String? = null,
    val wifiScanPauseEnabled: Boolean = false,
    val audioMediaStream: Int = -1,
    val audioNavigationStream: Int = -1,
    val audioNavigationGainDb: Int = 0,
    val audioDelayMillis: Int = 0,
    val disableInternalAutoReconnect: Boolean = false,
    val wifiBandPreference: Int = ProjectionWifiBand.AUTO,
) {
    override fun hashCode(): Int {
        var result = widthPx
        result = 31 * result + heightPx
        result = 31 * result + dpi
        result = 31 * result + fps
        result = 31 * result + if (fullScreen) 1231 else 1237
        result = 31 * result + if (audioOutputEnabled) 1231 else 1237
        result = 31 * result + if (micEnabled) 1231 else 1237
        result = 31 * result + if (mediaKeysEnabled) 1231 else 1237
        result = 31 * result + if (nightMode) 1231 else 1237
        result = 31 * result + if (dropCarBluetoothMusic) 1231 else 1237
        result = 31 * result + if (dropCarBluetoothCall) 1231 else 1237
        result = 31 * result + if (bydClusterSong) 1231 else 1237
        result = 31 * result + (preferredBluetoothAddress?.hashCode() ?: 0)
        result = 31 * result + if (wifiScanPauseEnabled) 1231 else 1237
        result = 31 * result + audioMediaStream
        result = 31 * result + audioNavigationStream
        result = 31 * result + audioNavigationGainDb
        result = 31 * result + audioDelayMillis
        result = 31 * result + if (disableInternalAutoReconnect) 1231 else 1237
        result = 31 * result + wifiBandPreference
        return result
    }
}

/** 扩展协议可选上报的连接站点。 */
enum class ProjectionConnectionStage {
    AUTHENTICATION, NETWORK, NEGOTIATION, FIRST_FRAME
}

/**
 * 单个协议后端向宿主暴露的统一状态快照。
 */
data class ProjectionBackendState(
    val protocolId: String,
    val phase: ProjectionPhase = ProjectionPhase.IDLE,
    val attempt: Int = 0,
    val deviceName: String? = null,
    val bluetoothAddress: String? = null,
    val statusDetail: String? = null,
    val errorMessage: String? = null,
    val view: ProjectionViewState = ProjectionViewState(),
    val mediaAudioActive: Boolean = false,
    val suggestWiredFallback: Boolean = false,
    val connectionStage: ProjectionConnectionStage? = null,
) {
    val isActive: Boolean get() = phase.isActive
    val isProjecting: Boolean get() = phase == ProjectionPhase.PROJECTING

    override fun hashCode(): Int {
        var result = protocolId.hashCode()
        result = 31 * result + phase.hashCode()
        result = 31 * result + attempt
        result = 31 * result + (deviceName?.hashCode() ?: 0)
        result = 31 * result + (bluetoothAddress?.hashCode() ?: 0)
        result = 31 * result + (statusDetail?.hashCode() ?: 0)
        result = 31 * result + (errorMessage?.hashCode() ?: 0)
        result = 31 * result + view.hashCode()
        result = 31 * result + if (mediaAudioActive) 1231 else 1237
        result = 31 * result + if (suggestWiredFallback) 1231 else 1237
        result = 31 * result + (connectionStage?.hashCode() ?: 0)
        return result
    }
}
