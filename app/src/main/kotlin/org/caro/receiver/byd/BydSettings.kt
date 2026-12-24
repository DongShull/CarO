package org.caro.receiver.byd

import android.content.Context
import androidx.core.content.edit
import org.caro.receiver.vehicle.api.VehicleSetting
import org.caro.receiver.vehicle.api.VehicleSettingDefaults

/**
 * 比亚迪联动开关的访问层。偏好文件与键名都沿用既有值（`caro-settings` 里的 `hide_byd_call_popup` 等），
 * 用户存量配置原样可用；这里只是把「比亚迪的开关」从底座设置里搬到了车型侧。
 *
 * 取值顺序：用户设置 > 车型默认 > 通用默认。偏好文件里没有这个键就是「用户没设置过」。
 */
internal class BydSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 投屏与融合桌面前台屏蔽比亚迪原生来电浮窗（比亚迪车机默认开）。 */
    var hideCallPopup: Boolean
        get() = resolve(KEY_HIDE_BYD_CALL_POPUP, VehicleSetting.HIDE_CALL_POPUP)
        set(value) = prefs.edit { putBoolean(KEY_HIDE_BYD_CALL_POPUP, value) }

    /** 比亚迪原车仪表盘显示当前播放歌名（比亚迪车机默认开）。 */
    var clusterSong: Boolean
        get() = resolve(KEY_BYD_CLUSTER_SONG, VehicleSetting.CLUSTER_SONG)
        set(value) = prefs.edit { putBoolean(KEY_BYD_CLUSTER_SONG, value) }

    /** 投屏认证期间停用车机高德（默认开）。 */
    var yieldAmapDuringProjection: Boolean
        get() = prefs.getBoolean(KEY_BYD_YIELD_AMAP, true)
        set(value) = prefs.edit { putBoolean(KEY_BYD_YIELD_AMAP, value) }

    /** 投屏结束 / 应用退出时自动恢复由 CarO 停用的车机高德（默认开）。 */
    var restoreAmapOnProjectionEnd: Boolean
        get() = prefs.getBoolean(KEY_BYD_RESTORE_AMAP, true)
        set(value) = prefs.edit { putBoolean(KEY_BYD_RESTORE_AMAP, value) }

    /** 投屏期间自动停用的车机包名清单（默认仅 com.autonavi.amapauto；硬编码禁止 com.byd.autovoice）。 */
    var yieldPackages: List<String>
        get() = BydAppYieldPolicy.parsePackageList(prefs.getString(KEY_BYD_YIELD_PACKAGES, null))
        set(value) {
            val sanitized = BydAppYieldPolicy.sanitizePackages(value)
            prefs.edit {
                if (sanitized.isEmpty()) {
                    remove(KEY_BYD_YIELD_PACKAGES)
                } else {
                    putString(KEY_BYD_YIELD_PACKAGES, sanitized.joinToString(","))
                }
            }
        }

    /** 当前生效值（按用户设置 > 车型默认 > 通用默认）；设置页/会话参数共用。 */
    fun current(setting: VehicleSetting): Boolean = when (setting) {
        VehicleSetting.HIDE_CALL_POPUP -> hideCallPopup
        VehicleSetting.CLUSTER_SONG -> clusterSong
        VehicleSetting.YIELD_NAV_APP_DURING_PROJECTION -> yieldAmapDuringProjection
        VehicleSetting.RESTORE_NAV_APP_ON_PROJECTION_END -> restoreAmapOnProjectionEnd
    }

    private fun resolve(key: String, setting: VehicleSetting): Boolean {
        val userValue = if (prefs.contains(key)) prefs.getBoolean(key, false) else null
        return VehicleSettingDefaults.resolve(setting, userValue, vehicleDefault(setting))
    }

    companion object {
        private const val FILE = "caro-settings"
        private const val KEY_HIDE_BYD_CALL_POPUP = "hide_byd_call_popup"
        private const val KEY_BYD_CLUSTER_SONG = "byd_cluster_song"
        private const val KEY_BYD_YIELD_AMAP = "byd_yield_amap_during_projection"
        private const val KEY_BYD_RESTORE_AMAP = "byd_restore_amap_on_projection_end"
        private const val KEY_BYD_YIELD_PACKAGES = "byd_yield_packages"

        /** 比亚迪车型对这几项的默认值；`null` = 没有车型默认，交给通用默认。 */
        fun vehicleDefault(setting: VehicleSetting): Boolean? = BydVehicleDefaults.of(setting)
    }
}

/** 比亚迪车型的设置默认值（契约第 1 组），与 [org.caro.receiver.byd.BydVehicle] 的身份声明同源。 */
internal object BydVehicleDefaults {
    fun of(setting: VehicleSetting): Boolean? = when (setting) {
        VehicleSetting.HIDE_CALL_POPUP -> true
        VehicleSetting.CLUSTER_SONG -> true
        VehicleSetting.YIELD_NAV_APP_DURING_PROJECTION -> null
        VehicleSetting.RESTORE_NAV_APP_ON_PROJECTION_END -> null
    }
}
