package org.caro.receiver.byd

import org.caro.receiver.input.toPlatformVendorKeyTable
import org.caro.receiver.platform.media.MediaKeyForwarder
import org.caro.receiver.platform.media.VendorKeyTable
import org.caro.receiver.vehicle.api.DefaultMirrorFrameSpec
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
    fun vendorKeyTableKeepsTheSameBydNormalization() {
        val table = BydWheelKeys.table
        // 比亚迪私有键码 → 标准安卓键码这个中性值，逐个核对既有键码表。
        assertEquals(231, table.neutralOf(304)?.androidKeyCode)
        assertEquals(231, table.neutralOf(312)?.androidKeyCode)
        assertEquals(231, table.neutralOf(327)?.androidKeyCode)
        assertEquals(231, table.neutralOf(328)?.androidKeyCode)
        assertEquals(5, table.neutralOf(313)?.androidKeyCode)
        assertEquals(6, table.neutralOf(314)?.androidKeyCode)
        assertEquals(6, table.neutralOf(309)?.androidKeyCode)
        assertEquals(85, table.neutralOf(353)?.androidKeyCode)
        assertEquals(85, table.neutralOf(331)?.androidKeyCode)
        assertNull(table.neutralOf(289))
        assertNull(table.neutralOf(294))
        assertNull(table.neutralOf(85))
        // 表里只有这些厂商私有键；其余键码一律原样交给标准处理。
        assertEquals(
            setOf(304, 312, 327, 328, 313, 314, 309, 353, 331),
            table.normalized.keys,
        )
    }

    @Test
    fun voicePassThroughAndLogNotesMatchTheOriginalWording() {
        val table = BydWheelKeys.table
        assertEquals(setOf(304, 312, 327, 328), table.pairedVoiceKeys)
        assertEquals(setOf(304, 327), table.shortPressVoiceKeys)
        assertEquals(1_500L, table.pairedVoiceDedupeMillis)
        assertEquals(setOf(294), table.passThroughKeys)
        assertEquals("比亚迪配对语音键去重，不重复转发", table.pairedVoiceDedupeNote)
        assertEquals("判定=全景放行、未消费、未发媒体键", table.passThroughNote)
    }

    @Test
    fun labelsReproduceTheOriginalLogNames() {
        val table = BydWheelKeys.table
        MediaKeyForwarder.configureVendorLabels(table.labels)
        try {
            for ((code, label) in table.labels) {
                // 日志里键名与键码的拼法不变：名称(键码)。
                assertEquals("${label}(${code})", MediaKeyForwarder.label(code))
            }
        } finally {
            MediaKeyForwarder.configureVendorLabels(emptyMap())
        }
    }

    @Test
    fun platformForwarderConsumesTheBydTableFromContract() {
        val platform = toPlatformVendorKeyTable(BydWheelKeys.table)
        val expected = VendorKeyTable(
            normalized = mapOf(
                304 to 231, 312 to 231, 327 to 231, 328 to 231,
                313 to 5, 314 to 6, 309 to 6, 353 to 85, 331 to 85,
            ),
            pairedVoiceKeys = setOf(304, 312, 327, 328),
            pairedVoiceDedupeMillis = 1_500L,
            shortPressVoiceKeys = setOf(304, 327),
            passThroughKeys = setOf(294),
            labels = BydWheelKeys.table.labels,
            pairedVoiceDedupeNote = "比亚迪配对语音键去重，不重复转发",
            passThroughNote = "判定=全景放行、未消费、未发媒体键",
        )
        assertEquals(expected, platform)

        val f = MediaKeyForwarder().apply {
            vendorKeys = platform
            ready = true
            voiceKeysEnabled = true
            callKeysEnabled = true
        }
        // 304 -> 231，配对 312 在 1.5 秒内去重；313 -> 5；314 广播合成 6；294 直通放行。
        val voice = f.onKey(304, down = true, repeatCount = 0, eventTime = 1_000L)
        assertTrue(voice.handled)
        assertEquals(listOf(231 to "下"), voice.keys.map { it.keyCode to if (it.action == org.caro.receiver.projection.api.ProjectionInput.Key.Action.DOWN) "下" else "上" })
        val dedupe = f.onKey(312, down = true, repeatCount = 0, eventTime = 1_500L)
        assertTrue(dedupe.handled)
        assertTrue(dedupe.keys.isEmpty())
        assertEquals(listOf(5), f.onKey(313, true, 0, 4_000L).keys.map { it.keyCode })
        assertEquals(listOf(6, 6), f.onSyntheticPress(314).keys.map { it.keyCode })
        val passThrough = f.onKey(294, true, 0, 5_000L)
        assertFalse(passThrough.handled)
        assertTrue(passThrough.keys.isEmpty())
        assertTrue(passThrough.note.contains("全景放行"))
    }

    @Test
    fun bydIdentityProviderProvidesClassificationLabelsOnly() {
        val provider = BydVehicleIdentityProvider
        assertEquals("byd-dilink3", provider.vehicleId)
        val cls = provider.classInfo()
        assertEquals(cls, provider.classInfo())
        assertEquals(cls.summary, cls.board + "/" + cls.hardware + "/" + cls.model)
        assertEquals("byd-dilink3", org.caro.receiver.vehicle.api.VehicleIdentityProvider.sanitizeVehicleId(provider.vehicleId))
    }

    @Test
    fun bydDisplayKeepsTheOriginalMirrorFrameDefaults() {
        val spec = BydVehicleDisplay.mirrorFrame
        assertEquals(38f, spec.horizontalBorderDp)
        assertEquals(32f, spec.topBorderDp)
        assertEquals(22f, spec.bottomBorderDp)
        assertEquals(20f, spec.cornerRadiusDp)
        assertEquals(12f, spec.innerCornerRadiusDp)
        assertEquals(3f, spec.shadowElevationDp)
        assertEquals(3_000L, spec.menuAutoHideMillis)
        assertEquals(946.0 / 1080.0, spec.referenceHeightRatio)
        assertEquals(0.75, spec.fallbackSquareRatio)
        assertEquals(DefaultMirrorFrameSpec, spec)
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
