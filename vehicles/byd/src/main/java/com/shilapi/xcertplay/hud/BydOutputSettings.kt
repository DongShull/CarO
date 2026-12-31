package com.shilapi.xcertplay.hud

import android.content.Context
import android.os.Build
import com.shilapi.xcertplay.telecom.PhoneAudioRoute
import org.caro.receiver.platform.vehicleui.VehicleUiPlugins

/** 比亚迪协议输出开关（偏好文件名 `caro_byd_outputs` 与全部键名沿用存量值，不改名）。 */
internal object BydOutputSettings {
    private const val PREFS = "caro_byd_outputs"
    private const val KEY_NAV_ENABLED = "navigation_enabled"
    private const val KEY_CLUSTER_SONG = "cluster_song"
    private const val KEY_PHONE_AUDIO_ROUTE = "phone_audio_route"

    /** 导航投射比亚迪 HUD 与原车仪表（DiLink 4/5 零 ADB，默认开启）。 */
    fun enabled(context: Context): Boolean = prefs(context).getBoolean(KEY_NAV_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_NAV_ENABLED, enabled).apply()
    }

    /** 仪表盘多媒体卡片显示 CarPlay 当前歌名（需车机网络 ADB 授权，默认关闭）。 */
    fun clusterSong(context: Context): Boolean = prefs(context).getBoolean(KEY_CLUSTER_SONG, false)

    fun setClusterSong(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_CLUSTER_SONG, enabled).apply()
    }

    fun navigationReceivers(context: Context): List<String> = buildList {
        BydAmapAdapter.entries.filter { installed(context, it.packageName) }.forEach { add(it.packageName) }
        if (BydHudBridge.someIpServiceAvailable(context)) add(BydHudBridge.SOMEIP_PACKAGE)
    }

    fun receiverSummary(context: Context): String? {
        val hasCluster = BydAmapAdapter.entries.any { installed(context, it.packageName) }
        val hasHud = BydHudBridge.someIpServiceAvailable(context)
        return when {
            hasCluster && hasHud -> "已检测到比亚迪原车仪表与挡风玻璃 HUD 服务（免 ADB）"
            hasHud -> "已检测到比亚迪挡风玻璃 HUD 服务（免 ADB）"
            hasCluster -> "已检测到比亚迪原车仪表导航服务（免 ADB）"
            else -> null
        }
    }

    /** 是否为比亚迪车机或检测到比亚迪 HUD/仪表接收服务；当前车型不是比亚迪时一律不显示/不启用。 */
    fun available(context: Context): Boolean =
        VehicleUiPlugins.activeVehicleId() == "byd" && (
            navigationReceivers(context).isNotEmpty() ||
                installed(context, "com.byd.carsettings") ||
                installed(context, "com.byd.appmgr") ||
                installed(context, "com.byd.deviceinfo") ||
                installed(context, "com.byd.service") ||
                Build.FINGERPRINT.contains("BYD", ignoreCase = true) ||
                Build.BRAND.contains("BYD", ignoreCase = true) ||
                Build.MANUFACTURER.contains("BYD", ignoreCase = true) ||
                Build.PRODUCT.contains("BYD", ignoreCase = true) ||
                Build.DEVICE.contains("BYD", ignoreCase = true)
            )

    fun phoneAudioRoute(context: Context): Boolean = prefs(context).getBoolean(KEY_PHONE_AUDIO_ROUTE, false)

    fun setPhoneAudioRoute(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_PHONE_AUDIO_ROUTE, enabled).apply()
        PhoneAudioRoute.settingsChanged(context)
    }

    fun phoneAudioRouteApps(context: Context): Boolean = false

    private fun installed(context: Context, pkg: String): Boolean =
        runCatching { context.packageManager.getPackageInfo(pkg, 0) }.isSuccess

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
