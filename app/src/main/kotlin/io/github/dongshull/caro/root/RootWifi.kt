package io.github.dongshull.caro.root

import android.content.Context
import java.util.concurrent.Executors

internal object RootWifi {
    const val POWER_OPTION = "wifi_disable_power_save"
    private const val OWNED_INTERFACE = "wifi_power_save_changed_interface"
    private const val OWNED_INTERFACES = "wifi_power_save_changed_interfaces"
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

    fun hasPendingRestore(context: Context): Boolean = RootOptions.preferences(context).let {
        it.contains(OWNED_INTERFACE) || it.getStringSet(OWNED_INTERFACES, emptySet()).orEmpty().isNotEmpty()
    }

    fun reconcile(context: Context) {
        val app = context.applicationContext
        val prefs = RootOptions.preferences(app)
        if (RootAccess.available.value != true ||
            (!RootOptions.enabled(app, POWER_OPTION) && !hasPendingRestore(app))
        ) return

        worker.execute {
            val owned = prefs.getStringSet(OWNED_INTERFACES, emptySet()).orEmpty().toMutableSet()
            prefs.getString(OWNED_INTERFACE, null)?.takeIf(::validInterfaceName)?.let(owned::add)
            val enabled = RootOptions.enabled(app, POWER_OPTION)
            if (owned.isEmpty() && !enabled) return@execute
            fun saveOwnership(names: Set<String>): Boolean = prefs.edit()
                .remove(OWNED_INTERFACE)
                .putStringSet(OWNED_INTERFACES, names.toSet())
                .commit()

            val present = interfaces()
            for (name in present) {
                if (!enabled && name !in owned) continue
                val power = RootAccess.run("iw dev $name get power_save")?.trim() ?: continue
                if (enabled && power == "Power save: on") {
                    if (name !in owned && !saveOwnership(owned + name)) continue
                    owned.add(name)
                    RootAccess.run("iw dev $name set power_save off")
                } else if (!enabled) {
                    if (power == "Power save: off") RootAccess.run("iw dev $name set power_save on")
                    if (RootAccess.run("iw dev $name get power_save")?.trim() == "Power save: on" &&
                        saveOwnership(owned - name)
                    ) owned.remove(name)
                }
                val expected = if (enabled) "off" else "on"
                if (RootAccess.run("iw dev $name get power_save")?.trim() != "Power save: $expected") {
                    io.github.dongshull.caro.platform.log.Log.w("CarO-RootWifi", "$name 省电状态未确认切换为 $expected")
                }
            }
        }
    }
}
