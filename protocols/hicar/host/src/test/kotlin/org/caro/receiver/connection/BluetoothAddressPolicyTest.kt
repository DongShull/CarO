package org.caro.receiver.connection

import org.caro.receiver.core.common.identity.HostIdentity
import org.caro.receiver.core.nearby.NearbySession
import org.caro.receiver.settings.AppSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 车机蓝牙地址的来源顺序与格式整理。地址都是合成值。 */
class BluetoothAddressPolicyTest {

    private val property = "0A:1B:2C:3D:4E:5F"
    private val manual = "02:12:34:56:78:9A"

    @Test
    fun wirelessPrefersSystemPropertyThenManual() {
        assertEquals(
            BluetoothChoice(property, BluetoothSource.SYSTEM_PROPERTY),
            BluetoothAddressPolicy.chooseForWireless(property, manual),
        )
        assertEquals(BluetoothChoice(manual, BluetoothSource.MANUAL), BluetoothAddressPolicy.chooseForWireless(null, manual))
        assertEquals(
            BluetoothChoice(manual, BluetoothSource.MANUAL),
            BluetoothAddressPolicy.chooseForWireless("02:00:00:00:00:00", manual),
            "系统属性是占位值时退到手填的",
        )
        assertEquals(BluetoothChoice(null, BluetoothSource.UNAVAILABLE), BluetoothAddressPolicy.chooseForWireless(null, ""))
    }

    @Test
    fun wiredFallsBackToTheGeneratedAddressOnlyWhenNothingElseIsUsable() {
        // 回归：有线在系统属性和手填都不可用时回退到本地生成固定地址，避免占位地址导致免码回连 errorCode 17。
        var asked = 0
        val generated = { asked++; "06:11:22:33:44:55" }
        assertEquals(
            BluetoothChoice("00:11:22:33:44:66", BluetoothSource.MANUAL),
            BluetoothAddressPolicy.chooseForWired("00:11:22:33:44:55", "00:11:22:33:44:66", generated),
        )
        assertEquals(
            BluetoothChoice("00:11:22:33:44:55", BluetoothSource.SYSTEM_PROPERTY),
            BluetoothAddressPolicy.chooseForWired("00:11:22:33:44:55", null, generated),
        )
        assertEquals(0, asked, "读得到、填了的时候不生成")
        assertEquals(
            BluetoothChoice("06:11:22:33:44:55", BluetoothSource.GENERATED),
            BluetoothAddressPolicy.chooseForWired("02:00:00:00:00:00", "", generated),
        )
        assertEquals(1, asked)
        // 无线路径不受影响：读不到且没手填仍返回 UNAVAILABLE。
        assertEquals(BluetoothChoice(null, BluetoothSource.UNAVAILABLE), BluetoothAddressPolicy.chooseForWireless("02:00:00:00:00:00", ""))
    }

    @Test
    fun generatedAddressesAreLocallyAdministeredUnicastAndNeverThePlaceholder() {
        val address = BluetoothAddressPolicy.generate(byteArrayOf(0x01, 0x23, 0x45, 0x67, 0x89.toByte(), 0xAB.toByte()))
        assertEquals("02:23:45:67:89:AB", address)
        assertTrue(BluetoothAddressPolicy.isLocallyAdministered(address))
        assertEquals("FE:FF:FF:FF:FF:FF", BluetoothAddressPolicy.generate(ByteArray(6) { 0xFF.toByte() }))
        // 全 0 会变成占位值 02:00:00:00:00:00，要换掉。
        assertEquals("02:00:00:00:00:01", BluetoothAddressPolicy.generate(ByteArray(6)))
        assertEquals("02:00:00:00:00:01", BluetoothAddressPolicy.normalize(BluetoothAddressPolicy.generate(ByteArray(6))))
        // 6 字节全同（如 AA:AA:AA:AA:AA:AA）也会被 normalize 拦截，需兜底为合法固定地址。
        assertEquals("02:00:00:00:00:01", BluetoothAddressPolicy.generate(ByteArray(6) { 0xAA.toByte() }))
    }

    @Test
    fun generatedWiredAddressIsPersistedAndReusedAcrossConnections() {
        var stored: String? = null
        var writes = 0
        var randomCalls = 0
        val seeds = listOf(
            byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66),
            byteArrayOf(0x77, 0x88.toByte(), 0x99.toByte(), 0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte()),
        )
        val first = AppSettings.resolveOrGenerateBluetoothAddress(
            read = { stored },
            write = { writes++; stored = it },
            randomBytes = { seeds[randomCalls++] },
        )
        val second = AppSettings.resolveOrGenerateBluetoothAddress(
            read = { stored },
            write = { writes++; stored = it },
            randomBytes = { seeds[randomCalls++] },
        )
        assertEquals("12:22:33:44:55:66", first)
        assertEquals(first, second, "后续有线连接必须复用同一持久化地址")
        assertEquals(1, writes)
        assertEquals(1, randomCalls)

        // 若持久化值意外损坏为占位值，重新生成并写回有效地址。
        stored = "02:00:00:00:00:00"
        val recovered = AppSettings.resolveOrGenerateBluetoothAddress(
            read = { stored },
            write = { writes++; stored = it },
            randomBytes = { seeds[randomCalls++] },
        )
        assertEquals("76:88:99:AA:BB:CC", recovered)
        assertEquals(recovered, stored)
        assertEquals(2, writes)
    }

    @Test
    fun theFirstUsablePropertyWins() {
        // 第一个属性读到了就用它；空的、占位值就看下一个。
        assertEquals("00:11:22:33:44:55", BluetoothAddressPolicy.firstValid(listOf("00:11:22:33:44:55", "00:66:77:88:99:AA")))
        assertEquals("00:66:77:88:99:AA", BluetoothAddressPolicy.firstValid(listOf("", "00:66:77:88:99:aa")))
        assertEquals("00:66:77:88:99:AA", BluetoothAddressPolicy.firstValid(listOf("02:00:00:00:00:00", "00:66:77:88:99:AA")))
        assertEquals("00:66:77:88:99:AA", BluetoothAddressPolicy.firstValid(listOf(null, "00:66:77:88:99:AA")))
        assertEquals(null, BluetoothAddressPolicy.firstValid(listOf(null, "00:00:00:00:00:00")))
        assertEquals(
            listOf("persist.sys.bt_addr", "persist.vehicle.bt.mac_addr"),
            BluetoothAddressPolicy.SYSTEM_PROPERTY_KEYS.take(2),
        )
        assertEquals(true, BluetoothAddressPolicy.SYSTEM_PROPERTY_KEYS.contains("persist.vendor.service.bdroid.bdaddr"))
    }

    @Test
    fun locallyAdministeredBitIsDetected() {
        assertEquals(true, BluetoothAddressPolicy.isLocallyAdministered("02:12:34:56:78:9A"))
        assertEquals(true, BluetoothAddressPolicy.isLocallyAdministered("06:11:22:33:44:55"))
        assertEquals(true, BluetoothAddressPolicy.isLocallyAdministered("0A:1B:2C:3D:4E:5F"), "0x0A 的本地管理位为 1")
        assertEquals(false, BluetoothAddressPolicy.isLocallyAdministered("00:1B:2C:3D:4E:5F"))
        assertEquals(false, BluetoothAddressPolicy.isLocallyAdministered("A8:1B:2C:3D:4E:5F"))
    }

    @Test
    fun manualWins() {
        assertEquals(BluetoothChoice(manual, BluetoothSource.MANUAL), BluetoothAddressPolicy.choose(property, manual))
    }

    @Test
    fun systemPropertyIsUsedWhenManualIsMissingOrUnusable() {
        val expected = BluetoothChoice(property, BluetoothSource.SYSTEM_PROPERTY)
        for (bad in listOf(null, "", "   ", "garbage", "00:00:00:00:00:00", "FF:FF:FF:FF:FF:FF", "02:00:00:00:00:00")) {
            assertEquals(expected, BluetoothAddressPolicy.choose(property, bad), "手填值：$bad")
        }
    }

    @Test
    fun manualIsUsedWhenThePropertyIsMissingOrUnusable() {
        val expected = BluetoothChoice(manual, BluetoothSource.MANUAL)
        for (bad in listOf(null, "", "   ", "garbage", "00:00:00:00:00:00", "FF:FF:FF:FF:FF:FF", "02:00:00:00:00:00")) {
            assertEquals(expected, BluetoothAddressPolicy.choose(bad, manual), "属性值：$bad")
        }
    }

    @Test
    fun unavailableWhenNeitherIsUsable() {
        assertEquals(BluetoothChoice(null, BluetoothSource.UNAVAILABLE), BluetoothAddressPolicy.choose(null, null))
        assertEquals(BluetoothChoice(null, BluetoothSource.UNAVAILABLE), BluetoothAddressPolicy.choose("", "12:34"))
    }

    @Test
    fun normalizesCommonSpellings() {
        assertEquals(property, BluetoothAddressPolicy.normalize("0a:1b:2c:3d:4e:5f"))
        assertEquals(property, BluetoothAddressPolicy.normalize("0A-1B-2C-3D-4E-5F"))
        assertEquals(property, BluetoothAddressPolicy.normalize("0a1b2c3d4e5f"))
        assertEquals(property, BluetoothAddressPolicy.normalize("  0A:1B:2C:3D:4E:5F\n"))
    }

    @Test
    fun rejectsMalformedAndPlaceholderAddresses() {
        for (bad in listOf(
            "0A:1B:2C:3D:4E", "0A:1B:2C:3D:4E:5G", "0A:1B-2C:3D:4E:5F", "0A1B2C3D4E5", "0A:1B:2C:3D:4E:5F:60",
            "00:00:00:00:00:00", "ff:ff:ff:ff:ff:ff", "02:00:00:00:00:00",
        )) {
            assertNull(BluetoothAddressPolicy.normalize(bad), bad)
        }
    }

    @Test
    fun unavailableAddressDerivesTheSameDeviceIdAsThePlaceholder() {
        // 取不到地址时传 null：设备 ID 按退化规则算，与显式写 02:00:00:00:00:00 相同；换了地址就是另一台车。
        val host = HostIdentity("000000", "00", "合成品牌", "合成车机")
        assertEquals(NearbySession.deviceId(host, "02:00:00:00:00:00"), NearbySession.deviceId(host, null))
        assertNotEquals(NearbySession.deviceId(host, null), NearbySession.deviceId(host, property))
    }

    @Test
    fun missingAddressDialogRejectsPlaceholderAndManualEntryUnblocksWireless() {
        assertNull(BluetoothAddressPolicy.normalize("020000000000"))
        val saved = BluetoothAddressPolicy.normalize(manual.replace(":", "").lowercase())
        assertEquals(BluetoothChoice(manual, BluetoothSource.MANUAL), BluetoothAddressPolicy.chooseForWireless(null, saved))
    }
}
