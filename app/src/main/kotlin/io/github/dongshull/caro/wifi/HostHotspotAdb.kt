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
            readings += parse(client.shell(helper(DeviceAdbReadMain.CMD_SOFTAP)), "ADB 系统配置")
            val settings = client.shell("settings get global soft_ap_ssid")
            val name = settings.trim().takeIf { it.isNotEmpty() && it != "null" }
            readings += HotspotReading(6, "ADB settings", if (name == null) HotspotReadStatus.EMPTY else HotspotReadStatus.FOUND, name)
            val wifi = client.shell("dumpsys -t 1 wifi | grep -Ei 'SoftApManager|mApState' | head -n 16")
            val tether = client.shell("dumpsys -t 1 tethering | grep -Ei 'wlan|ap0' | head -n 16; cmd wifi status | head -n 4")
            val active = (wifi + "\n" + tether).lineSequence().any {
                Regex("""\b(?:ap0|wlan\d+|softap\d*)\b.*\bTetheredState\b""", RegexOption.IGNORE_CASE).containsMatchIn(it)
            }
            readings += HotspotReading(
                6, "ADB dumpsys wifi/tethering 与 cmd wifi",
                if (active) HotspotReadStatus.FOUND else HotspotReadStatus.EMPTY,
                active = true.takeIf { active },
                detail = if (active) "共享网卡旁证" else "未取得可确认的共享网卡状态",
            )
        }
        if (status != null) readings += status
        return readings
    }

    fun configure(): HotspotReading {
        var readback = HotspotReading(6, "ADB 写后回读", HotspotReadStatus.FAILED)
        val status = withAdb { client ->
            readback = parse(client.shell(helper(DeviceAdbReadMain.CMD_CONFIGURE_SOFTAP)), "ADB 写后回读")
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
            HotspotReading(6, "已授权本机 ADB", HotspotReadStatus.SKIPPED, detail = "没有既有 ADB 钥匙")
        } else Socket().use { socket ->
            val timer = Timer("CarO-HotspotProbeDeadline", true)
            try {
                timer.schedule(object : TimerTask() {
                    override fun run() { runCatching { socket.close() } }
                }, 4_000)
                socket.connect(InetSocketAddress(LocalAdbRunner.LOCALHOST, LocalAdbRunner.PORT), 500)
                socket.soTimeout = 2_000
                val client = AdbClient(socket.getInputStream().buffered(), socket.getOutputStream(), keys, LocalAdbRunner.KEY_COMMENT)
                when (client.connect(mayAsk = false)) {
                    AdbClient.Access.READY -> { block(client); null }
                    AdbClient.Access.NOT_APPROVED -> HotspotReading(6, "已授权本机 ADB", HotspotReadStatus.DENIED)
                    AdbClient.Access.TLS_ONLY -> HotspotReading(6, "已授权本机 ADB", HotspotReadStatus.UNSUPPORTED)
                    AdbClient.Access.FAILED -> HotspotReading(6, "已授权本机 ADB", HotspotReadStatus.FAILED)
                }
            } finally {
                timer.cancel()
            }
        }
    } catch (e: Exception) {
        HotspotReading(6, "已授权本机 ADB", HotspotReadStatus.FAILED,
            detail = if (e is IOException) "连接不可用或达到读取时限" else "读取接口不可用")
    }

    private fun parse(output: String, source: String): HotspotReading {
        val fields = output.lineSequence().firstOrNull { it.startsWith("${DeviceAdbReadMain.HEADER}|") }
            ?.split('|').orEmpty()
        fun field(index: Int) = fields.getOrNull(index)
        fun decode(index: Int): String? = field(index)?.takeUnless { it == "-" }?.let {
            Base64.decode(it, Base64.NO_WRAP).toString(Charsets.UTF_8)
        }
        return when (field(1)) {
            "SOFTAP" -> HotspotReading(
                6, source, HotspotReadStatus.FOUND, decode(2), decode(3), field(4)?.toBooleanStrictOrNull(),
                WifiBand.entries.firstOrNull { it.name == field(5) }, field(6)?.toBooleanStrictOrNull(),
                trustedPassword = true, authoritativeState = true,
            )
            "SOFTAP_EMPTY" -> HotspotReading(6, source, HotspotReadStatus.EMPTY, active = field(2)?.toBooleanStrictOrNull(),
                confirmsAbsent = field(2) == "false", authoritativeState = true, detail = "系统接口确认未保存配置")
            "DENIED" -> HotspotReading(6, source, HotspotReadStatus.DENIED)
            "UNSUPPORTED" -> HotspotReading(6, source, HotspotReadStatus.UNSUPPORTED)
            else -> HotspotReading(6, source, HotspotReadStatus.FAILED)
        }
    }
}
