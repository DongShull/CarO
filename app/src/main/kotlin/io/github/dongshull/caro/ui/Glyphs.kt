package io.github.dongshull.caro.ui

import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/**
 * 界面上的线条图标：24×24 的画布、2.1 单位粗的圆头线，颜色由使用处着色。都是简单几何图形，在这里直接画，不用图标库。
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

    // ------------------------------------------------------------------ 设置页六分类与全设置行专属图标（零共用）

    /** 汽车轮廓图标（设置页「车辆」分类专属，对照原型 v15）。 */
    val Car by lazy {
        stroke(
            "car",
            "M4 16.5L5.6 10a2 2 0 0 1 2-1.5h8.8a2 2 0 0 1 2 1.5L20 16.5 M4 16.5h16 " +
                "M4 16.5V19a1 1 0 0 0 1 1h1a1 1 0 0 0 1-1v-1h10v1a1 1 0 0 0 1 1h1a1 1 0 0 0 1-1v-2.5 " +
                "M7.5 13.5h0.01 M16.5 13.5h0.01",
        )
    }
    /** 清除/关闭叉号（搜索框清空按钮）。 */
    val Close by lazy { stroke("close", "M6 6l12 12 M18 6L6 18") }
    /** 四格应用方阵（桌面图标随主题自动切换）。 */
    val AppGrid by lazy {
        stroke(
            "app_grid",
            "M4 5a1 1 0 0 1 1-1h5a1 1 0 0 1 1 1v5a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1z " +
                "M13 5a1 1 0 0 1 1-1h5a1 1 0 0 1 1 1v5a1 1 0 0 1-1 1h-5a1 1 0 0 1-1-1z " +
                "M4 14a1 1 0 0 1 1-1h5a1 1 0 0 1 1 1v5a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1z " +
                "M13 14a1 1 0 0 1 1-1h5a1 1 0 0 1 1 1v5a1 1 0 0 1-1 1h-5a1 1 0 0 1-1-1z",
        )
    }
    /** 静音铃铛（开机静默连接）。 */
    val QuietBoot by lazy {
        stroke(
            "quiet_boot",
            "M6 8a6 6 0 0 1 10.6-3.8 M18 10v3l2 2H9 M10.3 20a2 2 0 0 0 3.4 0 M3 3l18 18",
        )
    }
    /** 对角展开箭头（蓝牙静默拉起后自动全屏）。 */
    val ExpandFrame by lazy {
        stroke(
            "expand_frame",
            "M15 3h6v6 M9 21H3v-6 M21 3l-7 7 M3 21l7-7",
        )
    }
    /** 勾选盾牌（比亚迪后台启动放行）。 */
    val ShieldCheck by lazy {
        stroke(
            "shield_check",
            "M12 3l7 3v6c0 4.5-3 7.4-7 9c-4-1.6-7-4.5-7-9V6z M9 12l2 2 4-4",
        )
    }
    /** 闪电修复（比亚迪一键 ADB 授权修复）。 */
    val BoltTool by lazy { stroke("bolt_tool", "M13 2L4 14h7l-1 8 9-12h-7z") }
    /** 叠层窗口（悬浮窗权限）。 */
    val Layers by lazy {
        stroke(
            "layers",
            "M12 3l9 5-9 5-9-5z M3 13l9 5 9-5 M3 17.5l9 4.5 9-4.5",
        )
    }
    /** 安装包立方盒（安装未知应用权限）。 */
    val PackageBox by lazy {
        stroke(
            "package_box",
            "M12 2.5L4 7v10l8 4.5 8-4.5V7z M12 12L4 7 M12 12l8-5 M12 12v9.5",
        )
    }
    /** 火箭自启（系统自启动管理）。 */
    val Rocket by lazy {
        stroke(
            "rocket",
            "M12 3c3.5 1.8 5 5.4 5 9.5L12 16l-5-3.5C7 8.4 8.5 4.8 12 3z M7 12.5L4 15v3l3.5-1.5 M17 12.5L20 15v3l-3.5-1.5 M10 19l2 2 2-2",
        )
    }
    /** 声波曲线（通话音量基线与平滑过渡）。 */
    val VolumeWave by lazy {
        stroke(
            "volume_wave",
            "M3 12h2 M7 9v6 M11 5v14 M15 8v8 M19 10v4 M21 12h0.01",
        )
    }
    /** 音符（音乐音量基线）。 */
    val MusicNote by lazy {
        stroke(
            "music_note",
            "M9 18V6l11-2v12 M6.5 18a2.5 2.5 0 1 0 5 0a2.5 2.5 0 1 0-5 0z M17.5 16a2.5 2.5 0 1 0 5 0a2.5 2.5 0 1 0-5 0z",
        )
    }
    /** 听筒（通话音量基线）。 */
    val PhoneCall by lazy {
        stroke(
            "phone_call",
            "M5 4h4l2 5-2.5 1.5a11 11 0 0 0 5 5L15 13l5 2v4a2 2 0 0 1-2 2A16 16 0 0 1 3 6a2 2 0 0 1 2-2z",
        )
    }
    /** 麦克风（使用车机麦克风）。 */
    val Microphone by lazy {
        stroke(
            "microphone",
            "M9 5a3 3 0 0 1 6 0v6a3 3 0 0 1-6 0z M5 11a7 7 0 0 0 14 0 M12 18v4 M8 22h8",
        )
    }
    /** 带斜线蓝牙（投屏期间暂停车机蓝牙）。 */
    val BluetoothOff by lazy {
        stroke(
            "bluetooth_off",
            "M12 3v6 M12 3l5 4.5-2.5 2.2 M12 15v6l4-3.6 M7 16l4-3.5 M3 3l18 18",
        )
    }
    /** 带斜线听筒（同时暂停车机蓝牙通话）。 */
    val PhoneOff by lazy {
        stroke(
            "phone_off",
            "M10.5 6.5L9 4H5a2 2 0 0 0-2 2a16 16 0 0 0 15 15a2 2 0 0 0 2-2v-3.5l-3.5-1.5 M3 3l18 18",
        )
    }
    /** 时钟表盘（声音延后）。 */
    val TimerClock by lazy {
        stroke(
            "timer_clock",
            "M12 3a9 9 0 1 0 0 18a9 9 0 1 0 0-18z M12 7v5l3.5 2",
        )
    }
    /** 导航箭头（导航声道）。 */
    val NavArrow by lazy { stroke("nav_arrow", "M3 11l18-8-8 18-2.5-7.5z") }
    /** 三柱均衡器（导航播报数字增益）。 */
    val Equalizer by lazy {
        stroke(
            "equalizer",
            "M5 20v-7 M5 9V4 M3 13h4 M12 20V11 M12 7V4 M10 7h4 M19 20v-4 M19 12V4 M17 16h4",
        )
    }
    /** 耳机（音乐声道）。 */
    val Headphones by lazy {
        stroke(
            "headphones",
            "M4 13a8 8 0 0 1 16 0 M4 13v5a2 2 0 0 0 2 2h1v-6H5a1 1 0 0 0-1 1z M20 13v5a2 2 0 0 1-2 2h-1v-6h2a1 1 0 0 1 1 1z",
        )
    }
    /** 双向协议切换（连接协议选择）。 */
    val ProtocolSwitch by lazy {
        stroke(
            "protocol_switch",
            "M4 8h16 M16 4l4 4-4 4 M20 16H4 M8 12l-4 4 4 4",
        )
    }
    /** 蓝牙标志（自动连接手机）。 */
    val Bluetooth by lazy {
        stroke("bluetooth", "M7 7.5l10 9-5 4.5V3l5 4.5-10 9")
    }
    /** 信号塔热点（无线连接方式）。 */
    val Hotspot by lazy {
        stroke(
            "hotspot",
            "M12 12m-1.5 0a1.5 1.5 0 1 0 3 0a1.5 1.5 0 1 0-3 0 M12 13.5V21 M8.2 8.2a5.5 5.5 0 0 0 0 7.6 M15.8 8.2a5.5 5.5 0 0 1 0 7.6 M5.2 5.2a9.6 9.6 0 0 0 0 13.6 M18.8 5.2a9.6 9.6 0 0 1 0 13.6",
        )
    }
    /** 暂停圆框（直连时暂停车机 Wi-Fi 扫描）。 */
    val ScanPause by lazy {
        stroke(
            "scan_pause",
            "M12 3a9 9 0 1 0 0 18a9 9 0 1 0 0-18z M9.5 8.5v7 M14.5 8.5v7",
        )
    }
    /** 频段波形（车机自带热点频段）。 */
    val RadioWave by lazy {
        stroke(
            "radio_wave",
            "M2 12h3l2.5-6 3.5 12 3-9 2.5 5 2-2H22",
        )
    }
    /** 自动热点广播（自动打开车机热点）。 */
    val HotspotAuto by lazy {
        stroke(
            "hotspot_auto",
            "M4 17a8 8 0 0 1 16 0 M7.5 17a4.5 4.5 0 0 1 9 0 M12 17h0.01 M12 3v3 M6 5.5l1.8 1.8 M18 5.5l-1.8 1.8",
        )
    }
    /** 地址标识框（车机蓝牙地址）。 */
    val TagHex by lazy {
        stroke(
            "tag_hex",
            "M4 9h16 M4 15h16 M10 4L8 20 M16 4l-2 16",
        )
    }
    /** 有线路由分支（有线连接方式）。 */
    val CableRoute by lazy {
        stroke(
            "cable_route",
            "M6 4v10a4 4 0 0 0 4 4h8 M15 15l3 3-3 3 M6 8a2 2 0 1 0 0-4a2 2 0 1 0 0 4z M18 7a2 2 0 1 0 0-4a2 2 0 1 0 0 4z M18 7v3a4 4 0 0 1-4 4H6",
        )
    }
    /** 双手机叠框（多手机优先级自动降级）。 */
    val MultiPhone by lazy {
        stroke(
            "multi_phone",
            "M5 4h8a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2z M8 17h2 M15 7h4a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2h-4",
        )
    }
    /** 沙漏（连接超时降级时间）。 */
    val Hourglass by lazy {
        stroke(
            "hourglass",
            "M6 3h12 M6 21h12 M7 3v3.5a5 5 0 0 0 5 5a5 5 0 0 0 5-5V3 M7 21v-3.5a5 5 0 0 1 5-5a5 5 0 0 1 5 5V21",
        )
    }
    /** 星标圆环（优先已连接蓝牙的手机）。 */
    val StarCircle by lazy {
        stroke(
            "star_circle",
            "M12 3l2.6 5.4 6 0.9-4.3 4.2 1 6-5.3-2.8-5.3 2.8 1-6-4.3-4.2 6-0.9z",
        )
    }
    /** 书签（自动记住成功连接过的手机）。 */
    val Bookmark by lazy {
        stroke("bookmark", "M6 4a2 2 0 0 1 2-2h8a2 2 0 0 1 2 2v17l-6-4-6 4z")
    }
    /** 设备清单（已保存的手机列表）。 */
    val DeviceList by lazy {
        stroke(
            "device_list",
            "M8 6h12 M8 12h12 M8 18h12 M4 6h0.01 M4 12h0.01 M4 18h0.01",
        )
    }
    /** 钥匙（车机功能授权检测）。 */
    val KeyShield by lazy {
        stroke(
            "key_shield",
            "M8 15a4 4 0 1 0 0-8a4 4 0 1 0 0 8z M12 11h9 M18 11v3 M21 11v2",
        )
    }
    /** 禁止浮窗（屏蔽比亚迪原生来电浮窗）。 */
    val CallBlock by lazy {
        stroke(
            "call_block",
            "M4 5h16a1 1 0 0 1 1 1v12a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V6a1 1 0 0 1 1-1z M9 9l6 6 M15 9l-6 6",
        )
    }
    /** 仪表盘半圆指针（比亚迪仪表盘显示当前歌名）。 */
    val Dashboard by lazy {
        stroke(
            "dashboard",
            "M4 17a8 8 0 1 1 16 0 M12 17l4-5 M12 17h0.01 M5 17h14",
        )
    }
    /** 地图定位针（投屏时停用车机高德）。 */
    val MapPin by lazy {
        stroke(
            "map_pin",
            "M12 21s-6.5-5.6-6.5-10.5a6.5 6.5 0 1 1 13 0C18.5 15.4 12 21 12 21z M12 8.5a2 2 0 1 0 0 4a2 2 0 1 0 0-4z",
        )
    }
    /** 折页地图（投屏结束时恢复高德）。 */
    val MapReturn by lazy {
        stroke(
            "map_return",
            "M3 6l6-2 6 2 6-2v14l-6 2-6-2-6 2z M9 4v14 M15 6v14",
        )
    }
    /** 回退箭头（手动恢复车机高德）。 */
    val UndoArrow by lazy {
        stroke(
            "undo_arrow",
            "M4 9h10a5 5 0 1 1 0 10H9 M8 5L4 9l4 4",
        )
    }
    /** 语音星芒（转发方向盘语音键）。 */
    val VoiceSpark by lazy {
        stroke(
            "voice_spark",
            "M12 3l2.2 6.8L21 12l-6.8 2.2L12 21l-2.2-6.8L3 12l6.8-2.2z",
        )
    }
    /** 双圈按压（语音键唤醒预设）。 */
    val GestureTap by lazy {
        stroke(
            "gesture_tap",
            "M12 12a2.5 2.5 0 1 0 0 5a2.5 2.5 0 1 0 0-5z M7.5 10.5a5 5 0 0 1 9 0 M4.5 7.5a9 9 0 0 1 15 0 M12 17v4",
        )
    }
    /** 带斜线麦克风（投屏期间屏蔽原车语音）。 */
    val MicOff by lazy {
        stroke(
            "mic_off",
            "M9 5a3 3 0 0 1 6 0v5 M5 11a7 7 0 0 0 11.4 5.4 M12 18v4 M8 22h8 M3 3l18 18",
        )
    }
    /** 响铃听筒（方向盘接听与挂断通话）。 */
    val PhoneRing by lazy {
        stroke(
            "phone_ring",
            "M5 5h3.5l1.8 4.2-2.2 1.4a9.5 9.5 0 0 0 4.3 4.3l1.4-2.2L18 14.5V18a2 2 0 0 1-2 2A13 13 0 0 1 3 7a2 2 0 0 1 2-2z M15 4a5 5 0 0 1 5 5 M15 7.5a1.8 1.8 0 0 1 1.8 1.8",
        )
    }
    /** 辅助功能人形（方向盘按键无障碍服务）。 */
    val Accessibility by lazy {
        stroke(
            "accessibility",
            "M12 5a2 2 0 1 0 0-4a2 2 0 1 0 0 4z M4 9h16 M12 9v5 M12 14l-4 7 M12 14l4 7",
        )
    }
    /** 键盘按键（自定义方向盘按键映射，对照原型 v15）。 */
    val Keypad by lazy {
        stroke(
            "keypad",
            "M3 7a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z M7 10h0.01 M11 10h0.01 M15 10h0.01 M17 10h0.01 M7 14h10",
        )
    }
    /** 画质棱镜（投屏画质档位）。 */
    val QualityPrism by lazy {
        stroke(
            "quality_prism",
            "M4 6h16a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2z M7 15V9 M7 12h3 M10 15V9 M14 15V9h2a2.5 2.5 0 0 1 0 6z",
        )
    }
    /** 帧率胶片框（画面流畅度帧率）。 */
    val FrameRate by lazy {
        stroke(
            "frame_rate",
            "M3 5h18v14H3z M7 5v14 M17 5v14 M3 9h4 M3 15h4 M17 9h4 M17 15h4 M10 10l4 2-4 2z",
        )
    }
    /** 诊断护盾（允许诊断上报）。 */
    val ShieldReport by lazy {
        stroke(
            "shield_report",
            "M12 3l7 3v6c0 4.5-3 7.4-7 9c-4-1.6-7-4.5-7-9V6z M12 8v5 M12 16h0.01",
        )
    }
    /** 云端上传（一键上报日志）。 */
    val UploadCloud by lazy {
        stroke(
            "upload_cloud",
            "M12 19V9 M8.5 12.5L12 9l3.5 3.5 M6.5 18a4.5 4.5 0 0 1-.8-8.9A5.5 5.5 0 0 1 16.5 7.5a4 4 0 0 1 1 7.9",
        )
    }
    /** 导出出框（导出诊断日志）。 */
    val ExportBox by lazy {
        stroke(
            "export_box",
            "M12 3v11 M8 7l4-4 4 4 M5 14v5a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2v-5",
        )
    }
    /** 文件夹（打开日志目录）。 */
    val FolderOpen by lazy {
        stroke(
            "folder_open",
            "M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z",
        )
    }
    /** 历史回溯（上次开机结果）。 */
    val HistoryLog by lazy {
        stroke(
            "history_log",
            "M4 12a8 8 0 1 0 2.3-5.7 M4 4v4.5h4.5 M12 8v4l3 1.5",
        )
    }
    /** 音频脉冲（已自动改用 AAC 的手机）。 */
    val AudioCodec by lazy {
        stroke(
            "audio_codec",
            "M3 10v4 M7 7v10 M11 4v16 M15 8v8 M19 6v12 M21 11v2",
        )
    }
    /** 终端命令框（本机网络 ADB 授权与保活）。 */
    val Terminal by lazy {
        stroke(
            "terminal",
            "M3 5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z M7 9l3 3-3 3 M12 15h5",
        )
    }
    /** 雷达扫描（蓝牙唤醒后台哨兵）。 */
    val Radar by lazy {
        stroke(
            "radar",
            "M12 3a9 9 0 1 0 9 9 M12 7a5 5 0 1 0 5 5 M12 12l6-6 M12 12h0.01",
        )
    }
    /** Wi-Fi 修复（恢复车机 Wi-Fi）。 */
    val WifiRestore by lazy {
        stroke(
            "wifi_restore",
            "M3 9a14 14 0 0 1 18 0 M6.5 12.5a9.5 9.5 0 0 1 11 0 M10 16a4.5 4.5 0 0 1 4 0 M12 19.5l1.5 1.5 3-3",
        )
    }
    /** 扩展拼图模块（扩展协议开关）。 */
    val Puzzle by lazy {
        stroke(
            "puzzle",
            "M10 4h4v2a2 2 0 1 0 4 0V4h2v6h-2a2 2 0 1 0 0 4h2v6h-6v-2a2 2 0 1 0-4 0v2H4v-6h2a2 2 0 1 0 0-4H4V4h6z",
        )
    }
    /** 指南针（扩展动态功能图标池备用）。 */
    val Compass by lazy {
        stroke(
            "compass",
            "M12 3a9 9 0 1 0 0 18a9 9 0 1 0 0-18z M15.5 8.5l-2 5-5 2 2-5z",
        )
    }
    /** 滤镜调校（扩展动态功能图标池备用）。 */
    val Tune by lazy {
        stroke(
            "tune",
            "M4 6h16 M7 12h10 M10 18h4",
        )
    }
    /** 播放三角形（日志继续按钮）。 */
    val Play by lazy { stroke("play", "M7 5l12 7-12 7z") }
    /** 暂停双竖（日志暂停按钮）。 */
    val LiveLog by lazy { stroke("live_log", "M3 4h18v16H3z M6 12h3l2-4 2 8 2-4h3") }

    val DownloadTray by lazy { stroke("download_tray", "M12 3v12 M8 11l4 4 4-4 M4 16v4h16v-4") }

    val Pause by lazy { stroke("pause", "M8 5v14 M16 5v14") }
    /** 清空垃圾桶（日志清空按钮）。 */
    val Trash by lazy {
        stroke(
            "trash",
            "M4 7h16 M9 7V4h6v3 M7 7l1 13h8l1-13 M10 11v5 M14 11v5",
        )
    }

    val NetworkWifi by lazy { stroke("network_wifi", "M3 10a14 14 0 0 1 18 0 M6 13a9 9 0 0 1 12 0 M9 16a4.5 4.5 0 0 1 6 0 M12 20h0.01") }
    val ScanNetwork by lazy { stroke("scan_network", "M8 4H4v4 M16 4h4v4 M8 20H4v-4 M16 20h4v-4 M8 11a6 6 0 0 1 8 0 M12 15h0.01") }
    val SettingsMenu by lazy { stroke("settings_menu", "M4 6h5 M13 6h7 M11 4v4 M4 12h10 M18 12h2 M16 10v4 M4 18h2 M10 18h10 M8 16v4") }
    val Appearance by lazy { stroke("appearance", "M12 3a9 9 0 1 0 0 18z M12 3a9 9 0 0 1 0 18") }
    val ImmersiveScreen by lazy { stroke("immersive_screen", "M3 5h18v14H3z M7 9h3 M7 9v3 M17 15h-3 M17 15v-3") }
    val DisplayDensity by lazy { stroke("display_density", "M3 5h18v14H3z M7 9h2 M12 9h2 M17 9h0.01 M7 14h2 M12 14h2 M17 14h0.01") }
    val BootLaunch by lazy { stroke("boot_launch", "M3 5h18v14H3z M10 9l5 3-5 3z") }
    val MediaRouting by lazy { stroke("media_routing", "M4 8h3l4-4v16l-4-4H4z M15 9h6 M18 12h3 M15 15h6") }
    val StartWireless by lazy { stroke("start_wireless", "M2.5 8a15 15 0 0 1 19 0 M6 11.5a10 10 0 0 1 12 0 M10 14l5 3.5-5 3.5z") }
    val JoinWireless by lazy { stroke("join_wireless", "M4 8a13 13 0 0 1 16 0 M7 11a8 8 0 0 1 10 0 M12 14v7 M8.5 17.5h7") }
    val StartCable by lazy { stroke("start_cable", "M9 3v4 M15 3v4 M7 7h10v3a5 5 0 0 1-10 0z M12 15v3a3 3 0 0 0 3 3h4") }
    val SwitchToCable by lazy { stroke("switch_to_cable", "M5 3v4 M11 3v4 M3 7h10v3a5 5 0 0 1-10 0z M8 15v5h12 M17 17l3 3-3 2") }
    val WiredReady by lazy { stroke("wired_ready", "M6 3v4 M12 3v4 M4 7h10v3a5 5 0 0 1-10 0z M9 15v6 M14 17l2.5 2.5L21 15") }
    val WiredWaiting by lazy { stroke("wired_waiting", "M7 3v4 M13 3v4 M5 7h10v3a5 5 0 0 1-10 0z M10 15v6 M19 8v4 M19 16h0.01") }
    val WiredMode by lazy { stroke("wired_mode", "M8 3h8v5H8z M6 8h12v6a3 3 0 0 1-3 3H9a3 3 0 0 1-3-3z M12 17v4") }
    val SignalThreshold by lazy { stroke("signal_threshold", "M4 19v-2 M9 19v-5 M14 19V11 M19 19V8 M3 6h18") }
    val WiredNetworkSetup by lazy { stroke("wired_network_setup", "M4 5h16v9H4z M8 9h0.01 M12 9h0.01 M16 9h0.01 M12 14v5H7") }
    val AdbConsole by lazy { stroke("adb_console", "M3 5h18v14H3z M7 9l3 3-3 3 M14 10h3 M14 14h3") }
    val VehicleTuning by lazy { stroke("vehicle_tuning", "M3 7h18 M3 17h18 M8 4v6 M16 14v6") }
    val PasswordVisible by lazy { stroke("password_visible", "M3 5h18v14H3z M6 12h3 M12 12h6") }
    val PasswordHidden by lazy { stroke("password_hidden", "M3 5h18v14H3z M7 11l3 3 M10 11l-3 3 M14 11l3 3 M17 11l-3 3") }
    val VideoCadence by lazy { stroke("video_cadence", "M3 6h18v12H3z M6 13h2l2-4 3 6 2-4h3") }
    val ReconnectRadio by lazy { stroke("reconnect_radio", "M4 11a11 11 0 0 1 16-2 M7 14a7 7 0 0 1 9-1 M11 17a4 4 0 1 0 7-2 M19 12v4h-4") }
    val VideoCodec by lazy { stroke("video_codec", "M3 6h13v12H3z M16 10l5-3v10l-5-3 M7 10h5 M7 14h5") }
    val NavigationDucking by lazy { stroke("navigation_ducking", "M3 10h3l4-4v12l-4-4H3z M14 13l4 4 4-4 M18 6v11") }
    val GpsForwarding by lazy { stroke("gps_forwarding", "M12 21s-6-5-6-10a6 6 0 1 1 12 0c0 5-6 10-6 10z M10 11h4 M12 9v4") }
    val CallAudioRoute by lazy { stroke("call_audio_route", "M4 5h4l2 5-2 1a9 9 0 0 0 4 4l1-2 5 2v4a1 1 0 0 1-1 1A14 14 0 0 1 3 6a1 1 0 0 1 1-1z M15 5l4 4 M19 5l-4 4") }
    val AutomaticAppearance by lazy { stroke("automatic_appearance", "M4 14a8 8 0 0 1 10-10 6 6 0 0 0 6 9v1 M4 18h16 M9 14a3 3 0 0 1 6 0") }
    val NavigationHud by lazy { stroke("navigation_hud", "M4 7h16l2 11H2z M12 15V10 M9 13l3-3 3 3") }

    private fun stroke(name: String, path: String): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
            .addPath(
                pathData = addPathNodes(path),
                stroke = SolidColor(Palette.PureBlack),
                strokeLineWidth = 2.1f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            )
            .build()
}
