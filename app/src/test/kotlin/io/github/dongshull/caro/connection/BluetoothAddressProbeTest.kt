package io.github.dongshull.caro.connection

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BluetoothAddressProbeTest {
    @Test
    fun stopsAtFirstValidPathAndLogsFailuresWithoutAddress() {
        val attempts = mutableListOf<String>()
        val reports = mutableListOf<Pair<String, String>>()
        val probe = BluetoothAddressProbe({ 0 }, 60_000) { source, result -> reports += source to result }
        val address = probe.read(true) {
            sequenceOf(
                BluetoothAddressProbe.Path("public") { attempts += "public"; "02:00:00:00:00:00" },
                BluetoothAddressProbe.Path("service") { attempts += "service"; throw SecurityException() },
                BluetoothAddressProbe.Path("settings") { attempts += "settings"; "00:11:22:33:44:55" },
                BluetoothAddressProbe.Path("property") { error("有效地址之后不可继续探测") },
            )
        }
        assertEquals("00:11:22:33:44:55", address)
        assertEquals(listOf("public", "service", "settings"), attempts)
        assertEquals(listOf("public", "service", "settings"), reports.map { it.first })
        assertTrue(reports.first().second.contains("02:00:00:00:00:00"))
        assertTrue(reports.none { "00:11:22:33:44:55" in it.second })
        assertEquals(address, probe.read(false) { error("成功缓存应跨权限状态复用") })
    }

    @Test
    fun cachesMissesUntilCooldownOrPermissionChange() {
        var now = 100L
        var scans = 0
        val probe = BluetoothAddressProbe({ now }, 60_000) { _, _ -> }
        val paths = {
            scans++
            sequenceOf(
                BluetoothAddressProbe.Path("invalid") { "wrong" },
                BluetoothAddressProbe.Path("zero") { "00:00:00:00:00:00" },
                BluetoothAddressProbe.Path("broadcast") { "FF:FF:FF:FF:FF:FF" },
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
