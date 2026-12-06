package io.github.dongshull.caro.startup

import io.github.dongshull.caro.input.CaroWheelKeyService
import io.github.dongshull.caro.wireless.WirelessPermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HeadUnitAuthCheckerTest {

    @Test
    fun android13ReportsAllSixItemsAndCountsCorrectly() {
        val granted = setOf(
            WirelessPermissions.BLUETOOTH_CONNECT,
            WirelessPermissions.BLUETOOTH_ADVERTISE,
            WirelessPermissions.NEARBY_WIFI_DEVICES,
            "android.permission.RECORD_AUDIO",
        )
        val report = HeadUnitAuthChecker.evaluate(
            sdkInt = 33,
            hasPermission = { it in granted },
            canDrawOverlays = false,
            accessibilityState = CaroWheelKeyService.BindState.DISABLED,
        )
        assertEquals(6, report.totalCount)
        assertEquals(2, report.grantedCount)
        assertEquals(4, report.missingCount)
        assertFalse(report.allGranted)
        assertTrue(WirelessPermissions.FINE_LOCATION in report.allMissingRuntimePermissions)
        assertTrue(WirelessPermissions.POST_NOTIFICATIONS in report.allMissingRuntimePermissions)
    }

    @Test
    fun marksNeedsRebindWhenAccessibilityEnabledButNotBound() {
        val report = HeadUnitAuthChecker.evaluate(
            sdkInt = 31,
            hasPermission = { true },
            canDrawOverlays = true,
            accessibilityState = CaroWheelKeyService.BindState.ENABLED_NOT_BOUND,
        )
        assertEquals(5, report.totalCount)
        assertEquals(4, report.grantedCount)
        assertEquals(1, report.missingCount)
        val a11y = report.items.first { it.id == AuthItemId.ACCESSIBILITY }
        assertEquals(AuthItemState.NEEDS_REBIND, a11y.state)
    }

    @Test
    fun android9OmitsNotificationAndOverlayAndReportsAllGranted() {
        val report = HeadUnitAuthChecker.evaluate(
            sdkInt = 28,
            hasPermission = { true },
            canDrawOverlays = false,
            accessibilityState = CaroWheelKeyService.BindState.BOUND,
        )
        assertEquals(4, report.totalCount)
        assertEquals(4, report.grantedCount)
        assertTrue(report.allGranted)
        assertTrue(report.allMissingRuntimePermissions.isEmpty())
    }
}
