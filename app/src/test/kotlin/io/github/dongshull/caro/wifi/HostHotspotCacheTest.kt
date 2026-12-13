package io.github.dongshull.caro.wifi

import io.github.dongshull.caro.platform.wifi.CarHotspotPreparation
import io.github.dongshull.caro.platform.wifi.CarHotspotSettings
import io.github.dongshull.caro.platform.wifi.WifiBand
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class HostHotspotCacheTest {
    private val settings = CarHotspotSettings("CarO", HostHotspotPolicy.DEFAULT_PASSWORD, WifiBand.GHZ_5)
    private val key = HotspotCacheKey(WifiBand.GHZ_5, allowAutoOpen = true, manualFingerprint = 0)

    @Test
    fun missesBeforeProbeThenHitsUntilExpired() {
        val cache = HostHotspotCache(readyTtlMillis = 300_000L, blockedTtlMillis = 30_000L)
        assertEquals(HotspotCacheInvalidation.NO_CACHE, assertIs<HotspotCacheLookup.Miss>(cache.lookup(key, null, 1_000L)).reason)

        val ready = CarHotspotPreparation.Ready(settings, alreadyOn = false, strictOpen = true)
        cache.store(key, ready, apActiveSnapshot = false, autoConfigured = true, nowMillis = 1_000L)

        val hit = assertIs<HotspotCacheLookup.Hit>(cache.lookup(key, currentApActive = false, nowMillis = 61_000L))
        assertEquals(ready, hit.preparation)
        assertEquals(60_000L, hit.ageMillis)
        assertTrue(hit.autoConfigured)

        // 本地无法快查 AP 状态（null）时仍可直接复用未过期缓存
        assertIs<HotspotCacheLookup.Hit>(cache.lookup(key, currentApActive = null, nowMillis = 120_000L))

        // 达到 Ready TTL 过期
        val expired = assertIs<HotspotCacheLookup.Miss>(cache.lookup(key, currentApActive = false, nowMillis = 301_000L))
        assertEquals(HotspotCacheInvalidation.EXPIRED, expired.reason)
    }

    @Test
    fun blockedResultUsesShorterTtl() {
        val cache = HostHotspotCache(readyTtlMillis = 300_000L, blockedTtlMillis = 30_000L)
        val blocked = CarHotspotPreparation.Blocked("权限受限")
        cache.store(key, blocked, apActiveSnapshot = null, autoConfigured = false, nowMillis = 10_000L)

        assertIs<HotspotCacheLookup.Hit>(cache.lookup(key, null, 39_999L))
        val miss = assertIs<HotspotCacheLookup.Miss>(cache.lookup(key, null, 40_000L))
        assertEquals(HotspotCacheInvalidation.EXPIRED, miss.reason)
    }

    @Test
    fun invalidatesWhenPreferencesOrApStateChangeOrManuallyInvalidated() {
        val cache = HostHotspotCache()
        val ready = CarHotspotPreparation.Ready(settings, alreadyOn = false, strictOpen = false)
        cache.store(key, ready, apActiveSnapshot = false, autoConfigured = false, nowMillis = 5_000L)

        // 偏好变化：频段 / 自动打开 / 手动配置变化均失效
        val bandChanged = key.copy(preferredBand = WifiBand.GHZ_2)
        assertEquals(HotspotCacheInvalidation.PREFS_CHANGED, assertIs<HotspotCacheLookup.Miss>(cache.lookup(bandChanged, false, 6_000L)).reason)
        val autoChanged = key.copy(allowAutoOpen = false)
        assertEquals(HotspotCacheInvalidation.PREFS_CHANGED, assertIs<HotspotCacheLookup.Miss>(cache.lookup(autoChanged, false, 6_000L)).reason)
        val manualChanged = key.copy(manualFingerprint = HostHotspotCache.manualFingerprint(settings))
        assertEquals(HotspotCacheInvalidation.PREFS_CHANGED, assertIs<HotspotCacheLookup.Miss>(cache.lookup(manualChanged, false, 6_000L)).reason)

        // 宿主机热点开关状态变化：由关变开立即失效重探
        assertEquals(HotspotCacheInvalidation.AP_STATE_CHANGED, assertIs<HotspotCacheLookup.Miss>(cache.lookup(key, currentApActive = true, nowMillis = 6_000L)).reason)

        // 即使原快照未拿到本地状态，与 Ready.alreadyOn 矛盾也判失效
        cache.store(key, CarHotspotPreparation.Ready(settings, alreadyOn = true), apActiveSnapshot = null, autoConfigured = false, nowMillis = 7_000L)
        assertEquals(HotspotCacheInvalidation.AP_STATE_CHANGED, assertIs<HotspotCacheLookup.Miss>(cache.lookup(key, currentApActive = false, nowMillis = 8_000L)).reason)

        // 主动失效
        assertTrue(cache.invalidate())
        assertFalse(cache.invalidate())
        assertEquals(HotspotCacheInvalidation.MANUAL_INVALIDATED, assertIs<HotspotCacheLookup.Miss>(cache.lookup(key, true, 9_000L)).reason)
    }

    @Test
    fun manualFingerprintChangesOnAnyFieldDifference() {
        val a = CarHotspotSettings("AP1", "12345678", WifiBand.GHZ_5)
        val b = CarHotspotSettings("AP1", "87654321", WifiBand.GHZ_5)
        val c = CarHotspotSettings("AP1", "12345678", WifiBand.GHZ_2)
        assertEquals(0, HostHotspotCache.manualFingerprint(null))
        assertNotEquals(HostHotspotCache.manualFingerprint(a), HostHotspotCache.manualFingerprint(b))
        assertNotEquals(HostHotspotCache.manualFingerprint(a), HostHotspotCache.manualFingerprint(c))
    }
}
