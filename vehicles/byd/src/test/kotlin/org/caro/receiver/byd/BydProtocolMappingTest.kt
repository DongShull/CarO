package org.caro.receiver.byd

import com.shilapi.xcertplay.hud.BydClusterFrame
import com.shilapi.xcertplay.hud.BydHudRouteState
import com.shilapi.xcertplay.hud.BydManeuverCodes
import org.caro.receiver.vehicle.api.VehicleNavigationGuidance
import org.caro.receiver.vehicle.api.VehicleNavigationManeuver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** 回归：车型侧只吃中性导航引导，映射出的 HUD 箭头/仪表图标与原 BYD 映射表逐项一致。 */
class BydProtocolMappingTest {
    @Test
    fun neutralManeuverMapsToOriginalHudAndClusterValues() {
        assertEquals(BydManeuverCodes.LEFT, BydManeuverCodes.gaode(VehicleNavigationManeuver.LEFT))
        assertEquals(BydManeuverCodes.SHARP_LEFT, BydManeuverCodes.gaode(VehicleNavigationManeuver.SHARP_LEFT))
        assertEquals(BydManeuverCodes.ROUNDABOUT_ENTER, BydManeuverCodes.gaode(VehicleNavigationManeuver.ROUNDABOUT_ENTER))
        assertEquals(BydManeuverCodes.ROUNDABOUT_EXIT, BydManeuverCodes.gaode(VehicleNavigationManeuver.ROUNDABOUT_EXIT))
        assertEquals(34 + 2, BydManeuverCodes.gaode(
            VehicleNavigationManeuver.ROUNDABOUT, roundaboutExit = 2, leftHand = true,
        ))
        assertEquals(24 + 2, BydManeuverCodes.gaode(
            VehicleNavigationManeuver.ROUNDABOUT, roundaboutExit = 2, leftHand = false,
        ))
        assertEquals(BydManeuverCodes.gaode(VehicleNavigationManeuver.ROUNDABOUT_ENTER),
            BydManeuverCodes.gaode(VehicleNavigationManeuver.ROUNDABOUT, roundaboutExit = 11, leftHand = false))

        val left = BydClusterFrame.from(guidance(VehicleNavigationManeuver.LEFT, 120))
        assertEquals(2, left.icon)
        assertEquals(120, left.distanceMeters)
        val roundabout = BydClusterFrame.from(
            guidance(VehicleNavigationManeuver.ROUNDABOUT, 300, exit = 3, leftHand = true),
        )
        assertEquals(17, roundabout.icon)
        assertEquals(3, roundabout.roundaboutExit)
        val destination = BydClusterFrame.from(guidance(VehicleNavigationManeuver.DESTINATION, 50))
        assertEquals(15, destination.icon)
    }

    @Test
    fun hudRouteStateExpiresStaleGuidanceInsteadOfShowingOldValue() {
        val state = BydHudRouteState()
        state.update(guidance(VehicleNavigationManeuver.RIGHT, 80, validUntil = 1_000L))
        val before = state.current(nowNanos = 999L)
        assertEquals(BydManeuverCodes.hudArrow(BydManeuverCodes.RIGHT), before?.maneuver)
        assertNull(state.current(nowNanos = 1_000L), "过期引导必须视为无引导")
    }

    private fun guidance(
        maneuver: VehicleNavigationManeuver,
        distance: Int,
        exit: Int = 0,
        leftHand: Boolean = false,
        validUntil: Long = Long.MAX_VALUE,
    ) = VehicleNavigationGuidance(
        distanceMeters = distance,
        maneuver = maneuver,
        roundaboutExit = exit,
        leftHandTraffic = leftHand,
        validUntilNanos = validUntil,
    )
}
