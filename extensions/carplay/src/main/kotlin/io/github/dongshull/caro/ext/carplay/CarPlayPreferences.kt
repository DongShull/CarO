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

    companion object {
        private const val FILE = "openhc-ext-carplay"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_MODE = "mode"
        private const val KEY_SMOOTH_VIDEO = "smooth_video"

        const val MODE_WIRELESS_P2P = "wireless_p2p"
        const val MODE_WIRELESS_LOH = "wireless_loh"
        const val MODE_WIRED_USB = "wired_usb"

        val MODES: List<ProjectionModeOption> = listOf(
            ProjectionModeOption(
                id = MODE_WIRELESS_P2P,
                label = "无线（Wi-Fi 直连）",
                description = "推荐：通过蓝牙握手 + 车机 Wi-Fi 直连热点，无需手动配密码",
            ),
            ProjectionModeOption(
                id = MODE_WIRELESS_LOH,
                label = "无线（本地热点）",
                description = "备用：由车机系统创建临时本地热点（需 Android 8+）",
            ),
            ProjectionModeOption(
                id = MODE_WIRED_USB,
                label = "有线 USB",
                description = "数据线直连 iPhone（首次需在 iPhone 上点「信任此电脑」并同意 VPN 授权）",
                transport = ProjectionTransport.WIRED,
            ),
        )

        private val VALID_MODES = MODES.map { it.id }.toSet()
    }
}
