package io.github.dongshull.caro.device

import io.github.dongshull.caro.platform.device.DeviceProfilePolicy
import io.github.dongshull.caro.platform.device.PerformanceTier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DecodeBenchmarkCacheTest {
    @Test
    fun cacheRequiresMeasuredTierCurrentFingerprintAndFreshTimestamp() {
        val saved = 100L
        val ttl = DeviceProfilePolicy.CACHE_TTL_MS
        assertEquals(PerformanceTier.HIGH, DeviceProfile.cachedBenchmarkTier("rom:HIGH", "rom", saved, saved + ttl))
        assertNull(DeviceProfile.cachedBenchmarkTier("rom:HIGH", "rom", saved, saved + ttl + 1))
        assertNull(DeviceProfile.cachedBenchmarkTier("old:HIGH", "rom", saved, saved))
        assertNull(DeviceProfile.cachedBenchmarkTier("rom:LOW", "rom", saved, saved))
    }
}
