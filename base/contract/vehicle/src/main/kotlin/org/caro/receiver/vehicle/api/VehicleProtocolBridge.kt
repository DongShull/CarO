package org.caro.receiver.vehicle.api

// ============================================================================================
// 协议 → 车型 的中性输出契约（由 base/app 把协议手势/引导转成这些中性数据后交给当前车型）
// 车型适配只消费中性数据，不依赖、不认识任何投屏协议模块。
// ============================================================================================

/** 中性导航动作（与协议帧/车机私有码无关）。 */
enum class VehicleNavigationManeuver {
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

/** 中性导航引导快照。 */
data class VehicleNavigationGuidance(
    val distanceMeters: Int,
    val maneuver: VehicleNavigationManeuver,
    val roundaboutExit: Int = 0,
    val leftHandTraffic: Boolean = false,
    val road: String = "",
    val remainingMeters: Long? = null,
    val remainingSeconds: Long? = null,
    val arrivalEpochSeconds: Long? = null,
    val remainingAtMillis: Long? = null,
    /** `System.nanoTime()` 时基的失效时刻；过期后按无引导清除。 */
    val validUntilNanos: Long = Long.MAX_VALUE,
)

/** 中性媒体卡片（歌名/歌手/播放状态）。 */
data class VehicleMediaMetadata(
    val title: String?,
    val artist: String?,
    val playing: Boolean,
)

/** 通话阶段（中性枚举）。 */
enum class VehicleCallPhase {
    IDLE,
    RINGING,
    DIALING,
    ACTIVE,
}

/**
 * 车型对协议输出的适配插槽（第 6 组的扩展）：导航 HUD/仪表、媒体歌名、通话通道、蓝牙挂起、
 * Wi-Fi 扫描暂停租约等。全部方法都有安全默认空实现；`null` 表示该车型没有这类输出。
 */
interface VehicleProtocolOutputs {
    fun onNavigationSessionStarted() {}

    fun onNavigationSessionEnded(preserveTurnOverlay: Boolean = false) {}

    fun onNavigationGuidance(guidance: VehicleNavigationGuidance?) {}

    fun onMediaCard(card: VehicleMediaMetadata?) {}

    fun onCallPhase(phase: VehicleCallPhase) {}

    fun attachNavigationLog(owner: Any, sink: (String) -> Unit) {}

    fun detachNavigationLog(owner: Any) {}

    fun suspendVehicleBluetooth(
        owner: Any,
        delayMillis: Long = 0L,
        log: (String) -> Unit = {},
        stillActive: () -> Boolean = { true },
    ) {}

    fun resumeVehicleBluetooth(owner: Any, log: (String) -> Unit = {}) {}

    fun resumeVehicleBluetoothAndWait(timeoutMillis: Long = 5_000L): Boolean = true

    fun isVehicleBluetoothSuspended(): Boolean = false

    fun supportsVehiclePhoneAudio(): Boolean = false

    fun isVehiclePhoneAudioEnabled(): Boolean = false

    fun setVehiclePhoneAudio(enabled: Boolean) {}

    fun shouldUseVehiclePhoneAudio(): Boolean = false

    fun onVehicleClusterSongOption(enabled: Boolean) {}

    fun navigationOutputEnabled(): Boolean = false

    fun navigationReceivers(): List<String> = emptyList()

    fun acquireWifiScanPause(owner: Any, log: (String) -> Unit) {}

    fun releaseWifiScanPause(owner: Any, log: (String) -> Unit) {}

    fun restoreWifiScanPauseOnStartup() {}

    /** 车型切换 / 应用退出时释放输出资源。 */
    fun teardown() {}
}
