package io.github.dongshull.caro.wireless

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** 全版本无线建热点/直连失败错误映射表（0.3.52 改进 2）单测。 */
class WirelessErrorMapperTest {

    @Test
    fun mapsLocationModeDisabledOnAndroid9() {
        val mapped = WirelessErrorMapper.classify("Location mode is not enabled.", sdkInt = 28)
        assertNotNull(mapped)
        assertEquals(WirelessErrorMapper.Category.LOCATION_DISABLED, mapped.category)
        assertEquals(WirelessErrorMapper.QuickAction.OPEN_LOCATION_SETTINGS, mapped.action)
    }

    @Test
    fun mapsNearbyWifiDevicesMissingOnAndroid13() {
        val mapped = WirelessErrorMapper.classify("Requires NEARBY_WIFI_DEVICES permission", sdkInt = 33)
        assertNotNull(mapped)
        assertEquals(WirelessErrorMapper.Category.NEARBY_WIFI_PERMISSION, mapped.category)
        assertEquals(WirelessErrorMapper.QuickAction.REQUEST_PERMISSIONS, mapped.action)
    }

    @Test
    fun mapsRestrictedSecurityExceptionOnAndroid13Plus() {
        val mapped = WirelessErrorMapper.classify("SecurityException: restricted settings blocked", sdkInt = 34)
        assertNotNull(mapped)
        assertEquals(WirelessErrorMapper.Category.RESTRICTED_OR_SECURITY, mapped.category)
        assertEquals(WirelessErrorMapper.QuickAction.OPEN_APP_DETAILS, mapped.action)
    }

    @Test
    fun mapsHotspotConflict() {
        val mapped = WirelessErrorMapper.classify("ERROR_INCOMPATIBLE_MODE: tethering already active", sdkInt = 29)
        assertNotNull(mapped)
        assertEquals(WirelessErrorMapper.Category.HOTSPOT_CONFLICT, mapped.category)
        assertEquals(WirelessErrorMapper.QuickAction.OPEN_CARO_SETTINGS, mapped.action)
    }

    @Test
    fun returnsNullForUnknownErrors() {
        assertNull(WirelessErrorMapper.classify("random socket timeout", sdkInt = 30))
        assertNull(WirelessErrorMapper.classify("", sdkInt = 30))
        assertNull(WirelessErrorMapper.classify(null, sdkInt = 30))
    }
}
