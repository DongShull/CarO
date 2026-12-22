package io.github.dongshull.caro.settings

import io.github.dongshull.caro.core.common.identity.AuthServiceIdentity
import io.github.dongshull.caro.core.common.identity.HostIdentity
import io.github.dongshull.caro.core.common.identity.IdentityAssets
import io.github.dongshull.caro.core.common.identity.NearbyKeyMaterial
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ModelIdPolicyTest {
    private fun baseIdentity(): IdentityAssets = IdentityAssets(
        host = HostIdentity(
            modelId = "000480",
            subModelId = "00",
            brand = "CarO",
            deviceName = "CarO",
        ),
        nearbyKeys = NearbyKeyMaterial(
            rootKey = ByteArray(16) { 1 },
            constA = ByteArray(16) { 2 },
            constB = ByteArray(16) { 3 },
        ),
        authService = AuthServiceIdentity("com.example.pkg", "hicar"),
        authEnvelopeVersion = "1.0.0",
    )

    @Test
    fun normalizeValidates8CharHexAndUppercases() {
        assertEquals("00040504", ModelIdPolicy.normalize("00040504"))
        assertEquals("ABCDEF01", ModelIdPolicy.normalize("  abcdef01  "))
        assertEquals("A1B2C3D4", ModelIdPolicy.normalize("a1B2c3D4"))

        assertNull(ModelIdPolicy.normalize(null))
        assertNull(ModelIdPolicy.normalize(""))
        assertNull(ModelIdPolicy.normalize("   "))
        assertNull(ModelIdPolicy.normalize("0004050"))
        assertNull(ModelIdPolicy.normalize("000405041"))
        assertNull(ModelIdPolicy.normalize("0004050G"))
        assertNull(ModelIdPolicy.normalize("0004-0504"))
    }

    @Test
    fun resolveReturnsOriginalIdentityWhenUnsetOrInvalid() {
        val base = baseIdentity()
        for (raw in listOf(null, "", "   ", "invalid")) {
            val resolved = ModelIdPolicy.resolve(base, raw)
            assertSame(base, resolved.identity)
            assertEquals("00048000", resolved.modelId)
            assertEquals(ModelIdPolicy.SOURCE_DEFAULT, resolved.source)
            assertFalse(resolved.overridden)
        }
    }

    @Test
    fun resolveOverridesModelAndSubModelAtomically() {
        val base = baseIdentity()
        val resolved = ModelIdPolicy.resolve(base, "000405ab")
        assertTrue(resolved.overridden)
        assertEquals(ModelIdPolicy.SOURCE_SETTINGS, resolved.source)
        assertEquals("000405AB", resolved.modelId)
        assertEquals("000405", resolved.identity.host.modelId)
        assertEquals("AB", resolved.identity.host.subModelId)
        assertEquals("000405AB", resolved.identity.host.fullModel)
        assertEquals(base.host.brand, resolved.identity.host.brand)
        assertEquals(base.host.deviceName, resolved.identity.host.deviceName)
        assertSame(base.nearbyKeys, resolved.identity.nearbyKeys)
        assertEquals(base.authService, resolved.identity.authService)
        assertEquals(base.authEnvelopeVersion, resolved.identity.authEnvelopeVersion)
    }
}
