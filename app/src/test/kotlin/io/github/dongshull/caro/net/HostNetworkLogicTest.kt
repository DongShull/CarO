package io.github.dongshull.caro.net

import io.github.dongshull.caro.net.HostNetworkLogic.NetworkSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostNetworkLogicTest {

    @Test
    fun offlineOrOnlyOpenHcVpnReturnsNone() {
        assertEquals(HostNetworkKind.NONE, HostNetworkLogic.classify(emptyList()))
        assertFalse(HostNetworkKind.NONE.isConnected)

        val vpnOnly = listOf(
            NetworkSnapshot(
                hasInternet = true,
                isVpn = true,
                isValidated = true,
                isActive = true,
                isOtherTransport = true,
            ),
        )
        assertEquals(HostNetworkKind.NONE, HostNetworkLogic.classify(vpnOnly))
    }

    @Test
    fun distinguishesWifiEthernetAndCellularGenerations() {
        assertEquals(
            HostNetworkKind.WIFI,
            HostNetworkLogic.classify(listOf(NetworkSnapshot(hasInternet = true, isWifi = true, isActive = true))),
        )
        assertEquals(
            HostNetworkKind.ETHERNET,
            HostNetworkLogic.classify(listOf(NetworkSnapshot(hasInternet = true, isEthernet = true, isActive = true))),
        )
        assertEquals(
            HostNetworkKind.CELLULAR_5G,
            HostNetworkLogic.classify(
                listOf(NetworkSnapshot(hasInternet = true, isCellular = true, cellularSubtype = HostNetworkLogic.TYPE_NR)),
            ),
        )
        assertEquals(
            HostNetworkKind.CELLULAR_4G,
            HostNetworkLogic.classify(
                listOf(NetworkSnapshot(hasInternet = true, isCellular = true, cellularSubtype = HostNetworkLogic.TYPE_LTE)),
            ),
        )
        assertEquals(
            HostNetworkKind.CELLULAR_4G,
            HostNetworkLogic.classify(
                listOf(NetworkSnapshot(hasInternet = true, isCellular = true, cellularSubtype = HostNetworkLogic.TYPE_LTE_CA)),
            ),
        )
        assertEquals(
            HostNetworkKind.CELLULAR_3G,
            HostNetworkLogic.classify(
                listOf(NetworkSnapshot(hasInternet = true, isCellular = true, cellularSubtype = HostNetworkLogic.TYPE_HSPAP)),
            ),
        )
        assertEquals(
            HostNetworkKind.CELLULAR_2G,
            HostNetworkLogic.classify(
                listOf(NetworkSnapshot(hasInternet = true, isCellular = true, cellularSubtype = HostNetworkLogic.TYPE_EDGE)),
            ),
        )
        assertEquals(
            HostNetworkKind.CELLULAR,
            HostNetworkLogic.classify(
                listOf(NetworkSnapshot(hasInternet = true, isCellular = true, cellularSubtype = HostNetworkLogic.TYPE_UNKNOWN)),
            ),
        )
        assertTrue(HostNetworkKind.CELLULAR_5G.isConnected)
    }

    @Test
    fun supportsUnvalidatedChinaHeadUnitNetworksAndSkipsSuspended() {
        // 国内车机无法访问 gstatic 导致 validated=false，但已连接且具备 INTERNET 能力时应判定为在线
        val chinaWifi = listOf(
            NetworkSnapshot(
                hasInternet = true,
                isValidated = false,
                isConnectedInfo = true,
                isWifi = true,
            ),
        )
        assertEquals(HostNetworkKind.WIFI, HostNetworkLogic.classify(chinaWifi))

        val suspended = listOf(
            NetworkSnapshot(
                hasInternet = true,
                isValidated = true,
                isNotSuspended = false,
                isWifi = true,
            ),
        )
        assertEquals(HostNetworkKind.NONE, HostNetworkLogic.classify(suspended))
    }

    @Test
    fun ignoresVpnAndPrefersActiveRealNetwork() {
        val mixed = listOf(
            NetworkSnapshot(hasInternet = true, isVpn = true, isValidated = true, isActive = true, isOtherTransport = true),
            NetworkSnapshot(hasInternet = true, isCellular = true, isValidated = true, cellularSubtype = HostNetworkLogic.TYPE_LTE),
            NetworkSnapshot(hasInternet = true, isWifi = true, isValidated = true, isActive = false),
        )
        // VPN 被过滤，同等 validated 下优先 Wi-Fi
        assertEquals(HostNetworkKind.WIFI, HostNetworkLogic.classify(mixed))

        val activeCellular = listOf(
            NetworkSnapshot(hasInternet = true, isWifi = true, isValidated = true, isActive = false),
            NetworkSnapshot(hasInternet = true, isCellular = true, isValidated = true, isActive = true, cellularSubtype = HostNetworkLogic.TYPE_NR),
        )
        assertEquals(HostNetworkKind.CELLULAR_5G, HostNetworkLogic.classify(activeCellular))
    }
}
