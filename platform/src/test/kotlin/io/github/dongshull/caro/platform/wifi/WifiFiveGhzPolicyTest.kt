package io.github.dongshull.caro.platform.wifi

import io.github.dongshull.caro.projection.api.ProjectionWifiBand
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WifiFiveGhzPolicyTest {

    @Test
    fun resolvesUnifiedBandWithGracefulFallbackTo24Ghz() {
        val auto5g = WifiFiveGhzPolicy.resolve(ProjectionWifiBand.AUTO, fiveGhzSupported = true, fiveGhzDegraded = false)
        assertEquals(WifiBand.GHZ_5, auto5g.band)
        assertNull(auto5g.fallbackTo24Reason)

        val autoUnsupported = WifiFiveGhzPolicy.resolve(ProjectionWifiBand.AUTO, fiveGhzSupported = false, fiveGhzDegraded = false)
        assertEquals(WifiBand.GHZ_2, autoUnsupported.band)
        assertNotNull(autoUnsupported.fallbackTo24Reason)

        val autoDegraded = WifiFiveGhzPolicy.resolve(ProjectionWifiBand.AUTO, fiveGhzSupported = true, fiveGhzDegraded = true)
        assertEquals(WifiBand.GHZ_2, autoDegraded.band)
        assertNotNull(autoDegraded.fallbackTo24Reason)

        val forced24 = WifiFiveGhzPolicy.resolve(ProjectionWifiBand.BAND_2_4_GHZ, fiveGhzSupported = true, fiveGhzDegraded = false)
        assertEquals(WifiBand.GHZ_2, forced24.band)
        assertNull(forced24.fallbackTo24Reason)

        val forced5gUnsupported = WifiFiveGhzPolicy.resolve(ProjectionWifiBand.BAND_5_GHZ, fiveGhzSupported = false, fiveGhzDegraded = false)
        assertEquals(WifiBand.GHZ_2, forced5gUnsupported.band)
        assertNotNull(forced5gUnsupported.fallbackTo24Reason)
    }

    @Test
    fun directGroupRulesHonorBandPreferenceAndKeep24Fallback() {
        val plan24 = DirectGroupRules.plan(stationMhz = 5200, bandPreference = ProjectionWifiBand.BAND_2_4_GHZ)
        assertTrue(plan24.filterNotNull().none { DirectGroupRules.isFiveGhz(it) })
        assertEquals(2437, plan24.first())

        val plan5 = DirectGroupRules.plan(stationMhz = null, bandPreference = ProjectionWifiBand.BAND_5_GHZ)
        assertTrue(DirectGroupRules.isFiveGhz(plan5.first()!!))
        assertTrue(plan5.contains(2437), "5 GHz 建链被固件拒绝时仍保留 2.4 GHz 兜底回退")
        assertFalse(plan5.isEmpty())
    }
}
