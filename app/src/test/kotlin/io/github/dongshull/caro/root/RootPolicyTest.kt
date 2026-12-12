package io.github.dongshull.caro.root

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RootPolicyTest {
    @Test
    fun rootUidMustBeExactlyZero() {
        assertTrue(RootAccess.hasRootUid("uid=0(root) gid=0(root)"))
        assertTrue(RootAccess.hasRootUid("uid=0(root) gid=0(root) groups=0(root) context=u:r:su:s0"))
        assertFalse(RootAccess.hasRootUid("uid=1000(system) gid=1000(system)"))
        assertFalse(RootAccess.hasRootUid("uid=10000(u0_a0)"))
        assertFalse(RootAccess.hasRootUid("not authorized"))
    }

    @Test
    fun interfaceNamesAreRestrictedForShellCommands() {
        assertTrue(RootWifi.validInterfaceName("wlan0"))
        assertTrue(RootWifi.validInterfaceName("ap0"))
        assertTrue(RootWifi.validInterfaceName("p2p-wlan0-0"))
        assertFalse(RootWifi.validInterfaceName("wlan0; rm -rf /"))
        assertFalse(RootWifi.validInterfaceName("wlan0 station dump"))
        assertFalse(RootWifi.validInterfaceName(""))
    }
}
