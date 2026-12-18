package io.github.dongshull.caro.core.session

import io.github.dongshull.caro.core.auth.PhoneHandshake
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DesktopSessionTest {
    private val phone = PhoneHandshake(
        "private-id", false, false, null,
        Json.parseToJsonElement("""{"deviceId":"private-id","deviceParams":{"supportDesktops":[1,2,3]}}""").jsonObject,
    )

    @Test fun classicPreservesOrderedEntriesOnBothLinks() {
        val desktop = DesktopSession(false, { error("经典档不读记忆") }, { _, _ -> error("经典档不写记忆") })
        desktop.onPhoneAddress("02:66:77:88:99:AA")
        val base = WirelessSynthetic.config()
        val wired = ReceiverConfig(
            Synthetic.IDENTITY, Synthetic.BLUETOOTH, Synthetic.LOCAL_IP, Synthetic.PORT,
            base.display, base.authEnvelopeVersion, base.trustStore,
            onlyParkAllow = true, initialDayNightMode = "day", desktop = desktop,
        )
        val wireless = WirelessReceiverConfig(
            Synthetic.IDENTITY, Synthetic.BLUETOOTH, base.display, base.trustStore,
            onlyParkAllow = false, initialDayNightMode = "night", desktop = desktop,
        )
        assertEquals(wired.authDeviceInfo().toList(), wired.authDeviceInfo(phone).toList())
        assertEquals(wireless.authDeviceInfo().toList(), wireless.authDeviceInfo(phone).toList())
        desktop.onVideoStarted {}
    }

    @Test fun persistOnlyAfterProjectionAndDoNotLogIdentity() {
        val writes = mutableMapOf<String, Int>()
        val logs = mutableListOf<String>()
        val desktop = DesktopSession(true, { if (it == "02:66:77:88:99:AA") 2 else null }, { mac, id -> writes[mac] = id })
        desktop.onPhoneAddress("02:66:77:88:99:aa")
        val info = linkedMapOf<String, String>()
        desktop.declare(phone, info) { logs.add(it) }
        assertEquals("""{"currentDesktop":2,"allDesktop":[2,3]}""", info["DESKTOP_INFO_KEY"])
        assertTrue(writes.isEmpty())
        desktop.onVideoStarted { logs.add(it) }
        assertEquals(2, writes["02:66:77:88:99:AA"])
        assertTrue(logs.none { "private-id" in it })
    }
}
