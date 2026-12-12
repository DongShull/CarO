package com.shilapi.xcertplay.network

import android.net.wifi.WifiInfo
import com.shilapi.xcertplay.transport.Iap2WirelessSecurity
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ExistingWifiSecurityTest {
    @Test
    fun advertisesTheObservedPersonalSecurityType() {
        assertEquals(Iap2WirelessSecurity.WPA3_ONLY, existingWifiWirelessSecurity(WifiInfo.SECURITY_TYPE_SAE))
        assertEquals(Iap2WirelessSecurity.WPA_WPA2, existingWifiWirelessSecurity(WifiInfo.SECURITY_TYPE_PSK))
        assertEquals(Iap2WirelessSecurity.WPA_WPA2, existingWifiWirelessSecurity(WifiInfo.SECURITY_TYPE_UNKNOWN))
        assertNull(existingWifiWirelessSecurity(WifiInfo.SECURITY_TYPE_OPEN))
        assertNull(existingWifiWirelessSecurity(WifiInfo.SECURITY_TYPE_EAP))
    }
}
