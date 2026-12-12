package io.github.dongshull.caro.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/**
 * 界面上的线条图标：24×24 的画布、2 单位粗的圆头线，颜色由使用处着色。都是简单几何图形，在这里直接画，不用图标库。
 */
internal object Glyphs {
    val Search by lazy { stroke("search", "M17 10a7 7 0 1 1-14 0a7 7 0 0 1 14 0z M15 15l6 6") }
    val Back by lazy { stroke("back", "M15 18l-6-6 6-6") }
    val Chevron by lazy { stroke("chevron", "M9 18l6-6-6-6") }
    val Gear by lazy {
        stroke(
            "gear",
            "M12 9a3 3 0 1 0 0 6a3 3 0 1 0 0-6z M12 5a7 7 0 1 0 0 14a7 7 0 1 0 0-14z " +
                "M12 2v3 M12 19v3 M2 12h3 M19 12h3 M4.9 4.9l2.1 2.1 M17 17l2.1 2.1 M4.9 19.1l2.1-2.1 M17 7l2.1-2.1",
        )
    }
    val Sun by lazy {
        stroke(
            "sun",
            "M12 8a4 4 0 1 0 0 8a4 4 0 1 0 0-8z M12 2v2 M12 20v2 M4.9 4.9l1.4 1.4 M17.7 17.7l1.4 1.4 " +
                "M2 12h2 M20 12h2 M4.9 19.1l1.4-1.4 M17.7 6.3l1.4-1.4",
        )
    }
    val Moon by lazy { stroke("moon", "M20 14.5A8 8 0 1 1 9.5 4a6.5 6.5 0 0 0 10.5 10.5z") }
    val Wifi by lazy {
        stroke("wifi", "M2 8.8a15 15 0 0 1 20 0 M5 12.4a10.5 10.5 0 0 1 14 0 M8.5 15.9a5.5 5.5 0 0 1 7 0 M12 19.5h0.01")
    }
    val Phone by lazy { stroke("phone", "M8 2h8a2 2 0 0 1 2 2v16a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2z M11 18h2") }
    val Plug by lazy { stroke("plug", "M9 2v4 M15 2v4 M7 6h10v5a5 5 0 0 1-10 0z M12 16v6") }
    val Alert by lazy { stroke("alert", "M12 3l10 18H2z M12 10v5 M12 18h0.01") }
    val Monitor by lazy { stroke("monitor", "M3 4h18v13H3z M8 21h8 M12 17v4") }
    val Power by lazy { stroke("power", "M12 2v9 M6.3 5.8a8 8 0 1 0 11.4 0") }
    val Speaker by lazy { stroke("speaker", "M11 5L6 9H3v6h3l5 4z M15.5 8.5a5 5 0 0 1 0 7 M18.5 5.5a9 9 0 0 1 0 13") }
    val SpeakerOff by lazy { stroke("speaker_off", "M11 5L6 9H3v6h3l5 4z M22 9l-6 6 M16 9l6 6") }
    val AutoLink by lazy { stroke("auto_link", "M20 12a8 8 0 0 1-13.6 5.7 M4 12a8 8 0 0 1 13.6-5.7 M17 3v4h4 M7 21v-4H3") }
    val Wheel by lazy {
        stroke(
            "wheel",
            "M12 3a9 9 0 1 0 0 18a9 9 0 1 0 0-18z M12 9.5a2.5 2.5 0 1 0 0 5a2.5 2.5 0 1 0 0-5z " +
                "M3.5 10.5h6 M14.5 10.5h6 M12 14.5V21",
        )
    }
    val Document by lazy { stroke("document", "M14 2H6v20h12V6z M14 2v4h4 M8 13h8 M8 17h5") }
    /** 车机投屏互联图形徽标：无线电波 + 屏幕框架。 */
    val CarLink by lazy {
        stroke(
            "car_link",
            "M3 7a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2h-4 M3 17a2 2 0 0 1 2 2 M3 13a6 6 0 0 1 6 6 M3 9a10 10 0 0 1 10 10",
        )
    }
    val Check by lazy { stroke("check", "M5 13l4 4L19 7") }
    /** 开源致谢爱心图标。 */
    val Heart by lazy {
        stroke(
            "heart",
            "M12 20.5l-1.4-1.3C5.6 14.7 3 12.2 3 8.9A4.9 4.9 0 0 1 7.9 4c1.6 0 3.2.8 4.1 2.1A5.0 5.0 0 0 1 16.1 4 4.9 4.9 0 0 1 21 8.9c0 3.3-2.6 5.8-7.6 10.3L12 20.5z",
        )
    }
    /** 移动网络信号格图标（4G / 5G / 3G / 2G）。 */
    val Signal by lazy { stroke("signal", "M4 19v-3 M9 19v-6 M14 19v-10 M19 19V5") }
    /** 有线以太网拓扑图标。 */
    val Ethernet by lazy { stroke("ethernet", "M9 3h6v5H9z M12 8v4 M5 12h14 M5 12v4 M19 12v4 M3 16h4v5H3z M17 16h4v5h-4z") }
    /** 通用已联网地球图标。 */
    val Globe by lazy { stroke("globe", "M12 3a9 9 0 1 0 0 18a9 9 0 1 0 0-18z M3 12h18 M12 3a13 13 0 0 1 0 18 M12 3a13 13 0 0 0 0 18") }
    /** 眼睛图标（脱敏关闭：查看原始日志）。 */
    val Eye by lazy {
        stroke(
            "eye",
            "M2 12s3.8-6.5 10-6.5S22 12 22 12s-3.8 6.5-10 6.5S2 12 2 12z M12 9a3 3 0 1 0 0 6a3 3 0 1 0 0-6z",
        )
    }
    /** 带斜线眼睛图标（脱敏开启：隐藏关键敏感信息）。 */
    val EyeOff by lazy {
        stroke(
            "eye_off",
            "M3 3l18 18 M10.6 10.6a2.5 2.5 0 0 0 2.8 2.8 M9.9 5.3A10.7 10.7 0 0 1 12 5.5c6.2 0 10 6.5 10 6.5a18 18 0 0 1-3.4 4.2 " +
                "M6.4 6.6C4 8.3 2 12 2 12s3.8 6.5 10 6.5c1.5 0 2.9-.3 4.2-.9",
        )
    }
    /** 全屏显示四角展开图标（首页全屏磁贴专属，避免与回到投屏的 Monitor 重复）。 */
    val FullScreen by lazy {
        stroke(
            "full_screen",
            "M8 3H5a2 2 0 0 0-2 2v3 M16 3h3a2 2 0 0 1 2 2v3 M8 21H5a2 2 0 0 1-2-2v-3 M16 21h3a2 2 0 0 0 2-2v-3",
        )
    }
    /** 界面缩放双框比例图标（首页界面缩放磁贴专属，替换旧 AutoLink 图标）。 */
    val UiScale by lazy {
        stroke(
            "ui_scale",
            "M4 8V6a2 2 0 0 1 2-2h12a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2h-2 M4 12h8v8H4z M13 11l4-4 M14 7h3v3",
        )
    }
    /** 车机硬件芯片图标（车机信息卡标题专属）。 */
    val CarChip by lazy {
        stroke(
            "car_chip",
            "M7 7h10v10H7z M10 10h4v4h-4z M9 3v4 M15 3v4 M9 17v4 M15 17v4 M3 9h4 M3 15h4 M17 9h4 M17 15h4",
        )
    }
    /** 调校滑块图标（车机信息卡「更多设置」入口专属，避免与顶栏 Gear 重复）。 */
    val Sliders by lazy {
        stroke(
            "sliders",
            "M4 7h4 M12 7h8 M10 5a2 2 0 1 0 0 4a2 2 0 1 0 0-4z " +
                "M4 17h10 M18 17h2 M16 15a2 2 0 1 0 0 4a2 2 0 1 0 0-4z",
        )
    }
    /** 扳手图标（设置页「维护」分类专属，消除与「日志」共用 Document）。 */
    val Wrench by lazy {
        stroke(
            "wrench",
            "M14.7 6.3a4.5 4.5 0 0 0-6 6L3 18v3h3l5.7-5.7a4.5 4.5 0 0 0 6-6L14 13l-3-3 3.7-3.7z",
        )
    }
    /** 版本更新下载箭头图标（设置页「更新」分类专属，替换旧 Chevron）。 */
    val UpdateArrow by lazy {
        stroke(
            "update_arrow",
            "M12 3v12 M7 10l5 5 5-5 M4 21h16",
        )
    }

    private fun stroke(name: String, path: String): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
            .addPath(
                pathData = addPathNodes(path),
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            )
            .build()
}
