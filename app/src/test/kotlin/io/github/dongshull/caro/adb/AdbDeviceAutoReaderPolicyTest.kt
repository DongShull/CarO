package io.github.dongshull.caro.adb

import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 本机 ADB 自动读取车机蓝牙 MAC 与系统热点配置的纯解析策略单测。 */
class AdbDeviceAutoReaderPolicyTest {

    @Test
    fun parsesBluetoothFromSecureSettingsFirst() {
        val out = """
            a4:50:46:11:22:33
            ---DUMPSYS---
            Bluetooth Status
              enabled: true
              address: 02:00:00:00:00:00
        """.trimIndent()
        assertEquals("A4:50:46:11:22:33", AdbDeviceAutoReaderPolicy.parseBluetoothAddressFromShell(out))
    }

    @Test
    fun fallsBackToDumpsysAdapterAddressAndIgnoresBondedPhones() {
        val out = """
            null
            ---DUMPSYS---
            Bluetooth Status
              enabled: true
              state: ON
              address: 10:2b:3c:4d:5e:6f
              name: BYD-Car
            Bonded devices:
              address: AA:BB:CC:DD:EE:FF
        """.trimIndent()
        assertEquals("10:2B:3C:4D:5E:6F", AdbDeviceAutoReaderPolicy.parseBluetoothAddressFromShell(out))
    }

    @Test
    fun rejectsMaskedAndroid14DumpsysAndNeverPicksBondedDevice() {
        val out = """
            null
            ---DUMPSYS---
            Bluetooth Status
              enabled: true
              address: XX:XX:XX:XX:5E:6F
            Bonded devices:
              address: AA:BB:CC:DD:EE:FF
        """.trimIndent()
        assertNull(AdbDeviceAutoReaderPolicy.parseBluetoothAddressFromShell(out))
    }

    @Test
    fun parsesAppProcessBluetoothLineAndRejectsPlaceholder() {
        assertEquals(
            "12:34:56:78:9A:BC",
            AdbDeviceAutoReaderPolicy.parseDeviceReadBtLine("noise\nCARO_DEV_READ|BT|12:34:56:78:9a:bc\n"),
        )
        assertNull(AdbDeviceAutoReaderPolicy.parseDeviceReadBtLine("CARO_DEV_READ|BT|02:00:00:00:00:00"))
        assertNull(AdbDeviceAutoReaderPolicy.parseDeviceReadBtLine("CARO_DEV_READ|NONE|-"))
    }

    @Test
    fun parsesSoftApLineWithUtf8SsidAndSpecialCharsPassword() {
        val ssid = "比亚迪汉_5G"
        val pass = "P@ss|word 123!"
        val b64Ssid = Base64.getEncoder().encodeToString(ssid.toByteArray(StandardCharsets.UTF_8))
        val b64Pass = Base64.getEncoder().encodeToString(pass.toByteArray(StandardCharsets.UTF_8))
        val parsed = AdbDeviceAutoReaderPolicy.parseDeviceReadSoftApLine(
            "warning line\nCARO_DEV_READ|SOFTAP|$b64Ssid|$b64Pass|5\n",
        )
        assertEquals(SoftApAutoConfig(ssid = ssid, passphrase = pass, fiveGhz = true), parsed)
        assertFalse(parsed.toString().contains(ssid))
        assertFalse(parsed.toString().contains(pass))
    }

    @Test
    fun parsesSoftApLineWith24GhzAndOpenPassphrase() {
        val b64Ssid = Base64.getEncoder().encodeToString("CarAP".toByteArray(StandardCharsets.UTF_8))
        val parsed = AdbDeviceAutoReaderPolicy.parseDeviceReadSoftApLine("CARO_DEV_READ|SOFTAP|$b64Ssid||2")
        assertEquals(SoftApAutoConfig(ssid = "CarAP", passphrase = "", fiveGhz = false), parsed)
    }

    @Test
    fun detectsDeniedAndRejectsBlankSsid() {
        assertTrue(AdbDeviceAutoReaderPolicy.isDenied("CARO_DEV_READ|DENIED|-"))
        assertNull(AdbDeviceAutoReaderPolicy.parseDeviceReadSoftApLine("CARO_DEV_READ|SOFTAP|||5"))
        assertNull(AdbDeviceAutoReaderPolicy.parseDeviceReadSoftApLine("CARO_DEV_READ|DENIED|-"))
    }
}
