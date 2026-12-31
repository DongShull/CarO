package org.caro.receiver.connection

import org.caro.receiver.diagnostics.DiagnosticsLogPipeline
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** WiFi MAC 多路探测的格式、排除规则、加权与脱敏。地址都是合成/实机样例。 */
class WifiMacPolicyTest {
    private val real = "8C:35:92:8C:CD:6F"
    private val other = "00:11:22:33:44:66"

    @Test
    fun normalizesCommonForms() {
        assertEquals(real, WifiMacPolicy.normalize("8c:35:92:8c:cd:6f"))
        assertEquals(real, WifiMacPolicy.normalize("8C-35-92-8C-CD-6F"))
        assertEquals(real, WifiMacPolicy.normalize("8C35928CCD6F"))
        assertEquals(real, WifiMacPolicy.normalize("  " + real + "\n"))
        assertEquals("0A:1B:2C:3D:4E:5F", WifiMacPolicy.normalize("0A:1B:2C:3D:4E:5F"), "本地管理地址是真实接口地址，保留")
    }

    @Test
    fun rejectsPlaceholderAllZeroAllBroadcastAndMulticast() {
        for (bad in listOf(
            null,
            "",
            "   ",
            "garbage",
            "8C:35:92:8C:CD",
            "02:00:00:00:00:00",
            "00:00:00:00:00:00",
            "FF:FF:FF:FF:FF:FF",
            "01:1B:2C:3D:4E:5F",
            "AA:AA:AA:AA:AA:AA",
        )) {
            assertNull(WifiMacPolicy.normalize(bad), "应排除：$bad")
        }
    }

    @Test
    fun extractsSingleMacFromCommandText() {
        assertEquals(
            real,
            WifiMacPolicy.normalize("7: wlan0: <BROADCAST,MULTICAST,UP> link/ether 8c:35:92:8c:cd:6f brd ff:ff:ff:ff:ff:ff"),
        )
    }

    @Test
    fun rejectsAmbiguousCommandText() {
        assertNull(WifiMacPolicy.normalize("wlan0 $real peer $other"))
    }

    @Test
    fun singleSysfsRouteIsEnough() {
        val snapshot = WifiMacPolicy.resolve(
            listOf(WifiMacReading("/sys/class/net/wlan0/address", WifiMacEvidence.SYSFS, real)),
        )
        assertEquals(real, snapshot.address)
        assertEquals(WifiMacProbeStatus.VERIFIED, snapshot.status)
        assertEquals(60, snapshot.score)
        assertEquals(WifiMacTrustTier.T1, snapshot.topTier)
        assertTrue(snapshot.isVerified)
    }

    @Test
    fun matchingRoutesScoreHigher() {
        val snapshot = WifiMacPolicy.resolve(
            listOf(
                WifiMacReading("NetworkInterface wlan0", WifiMacEvidence.NETWORK_INTERFACE, real),
                WifiMacReading("/sys/class/net/wlan0/address", WifiMacEvidence.SYSFS, real),
            ),
        )
        assertEquals(real, snapshot.address)
        assertEquals(120, snapshot.score)
        assertEquals(2, snapshot.sources.size)
    }

    @Test
    fun vendorPropertyWins() {
        val snapshot = WifiMacPolicy.resolve(
            listOf(
                WifiMacReading("系统属性 persist.xgimi.wifi.mac", WifiMacEvidence.PROPERTY, real),
                WifiMacReading("/sys/class/net/wlan0/address", WifiMacEvidence.SYSFS, real),
            ),
        )
        assertEquals(real, snapshot.address)
        assertEquals(160, snapshot.score)
        assertEquals(WifiMacTrustTier.T0, snapshot.topTier)
    }

    @Test
    fun wifiInfoPlaceholderDoesNotBlockSysfs() {
        val snapshot = WifiMacPolicy.resolve(
            listOf(
                WifiMacReading("WifiInfo.getMacAddress", WifiMacEvidence.CONTROLLER, "02:00:00:00:00:00"),
                WifiMacReading("/sys/class/net/wlan0/address", WifiMacEvidence.SYSFS, real),
            ),
        )
        assertEquals(real, snapshot.address)
        assertEquals(WifiMacProbeStatus.VERIFIED, snapshot.status)
    }

    @Test
    fun conflictingRoutesShowNothing() {
        val snapshot = WifiMacPolicy.resolve(
            listOf(
                WifiMacReading("NetworkInterface wlan0", WifiMacEvidence.NETWORK_INTERFACE, real),
                WifiMacReading("/sys/class/net/wlan0/address", WifiMacEvidence.SYSFS, other),
            ),
        )
        assertNull(snapshot.address)
        assertEquals(WifiMacProbeStatus.CONFLICT, snapshot.status)
        assertTrue(snapshot.warningMessage!!.contains("冲突"))
    }

    @Test
    fun allInvalidMeansNoMac() {
        val snapshot = WifiMacPolicy.resolve(
            listOf(
                WifiMacReading("WifiInfo.getMacAddress", WifiMacEvidence.CONTROLLER, "02:00:00:00:00:00"),
                WifiMacReading("/sys/class/net/wlan0/address", WifiMacEvidence.SYSFS, ""),
            ),
        )
        assertNull(snapshot.address)
        assertEquals(WifiMacProbeStatus.EMPTY, snapshot.status)
    }

    @Test
    fun probeLogsEveryRouteAndDecisionAndCaches() {
        var now = 1_000L
        val reports = mutableListOf<Pair<String, String>>()
        val probe = WifiMacProbe({ now }, 60_000L) { source, body -> reports += source to body }
        val address = probe.read {
            sequenceOf(
                WifiMacPath("WifiInfo.getMacAddress", WifiMacEvidence.CONTROLLER) { "02:00:00:00:00:00" },
                WifiMacPath("/sys/class/net/wlan0/address", WifiMacEvidence.SYSFS) { real },
            )
        }
        assertEquals(real, address)
        assertTrue(reports.any { it.first == "2 /sys/class/net/wlan0/address" && it.second.contains(real) })
        assertTrue(reports.last().first == "定案")
        assertTrue(reports.last().second.contains("采用 MAC=$real"))
        // 原始日志保留完整 MAC；脱敏管线负责遮掩，不在源头预脱敏。
        assertTrue(reports.any { real in it.second })
        for ((source, body) in reports) {
            val redacted = DiagnosticsLogPipeline.redactSensitive("$source：$body")
            assertFalse(real in redacted, "脱敏后不得泄露完整 MAC：$redacted")
        }
        // 已验证缓存命中后不再重复探测。
        assertEquals(real, probe.read { error("缓存命中后不应再探测") })
        assertEquals(real, probe.snapshot().address)
    }

    @Test
    fun idleRefreshDoesNotRepeatFailedOrSuccessfulProbeForTenMinutes() {
        var now = 0L
        val probe = WifiMacProbe({ now }) { _, _ -> }
        assertNull(probe.read { emptySequence() })
        now = 599_999
        assertNull(probe.read { error("失败后重复探测") })
        now++
        assertEquals(real, probe.read { sequenceOf(WifiMacPath("test", WifiMacEvidence.SYSFS) { real }) })
        now += 599_999
        assertEquals(real, probe.read { error("成功后重复探测") })
    }
}
