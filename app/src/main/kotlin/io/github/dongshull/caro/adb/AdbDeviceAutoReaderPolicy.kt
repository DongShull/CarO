package io.github.dongshull.caro.adb

import io.github.dongshull.caro.connection.BluetoothAddressPolicy
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/** 自动探测到的车机自带热点配置（toString 严禁打印名称和密码，防止泄露至日志）。 */
data class SoftApAutoConfig(
    val ssid: String,
    val passphrase: String,
    val fiveGhz: Boolean,
) {
    override fun toString(): String = "SoftApAutoConfig(band=${if (fiveGhz) "5GHz" else "2.4GHz"}, hasPass=${passphrase.isNotEmpty()})"
}

/**
 * 本机 ADB 自动读取车机蓝牙 MAC 与系统热点配置的纯解析与命令拼装策略（纯 JVM 可测）。
 *
 * 所有解析均自动过滤 `02:00:00:00:00:00`、全 0、全 F 与 Android 14+ `XX:XX:XX:XX:EE:FF` 脱敏占位值，
 * 且从 `dumpsys bluetooth_manager` 解析时只认车机本机适配器行，严禁误取远端已配对手机的蓝牙地址。
 */
internal object AdbDeviceAutoReaderPolicy {
    private val MAC_REGEX = Regex("(?i)\\b([0-9a-f]{2}(?::[0-9a-f]{2}){5})\\b")
    private val ADAPTER_ADDRESS_LINE = Regex("(?i)^\\s*(?:address|adapter\\s+address|local\\s+address|bd_addr)\\s*[:=]\\s*(.+)$")

    /** 构造本机 ADB 快速壳命令：优先读取 `settings get secure bluetooth_address` 与 `dumpsys bluetooth_manager` 头部适配器地址。 */
    fun buildBluetoothShellProbeCommand(): String =
        "settings get secure bluetooth_address 2>/dev/null; echo '---DUMPSYS---'; " +
            "dumpsys bluetooth_manager 2>/dev/null | head -n 40"

    /** 构造经 `app_process` 以 shell 身份运行 [DeviceAdbReadMain] 的命令行。 */
    fun buildAppProcessCommand(apkPath: String, command: String): String {
        val quoted = "'" + apkPath.replace("'", "'\\''") + "'"
        return "CLASSPATH=$quoted app_process /system/bin ${DeviceAdbReadMain::class.java.name} $command"
    }

    /**
     * 解析 [buildBluetoothShellProbeCommand] 的输出，提取车机本机真实蓝牙地址：
     * 1. 先检查 `---DUMPSYS---` 之前（`settings get secure bluetooth_address`）的有效 MAC；
     * 2. 再检查 `dumpsys bluetooth_manager` 顶部本机适配器字段 `address: ...`（忽略 `Bonded devices:` 之后的远端手机 MAC）。
     */
    fun parseBluetoothAddressFromShell(output: String): String? {
        if (output.isBlank()) return null
        val parts = output.split("---DUMPSYS---", limit = 2)
        // 1. settings get secure bluetooth_address
        for (line in parts[0].lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.equals("null", ignoreCase = true)) continue
            BluetoothAddressPolicy.normalize(trimmed)?.let { return it }
        }
        // 2. dumpsys bluetooth_manager 头部本机适配器属性
        val dumpSection = parts.getOrNull(1) ?: return null
        for (line in dumpSection.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("Bonded devices", ignoreCase = true) ||
                trimmed.startsWith("AdapterService", ignoreCase = true)
            ) {
                // 继续仅当尚未进入远端设备列表；Bonded devices 之后全是手机 MAC，立即停止
                if (trimmed.startsWith("Bonded devices", ignoreCase = true)) break
            }
            val match = ADAPTER_ADDRESS_LINE.matchEntire(line) ?: continue
            val value = match.groupValues[1]
            val macMatch = MAC_REGEX.find(value) ?: continue
            BluetoothAddressPolicy.normalize(macMatch.groupValues[1])?.let { return it }
        }
        return null
    }

    /** 解析 [DeviceAdbReadMain] `bt` 命令输出行 `CARO_DEV_READ|BT|<mac>`。 */
    fun parseDeviceReadBtLine(output: String): String? {
        val line = output.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("${DeviceAdbReadMain.HEADER}|BT|") }
            ?: return null
        val raw = line.split('|', limit = 3).getOrNull(2) ?: return null
        return BluetoothAddressPolicy.normalize(raw)
    }

    /**
     * 解析 [DeviceAdbReadMain] `softap` 命令输出行 `CARO_DEV_READ|SOFTAP|<b64Ssid>|<b64Pass>|<band>`。
     * 返回 null 表示未读取到有效 SSID 或被拒绝。
     */
    fun parseDeviceReadSoftApLine(output: String): SoftApAutoConfig? {
        val line = output.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("${DeviceAdbReadMain.HEADER}|SOFTAP|") }
            ?: return null
        val parts = line.split('|')
        if (parts.size < 5) return null
        val ssidBytes = decodeBase64(parts[2]) ?: return null
        val passBytes = decodeBase64(parts[3]) ?: return null
        val ssid = String(ssidBytes, StandardCharsets.UTF_8)
        if (ssid.isBlank()) return null
        val pass = String(passBytes, StandardCharsets.UTF_8)
        val fiveGhz = parts[4].trim() != "2"
        return SoftApAutoConfig(ssid = ssid, passphrase = pass, fiveGhz = fiveGhz)
    }

    /** 判断 [DeviceAdbReadMain] 输出是否为明确的权限拒绝 `CARO_DEV_READ|DENIED|...`。 */
    fun isDenied(output: String): Boolean = output.lineSequence()
        .map { it.trim() }
        .any { it.startsWith("${DeviceAdbReadMain.HEADER}|DENIED|") }

    /** 纯 Kotlin RFC 4648 Base64 解码器（minSdk 23 与纯 JVM 单测均无 API 版本依赖）。 */
    internal fun decodeBase64(input: String): ByteArray? {
        val clean = input.trim()
        if (clean.isEmpty()) return ByteArray(0)
        val out = ByteArrayOutputStream((clean.length * 3) / 4)
        var acc = 0
        var bits = 0
        for (ch in clean) {
            if (ch == '=') break
            val v = when (ch) {
                in 'A'..'Z' -> ch - 'A'
                in 'a'..'z' -> ch - 'a' + 26
                in '0'..'9' -> ch - '0' + 52
                '+' -> 62
                '/' -> 63
                '\r', '\n', ' ' -> continue
                else -> return null
            }
            acc = (acc shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((acc ushr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }
}
