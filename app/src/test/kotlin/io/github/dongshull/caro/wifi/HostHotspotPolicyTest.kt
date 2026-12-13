package io.github.dongshull.caro.wifi

import io.github.dongshull.caro.platform.wifi.CarHotspotSettings
import io.github.dongshull.caro.platform.wifi.WifiBand
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HostHotspotPolicyTest {
    private val band = WifiBand.GHZ_2
    private val pass = "synthetic-key"
    private fun found(
        route: Int,
        ssid: String,
        password: String? = null,
        secured: Boolean? = null,
        band: WifiBand? = null,
        active: Boolean? = null,
        authoritativeState: Boolean = false,
    ) = HotspotReading(
        route = route,
        source = "测试",
        status = HotspotReadStatus.FOUND,
        ssid = ssid,
        password = password,
        secured = secured,
        band = band,
        active = active,
        trustedPassword = password != null,
        authoritativeState = authoritativeState,
    )

    private fun decide(vararg readings: HotspotReading, preferredBand: WifiBand = band) =
        HostHotspotPolicy.decide(readings.toList(), preferredBand)

    @Test
    fun agreeingSourcesReuseAndCountIndependentRoutes() {
        val result = assertIs<HostHotspotDecision.Reuse>(
            decide(found(1, "My AP", pass, active = true, authoritativeState = true), found(6, "My AP"), found(6, "My AP")),
        )
        assertEquals(2, result.votes)
        assertTrue(result.active, "已开启的复用热点应标记 active=true 以避免重复开关")
        assertTrue(result.settings.passphrase == pass, "应复用同一组已读到的凭据")
    }

    @Test
    fun singleValidRouteReusesWithoutOverwriting() {
        val result = assertIs<HostHotspotDecision.Reuse>(decide(found(6, "OwnerCar", pass, band = WifiBand.GHZ_5, active = false)))
        assertEquals("OwnerCar", result.settings.networkName)
        assertEquals(WifiBand.GHZ_5, result.settings.band)
        assertEquals(1, result.votes)
        assertFalse(result.active)
    }

    @Test
    fun singleValidDefaultNameIsStillAConfiguredHotspot() {
        val result = assertIs<HostHotspotDecision.Reuse>(decide(found(1, "AndroidAP", pass)))
        assertEquals("AndroidAP", result.settings.networkName)
        assertEquals(1, result.votes)
    }

    @Test
    fun ssidOnlyOrHiddenPasswordCannotBeReusedOrOverwritten() {
        val ssidOnly = assertIs<HostHotspotDecision.Blocked>(decide(found(1, "My AP")))
        assertTrue(ssidOnly.allowManualFallback)
        val hidden = assertIs<HostHotspotDecision.Blocked>(decide(found(1, "My AP", secured = true)))
        assertTrue(hidden.allowManualFallback)
        val masked = assertIs<HostHotspotDecision.Blocked>(decide(found(1, "My AP", "********", true)))
        assertTrue(masked.allowManualFallback)
    }

    @Test
    fun explicitAbsenceAndAuthoritativeOffPermitDefaultConfiguration() {
        val absent = HotspotReading(6, "测试", HotspotReadStatus.EMPTY, confirmsAbsent = true, active = false, authoritativeState = true)
        val decision = assertIs<HostHotspotDecision.Configure>(decide(absent))
        assertEquals("CarO", decision.settings.networkName)
        assertTrue(decision.settings.passphrase == HostHotspotPolicy.DEFAULT_PASSWORD, "应使用指定的默认凭据")
        assertIs<HostHotspotDecision.Blocked>(decide(HotspotReading(6, "测试", HotspotReadStatus.EMPTY, confirmsAbsent = true)))
        assertIs<HostHotspotDecision.Blocked>(decide(absent, HotspotReading(7, "测试", HotspotReadStatus.FOUND, active = true)))
    }

    @Test
    fun conflictingPathsAndPermissionFailuresNeverAuthorizeWriting() {
        val ssidConflict = assertIs<HostHotspotDecision.Blocked>(decide(found(1, "First", pass), found(6, "Second", pass)))
        assertFalse(ssidConflict.allowManualFallback, "多路名称冲突时绝不回退手动或覆盖")

        val passConflict = assertIs<HostHotspotDecision.Blocked>(decide(found(1, "First", pass), found(6, "First", "other-key")))
        assertFalse(passConflict.allowManualFallback)

        val securityConflict = assertIs<HostHotspotDecision.Blocked>(
            decide(found(1, "First", pass, secured = true), found(6, "First", secured = false)),
        )
        assertFalse(securityConflict.allowManualFallback)

        val bandConflict = assertIs<HostHotspotDecision.Blocked>(
            decide(found(1, "First", pass, band = WifiBand.GHZ_2), found(6, "First", pass, band = WifiBand.GHZ_5)),
        )
        assertFalse(bandConflict.allowManualFallback)

        val radioConflict = assertIs<HostHotspotDecision.Blocked>(
            decide(
                HotspotReading(1, "测试", HotspotReadStatus.FOUND, active = true, authoritativeState = true),
                HotspotReading(6, "测试", HotspotReadStatus.FOUND, active = false, authoritativeState = true),
            ),
        )
        assertFalse(radioConflict.allowManualFallback)

        val allDenied = assertIs<HostHotspotDecision.Blocked>(
            decide(
                HotspotReading(1, "测试", HotspotReadStatus.DENIED),
                HotspotReading(5, "测试", HotspotReadStatus.DENIED),
                HotspotReading(6, "测试", HotspotReadStatus.SKIPPED),
            ),
        )
        assertTrue(allDenied.allowManualFallback, "全无权限时绝不覆盖，但允许回退用户手填只读凭据")
    }

    @Test
    fun rejectsPlaceholderControlAndOversizedSsid() {
        for (bad in listOf("<unknown ssid>", "unknown", "null", "none", "—", "   ", "bad\nname", "车".repeat(11))) {
            assertIs<HostHotspotDecision.Blocked>(decide(found(1, bad, pass)), "应拒绝非法或占位名称：$bad")
        }
        assertFalse(HostHotspotPolicy.validPassword("short7"))
        assertFalse(HostHotspotPolicy.validPassword("********"))
        assertFalse(HostHotspotPolicy.validPassword("a".repeat(64)))
        assertTrue(HostHotspotPolicy.validPassword(HostHotspotPolicy.DEFAULT_PASSWORD))
    }

    @Test
    fun writeReadbackRequiresExactSsidAndPasswordAndAdoptsActualBand() {
        val absent = HotspotReading(6, "测试", HotspotReadStatus.EMPTY, confirmsAbsent = true, active = false, authoritativeState = true)
        val expected = assertIs<HostHotspotDecision.Configure>(decide(absent, preferredBand = WifiBand.GHZ_5)).settings
        val verified = assertIs<HostHotspotDecision.Reuse>(
            HostHotspotPolicy.verify(listOf(found(6, expected.networkName, expected.passphrase, band = WifiBand.GHZ_2)), expected),
        )
        assertEquals(WifiBand.GHZ_2, verified.settings.band, "回读返回实际频段时应采纳真实频段而非误判失败")
        assertNull(HostHotspotPolicy.verify(listOf(found(6, expected.networkName)), expected))
        assertNull(HostHotspotPolicy.verify(listOf(found(6, "Wrong", expected.passphrase)), expected))
        assertNull(
            HostHotspotPolicy.verify(
                listOf(found(1, expected.networkName, expected.passphrase), found(6, "Conflict", expected.passphrase)),
                expected,
            ),
        )
    }

    @Test
    fun fallbackToManualOnlyWhenBlockedWithoutConflict() {
        val manual = CarHotspotSettings("ManualAP", "manual-pass", WifiBand.GHZ_5)
        val denied = HostHotspotDecision.Blocked("无权限", allowManualFallback = true)
        val conflict = HostHotspotDecision.Blocked("冲突", allowManualFallback = false)
        assertEquals(manual, HostHotspotPolicy.fallbackToManual(denied, manual))
        assertNull(HostHotspotPolicy.fallbackToManual(denied, null))
        assertNull(HostHotspotPolicy.fallbackToManual(conflict, manual))
    }

    @Test
    fun readingDescriptionNeverLeaksPlaintextPassword() {
        val reading = found(6, "CarO", HostHotspotPolicy.DEFAULT_PASSWORD, secured = true, band = WifiBand.GHZ_5, active = true)
        val text = reading.toString()
        assertFalse(HostHotspotPolicy.DEFAULT_PASSWORD in text, "诊断文本绝不能包含明文密码")
        assertTrue("SSID=CarO" in text)
        assertTrue("取得密码（${HostHotspotPolicy.DEFAULT_PASSWORD.length} 字符）" in text)
    }
}
