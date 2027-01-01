package org.caro.receiver.wifi

import org.caro.receiver.diagnostics.DiagnosticsLogPipeline
import org.caro.receiver.platform.wifi.CarHotspotPreparation
import org.caro.receiver.platform.wifi.CarHotspotSettings
import org.caro.receiver.platform.wifi.WifiBand
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HostHotspotPolicyTest {
    @Test fun singleEmptyRouteWithActiveApAllowsSavedManualSettingsOnly() {
        val decision = assertIs<HostHotspotDecision.Blocked>(
            decide(emptyAbsent(3), HotspotReading(7, "状态", HotspotReadStatus.FOUND, active = true)),
        )
        val saved = CarHotspotSettings("ManualAP", "manual-pass", WifiBand.GHZ_5)
        assertEquals(saved, HostHotspotPolicy.fallbackToManual(decision, saved))
        assertNull(HostHotspotPolicy.fallbackToManual(decision, null))
    }

    private val band = WifiBand.GHZ_2
    private val pass = "synthetic-key"

    private fun found(
        route: Int,
        ssid: String,
        password: String? = null,
        secured: Boolean? = null,
        band: WifiBand? = null,
        active: Boolean? = null,
        trustedPassword: Boolean = password != null,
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
        trustedPassword = trustedPassword,
        authoritativeState = authoritativeState,
    )

    private fun emptyAbsent(route: Int, active: Boolean? = null, authoritativeState: Boolean = false) = HotspotReading(
        route = route,
        source = "空路$route",
        status = HotspotReadStatus.EMPTY,
        active = active,
        confirmsAbsent = true,
        authoritativeState = authoritativeState,
    )

    private fun decide(vararg readings: HotspotReading, preferredBand: WifiBand = band) =
        HostHotspotPolicy.decide(readings.toList(), preferredBand)

    @Test
    fun state1ReusableWithPasswordOrOpenNetworkOrAlreadyCarO() {
        val multi = assertIs<HostHotspotDecision.Reuse>(
            decide(found(1, "My AP", pass, active = true, authoritativeState = true), found(5, "My AP"), found(5, "My AP")),
        )
        assertEquals(HostHotspotState.REUSABLE, multi.state)
        assertEquals(2, multi.votes)
        assertTrue(multi.active)
        assertFalse(multi.openNetwork)
        assertTrue(multi.settings.passphrase == pass)

        // 权威路开放网络（无密码）也允许原样复用
        val open = assertIs<HostHotspotDecision.Reuse>(
            decide(found(4, "OpenCarAP", password = null, secured = false, trustedPassword = true, active = true)),
        )
        assertEquals(HostHotspotState.REUSABLE, open.state)
        assertTrue(open.openNetwork)
        assertEquals("", open.settings.passphrase)

        // 已是 CarO 默认配置时幂等复用，不重复写入
        val carO = assertIs<HostHotspotDecision.Reuse>(
            decide(found(1, "Example", "test-pass")),
        )
        assertEquals(HostHotspotState.REUSABLE, carO.state)
        assertEquals("Example", carO.settings.networkName)

        // 默认名 AndroidAP 配合法密码仍作已配置复用
        val defaultName = assertIs<HostHotspotDecision.Reuse>(decide(found(1, "AndroidAP", pass)))
        assertEquals("AndroidAP", defaultName.settings.networkName)
    }

    @Test
    fun state2ExistingUnreadablePasswordNeverOverwritesAndSuggestsManual() {
        val ssidOnly = assertIs<HostHotspotDecision.Blocked>(decide(found(3, "OwnerHotspot")))
        assertEquals(HostHotspotState.EXISTING_UNREADABLE_PASSWORD, ssidOnly.state)
        assertTrue(ssidOnly.allowManualFallback)
        assertTrue("手动" in ssidOnly.reason)

        val hidden = assertIs<HostHotspotDecision.Blocked>(decide(found(1, "OwnerHotspot", secured = true)))
        assertEquals(HostHotspotState.EXISTING_UNREADABLE_PASSWORD, hidden.state)
        assertTrue(hidden.allowManualFallback)

        val masked = assertIs<HostHotspotDecision.Blocked>(decide(found(1, "OwnerHotspot", "********", true)))
        assertEquals(HostHotspotState.EXISTING_UNREADABLE_PASSWORD, masked.state)
        assertTrue(masked.allowManualFallback)
    }

    @Test
    fun state3ConfirmedAbsentRequiresAtLeastTwoIndependentEmptyRoutesAndNoActiveAp() {
        val r1Empty = emptyAbsent(route = 1)
        val r3Empty = emptyAbsent(route = 3)
        val r2Off = HotspotReading(2, "状态", HotspotReadStatus.FOUND, active = false, authoritativeState = true)

        val absent = assertIs<HostHotspotDecision.Blocked>(decide(r1Empty, r2Off, r3Empty))
        assertEquals(HostHotspotState.CONFIRMED_ABSENT, absent.state)
        assertFalse(absent.allowManualFallback)

        // 只有单路空证据（例如第 1 路无权限，只有第 3 路 Settings 为空）-> 绝不允许自动写入
        val singleEmpty = assertIs<HostHotspotDecision.Blocked>(
            decide(HotspotReading(1, "无权限", HotspotReadStatus.DENIED), r3Empty),
        )
        assertEquals(HostHotspotState.UNKNOWN_OR_CONFLICT, singleEmpty.state)

        // 虽然两路空，但第 7 路发现活跃 AP 网卡 -> 绝不覆盖
        val apActive = assertIs<HostHotspotDecision.Blocked>(
            decide(r1Empty, r3Empty, HotspotReading(7, "AP网卡", HotspotReadStatus.FOUND, active = true)),
        )
        assertEquals(HostHotspotState.UNKNOWN_OR_CONFLICT, apActive.state)
    }

    @Test
    fun state4ConflictsAndAllDeniedNeverAuthorizeWriting() {
        val ssidConflict = assertIs<HostHotspotDecision.Blocked>(decide(found(1, "First", pass), found(5, "Second", pass)))
        assertEquals(HostHotspotState.UNKNOWN_OR_CONFLICT, ssidConflict.state)
        assertFalse(ssidConflict.allowManualFallback)

        // 一路说有配置、一路权威说无配置 -> 冲突不写
        val presentVsAbsent = assertIs<HostHotspotDecision.Blocked>(decide(found(3, "Owner", pass), emptyAbsent(1)))
        assertEquals(HostHotspotState.UNKNOWN_OR_CONFLICT, presentVsAbsent.state)
        assertFalse(presentVsAbsent.allowManualFallback)

        val passConflict = assertIs<HostHotspotDecision.Blocked>(decide(found(1, "First", pass), found(5, "First", "other-key")))
        assertEquals(HostHotspotState.UNKNOWN_OR_CONFLICT, passConflict.state)
        assertFalse(passConflict.allowManualFallback)

        val securityConflict = assertIs<HostHotspotDecision.Blocked>(
            decide(found(1, "First", pass, secured = true), found(5, "First", secured = false)),
        )
        assertEquals(HostHotspotState.UNKNOWN_OR_CONFLICT, securityConflict.state)
        assertFalse(securityConflict.allowManualFallback)

        val bandConflict = assertIs<HostHotspotDecision.Blocked>(
            decide(found(1, "First", pass, band = WifiBand.GHZ_2), found(5, "First", pass, band = WifiBand.GHZ_5)),
        )
        assertEquals(HostHotspotState.UNKNOWN_OR_CONFLICT, bandConflict.state)
        assertFalse(bandConflict.allowManualFallback)

        val radioConflict = assertIs<HostHotspotDecision.Blocked>(
            decide(
                HotspotReading(2, "测试", HotspotReadStatus.FOUND, active = true, authoritativeState = true),
                HotspotReading(5, "测试", HotspotReadStatus.FOUND, active = false, authoritativeState = true),
            ),
        )
        assertEquals(HostHotspotState.UNKNOWN_OR_CONFLICT, radioConflict.state)
        assertFalse(radioConflict.allowManualFallback)

        val allDenied = assertIs<HostHotspotDecision.Blocked>(
            decide(
                HotspotReading(1, "测试", HotspotReadStatus.DENIED),
                HotspotReading(4, "测试", HotspotReadStatus.UNSUPPORTED),
                HotspotReading(5, "测试", HotspotReadStatus.SKIPPED),
                HotspotReading(6, "测试", HotspotReadStatus.TIMEOUT),
            ),
        )
        assertEquals(HostHotspotState.UNKNOWN_OR_CONFLICT, allDenied.state)
        assertTrue(allDenied.allowManualFallback)
    }

    @Test
    fun rejectsPlaceholderControlAndOversizedSsid() {
        for (bad in listOf("<unknown ssid>", "unknown", "null", "none", "—", "   ", "bad\nname", "车".repeat(11))) {
            assertIs<HostHotspotDecision.Blocked>(decide(found(1, bad, pass)), "应拒绝非法或占位名称：$bad")
        }
        assertFalse(HostHotspotPolicy.validPassword("short7"))
        assertFalse(HostHotspotPolicy.validPassword("********"))
        assertFalse(HostHotspotPolicy.validPassword("a".repeat(64)))
        assertTrue(HostHotspotPolicy.validPassword("test-pass"))
    }

    @Test
    fun writeReadbackRequiresExactSsidAndPasswordAndAdoptsActualBand() {
        val expected = CarHotspotSettings("Example", "test-pass", WifiBand.GHZ_5)
        val verified = assertIs<HostHotspotDecision.Reuse>(
            HostHotspotPolicy.verify(listOf(found(5, expected.networkName, expected.passphrase, band = WifiBand.GHZ_2)), expected),
        )
        assertEquals(WifiBand.GHZ_2, verified.settings.band)
        assertNull(HostHotspotPolicy.verify(listOf(found(5, expected.networkName)), expected))
        assertNull(HostHotspotPolicy.verify(listOf(found(5, "Wrong", expected.passphrase)), expected))
        assertNull(
            HostHotspotPolicy.verify(
                listOf(found(1, expected.networkName, expected.passphrase), found(5, "Conflict", expected.passphrase)),
                expected,
            ),
        )
    }

    @Test
    fun fallbackToManualOnlyWhenBlockedWithoutConflict() {
        val manual = CarHotspotSettings("ManualAP", "manual-pass", WifiBand.GHZ_5)
        val unreadable = HostHotspotDecision.Blocked("无明文密码", HostHotspotState.EXISTING_UNREADABLE_PASSWORD, allowManualFallback = true)
        val conflict = HostHotspotDecision.Blocked("冲突", HostHotspotState.UNKNOWN_OR_CONFLICT, allowManualFallback = false)
        assertEquals(manual, HostHotspotPolicy.fallbackToManual(unreadable, manual))
        assertNull(HostHotspotPolicy.fallbackToManual(unreadable, null))
        assertNull(HostHotspotPolicy.fallbackToManual(conflict, manual))
    }

    @Test
    fun readingDescriptionIncludesFullFieldsAndRedactsCleanlyThroughPipeline() {
        val rawSsid = """车机 热点 "5G" 客厅"""
        val rawPass = """pass word "1" \2, !@#"""
        val reading = HotspotReading(
            route = 5,
            source = "ADB IWifiManager/SoftAp",
            status = HotspotReadStatus.FOUND,
            ssid = rawSsid,
            password = rawPass,
            secured = true,
            band = WifiBand.GHZ_5,
            active = true,
            securityType = "WPA2_PSK",
            bssid = "AA:BB:CC:DD:EE:FF",
            ipAddress = "192.168.43.1",
            interfaceName = "ap0",
            channel = 149,
            frequencyMhz = 5745,
        )
        val raw = reading.toString()
        assertTrue("""SSID="车机 热点 \"5G\" 客厅"""" in raw)
        assertTrue("pass word" in raw)
        assertTrue("安全类型=WPA2_PSK" in raw)
        assertTrue("频段=5 GHz" in raw)
        assertTrue("频率=5745MHz" in raw)
        assertTrue("信道=149" in raw)
        assertTrue("BSSID=AA:BB:CC:DD:EE:FF" in raw)
        assertTrue("IP=192.168.43.1" in raw)
        assertTrue("接口=ap0" in raw)

        val redacted = DiagnosticsLogPipeline.redactSensitive(raw)
        assertFalse("车机 热点" in redacted)
        assertFalse("客厅" in redacted)
        assertFalse("pass word" in redacted)
        assertFalse("!@#" in redacted)
        assertFalse("AA:BB:CC:DD:EE:FF" in redacted)
        assertFalse("192.168.43.1" in redacted)
        assertTrue("""SSID="<已脱敏>"""" in redacted)
        assertTrue("""密码="<已脱敏>"""" in redacted)
        assertTrue("BSSID=AA:**:**:**:EE:FF" in redacted)
        assertTrue("IP=192.168.*.*" in redacted)
        assertTrue("安全类型=WPA2_PSK" in redacted)
        assertTrue("接口=ap0" in redacted)
    }

    @Test
    fun readingBoundaryStatesAndPreparationSummaryRedactCleanly() {
        val unreadable = HotspotReading(1, "WifiManager", HotspotReadStatus.FOUND, ssid = "My Home AP", secured = true)
        assertTrue("已设密码（未取得明文）" in unreadable.toString())
        val redactedUnreadable = DiagnosticsLogPipeline.redactSensitive(unreadable.toString())
        assertFalse("My Home AP" in redactedUnreadable)
        assertTrue("已设密码（未取得明文）" in redactedUnreadable)

        val openReading = HotspotReading(4, "SoftAp", HotspotReadStatus.FOUND, ssid = "Open AP", secured = false)
        assertTrue("开放网络（无密码）" in openReading.toString())
        assertFalse("Open AP" in DiagnosticsLogPipeline.redactSensitive(openReading.toString()))

        val readySummary = HostHotspotPolicy.formatPreparationSummary(
            CarHotspotPreparation.Ready(CarHotspotSettings("CarO 5G", "CarO pass!@#", WifiBand.GHZ_5), alreadyOn = true),
        )
        assertTrue("CarO 5G" in readySummary)
        assertTrue("CarO pass!@#" in readySummary)
        val redactedSummary = DiagnosticsLogPipeline.redactSensitive(readySummary)
        assertFalse("CarO 5G" in redactedSummary)
        assertFalse("CarO pass!@#" in redactedSummary)
        assertTrue("""SSID="<已脱敏>"""" in redactedSummary)
        assertTrue("""密码="<已脱敏>"""" in redactedSummary)

        val blockedDecision = assertIs<HostHotspotDecision.Blocked>(decide(found(3, "Owner Space AP")))
        val blockedSummary = HostHotspotPolicy.formatPreparationSummary(CarHotspotPreparation.Blocked(blockedDecision.reason))
        assertTrue("Owner Space AP" in blockedSummary)
        assertFalse("Owner Space AP" in DiagnosticsLogPipeline.redactSensitive(blockedSummary))
    }
}
