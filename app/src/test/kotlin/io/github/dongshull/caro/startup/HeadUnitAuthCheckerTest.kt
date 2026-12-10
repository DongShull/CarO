package io.github.dongshull.caro.startup

import io.github.dongshull.caro.adb.AdbAuthState
import io.github.dongshull.caro.input.CaroWheelKeyService
import io.github.dongshull.caro.update.AppUpdater
import io.github.dongshull.caro.wireless.WirelessPermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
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

    @Test
    fun includesOptionalAdbAndWriteSecureSettingsWithoutBlockingCoreReady() {
        val report = HeadUnitAuthChecker.evaluate(
            sdkInt = 30,
            hasPermission = { it != "android.permission.WRITE_SECURE_SETTINGS" },
            canDrawOverlays = true,
            accessibilityState = CaroWheelKeyService.BindState.BOUND,
            adbState = AdbAuthState.NOT_APPROVED,
            writeSecureSettingsGranted = false,
            packageName = "io.github.dongshull.caro",
        )
        assertTrue(report.allRequiredGranted)
        assertFalse(report.allGranted)
        assertEquals(5, report.requiredCount)
        assertEquals(7, report.totalCount)

        val adbItem = report.items.first { it.id == AuthItemId.ADB_PAIRING }
        assertTrue(adbItem.optional)
        assertEquals(AuthItemState.MISSING, adbItem.state)

        val secureItem = report.items.first { it.id == AuthItemId.WRITE_SECURE_SETTINGS }
        assertTrue(secureItem.optional)
        assertNotNull(secureItem.copyCommand)
        assertTrue("pm grant io.github.dongshull.caro android.permission.WRITE_SECURE_SETTINGS" in secureItem.copyCommand!!)
    }

    @Test
    fun versionedWizardDoesNotRePromptUpgradedUsersWithApprovedOrDisabledAdb() {
        assertTrue(HeadUnitAuthChecker.shouldShowWizardOnLaunch(completedVersion = 0, currentVersion = 2, adbState = AdbAuthState.APPROVED))
        assertFalse(HeadUnitAuthChecker.shouldShowWizardOnLaunch(completedVersion = 2, currentVersion = 2, adbState = AdbAuthState.NOT_APPROVED))
        assertFalse(HeadUnitAuthChecker.shouldShowWizardOnLaunch(completedVersion = 1, currentVersion = 2, adbState = AdbAuthState.APPROVED))
        assertFalse(HeadUnitAuthChecker.shouldShowWizardOnLaunch(completedVersion = 1, currentVersion = 2, adbState = AdbAuthState.ADB_OFF))
        assertTrue(HeadUnitAuthChecker.shouldShowWizardOnLaunch(completedVersion = 1, currentVersion = 2, adbState = AdbAuthState.NOT_APPROVED))
    }

    @Test
    fun unknownAppsItemAutoPassesOnBydAndRequiresGrantOnStandardAndroid() {
        val bydStatus = AppUpdater.evaluateUnknownInstallStatus(sdkInt = 29, isByd = true, canRequestInstalls = false)
        assertEquals(AppUpdater.UnknownInstallStatus.HANDLED_BY_BYD_SYSTEM, bydStatus)
        val bydReport = HeadUnitAuthChecker.evaluate(
            sdkInt = 29,
            hasPermission = { true },
            canDrawOverlays = true,
            accessibilityState = CaroWheelKeyService.BindState.BOUND,
            unknownInstallStatus = bydStatus,
        )
        val bydUnknown = bydReport.items.first { it.id == AuthItemId.UNKNOWN_APPS }
        assertTrue(bydUnknown.isGranted)
        assertTrue("无需授权" in bydUnknown.summary)
        assertTrue(bydReport.allRequiredGranted)

        val stdMissing = AppUpdater.evaluateUnknownInstallStatus(sdkInt = 29, isByd = false, canRequestInstalls = false)
        assertEquals(AppUpdater.UnknownInstallStatus.MISSING, stdMissing)
        val stdReport = HeadUnitAuthChecker.evaluate(
            sdkInt = 29,
            hasPermission = { true },
            canDrawOverlays = true,
            accessibilityState = CaroWheelKeyService.BindState.BOUND,
            unknownInstallStatus = stdMissing,
        )
        val stdUnknown = stdReport.items.first { it.id == AuthItemId.UNKNOWN_APPS }
        assertFalse(stdUnknown.isGranted)
        assertFalse(stdReport.allRequiredGranted)
    }

    @Test
    fun android9FailsLocationItemWhenSystemLocationSwitchIsOff() {
        val report = HeadUnitAuthChecker.evaluate(
            sdkInt = 28,
            hasPermission = { true },
            canDrawOverlays = false,
            accessibilityState = CaroWheelKeyService.BindState.BOUND,
            locationServiceEnabled = false,
            includeOptionalOverlayOnPreQ = true,
        )
        val loc = report.items.first { it.id == AuthItemId.LOCATION }
        assertEquals(AuthItemState.MISSING, loc.state)
        assertTrue(loc.needsLocationSwitch)
        assertFalse(report.allRequiredGranted)

        // Android 9 上缺失悬浮窗且设备支持设置页时作为可选建议项展示（覆盖 XGIMI）
        val overlay = report.items.first { it.id == AuthItemId.OVERLAY }
        assertTrue(overlay.optional)
        assertEquals(AuthItemState.MISSING, overlay.state)
    }

    @Test
    fun android13ShowsRestrictedSettingsHintAndAndroid15DetectsPrivateSpace() {
        val r13 = HeadUnitAuthChecker.evaluate(
            sdkInt = 33,
            hasPermission = { true },
            canDrawOverlays = true,
            accessibilityState = CaroWheelKeyService.BindState.DISABLED,
            locationServiceEnabled = false,
        )
        // Android 13+ 无线建热点已由 NEARBY_WIFI_DEVICES 接管，定位开关关闭不卡住 LOCATION（已有精确定位权限）
        val loc13 = r13.items.first { it.id == AuthItemId.LOCATION }
        assertEquals(AuthItemState.GRANTED, loc13.state)
        assertFalse(loc13.needsLocationSwitch)
        val a11y13 = r13.items.first { it.id == AuthItemId.ACCESSIBILITY }
        assertTrue(a11y13.needsRestrictedSettingsHint)

        val r15 = HeadUnitAuthChecker.evaluate(
            sdkInt = 35,
            hasPermission = { true },
            canDrawOverlays = true,
            accessibilityState = CaroWheelKeyService.BindState.BOUND,
            inPrivateSpace = true,
        )
        val ps = r15.items.firstOrNull { it.id == AuthItemId.PRIVATE_SPACE }
        assertNotNull(ps)
        assertTrue(ps.optional)
    }

    @Test
    fun unsupportedCapabilitiesAreDistinguishedFromMissingOnStreamlinedFirmware() {
        val report = HeadUnitAuthChecker.evaluate(
            sdkInt = 28,
            hasPermission = { true },
            canDrawOverlays = true,
            accessibilityState = CaroWheelKeyService.BindState.DISABLED,
            adbState = AdbAuthState.ADB_OFF,
            writeSecureSettingsGranted = false,
            accessibilitySettingsAvailable = false,
        )
        val a11y = report.items.first { it.id == AuthItemId.ACCESSIBILITY }
        val adb = report.items.first { it.id == AuthItemId.ADB_PAIRING }
        val secure = report.items.first { it.id == AuthItemId.WRITE_SECURE_SETTINGS }
        assertEquals(AuthItemState.UNSUPPORTED, a11y.state)
        assertEquals(AuthItemState.UNSUPPORTED, adb.state)
        assertEquals(AuthItemState.UNSUPPORTED, secure.state)
        assertEquals(3, report.unsupportedCount)
        assertTrue(report.allRequiredGranted)
        assertTrue(report.allGranted)
    }
    @Test
    fun bydWithAdbOffCanRetryAndUnusedFeaturesAreOptional() {
        val report = HeadUnitAuthChecker.evaluate(
            sdkInt = 32,
            hasPermission = { false },
            canDrawOverlays = false,
            accessibilityState = CaroWheelKeyService.BindState.DISABLED,
            adbState = AdbAuthState.ADB_OFF,
            retryableAdbOff = true,
            wirelessRequired = false,
            microphoneRequired = false,
            accessibilityRequired = false,
            overlayNeeded = false,
        )
        assertEquals(AuthItemState.MISSING, report.items.first { it.id == AuthItemId.ADB_PAIRING }.state)
        assertTrue(report.items.filter { it.id in setOf(
            AuthItemId.WIRELESS, AuthItemId.LOCATION, AuthItemId.MICROPHONE,
            AuthItemId.ACCESSIBILITY, AuthItemId.OVERLAY,
        ) }.all { it.optional })
    }
}
