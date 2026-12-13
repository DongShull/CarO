package io.github.dongshull.caro.connection

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BluetoothAddressProbeTest {
    private val real = "00:11:22:33:44:55"
    private val other = "22:33:44:55:66:77"

    private fun select(vararg readings: Pair<BluetoothEvidence, String?>): String? =
        BluetoothAddressProbe({ 0 }, 60_000) { _, _ -> }.read(true) {
            readings.asSequence().mapIndexed { index, (source, address) ->
                BluetoothAddressProbe.Path("路径 $index", source) { address }
            }
        }

    @Test
    fun collectsAllPathsAndPrefersIndependentAgreement() {
        val reports = mutableListOf<Pair<String, String>>()
        val probe = BluetoothAddressProbe({ 0 }, 60_000) { source, result -> reports += source to result }
        val address = probe.read(true) {
            sequenceOf(
                BluetoothAddressProbe.Path("ADB", BluetoothEvidence.ADB) { other },
                BluetoothAddressProbe.Path("反射", BluetoothEvidence.REFLECTION) { throw SecurityException() },
                BluetoothAddressProbe.Path("属性", BluetoothEvidence.PROPERTY) { "00-11-22-33-44-55" },
                BluetoothAddressProbe.Path("设置", BluetoothEvidence.SECURE) { "001122334455" },
            )
        }
        assertTrue(address == real, "应采用得到独立来源支持的地址")
        assertEquals(8, reports.size)
        assertTrue(reports.all { it.first == "蓝牙MAC探测" })
        assertTrue(reports.take(7).withIndex().all { (i, row) -> row.second.startsWith("${i + 1} ") })
        assertTrue(reports[0].second.contains("未尝试"))
        assertTrue(reports[3].second.contains("无权限"))
        assertTrue(reports[2].second.contains("00:11:**:**:**:55"))
        assertTrue(reports[2].second.contains("计票"))
        assertTrue(reports.last().second.contains("票数落败"))
        assertTrue(reports.last().second.contains("耗时"))
        assertTrue(reports.last().second.contains("2 票"))
        assertTrue(reports.none { real in it.second || other in it.second })
        assertTrue(address == probe.read(false) { error("成功缓存应跨权限状态复用") })
        assertEquals(8, reports.size)
    }

    @Test
    fun singleCandidateWinsButConfigurationCannotWinAloneOrOverrideIt() {
        assertTrue(real == select(BluetoothEvidence.SYSFS to real))
        assertNull(select(BluetoothEvidence.CONFIG to other))
        assertTrue(real == select(
            BluetoothEvidence.CONFIG to other, BluetoothEvidence.CONFIG to other, BluetoothEvidence.SYSFS to real,
        ))
    }

    @Test
    fun tiesUseTrustAndDuplicatePropertyAliasesDoNotAddVotes() {
        assertTrue(real == select(
            BluetoothEvidence.PROPERTY to other, BluetoothEvidence.PROPERTY to other, BluetoothEvidence.ADB to real,
        ))
        assertTrue(real == select(BluetoothEvidence.REFLECTION to other, BluetoothEvidence.SECURE to real))
        assertTrue(
            real == select(BluetoothEvidence.COMMAND to other, BluetoothEvidence.ADAPTER to real),
            "不同独立路径（第1路 ADAPTER 与第7路 COMMAND）各1票时应按可信度区分，不应判空",
        )
        val votingTrusts = BluetoothEvidence.entries.filter { it != BluetoothEvidence.CONFIG }.map { it.trust }
        assertEquals(votingTrusts.size, votingTrusts.distinct().size, "七路可信度必须严格互异")
        assertNull(select(BluetoothEvidence.PROPERTY to other, BluetoothEvidence.PROPERTY to real))
    }

    @Test
    fun rejectsPlaceholderBroadcastRepeatedBytesAndMulticast() {
        val invalid = listOf("02:00:00:00:00:00", "00:00:00:00:00:00", "FF:FF:FF:FF:FF:FF",
            "22:22:22:22:22:22", "01:11:22:33:44:55", "invalid")
        for (address in invalid) assertNull(BluetoothAddressPolicy.normalize(address), "应过滤无效候选")
        assertNull(select(*invalid.map { BluetoothEvidence.ADAPTER to it }.toTypedArray()))
    }

    @Test
    fun parsesOnlyExplicitOrUnambiguousHardwareAddresses() {
        assertTrue(real == BluetoothAddressParsers.embeddedAddress("BT address=$real; version=1"))
        assertNull(BluetoothAddressParsers.embeddedAddress("one=$real other=$other"))
        assertTrue(real == BluetoothAddressParsers.commandAddress("Address: $real"))
        assertTrue(real == BluetoothAddressParsers.hciAddress("hci0: Type: Primary\n BD Address: $real ACL MTU: 1021:8"))
        assertTrue(real == BluetoothAddressParsers.helperAddress("CARO_DEV_READ|BT|$real"))
    }

    @Test
    fun cachesMissesUntilCooldownOrPermissionChange() {
        var now = 100L
        var scans = 0
        val probe = BluetoothAddressProbe({ now }, 60_000) { _, _ -> }
        val paths = {
            scans++
            sequenceOf(
                BluetoothAddressProbe.Path("invalid", BluetoothEvidence.ADAPTER) { "wrong" },
                BluetoothAddressProbe.Path("zero", BluetoothEvidence.SECURE) { "00:00:00:00:00:00" },
                BluetoothAddressProbe.Path("broadcast", BluetoothEvidence.PROPERTY) { "FF:FF:FF:FF:FF:FF" },
            )
        }
        assertNull(probe.read(false, paths))
        now += 5_000
        assertNull(probe.read(false, paths))
        assertEquals(1, scans)
        assertNull(probe.read(true, paths))
        assertEquals(2, scans)
        now += 60_000
        assertNull(probe.read(true, paths))
        assertEquals(3, scans)
    }

    @Test
    fun reportsRejectionsAndOnlyRepeatsWhenEvidenceChanges() {
        var now = 100L
        var extra = false
        val reports = mutableListOf<String>()
        val probe = BluetoothAddressProbe({ now }, 60_000) { _, result -> reports += result }
        val paths = {
            sequenceOf(
                BluetoothAddressProbe.Path("占位", BluetoothEvidence.ADAPTER) { "02:00:00:00:00:00" },
                BluetoothAddressProbe.Path("全同", BluetoothEvidence.SECURE) { "22:22:22:22:22:22" },
                BluetoothAddressProbe.Path("组播", BluetoothEvidence.PROPERTY) { "01:11:22:33:44:55" },
                BluetoothAddressProbe.Path("配置", BluetoothEvidence.CONFIG) { other },
                BluetoothAddressProbe.Path("ADB", BluetoothEvidence.ADB) { throw java.net.SocketTimeoutException() },
                BluetoothAddressProbe.Path("命令", BluetoothEvidence.COMMAND) {
                    if (extra) real else throw BluetoothProbeSkipped(BluetoothProbeSkip.NO_ADB_KEY)
                },
            )
        }
        assertNull(probe.read(true, paths))
        val first = reports.toList()
        assertTrue(first[5].contains("超时"))
        assertTrue(first[6].contains("未尝试"))
        for (reason in listOf("系统占位", "全同字节", "组播地址", "仅配置文件", "无可信候选")) {
            assertTrue(first.last().contains(reason))
        }
        now += 60_000
        assertNull(probe.read(true, paths))
        assertEquals(first.size, reports.size)
        extra = true
        now += 60_000
        assertTrue(real == probe.read(true, paths))
        assertEquals(16, reports.size)
        assertTrue(reports.last().contains("单路合法采用"))
    }

    @Test
    fun explainsExactTieAndDuplicateVotes() {
        val reports = mutableListOf<String>()
        val probe = BluetoothAddressProbe({ 0 }, 60_000) { _, result -> reports += result }
        assertNull(probe.read(true) {
            sequenceOf(real, real, other).mapIndexed { i, address ->
                BluetoothAddressProbe.Path("属性 $i", BluetoothEvidence.PROPERTY) { address }
            }
        })
        assertTrue(reports[2].contains("同路重复"))
        assertTrue(reports.last().contains("同票且可信度相同"))
        assertTrue(reports.last().contains("返回空"))
    }

    @Test
    fun configOnlyReadsAdapterSection() {
        assertTrue("AA:BB:CC:DD:EE:FF" == BluetoothAddressParsers.adapterConfig(
            "[Peer]\nAddress=00:11:22:33:44:55\n[Adapter]\nAddress = AA:BB:CC:DD:EE:FF\n",
        ))
        assertNull(BluetoothAddressParsers.adapterConfig("[Adapter]\nName=Host\n[Peer]\nAddress=00:11:22:33:44:55"))
    }

    @Test
    fun dumpOnlyReadsAdapterStatus() {
        assertTrue("AA:BB:CC:DD:EE:FF" == BluetoothAddressParsers.managerDump(
            "Bluetooth Status\n  enabled: true\n  Address: AA:BB:CC:DD:EE:FF\n\nBonded devices\nAddress: 00:11:22:33:44:55",
        ))
        assertNull(BluetoothAddressParsers.managerDump("Bluetooth Status\n  enabled: true\n\nBonded devices\nAddress: 00:11:22:33:44:55"))
    }
}
