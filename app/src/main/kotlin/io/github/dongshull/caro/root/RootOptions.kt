package io.github.dongshull.caro.root

import android.content.Context
import android.content.SharedPreferences
import io.github.dongshull.caro.platform.wifi.WifiFiveGhzProbe
import io.github.dongshull.caro.projection.api.ProjectionWifiBand
import io.github.dongshull.caro.settings.AppSettings

internal object RootOptions {
    const val WIFI_5_GHZ = "wifi_5_ghz"

    fun preferences(context: Context): SharedPreferences =
        context.getSharedPreferences("caro_root_options", Context.MODE_PRIVATE)

    fun enabled(context: Context, key: String): Boolean =
        RootAccess.available.value == true && preferences(context).getBoolean(key, false)

    /** 是否曾开过任一 Root 选项；只有这种情况才在冷启动主动探测，避免每次开机都弹 Magisk 授权框。 */
    fun hasEnabledOption(context: Context): Boolean =
        preferences(context).all.values.any { it == true }

    fun projectionWifiBand(context: Context, settings: AppSettings = AppSettings(context)): Int {
        // 频段选择本身不执行 su。冷启动探测未完成时可直接使用用户保存的频段。
        if (RootAccess.available.value == false || !preferences(context).getBoolean(WIFI_5_GHZ, false)) {
            return settings.projectionWifiBand
        }
        // Root 开关语义是“锁 5 GHz”：每次决策前清掉劣化回退，硬件明确不支持时才由探测层回退 2.4 GHz。
        WifiFiveGhzProbe.clearDegradation()
        return ProjectionWifiBand.BAND_5_GHZ
    }
}
