package io.github.dongshull.caro.settings

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.core.content.edit
import io.github.dongshull.caro.connection.DisplayPlan

/**
 * 应用设置（SharedPreferences）。连接相关的几项在下一次连接开始时读。任意线程可读写。
 */
@Stable
class AppSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 声明给手机的帧率；0 表示按屏幕刷新率。 */
    var fps: Int
        get() = prefs.getInt(KEY_FPS, 0).coerceAtLeast(0)
        set(value) = prefs.edit { putInt(KEY_FPS, value.coerceAtLeast(0)) }

    /**
     * 用户手动覆盖的投屏画质档位（0.3.53 改进 1）：
     * - `null`（默认）：自动按车机硬件与投屏实测能力校准判档；
     * - `HIGH` / `MID` / `LOW`：手动固定档位，跳过自动压档逻辑。
     */
    var performanceTierOverride: io.github.dongshull.caro.platform.device.PerformanceTier?
        get() = io.github.dongshull.caro.platform.device.PerformanceTier.fromNameOrNull(
            prefs.getString(KEY_PERFORMANCE_TIER_OVERRIDE, null),
        )
        set(value) = prefs.edit {
            if (value == null) {
                remove(KEY_PERFORMANCE_TIER_OVERRIDE)
            } else {
                putString(KEY_PERFORMANCE_TIER_OVERRIDE, value.name)
            }
        }

    /** 「界面大小」：声明给手机的 DPI 按这个百分比缩小，只认设置页列出的档位，别的值按默认。下次连接生效。 */
    var uiScalePercent: Int
        get() = prefs.getInt(KEY_UI_SCALE, DisplayPlan.DEFAULT_UI_SCALE).takeIf { it in DisplayPlan.UI_SCALE_CHOICES }
            ?: DisplayPlan.DEFAULT_UI_SCALE
        set(value) = prefs.edit { putInt(KEY_UI_SCALE, value) }

    /** 用户手填的车机蓝牙地址（原样保存，用的时候再校验）；没填为 null。 */
    var manualBluetoothAddress: String?
        get() = prefs.getString(KEY_MANUAL_BT, null)?.takeIf { it.isNotBlank() }
        set(value) = prefs.edit {
            if (value.isNullOrBlank()) remove(KEY_MANUAL_BT) else putString(KEY_MANUAL_BT, value.trim())
        }

    /**
     * 通过本机 ADB 或系统通道自动探测并永久缓存的车机真实蓝牙硬件 MAC（硬件地址永不变，缓存后重启/关 ADB 仍免手填）。
     * 与 [manualBluetoothAddress] 独立存储，不覆盖用户主动手填的覆写值。
     */
    var autoBluetoothAddress: String?
        get() = prefs.getString(KEY_AUTO_BT, null)?.takeIf { it.isNotBlank() }
        set(value) = prefs.edit {
            if (value.isNullOrBlank()) remove(KEY_AUTO_BT) else putString(KEY_AUTO_BT, value.trim())
        }

    /**
     * 应用被「设备接入」拉起过：用户在系统框里同意过用本应用打开手机（勾了「默认」之后系统会自动授权）。
     * 这之后（「插线时不再弹窗」开着时）有线会话先等一会儿看系统会不会自动授权，再自己弹授权框，免掉一个多余的框。
     */
    var usbAttachAccepted: Boolean
        get() = prefs.getBoolean(KEY_USB_ATTACH_ACCEPTED, false)
        set(value) = prefs.edit { putBoolean(KEY_USB_ATTACH_ACCEPTED, value) }

    /**
     * 「全屏显示」：开（默认）时投屏藏起状态栏和底部导航栏、铺满整屏；关时保留底部导航栏，画面让出它的位置，
     * 声明给手机的尺寸也随之变小。下次连接生效。
     */
    var fullScreen: Boolean
        get() = prefs.getBoolean(KEY_FULL_SCREEN, true)
        set(value) = prefs.edit { putBoolean(KEY_FULL_SCREEN, value) }

    /** 界面主题模式：自动（按定位/时区太阳起落切换，默认）、浅色、深色。 */
    var themeMode: Int
        get() {
            if (prefs.contains(KEY_THEME_MODE)) {
                val mode = prefs.getInt(KEY_THEME_MODE, THEME_AUTO)
                if (mode in THEME_AUTO..THEME_DARK) return mode
            }
            if (prefs.contains(KEY_DARK_THEME)) {
                return if (prefs.getBoolean(KEY_DARK_THEME, true)) THEME_DARK else THEME_LIGHT
            }
            return THEME_AUTO
        }
        set(value) = prefs.edit { putInt(KEY_THEME_MODE, value.coerceIn(THEME_AUTO, THEME_DARK)) }

    /** 最近一次读到的定位坐标缓存（用于自动昼夜在无实时 GPS 锁定时维持本地日出日落精度）。 */
    internal var cachedLocation: SolarThemeCalculator.GeoPoint?
        get() {
            if (!prefs.contains(KEY_LAST_LAT_BITS) || !prefs.contains(KEY_LAST_LON_BITS)) return null
            val lat = Double.fromBits(prefs.getLong(KEY_LAST_LAT_BITS, 0L))
            val lon = Double.fromBits(prefs.getLong(KEY_LAST_LON_BITS, 0L))
            return if (SolarThemeCalculator.isValidCoordinate(lat, lon)) {
                SolarThemeCalculator.GeoPoint(lat, lon)
            } else {
                null
            }
        }
        set(value) = prefs.edit {
            if (value == null || !SolarThemeCalculator.isValidCoordinate(value.latitude, value.longitude)) {
                remove(KEY_LAST_LAT_BITS)
                remove(KEY_LAST_LON_BITS)
            } else {
                putLong(KEY_LAST_LAT_BITS, value.latitude.toRawBits())
                putLong(KEY_LAST_LON_BITS, value.longitude.toRawBits())
            }
        }

    /**
     * 按当前主题模式算出此刻该用深色还是浅色：
     * 自动模式优先跟随车机系统昼夜（[carSystemNight] 为 true 时如钻隧道/开大灯立即切深色；
     * 若车机支持实时切换且主动报白天，也跟随切浅色）；老车机未驱动 uiMode 时自动按定位/时区太阳起落切换。
     */
    fun resolveDark(context: Context, carSystemNight: Boolean? = null): Boolean = when (themeMode) {
        THEME_LIGHT -> false
        THEME_DARK -> true
        else -> when {
            carSystemNight != null -> carSystemNight
            (context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES -> true
            else -> resolveSolar(context).isNight
        }
    }

    /** 计算当前设备对应的太阳起落状态（含日出/日落时间与坐标来源）。 */
    internal fun resolveSolar(context: Context): SolarThemeCalculator.SolarSnapshot =
        SolarThemeResolver.resolve(context, this)

    /** 兼容旧字段：直接读写深浅色时同步更新 [themeMode]。 */
    var darkTheme: Boolean
        get() = themeMode != THEME_LIGHT
        set(value) {
            themeMode = if (value) THEME_DARK else THEME_LIGHT
            prefs.edit { putBoolean(KEY_DARK_THEME, value) }
        }

    /** 安卓 13 起的通知权限问过一次了（拒绝了也不再追问）。 */
    var notificationPermissionAsked: Boolean
        get() = prefs.getBoolean(KEY_NOTIFICATION_ASKED, false)
        set(value) = prefs.edit { putBoolean(KEY_NOTIFICATION_ASKED, value) }

    /** 首次启动「车机功能授权检测」弹窗是否已展示过（用户可在设置页随时重新打开检测）。 */
    var authGuideShown: Boolean
        get() = prefs.getBoolean(KEY_AUTH_GUIDE_SHOWN, false) || authGuideCompletedVersion > 0
        set(value) = prefs.edit {
            putBoolean(KEY_AUTH_GUIDE_SHOWN, value)
            if (value && authGuideCompletedVersion == 0) {
                putInt(KEY_AUTH_GUIDE_VERSION, 1)
            } else if (!value) {
                putInt(KEY_AUTH_GUIDE_VERSION, 0)
            }
        }

    /**
     * 车机授权向导已完成的清单版本号（0.3.50 第八章 8.2.2）：
     * - 仅首次安装或版本升级且新增需要用户人工确认的授权项时才弹出，避免老用户每次升级被反复打扰；
     * - 兼容旧版 `auth_guide_shown = true`（自动视作已完成第 1 版向导）。
     */
    var authGuideCompletedVersion: Int
        get() {
            if (prefs.contains(KEY_AUTH_GUIDE_VERSION)) {
                return prefs.getInt(KEY_AUTH_GUIDE_VERSION, 0).coerceAtLeast(0)
            }
            return if (prefs.getBoolean(KEY_AUTH_GUIDE_SHOWN, false)) 1 else 0
        }
        set(value) = prefs.edit {
            val clean = value.coerceAtLeast(0)
            putInt(KEY_AUTH_GUIDE_VERSION, clean)
            putBoolean(KEY_AUTH_GUIDE_SHOWN, clean > 0)
        }

    /** 启动 CarO 首页时默认选中的投屏协议 id（默认 `hicar`，扩展协议禁用或被切割时自动回落到华为 HiCar）。 */
    var defaultProtocolId: String
        get() = prefs.getString(KEY_DEFAULT_PROTOCOL, DEFAULT_PROTOCOL_HICAR)?.takeIf { it.isNotBlank() } ?: DEFAULT_PROTOCOL_HICAR
        set(value) = prefs.edit { putString(KEY_DEFAULT_PROTOCOL, value.ifBlank { DEFAULT_PROTOCOL_HICAR }) }

    /**
     * 协议连接策略（改进 9）：`auto`（自动按手机型号选 HiCar / CarPlay）、`hicar`（指定华为 HiCar）、`carplay`（指定苹果 CarPlay）。
     * 默认 `auto`（仅当 CarPlay 扩展未编译或被熔断关闭时表现为纯 HiCar）。
     */
    var protocolMode: String
        get() {
            val saved = prefs.getString(KEY_PROTOCOL_MODE, null)
            return when (saved) {
                PROTOCOL_MODE_AUTO, DEFAULT_PROTOCOL_HICAR, PROTOCOL_MODE_CARPLAY -> saved
                else -> PROTOCOL_MODE_AUTO
            }
        }
        set(value) {
            val clean = when (value) {
                DEFAULT_PROTOCOL_HICAR, PROTOCOL_MODE_CARPLAY -> value
                else -> PROTOCOL_MODE_AUTO
            }
            prefs.edit { putString(KEY_PROTOCOL_MODE, clean) }
        }

    /**
     * HiCar 与 CarPlay 共用的统一投屏 Wi-Fi 频段设置（改进 8）：
     * - [io.github.dongshull.caro.projection.api.ProjectionWifiBand.AUTO]（默认）：自动（5 GHz 可用优先 5 GHz，不可用/劣化自动回退 2.4 GHz）；
     * - [io.github.dongshull.caro.projection.api.ProjectionWifiBand.BAND_2_4_GHZ]：2.4 GHz；
     * - [io.github.dongshull.caro.projection.api.ProjectionWifiBand.BAND_5_GHZ]：5 GHz（硬件不支持或固件拒绝时自动回退 2.4 GHz）。
     */
    var projectionWifiBand: Int
        get() = io.github.dongshull.caro.projection.api.ProjectionWifiBand.sanitize(
            prefs.getInt(KEY_PROJECTION_WIFI_BAND, io.github.dongshull.caro.projection.api.ProjectionWifiBand.AUTO),
        )
        set(value) {
            val clean = io.github.dongshull.caro.projection.api.ProjectionWifiBand.sanitize(value)
            prefs.edit { putInt(KEY_PROJECTION_WIFI_BAND, clean) }
            io.github.dongshull.caro.platform.wifi.WifiFiveGhzProbe.clearDegradation()
        }

    /** 诊断日志关键信息脱敏开关（默认开：遮蔽 MAC、IP、SSID、密钥、序列号等；关闭时查看/导出原始日志）。 */
    var redactLogs: Boolean
        get() = prefs.getBoolean(KEY_REDACT_LOGS, true)
        set(value) = prefs.edit { putBoolean(KEY_REDACT_LOGS, value) }

    /** 桌面图标随应用日夜主题自动切换（默认关；在退回桌面且未投屏时生效，避免影响前台画面）。 */
    var dynamicLauncherIcon: Boolean
        get() = prefs.getBoolean(KEY_DYNAMIC_LAUNCHER_ICON, false)
        set(value) = prefs.edit { putBoolean(KEY_DYNAMIC_LAUNCHER_ICON, value) }

    /** 投屏前台屏蔽比亚迪原生来电浮窗（可选，需车机网络 ADB 授权，默认关）。 */
    var hideBydCallPopup: Boolean
        get() = prefs.getBoolean(KEY_HIDE_BYD_CALL_POPUP, false)
        set(value) = prefs.edit { putBoolean(KEY_HIDE_BYD_CALL_POPUP, value) }

    /** 比亚迪原车仪表盘显示当前播放歌名（HiCar + CarPlay 双协议通用，需车机网络 ADB 授权，默认关）。 */
    var bydClusterSong: Boolean
        get() = prefs.getBoolean(KEY_BYD_CLUSTER_SONG, false)
        set(value) = prefs.edit { putBoolean(KEY_BYD_CLUSTER_SONG, value) }

    /** 投屏认证期间经本机网络 ADB 自动停用车机高德（仅停用默认可配置清单，严禁停用原车语音，默认开）。 */
    var bydYieldAmapDuringProjection: Boolean
        get() = prefs.getBoolean(KEY_BYD_YIELD_AMAP, true)
        set(value) = prefs.edit { putBoolean(KEY_BYD_YIELD_AMAP, value) }

    /** 投屏结束/应用退出时自动恢复由 CarO 停用的车机高德（默认开）。 */
    var bydRestoreAmapOnProjectionEnd: Boolean
        get() = prefs.getBoolean(KEY_BYD_RESTORE_AMAP, true)
        set(value) = prefs.edit { putBoolean(KEY_BYD_RESTORE_AMAP, value) }

    /** 投屏期间自动停用的车机包名清单（默认仅 com.autonavi.amapauto；硬编码禁止 com.byd.autovoice）。 */
    var bydYieldPackages: List<String>
        get() = io.github.dongshull.caro.byd.BydAppYieldPolicy.parsePackageList(
            prefs.getString(KEY_BYD_YIELD_PACKAGES, null),
        )
        set(value) {
            val sanitized = io.github.dongshull.caro.byd.BydAppYieldPolicy.sanitizePackages(value)
            prefs.edit {
                if (sanitized.isEmpty()) {
                    remove(KEY_BYD_YIELD_PACKAGES)
                } else {
                    putString(KEY_BYD_YIELD_PACKAGES, sanitized.joinToString(","))
                }
            }
        }

    var diagnosticsReportingEnabled: Boolean
        get() = prefs.getBoolean("diagnostics_reporting_enabled", true)
        set(value) = prefs.edit { putBoolean("diagnostics_reporting_enabled", value) }

    var showAdvancedSettings: Boolean
        get() = prefs.getBoolean("show_advanced_settings", false)
        set(value) = prefs.edit { putBoolean("show_advanced_settings", value) }

    companion object {
        const val THEME_AUTO = 0
        const val THEME_LIGHT = 1
        const val THEME_DARK = 2
        const val DEFAULT_PROTOCOL_HICAR = "hicar"
        const val PROTOCOL_MODE_AUTO = "auto"
        const val PROTOCOL_MODE_CARPLAY = "carplay"
        /** 当前授权向导清单版本号：v2 新增本机无线 ADB 一次配对与可选 WRITE_SECURE_SETTINGS 引导。 */
        const val AUTH_GUIDE_CURRENT_VERSION = 2

        private const val FILE = "caro-settings"
        private const val KEY_PROTOCOL_MODE = "protocol_mode"
        private const val KEY_PROJECTION_WIFI_BAND = "projection_wifi_band"
        private const val KEY_FPS = "fps"
        private const val KEY_PERFORMANCE_TIER_OVERRIDE = "performance_tier_override"
        private const val KEY_UI_SCALE = "ui_scale_percent"
        private const val KEY_MANUAL_BT = "manual_bluetooth_address"
        private const val KEY_AUTO_BT = "auto_bluetooth_address"
        private const val KEY_USB_ATTACH_ACCEPTED = "usb_attach_accepted"
        private const val KEY_NOTIFICATION_ASKED = "notification_permission_asked"
        private const val KEY_AUTH_GUIDE_SHOWN = "auth_guide_shown"
        private const val KEY_AUTH_GUIDE_VERSION = "auth_guide_completed_version"
        private const val KEY_FULL_SCREEN = "full_screen"
        private const val KEY_DARK_THEME = "dark_theme"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_LAST_LAT_BITS = "solar_last_lat_bits"
        private const val KEY_LAST_LON_BITS = "solar_last_lon_bits"
        private const val KEY_DEFAULT_PROTOCOL = "default_protocol_id"
        private const val KEY_REDACT_LOGS = "diagnostics_redact_logs"
        private const val KEY_DYNAMIC_LAUNCHER_ICON = "dynamic_launcher_icon"
        private const val KEY_HIDE_BYD_CALL_POPUP = "hide_byd_call_popup"
        private const val KEY_BYD_CLUSTER_SONG = "byd_cluster_song"
        private const val KEY_BYD_YIELD_AMAP = "byd_yield_amap_during_projection"
        private const val KEY_BYD_RESTORE_AMAP = "byd_restore_amap_on_projection_end"
        private const val KEY_BYD_YIELD_PACKAGES = "byd_yield_packages"
    }
}
