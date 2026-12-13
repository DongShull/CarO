package io.github.dongshull.caro.wifi

import android.content.Context
import android.util.Base64
import io.github.dongshull.caro.adb.DeviceAdbReadMain
import io.github.dongshull.caro.core.common.adb.AdbClient
import io.github.dongshull.caro.platform.wifi.WifiBand
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Timer
import java.util.TimerTask

/** 仅复用已有授权；输出只用于解析，不能写入诊断日志。 */
internal class HostHotspotAdb(private val app: Context) {
    fun read(): List<HotspotReading> {
        val readings = mutableListOf<HotspotReading>()
        val status = withAdb { client ->
            readings += parse(client.shell(helper(DeviceAdbReadMain.CMD_SOFTAP)), route = 5, source = "ADB IWifiManager/SoftAp")
            val wifi = client.shell("dumpsys -t 1 wifi | grep -Ei 'SoftApManager|mApState|SoftApConfiguration|mWifiApState' | head -n 16")
            val tether = client.shell("dumpsys -t 1 tethering | grep -Ei 'wlan|ap0|softap' | head -n 16")
            val tetherRegex = Regex("""\b(ap0|wlan\d+|softap\d*)\b.*\bTetheredState\b""", RegexOption.IGNORE_CASE)
            val matchedIface = (wifi + "\n" + tether).lineSequence()
                .firstNotNullOfOrNull { tetherRegex.find(it)?.groupValues?.get(1) }
            val active = matchedIface != null
            readings += HotspotReading(
                5,
                "ADB dumpsys wifi/tethering",
                if (active) HotspotReadStatus.FOUND else HotspotReadStatus.EMPTY,
                active = true.takeIf { active },
                interfaceName = matchedIface,
                detail = if (active) "共享网卡旁证" else "未取得可确认的共享网卡状态",
            )
            val cmdOut = client.shell("cmd wifi status | head -n 8")
            val cmdDenied = cmdOut.contains("SecurityException", ignoreCase = true) ||
                cmdOut.contains("Permission Denial", ignoreCase = true)
            val cmdUnsupported = cmdOut.contains("Can't find service", ignoreCase = true) ||
                cmdOut.contains("Unknown command", ignoreCase = true)
            val cmdActive = !cmdDenied && !cmdUnsupported &&
                Regex("""\b(?:SoftAp|Hotspot|Tethered)\b.*\b(?:enabled|active|started)\b""", RegexOption.IGNORE_CASE).containsMatchIn(cmdOut)
            readings += HotspotReading(
                6,
                "ADB cmd wifi",
                when {
                    cmdDenied -> HotspotReadStatus.DENIED
                    cmdUnsupported -> HotspotReadStatus.UNSUPPORTED
                    cmdActive -> HotspotReadStatus.FOUND
                    else -> HotspotReadStatus.EMPTY
                },
                active = true.takeIf { cmdActive },
                detail = when {
                    cmdDenied -> "cmd wifi 无权限"
                    cmdUnsupported -> "系统不支持 cmd wifi"
                    cmdActive -> "cmd wifi 热点旁证"
                    else -> "cmd wifi 未见热点开启"
                },
            )
        }
        if (status != null) {
            readings += status
            readings += HotspotReading(6, "ADB cmd wifi", status.status, detail = status.detail)
        }
        return readings
    }

    fun configure(): HotspotReading {
        var readback = HotspotReading(5, "ADB 写后回读", HotspotReadStatus.FAILED)
        val status = withAdb { client ->
            readback = parse(client.shell(helper(DeviceAdbReadMain.CMD_CONFIGURE_SOFTAP)), route = 5, source = "ADB 写后回读")
        }
        return status ?: readback
    }

    private fun helper(command: String): String {
        val apk = "'" + app.applicationInfo.sourceDir.replace("'", "'\\''") + "'"
        return "CLASSPATH=$apk app_process /system/bin ${DeviceAdbReadMain::class.java.name} $command"
    }

    private fun withAdb(block: (AdbClient) -> Unit): HotspotReading? = try {
        val keys = LocalAdbRunner.loadExistingKeys(app)
        if (keys == null) {
            HotspotReading(5, "已授权本机 ADB", HotspotReadStatus.SKIPPED, detail = "没有既有 ADB 钥匙")
        } else Socket().use { socket ->
            val timer = Timer("CarO-HotspotProbeDeadline", true)
            try {
                timer.schedule(object : TimerTask() {
                    override fun run() { runCatching { socket.close() } }
                }, 1_200)
                socket.connect(InetSocketAddress(LocalAdbRunner.LOCALHOST, LocalAdbRunner.PORT), 300)
                socket.soTimeout = 300
                val client = AdbClient(socket.getInputStream().buffered(), socket.getOutputStream(), keys, LocalAdbRunner.KEY_COMMENT)
                when (client.connect(mayAsk = false)) {
                    AdbClient.Access.READY -> { block(client); null }
                    AdbClient.Access.NOT_APPROVED -> HotspotReading(5, "已授权本机 ADB", HotspotReadStatus.DENIED)
                    AdbClient.Access.TLS_ONLY -> HotspotReading(5, "已授权本机 ADB", HotspotReadStatus.UNSUPPORTED)
                    AdbClient.Access.FAILED -> HotspotReading(5, "已授权本机 ADB", HotspotReadStatus.FAILED)
                }
            } finally {
                timer.cancel()
            }
        }
    } catch (e: java.net.SocketTimeoutException) {
        HotspotReading(5, "已授权本机 ADB", HotspotReadStatus.TIMEOUT, detail = "ADB 读取超时")
    } catch (e: Exception) {
        HotspotReading(5, "已授权本机 ADB", HotspotReadStatus.FAILED,
            detail = if (e is IOException) "连接不可用或达到读取时限" else "读取接口不可用")
    }

    private fun parse(output: String, route: Int, source: String): HotspotReading {
        val fields = output.lineSequence().firstOrNull { it.startsWith("${DeviceAdbReadMain.HEADER}|") }
            ?.split('|').orEmpty()
        fun field(index: Int) = fields.getOrNull(index)
        fun decode(index: Int): String? = field(index)?.takeUnless { it == "-" }?.let {
            Base64.decode(it, Base64.NO_WRAP).toString(Charsets.UTF_8)
        }
        return when (field(1)) {
            "SOFTAP" -> HotspotReading(
                route = route,
                source = source,
                status = HotspotReadStatus.FOUND,
                ssid = decode(2),
                password = decode(3),
                secured = field(4)?.toBooleanStrictOrNull(),
                band = WifiBand.entries.firstOrNull { it.name == field(5) },
                active = field(6)?.toBooleanStrictOrNull(),
                trustedPassword = true,
                authoritativeState = true,
                securityType = field(7)?.takeUnless { it.isBlank() || it == "-" },
                bssid = field(8)?.takeUnless { it.isBlank() || it == "-" },
                channel = field(9)?.toIntOrNull()?.takeIf { it > 0 },
            )
            "SOFTAP_EMPTY" -> HotspotReading(route, source, HotspotReadStatus.EMPTY, active = field(2)?.toBooleanStrictOrNull(),
                confirmsAbsent = field(2) == "false", authoritativeState = true, detail = "系统接口确认未保存配置")
            "DENIED" -> HotspotReading(route, source, HotspotReadStatus.DENIED)
            "UNSUPPORTED" -> HotspotReading(route, source, HotspotReadStatus.UNSUPPORTED)
            else -> HotspotReading(route, source, HotspotReadStatus.FAILED)
        }
    }
}
