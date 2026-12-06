package io.github.dongshull.caro.ext.carplay

import android.content.Context
import androidx.core.content.edit
import io.github.dongshull.caro.projection.api.ProjectionModeOption
import io.github.dongshull.caro.projection.api.ProjectionTransport

/**
 * CarPlay 扩展专属配置（独立 SharedPreferences 文件 `openhc-ext-carplay`，绝不触碰华为 HiCar 配置）。
 */
internal class CarPlayPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 运行时熔断开关：关闭后立即停止 CarPlay、阻止再次启动并在首页隐藏入口。默认开。 */
    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, true)
        set(value) = prefs.edit { putBoolean(KEY_ENABLED, value) }

    /** 当前选择的 CarPlay 连接模式。 */
    var modeId: String
        get() = prefs.getString(KEY_MODE, MODE_WIRELESS_P2P)?.takeIf { it in VALID_MODES } ?: MODE_WIRELESS_P2P
        set(value) = prefs.edit { putString(KEY_MODE, if (value in VALID_MODES) value else MODE_WIRELESS_P2P) }

    /** 平滑渲染节拍（对齐 DiPlay Smooth Video）：在 SurfaceView 上按 iPhone 帧时间戳自适应节拍送显，默认开。 */
    var smoothVideo: Boolean
        get() = prefs.getBoolean(KEY_SMOOTH_VIDEO, true)
        set(value) = prefs.edit { putBoolean(KEY_SMOOTH_VIDEO, value) }

    /** 无线断线自动重连（指数退避重连，避免无线抖动后卡在假等待态），默认开。 */
    var autoReconnect: Boolean
        get() = prefs.getBoolean(KEY_AUTO_RECONNECT, true)
        set(value) = prefs.edit { putBoolean(KEY_AUTO_RECONNECT, value) }

    /** 启用 HEVC (H.265) 视频编码协商（更省无线带宽，画质更细腻，老车机不支持可关闭），默认关。 */
    var hevcEnabled: Boolean
        get() = prefs.getBoolean(KEY_HEVC, false)
        set(value) = prefs.edit { putBoolean(KEY_HEVC, value) }

    /** 车机高精度 GPS 定位转发给 iPhone（改善弱信号/金属膜导航定位精度），默认关。 */
    var gpsForwarding: Boolean
        get() = prefs.getBoolean(KEY_GPS_FORWARDING, false)
        set(value) = prefs.edit { putBoolean(KEY_GPS_FORWARDING, value) }

    /** 导航播报时申请短时可压低音频焦点，使原车收音机/音乐自动降低音量，默认开。 */
    var navAudioFocus: Boolean
        get() = prefs.getBoolean(KEY_NAV_AUDIO_FOCUS, true)
        set(value) = prefs.edit { putBoolean(KEY_NAV_AUDIO_FOCUS, value) }

    /** 自动跟随车机深浅色外观（部分老比亚迪车机不响应自动外观时可关闭，强制仅用夜模信号），默认开。 */
    var autoAppearance: Boolean
        get() = prefs.getBoolean(KEY_AUTO_APPEARANCE, true)
        set(value) = prefs.edit { putBoolean(KEY_AUTO_APPEARANCE, value) }

    companion object {
        private const val FILE = "openhc-ext-carplay"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_MODE = "mode"
        private const val KEY_SMOOTH_VIDEO = "smooth_video"
        private const val KEY_AUTO_RECONNECT = "auto_reconnect"
        private const val KEY_HEVC = "hevc"
        private const val KEY_GPS_FORWARDING = "gps_forwarding"
        private const val KEY_NAV_AUDIO_FOCUS = "nav_audio_focus"
        private const val KEY_AUTO_APPEARANCE = "auto_appearance"

        const val MODE_WIRELESS_P2P = "wireless_p2p"
        const val MODE_WIRELESS_CAR_HOTSPOT = "wireless_car_hotspot"
        const val MODE_WIRELESS_LOH = "wireless_loh"
        const val MODE_WIRELESS_EXISTING_WIFI = "wireless_existing_wifi"
        const val MODE_WIRED_USB = "wired_usb"

        val MODES: List<ProjectionModeOption> = listOf(
            ProjectionModeOption(
                id = MODE_WIRELESS_P2P,
                label = "无线（Wi-Fi 直连）",
                description = "推荐：蓝牙握手 + 车机 Wi-Fi 直连热点，无需手动配密码",
            ),
            ProjectionModeOption(
                id = MODE_WIRELESS_CAR_HOTSPOT,
                label = "无线（车机热点 5GHz）",
                description = "稳定备选：使用车机自带 5GHz 热点承载无线 CarPlay，抗干扰更强",
            ),
            ProjectionModeOption(
                id = MODE_WIRELESS_LOH,
                label = "无线（本地热点）",
                description = "备选：由车机系统创建临时本地热点（需 Android 8+）",
            ),
            ProjectionModeOption(
                id = MODE_WIRELESS_EXISTING_WIFI,
                label = "无线（同一 Wi-Fi）",
                description = "高级：车机与 iPhone 同连一个 5GHz 路由器或随身 Wi-Fi 时使用",
            ),
            ProjectionModeOption(
                id = MODE_WIRED_USB,
                label = "有线 USB",
                description = "数据线直连 iPhone（首次需在 iPhone 上点「信任此电脑」并同意虚拟网卡授权）",
                transport = ProjectionTransport.WIRED,
            ),
        )

        private val VALID_MODES = MODES.map { it.id }.toSet()
    }
}
