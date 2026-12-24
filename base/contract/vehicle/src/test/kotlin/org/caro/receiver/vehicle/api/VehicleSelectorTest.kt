package org.caro.receiver.vehicle.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class VehicleSelectorTest {

    private class FakeProvider(
        override val id: String,
        override val displayName: String = id,
        private val keyword: String? = null,
        private val entry: String? = null,
    ) : VehicleProvider {
        var created = 0
        override val detectionEntryActions: Set<String> = setOfNotNull(entry)
        override fun matches(fingerprint: VehicleFingerprint): Boolean =
            (keyword != null && fingerprint.containsKeyword(keyword)) ||
                (entry != null && entry in fingerprint.resolvableEntryActions)
        override fun create(host: VehicleHost): Vehicle {
            created++
            return DummyVehicle(id)
        }
    }

    private class DummyVehicle(private val vehicleId: String) : Vehicle {
        override val identity: VehicleIdentity = object : VehicleIdentity {
            override val id: String = vehicleId
            override val displayName: String = "dummy"
            override val detected: Boolean = true
            override fun defaultOf(setting: VehicleSetting): Boolean? = null
        }
        override val display: VehicleDisplay? = null
        override val wheelKeys: VehicleWheelKeys? = null
        override val accessibility: AccessibilityKeepAlive? = null
        override val signals: VehicleSignals? = null
        override val outputs: VehicleOutputs? = null
        override val lifecycle: VehicleLifecycle? = null
        override val network: VehicleNetwork? = null
    }

    private val byd = FakeProvider("byd", keyword = "byd", entry = "vendor.app.START_MANAGER")
    private val other = FakeProvider("other", keyword = "othercar")

    @Test
    fun fingerprintMatchPicksFirstProviderInOrder() {
        val fingerprint = VehicleFingerprint(manufacturer = "BYD", model = "DiLink4")
        val choice = VehicleSelector.pick(listOf(other, byd), fingerprint)
        assertSame(byd, choice.provider)
        assertEquals("byd", choice.id)
        assertEquals(VehicleSelector.REASON_FINGERPRINT, choice.reason)
    }

    @Test
    fun fingerprintKeywordIsCaseInsensitiveAndNeedsBothHalves() {
        val fingerprint = VehicleFingerprint(manufacturer = "Some", brand = "DiLink", model = "M2", product = "p")
        assertTrue(fingerprint.containsKeyword("dilink"))
        assertTrue(fingerprint.containsKeyword("DiLink M2"))
        assertFalse(fingerprint.containsKeyword("other"))
        // 空关键字一律不算命中，避免空指纹误配。
        assertFalse(VehicleFingerprint().containsKeyword(""))
    }

    @Test
    fun resolvableVendorEntryAlsoMatches() {
        val plain = VehicleFingerprint(manufacturer = "Unknown", brand = "u")
        val withEntry = plain.copy(resolvableEntryActions = setOf("vendor.app.START_MANAGER"))
        assertFalse(byd.matches(plain))
        assertTrue(byd.matches(withEntry))
        assertEquals(VehicleSelector.REASON_FINGERPRINT, VehicleSelector.pick(listOf(byd), withEntry).reason)
    }

    @Test
    fun settingOverrideWinsOverFingerprint() {
        val fingerprint = VehicleFingerprint(manufacturer = "BYD")
        val choice = VehicleSelector.pick(listOf(byd, other), fingerprint, overrideId = "other")
        assertSame(other, choice.provider)
        assertEquals(VehicleSelector.REASON_OVERRIDE, choice.reason)
    }

    @Test
    fun overrideToGenericSelectsGenericEvenWhenFingerprintMatches() {
        val fingerprint = VehicleFingerprint(manufacturer = "BYD")
        val choice = VehicleSelector.pick(listOf(byd), fingerprint, overrideId = GENERIC_VEHICLE_ID)
        assertNull(choice.provider)
        assertEquals(GENERIC_VEHICLE_ID, choice.id)
        assertEquals(VehicleSelector.REASON_OVERRIDE, choice.reason)
    }

    @Test
    fun overrideToMissingVehicleFallsBackToFingerprintAndSaysSo() {
        val fingerprint = VehicleFingerprint(manufacturer = "BYD")
        val choice = VehicleSelector.pick(listOf(byd), fingerprint, overrideId = "audi")
        assertSame(byd, choice.provider)
        assertEquals(VehicleSelector.REASON_OVERRIDE_MISSING, choice.reason)

        val none = VehicleSelector.pick(emptyList(), fingerprint, overrideId = "audi")
        assertNull(none.provider)
        assertEquals(VehicleSelector.REASON_OVERRIDE_MISSING, none.reason)
    }

    @Test
    fun blankOverrideMeansAuto() {
        val fingerprint = VehicleFingerprint(manufacturer = "BYD")
        val choice = VehicleSelector.pick(listOf(byd), fingerprint, overrideId = "  ")
        assertSame(byd, choice.provider)
        assertEquals(VehicleSelector.REASON_FINGERPRINT, choice.reason)
    }

    @Test
    fun noMatchFallsBackToGeneric() {
        val choice = VehicleSelector.pick(listOf(byd, other), VehicleFingerprint(manufacturer = "Nobody"))
        assertNull(choice.provider)
        assertEquals(GENERIC_VEHICLE_ID, choice.id)
        assertEquals(VehicleSelector.REASON_GENERIC, choice.reason)
    }
}
