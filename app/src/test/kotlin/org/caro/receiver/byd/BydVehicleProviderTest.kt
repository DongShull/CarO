package org.caro.receiver.byd

import org.caro.receiver.vehicle.api.VehicleFingerprint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 车型识别与键码表的回归：比亚迪适配必须与既有的 isBydHeadUnit 规则、转发器内置键码表完全一致。 */
class BydVehicleProviderTest {

    @Test
    fun fingerprintWithBydOrDilinkMatches() {
        val provider = BydVehicleProvider
        assertTrue(provider.matches(VehicleFingerprint(manufacturer = "BYD", brand = "BYD", model = "DiLink4")))
        assertTrue(provider.matches(VehicleFingerprint(manufacturer = "fake", brand = "DiLink", model = "M")))
        assertTrue(provider.matches(VehicleFingerprint(product = "dilink5")))
        assertEquals("byd", provider.id)
    }

    @Test
    fun resolvableVendorEntryMatchesWhenBrandLooksGeneric() {
        val fingerprint = VehicleFingerprint(manufacturer = "android", brand = "android")
        assertFalse(BydVehicleProvider.matches(fingerprint))
        val withEntry = fingerprint.copy(resolvableEntryActions = setOf(BydVehicleProvider.ACTION_BYD_APP_START_MANAGEMENT))
        assertTrue(BydVehicleProvider.matches(withEntry))
        assertEquals(
            "android.intent.action.BYD_APPSTARTMANAGEMENT",
            BydVehicleProvider.ACTION_BYD_APP_START_MANAGEMENT,
        )
    }

    @Test
    fun otherHeadUnitsDoNotMatch() {
        val provider = BydVehicleProvider
        assertFalse(provider.matches(VehicleFingerprint(manufacturer = "Audi", brand = "Audi", model = "MIB3")))
        assertFalse(provider.matches(VehicleFingerprint()))
    }

    @Test
    fun vendorKeyTableMirrorsTheForwarderBuiltInTable() {
        val table = BydWheelKeys.table
        // 比亚迪私有键码 → 标准安卓键码这个中性值，逐个与既有转发器的归一化结果一致。
        for (raw in 0..2000) {
            val builtIn = org.caro.receiver.platform.media.MediaKeyForwarder.normalizeKeyCode(raw)
            val fromTable = table.neutralOf(raw)?.androidKeyCode
            assertEquals(
                builtIn,
                fromTable ?: raw,
                "键码 $raw 的中性值与既有转发器不一致",
            )
        }
        // 写死几个关键值，防止两边一起改错。
        assertEquals(231, table.neutralOf(304)?.androidKeyCode)
        assertEquals(231, table.neutralOf(328)?.androidKeyCode)
        assertEquals(5, table.neutralOf(313)?.androidKeyCode)
        assertEquals(6, table.neutralOf(314)?.androidKeyCode)
        assertEquals(6, table.neutralOf(309)?.androidKeyCode)
        assertEquals(85, table.neutralOf(353)?.androidKeyCode)
        assertEquals(85, table.neutralOf(331)?.androidKeyCode)
        assertNull(table.neutralOf(289))
        assertNull(table.neutralOf(294))
        assertNull(table.neutralOf(85))
    }

    @Test
    fun voiceAndPassThroughSetsMatchTheForwarder() {
        val table = BydWheelKeys.table
        val forwarder = org.caro.receiver.platform.media.MediaKeyForwarder
        assertEquals(forwarder.BYD_VOICE_KEY_CODES, table.pairedVoiceKeys)
        assertEquals(forwarder.BYD_SHORT_VOICE_KEY_CODES, table.shortPressVoiceKeys)
        assertEquals(1_500L, table.pairedVoiceDedupeMillis)
        assertEquals(setOf(forwarder.KEYCODE_AUTO_VIDEO), table.passThroughKeys)
    }

    @Test
    fun labelsReproduceTheForwarderLogNames() {
        val table = BydWheelKeys.table
        for ((code, label) in table.labels) {
            // 日志里键名与键码的拼法不变：名称(键码)。
            assertEquals("${label}(${code})", org.caro.receiver.platform.media.MediaKeyForwarder.label(code))
        }
    }

    @Test
    fun hangupBroadcastOnlyForwardsHangUpAndMultiplexing() {
        val keys = BydVehicleWheelKeys
        assertEquals("com.byd.btcall.action.CLOSE_BLUETOOTHSETTING", keys.broadcasts.single().action)
        assertEquals(
            org.caro.receiver.platform.media.MediaKeyForwarder.KEYCODE_ENDCALL,
            keys.translateBroadcast(keys.broadcasts.single().action, 314)?.androidKeyCode,
        )
        assertEquals(
            org.caro.receiver.platform.media.MediaKeyForwarder.KEYCODE_ENDCALL,
            keys.translateBroadcast(keys.broadcasts.single().action, 309)?.androidKeyCode,
        )
        // 广播里的键码不在 309、314 名单里：不转发，避免被外部应用伪造注入任意媒体 / 语音键。
        assertNull(keys.translateBroadcast(keys.broadcasts.single().action, 85))
        assertNull(keys.translateBroadcast(keys.broadcasts.single().action, 313))
        assertNull(keys.translateBroadcast(keys.broadcasts.single().action, null))
        assertNull(keys.translateBroadcast("byd.intent.action.MEDIA_BUTTON", 314))
    }
}
