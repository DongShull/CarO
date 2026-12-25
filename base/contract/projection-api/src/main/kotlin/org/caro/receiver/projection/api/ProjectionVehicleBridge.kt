package org.caro.receiver.projection.api

/**
 * 协议手指 → 宿主/车型输出的中性契约：
 * - 协议只产出与协议帧格式解耦后的中性数据（导航引导、媒体卡片、通话阶段等），不引用任何车型类；
 * - 宿主（base/app）实现并注册 [ProjectionVehicleBridge.sink]，再按当前车型契约转发给 vehicles/<车型>；
 * - generic 构建没有车型输出实现时，默认空实现什么都不做，不伪造成功。
 */
enum class ProjectionManeuver {
    NONE,
    LEFT,
    RIGHT,
    SLIGHT_LEFT,
    SLIGHT_RIGHT,
    SHARP_LEFT,
    SHARP_RIGHT,
    U_TURN_LEFT,
    U_TURN_RIGHT,
    STRAIGHT,
    ROUNDABOUT_ENTER,
    ROUNDABOUT_EXIT,
    ROUNDABOUT,
    DESTINATION,
}

/**
 * 中性导航引导。时间字段沿用协议侧时间基准；[validUntilNanos] 是 `System.nanoTime()` 时基下的失效时刻，
 * 车型输出在定时刷新时发现已过期应按无引导清除（协议侧不再补发时也能收敛，档位/导航拿不到不编造）。
 */
data class ProjectionNavigationGuidance(
    val distanceMeters: Int,
    val maneuver: ProjectionManeuver,
    val roundaboutExit: Int = 0,
    val leftHandTraffic: Boolean = false,
    val road: String = "",
    val remainingMeters: Long? = null,
    val remainingSeconds: Long? = null,
    val arrivalEpochSeconds: Long? = null,
    val remainingAtMillis: Long? = null,
    val validUntilNanos: Long = Long.MAX_VALUE,
)

/** 中性媒体卡片（歌名/歌手/播放状态），供车型仪表歌名输出消费。 */
data class ProjectionMediaCard(
    val title: String?,
    val artist: String?,
    val playing: Boolean,
)

/** 通话阶段（中性枚举）。 */
enum class ProjectionCallPhase {
    IDLE,
    RINGING,
    DIALING,
    ACTIVE,
}

/** 协议侧调用宿主输出能力的唯一入口；方法都带安全默认实现。 */
interface ProjectionVehicleOutputSink {
    /** 导航输出会话开始（初始化 HUD / 仪表导航等）。 */
    fun onNavigationSessionStarted() {}

    /** 导航输出会话结束；[preserveTurnOverlay] 见原转场保留口径。 */
    fun onNavigationSessionEnded(preserveTurnOverlay: Boolean = false) {}

    /** 最新导航引导；null 表示清除。 */
    fun onNavigationGuidance(guidance: ProjectionNavigationGuidance?) {}

    /** 最新媒体卡片；null 表示清空。 */
    fun onMediaCard(card: ProjectionMediaCard?) {}

    /** 通话阶段变化（含回到 IDLE）。 */
    fun onCallPhase(phase: ProjectionCallPhase) {}

    /** 导航输出日志接收端挂接/摘除（原 NavigationOutputLog 口径）。 */
    fun attachNavigationLog(owner: Any, sink: (String) -> Unit) {}

    fun detachNavigationLog(owner: Any) {}

    /** 车机蓝牙挂起/恢复（原 BydBluetoothSuspend 口径，无实现时保持原样不动作）。 */
    fun suspendVehicleBluetooth(
        owner: Any,
        delayMillis: Long = 0L,
        log: (String) -> Unit = {},
        stillActive: () -> Boolean = { true },
    ) {}

    fun resumeVehicleBluetooth(owner: Any, log: (String) -> Unit = {}) {}

    fun resumeVehicleBluetoothAndWait(timeoutMillis: Long = 5_000L): Boolean = true

    fun isVehicleBluetoothSuspended(): Boolean = false

    /** 车机原厂通话通道（减回声）能力开关：不支持时协议不展示对应扩展开关。 */
    fun supportsVehiclePhoneAudio(): Boolean = false

    fun isVehiclePhoneAudioEnabled(): Boolean = false

    fun setVehiclePhoneAudio(enabled: Boolean) {}

    /** 原厂通话通道是否接管了本次通话回声（协议据此关闭自己的回声消除）。 */
    fun shouldUseVehiclePhoneAudio(): Boolean = false

    /** 会话参数里的车型联动歌名开关（由宿主下发给协议，协议只转交车型实现）。 */
    fun onVehicleClusterSongOption(enabled: Boolean) {}

    /** 导航引导统计用：导航输出开关与接收服务列表（仅诊断日志展示）。 */
    fun navigationOutputEnabled(): Boolean = false

    fun navigationReceivers(): List<String> = emptyList()

    /** Wi-Fi 扫描暂停租约（BYD 固件定时全频段扫描的车型侧兜底；无实现时不动作）。 */
    fun acquireWifiScanPause(owner: Any, log: (String) -> Unit) {}

    fun releaseWifiScanPause(owner: Any, log: (String) -> Unit) {}

    fun restoreWifiScanPauseOnStartup() {}
}

/** 宿主注册的中性输出桥；未注册时所有调用落到空实现。 */
object ProjectionVehicleBridge {
    private val noOp: ProjectionVehicleOutputSink = object : ProjectionVehicleOutputSink {}

    @Volatile
    var sink: ProjectionVehicleOutputSink = noOp
        private set

    fun register(sink: ProjectionVehicleOutputSink) {
        this.sink = sink
    }

    fun reset() {
        sink = noOp
    }
}
