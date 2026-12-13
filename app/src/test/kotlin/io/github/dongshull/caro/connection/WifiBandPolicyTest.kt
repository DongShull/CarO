package io.github.dongshull.caro.connection

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 5GHz 能力判定：API 与实测频率冲突时以实测为准。 */
class WifiBandPolicyTest {
    @Test
    fun frequencyRangeIsFiveGigahertz() {
        assertTrue(WifiBandPolicy.isFiveGigahertz(5180))
        assertTrue(WifiBandPolicy.isFiveGigahertz(5745))
        assertTrue(WifiBandPolicy.isFiveGigahertz(5895))
        assertFalse(WifiBandPolicy.isFiveGigahertz(2437))
        assertFalse(WifiBandPolicy.isFiveGigahertz(5925), "5925 起是 6GHz")
        assertFalse(WifiBandPolicy.isFiveGigahertz(null))
        assertFalse(WifiBandPolicy.isFiveGigahertz(0))
    }

    @Test
    fun apiTrueIsSupport() {
        assertEquals(true, WifiBandPolicy.supportsFiveGigahertz(true, null, null))
        assertEquals(true, WifiBandPolicy.supportsFiveGigahertz(true, 2437, null))
    }

    @Test
    fun connectedAt5180OverridesFalseApi() {
        assertEquals(true, WifiBandPolicy.supportsFiveGigahertz(false, 5180, null))
        assertEquals(true, WifiBandPolicy.supportsFiveGigahertz(false, 5745, false))
    }

    @Test
    fun scanResultCanProveSupport() {
        assertEquals(true, WifiBandPolicy.supportsFiveGigahertz(false, 2437, true))
        assertEquals(true, WifiBandPolicy.supportsFiveGigahertz(null, null, true))
    }

    @Test
    fun confirmedUnsupportedOnlyWhenApiSaysNoAndNoContraryEvidence() {
        assertEquals(false, WifiBandPolicy.supportsFiveGigahertz(false, 2437, null))
        assertEquals(false, WifiBandPolicy.supportsFiveGigahertz(false, null, null))
    }

    @Test
    fun noEvidenceDoesNotClaimUnsupported() {
        assertNull(WifiBandPolicy.supportsFiveGigahertz(null, 2437, null))
        assertNull(WifiBandPolicy.supportsFiveGigahertz(null, null, false))
    }
}
