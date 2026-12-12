package io.github.dongshull.caro.root

import android.content.Context
import java.util.concurrent.Executors

internal object RootWifi {
    const val POWER_OPTION = "wifi_disable_power_save"
    private const val OWNED_INTERFACE = "wifi_power_save_changed_interface"
    private val validInterface = Regex("[A-Za-z0-9_.-]{1,15}")
    private val interfaceLine = Regex("""^\s*Interface (\S+)\s*$""", RegexOption.MULTILINE)
    private val worker = Executors.newSingleThreadExecutor()

    private fun interfaces(): List<String> {
        val output = RootAccess.run("iw dev") ?: return emptyList()
        return interfaceLine.findAll(output).map { it.groupValues[1] }
            .filter { validInterface.matches(it) }.distinct().toList()
    }

    /** 车机是否有 `iw`（多数 ROM toybox 不带）；供设置页提示“未读到”而不是静默无-op。 */
    fun iwAvailable(): Boolean = RootAccess.run("iw dev") != null

    internal fun validInterfaceName(name: String): Boolean = validInterface.matches(name)

    fun linkStats(): String? = interfaces().take(3).mapNotNull { name ->
        val stats = RootAccess.run("iw dev $name station dump")?.trim()
        stats?.takeIf { it.isNotEmpty() }?.let { "$name\n$it" }
    }.joinToString("\n\n").ifBlank { null }

    fun reconcile(context: Context) {
        val app = context.applicationContext
        val prefs = RootOptions.preferences(app)
        if (RootAccess.available.value != true ||
            (!RootOptions.enabled(app, POWER_OPTION) && !prefs.contains(OWNED_INTERFACE))
        ) return

        worker.execute {
            val owned = prefs.getString(OWNED_INTERFACE, null)
            val enabled = RootOptions.enabled(app, POWER_OPTION)
            if (owned == null && !enabled) return@execute
            val usable = interfaces().filter { name ->
                val type = RootAccess.run("iw dev $name info")?.lineSequence()
                    ?.firstOrNull { it.trim().startsWith("type ") }?.trim()?.removePrefix("type ")
                // 投屏热点是 AP、Wi-Fi 直连是 P2P，不能只认 managed，否则恰恰投屏接口被排除。
                type in setOf("managed", "AP", "P2P")
            }
            val name = owned?.takeIf { it in usable }
                ?: usable.firstOrNull()
                    { RootAccess.run("iw dev $it station dump")?.lineSequence()?.any { line -> line.trim().startsWith("Station ") } == true }
                ?: usable.firstOrNull()
                ?: return@execute
            val power = RootAccess.run("iw dev $name get power_save")?.trim() ?: return@execute
            if (enabled && power == "Power save: on") {
                if (prefs.edit().putString(OWNED_INTERFACE, name).commit()) {
                    RootAccess.run("iw dev $name set power_save off")
                    // 读回验证：命令被拒绝/接口不支持时回滚标记，避免开关显示开而实际没关。
                    if (RootAccess.run("iw dev $name get power_save")?.contains("Power save: off") != true) {
                        prefs.edit().remove(OWNED_INTERFACE).apply()
                    }
                }
            } else if (!enabled && owned != null) {
                if (power == "Power save: off") RootAccess.run("iw dev $name set power_save on")
                if (RootAccess.run("iw dev $name get power_save")?.trim() == "Power save: on") {
                    prefs.edit().remove(OWNED_INTERFACE).apply()
                }
            }
        }
    }
}
