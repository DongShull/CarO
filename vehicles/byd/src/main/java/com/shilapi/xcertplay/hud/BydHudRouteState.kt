package com.shilapi.xcertplay.hud

import org.caro.receiver.vehicle.api.VehicleNavigationGuidance

internal data class BydHudGuidance(
    val distanceMeters: Int,
    val maneuver: Int,
    val gaode: Int = 0,
    val road: String = "",
    val arrivalEpochSeconds: Long? = null,
    val remainingSeconds: Long? = null,
    val remainingAtMillis: Long? = null,
)

internal data class BydAppleManeuver(
    val distanceMeters: Int,
    val type: Int,
    val drivingSide: Int,
    val road: String = "",
    val remainingSeconds: Long? = null,
    val remainingMeters: Long? = null,
    val arrivalEpochSeconds: Long? = null,
)

internal enum class BydHudRouteChange {
    NONE,
    GUIDANCE,
    CLEAR,
}

/**
 * 车型侧导航引导状态：只消费协议手指解析后的中性 [VehicleNavigationGuidance]，
 * 过期（[VehicleNavigationGuidance.validUntilNanos]）即视为无引导，不拿旧引导继续显示。
 */
internal class BydHudRouteState {
    private var latest: VehicleNavigationGuidance? = null

    fun update(guidance: VehicleNavigationGuidance?) {
        latest = guidance
    }

    fun clear(): Boolean {
        val had = latest != null
        latest = null
        return had
    }

    fun current(nowNanos: Long = System.nanoTime()): BydHudGuidance? {
        val guidance = currentGuidance(nowNanos) ?: return null
        val gaode = BydManeuverCodes.gaode(guidance.maneuver, guidance.roundaboutExit, guidance.leftHandTraffic)
        return BydHudGuidance(
            distanceMeters = guidance.distanceMeters,
            maneuver = BydManeuverCodes.hudArrow(gaode),
            gaode = gaode,
            road = guidance.road,
            arrivalEpochSeconds = guidance.arrivalEpochSeconds,
            remainingSeconds = guidance.remainingSeconds,
            remainingAtMillis = guidance.remainingAtMillis,
        )
    }

    fun currentGuidance(nowNanos: Long = System.nanoTime()): VehicleNavigationGuidance? {
        val guidance = latest ?: return null
        return if (nowNanos >= guidance.validUntilNanos) null else guidance
    }
}
