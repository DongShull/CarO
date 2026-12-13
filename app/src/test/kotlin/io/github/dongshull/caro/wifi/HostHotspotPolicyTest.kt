package io.github.dongshull.caro.wifi

import io.github.dongshull.caro.platform.wifi.WifiBand
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HostHotspotPolicyTest {
    private val band = WifiBand.GHZ_2
    private val pass = "synthetic-key"
    private fun found(route: Int, ssid: String, password: String? = null, secured: Boolean? = null) =
        HotspotReading(route, "测试", HotspotReadStatus.FOUND, ssid, password, secured, trustedPassword = password != null)

    private fun decide(vararg readings: HotspotReading) = HostHotspotPolicy.decide(readings.toList(), band)

    @Test
    fun agreeingSourcesReuseAndCountIndependentRoutes() {
        val result = assertIs<HostHotspotDecision.Reuse>(decide(found(1, "My AP", pass), found(6, "My AP"), found(6, "My AP")))
        assertEquals(2, result.votes)
        assertTrue(result.settings.passphrase == pass, "应复用同一组已读到的凭据")
    }

    @Test
    fun singleValidDefaultNameIsStillAConfiguredHotspot() {
        val result = assertIs<HostHotspotDecision.Reuse>(decide(found(1, "AndroidAP", pass)))
        assertEquals("AndroidAP", result.settings.networkName)
        assertEquals(1, result.votes)
    }

    @Test
    fun ssidOnlyOrHiddenPasswordCannotBeReusedOrOverwritten() {
        assertIs<HostHotspotDecision.Blocked>(decide(found(1, "My AP")))
        assertIs<HostHotspotDecision.Blocked>(decide(found(1, "My AP", secured = true)))
        assertIs<HostHotspotDecision.Blocked>(decide(found(1, "My AP", "********", true)))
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
        assertIs<HostHotspotDecision.Blocked>(decide(found(1, "First", pass), found(6, "Second", pass)))
        assertIs<HostHotspotDecision.Blocked>(decide(found(1, "First", pass), found(6, "First", "other-key")))
        assertIs<HostHotspotDecision.Blocked>(decide(HotspotReading(1, "测试", HotspotReadStatus.DENIED)))
    }

    @Test
    fun rejectsPlaceholderAndOversizedSsid() {
        assertIs<HostHotspotDecision.Blocked>(decide(found(1, "<unknown ssid>", pass)))
        assertIs<HostHotspotDecision.Blocked>(decide(found(1, "车".repeat(11), pass)))
    }

    @Test
    fun writeReadbackRequiresExactSsidAndPassword() {
        val absent = HotspotReading(6, "测试", HotspotReadStatus.EMPTY, confirmsAbsent = true, active = false, authoritativeState = true)
        val expected = assertIs<HostHotspotDecision.Configure>(decide(absent)).settings
        assertIs<HostHotspotDecision.Reuse>(HostHotspotPolicy.verify(listOf(found(6, expected.networkName, expected.passphrase)), expected))
        assertNull(HostHotspotPolicy.verify(listOf(found(6, expected.networkName)), expected))
        assertNull(HostHotspotPolicy.verify(listOf(found(6, "Wrong", expected.passphrase)), expected))
    }
}
