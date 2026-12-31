package org.caro.receiver.diagnostics

import android.content.Context

/** 只读取固定设置文件中的布尔和整数项，忽略未知键及类型异常的值。 */
internal object SettingsSnapshotDump {
    private val flags = setOf("debug_low_latency", "hicar_mirror_desktop")
    private val numbers = setOf("fps", "fusionDpi", "ui_scale_percent")

    fun lines(context: Context): List<String> =
        safeLines(context.getSharedPreferences("caro-settings", Context.MODE_PRIVATE).all)

    internal fun safeLines(values: Map<String, *>): List<String> =
        (flags + numbers).mapNotNull { key ->
            val value = values[key]
            if (key in flags && value is Boolean || key in numbers && value is Int) {
                "[设置] caro-settings $key = $value"
            } else null
        }
}
