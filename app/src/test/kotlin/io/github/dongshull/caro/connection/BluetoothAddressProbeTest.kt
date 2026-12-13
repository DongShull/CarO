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
        assertEquals(real, address)
        assertEquals(listOf("ADB", "反射", "属性", "设置", "本机蓝牙地址"), reports.map { it.first })
        assertEquals("无权限", reports[1].second)
        assertTrue(reports.last().second.contains("2 票"))
        assertTrue(reports.none { real in it.second || other in it.second })
        assertEquals(address, probe.read(false) { error("成功缓存应跨权限状态复用") })
    }

    @Test
    fun singleCandidateWinsButConfigurationCannotWinAloneOrOverrideIt() {
        assertEquals(real, select(BluetoothEvidence.SYSFS to real))
        assertNull(select(BluetoothEvidence.CONFIG to other))
        assertEquals(real, select(
            BluetoothEvidence.CONFIG to other, BluetoothEvidence.CONFIG to other, BluetoothEvidence.SYSFS to real,
        ))
    }

    @Test
    fun tiesUseTrustAndDuplicatePropertyAliasesDoNotAddVotes() {
        assertEquals(real, select(
            BluetoothEvidence.PROPERTY to other, BluetoothEvidence.PROPERTY to other, BluetoothEvidence.ADB to real,
        ))
        assertEquals(real, select(BluetoothEvidence.REFLECTION to other, BluetoothEvidence.SECURE to real))
        assertNull(select(BluetoothEvidence.PROPERTY to other, BluetoothEvidence.PROPERTY to real))
    }

    @Test
    fun rejectsPlaceholderBroadcastRepeatedBytesAndMulticast() {
        val invalid = listOf("02:00:00:00:00:00", "00:00:00:00:00:00", "FF:FF:FF:FF:FF:FF",
            "22:22:22:22:22:22", "01:11:22:33:44:55", "invalid")
        for (address in invalid) assertNull(BluetoothAddressPolicy.normalize(address), address)
        assertNull(select(*invalid.map { BluetoothEvidence.ADAPTER to it }.toTypedArray()))
    }

    @Test
    fun parsesOnlyExplicitOrUnambiguousHardwareAddresses() {
        assertEquals(real, BluetoothAddressParsers.embeddedAddress("BT address=$real; version=1"))
        assertNull(BluetoothAddressParsers.embeddedAddress("one=$real other=$other"))
        assertEquals(real, BluetoothAddressParsers.commandAddress("Address: $real"))
        assertEquals(real, BluetoothAddressParsers.hciAddress("hci0: Type: Primary\n BD Address: $real ACL MTU: 1021:8"))
        assertEquals(real, BluetoothAddressParsers.helperAddress("CARO_DEV_READ|BT|$real"))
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
    fun configOnlyReadsAdapterSection() {
        assertEquals("AA:BB:CC:DD:EE:FF", BluetoothAddressParsers.adapterConfig(
            "[Peer]\nAddress=00:11:22:33:44:55\n[Adapter]\nAddress = AA:BB:CC:DD:EE:FF\n",
        ))
        assertNull(BluetoothAddressParsers.adapterConfig("[Adapter]\nName=Host\n[Peer]\nAddress=00:11:22:33:44:55"))
    }

    @Test
    fun dumpOnlyReadsAdapterStatus() {
        assertEquals("AA:BB:CC:DD:EE:FF", BluetoothAddressParsers.managerDump(
            "Bluetooth Status\n  enabled: true\n  Address: AA:BB:CC:DD:EE:FF\n\nBonded devices\nAddress: 00:11:22:33:44:55",
        ))
        assertNull(BluetoothAddressParsers.managerDump("Bluetooth Status\n  enabled: true\n\nBonded devices\nAddress: 00:11:22:33:44:55"))
    }
}
