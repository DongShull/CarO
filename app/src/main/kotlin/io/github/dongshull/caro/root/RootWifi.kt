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
            val managed = interfaces().filter { name ->
                RootAccess.run("iw dev $name info")?.lineSequence()?.any { it.trim() == "type managed" } == true
            }
            val name = owned ?: managed.singleOrNull() ?: return@execute
            if (name !in managed) return@execute
            val power = RootAccess.run("iw dev $name get power_save")?.trim() ?: return@execute
            if (enabled && power == "Power save: on") {
                if (prefs.edit().putString(OWNED_INTERFACE, name).commit()) {
                    RootAccess.run("iw dev $name set power_save off")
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
