package io.github.dongshull.caro.ui

import androidx.compose.ui.graphics.vector.ImageVector
import io.github.dongshull.caro.R
import io.github.dongshull.caro.update.UpdateState

/**
 * 设置页六分类定义（顺序与文案严格对齐原型 v15 规格）：
 * 通用 → 连接 → 车辆 → 维护 → 日志 → 更新。
 */
internal enum class SettingsCategory(
    val key: String,
    val labelRes: Int,
    val railSubtitleRes: Int,
    val paneSubtitleRes: Int,
) {
    COMMON(
        key = "common",
        labelRes = R.string.settings_cat_common,
        railSubtitleRes = R.string.settings_cat_common_rail,
        paneSubtitleRes = R.string.settings_cat_common_pane,
    ),
    CONNECTION(
        key = "conn",
        labelRes = R.string.settings_cat_conn,
        railSubtitleRes = R.string.settings_cat_conn_rail,
        paneSubtitleRes = R.string.settings_cat_conn_pane,
    ),
    CAR(
        key = "car",
        labelRes = R.string.settings_cat_car,
        railSubtitleRes = R.string.settings_cat_car_rail,
        paneSubtitleRes = R.string.settings_cat_car_pane,
    ),
    TOOLS(
        key = "tools",
        labelRes = R.string.settings_cat_tools,
        railSubtitleRes = R.string.settings_cat_tools_rail,
        paneSubtitleRes = R.string.settings_cat_tools_pane,
    ),
    LOGS(
        key = "logs",
        labelRes = R.string.settings_cat_logs,
        railSubtitleRes = R.string.settings_cat_logs_rail,
        paneSubtitleRes = R.string.settings_cat_logs_pane,
    ),
    UPDATE(
        key = "update",
        labelRes = R.string.settings_cat_update,
        railSubtitleRes = R.string.settings_cat_update_rail,
        paneSubtitleRes = R.string.settings_cat_update_pane,
    ),
    ;

    fun glyph(): ImageVector = when (this) {
        COMMON -> Glyphs.Gear
        CONNECTION -> Glyphs.Wifi
        CAR -> Glyphs.Car
        TOOLS -> Glyphs.Wrench
        LOGS -> Glyphs.Document
        UPDATE -> Glyphs.UpdateArrow
    }

    /** 六分类渐变色严格对齐原型：通用蓝、连接紫、车辆绿、维护橙、日志粉红、更新青绿。 */
    fun gradient(): TileGradient = when (this) {
        COMMON -> Palette.TileBlue
        CONNECTION -> Palette.TilePurple
        CAR -> Palette.TileGreen
        TOOLS -> Palette.TileAmber
        LOGS -> Palette.TilePink
        UPDATE -> Palette.TileTeal
    }

    companion object {
        fun fromKey(raw: String?): SettingsCategory = when (raw?.trim()?.lowercase()) {
            "conn", "connection" -> CONNECTION
            "car", "vehicle" -> CAR
            "tools", "maintenance" -> TOOLS
            "logs", "log" -> LOGS
            "update", "version" -> UPDATE
            else -> COMMON
        }
    }
}

/** 彩色渐变图标方块标识（绑定至 [Palette] 单一 Token，避免业务层直接硬编码颜色）。 */
internal enum class SettingIconTone {
    BLUE,
    PURPLE,
    GREEN,
    AMBER,
    PINK,
    TEAL,
    ;

    fun gradient(): TileGradient = when (this) {
        BLUE -> Palette.TileBlue
        PURPLE -> Palette.TilePurple
        GREEN -> Palette.TileGreen
        AMBER -> Palette.TileAmber
        PINK -> Palette.TilePink
        TEAL -> Palette.TileTeal
    }
}

/**
 * 全量真实设置项注册表（单一真相）：
 * - 统一管理每个真实设置项所属的分类、语义分组、专属线性图标（全量零共用）与彩色渐变色系；
 * - 为跨分类搜索与 JVM 单测提供可验证的结构化索引，防止重构遗漏任何现有设置项。
 */
internal enum class SettingsItemSpec(
    val category: SettingsCategory,
    val groupKey: String,
    val tone: SettingIconTone,
    val glyphProvider: () -> ImageVector,
    val searchTerms: List<String>,
) {
    // ── 通用 · 外观 ──────────────────────────────────────────────
    THEME_MODE(
        SettingsCategory.COMMON,
        "appearance",
        SettingIconTone.BLUE,
        { Glyphs.Appearance },
        listOf("深浅色", "主题", "外观", "自动", "日出日落", "深色", "浅色", "夜间"),
    ),
    FULL_SCREEN(
        SettingsCategory.COMMON,
        "appearance",
        SettingIconTone.PURPLE,
        { Glyphs.ImmersiveScreen },
        listOf("全屏显示", "全屏投屏", "导航栏", "状态栏", "外观"),
    ),
    UI_SCALE(
        SettingsCategory.COMMON,
        "appearance",
        SettingIconTone.TEAL,
        { Glyphs.DisplayDensity },
        listOf("界面大小", "界面缩放", "DPI", "字体", "图标大小"),
    ),
    DYNAMIC_LAUNCHER_ICON(
        SettingsCategory.COMMON,
        "appearance",
        SettingIconTone.AMBER,
        { Glyphs.AppGrid },
        listOf("桌面图标随主题自动切换", "桌面图标", "应用图标", "深邃蓝", "炫彩蓝"),
    ),

    // ── 通用 · 启动 ──────────────────────────────────────────────
    BOOT_MODE(
        SettingsCategory.COMMON,
        "startup",
        SettingIconTone.GREEN,
        { Glyphs.BootLaunch },
        listOf("启动方式", "开机自启", "开机自动打开", "蓝牙唤醒静默", "全手动"),
    ),
    BOOT_SILENT(
        SettingsCategory.COMMON,
        "startup",
        SettingIconTone.TEAL,
        { Glyphs.QuietBoot },
        listOf("开机静默连接", "后台等待", "静默启动"),
    ),
    BT_SILENT_AUTO_FULLSCREEN(
        SettingsCategory.COMMON,
        "startup",
        SettingIconTone.BLUE,
        { Glyphs.ExpandFrame },
        listOf("蓝牙静默自动全屏", "蓝牙唤醒静默", "静默拉起全屏"),
    ),
    BYD_AUTOSTART(
        SettingsCategory.COMMON,
        "startup",
        SettingIconTone.GREEN,
        { Glyphs.ShieldCheck },
        listOf("比亚迪后台启动", "选择禁止后台启动项", "后台放行"),
    ),
    BYD_ADB_REPAIR(
        SettingsCategory.COMMON,
        "startup",
        SettingIconTone.AMBER,
        { Glyphs.BoltTool },
        listOf("比亚迪一键 ADB 授权修复", "省电白名单", "后台保活", "无障碍开关"),
    ),
    OVERLAY_PERMISSION(
        SettingsCategory.COMMON,
        "startup",
        SettingIconTone.PURPLE,
        { Glyphs.Layers },
        listOf("悬浮窗权限", "显示在其他应用上层", "权限"),
    ),
    INSTALL_UNKNOWN_PERMISSION(
        SettingsCategory.COMMON,
        "startup",
        SettingIconTone.TEAL,
        { Glyphs.PackageBox },
        listOf("安装未知应用权限", "覆盖安装", "更新权限"),
    ),
    SYSTEM_AUTOSTART(
        SettingsCategory.COMMON,
        "startup",
        SettingIconTone.BLUE,
        { Glyphs.Rocket },
        listOf("系统自启动管理", "后台启动", "应用详情"),
    ),

    // ── 通用 · 声音 ──────────────────────────────────────────────
    AUDIO_ENABLED(
        SettingsCategory.COMMON,
        "audio",
        SettingIconTone.PINK,
        { Glyphs.MediaRouting },
        listOf("把手机的声音放到车机上", "投屏声音", "车机声音", "音频输出"),
    ),
    AUDIO_CALL_VOL_MANAGE(
        SettingsCategory.COMMON,
        "audio",
        SettingIconTone.TEAL,
        { Glyphs.VolumeWave },
        listOf("通话音量基线与平滑过渡", "通话音量", "防音爆", "平滑过渡"),
    ),
    AUDIO_MUSIC_BASELINE(
        SettingsCategory.COMMON,
        "audio",
        SettingIconTone.BLUE,
        { Glyphs.MusicNote },
        listOf("音乐音量基线", "媒体音量", "音量档"),
    ),
    AUDIO_CALL_BASELINE(
        SettingsCategory.COMMON,
        "audio",
        SettingIconTone.GREEN,
        { Glyphs.PhoneCall },
        listOf("通话音量基线", "微信语音", "来电音量"),
    ),
    AUDIO_MIC_ENABLED(
        SettingsCategory.COMMON,
        "audio",
        SettingIconTone.PURPLE,
        { Glyphs.Microphone },
        listOf("使用车机麦克风", "麦克风", "录音权限", "语音通话"),
    ),
    AUDIO_DROP_BT_MUSIC(
        SettingsCategory.COMMON,
        "audio",
        SettingIconTone.AMBER,
        { Glyphs.BluetoothOff },
        listOf("投屏期间暂停车机蓝牙", "防冲突", "A2DP", "蓝牙音乐"),
    ),
    AUDIO_DROP_BT_CALL(
        SettingsCategory.COMMON,
        "audio",
        SettingIconTone.PINK,
        { Glyphs.PhoneOff },
        listOf("同时暂停车机蓝牙通话", "HFP", "原车蓝牙通话"),
    ),
    AUDIO_DELAY(
        SettingsCategory.COMMON,
        "audio",
        SettingIconTone.BLUE,
        { Glyphs.TimerClock },
        listOf("声音延后", "音频延迟", "口型同步"),
    ),
    AUDIO_NAV_STREAM(
        SettingsCategory.COMMON,
        "audio",
        SettingIconTone.GREEN,
        { Glyphs.NavArrow },
        listOf("导航声道", "试听", "导航音量"),
    ),
    AUDIO_NAV_GAIN(
        SettingsCategory.COMMON,
        "audio",
        SettingIconTone.AMBER,
        { Glyphs.Equalizer },
        listOf("导航播报数字增益", "导航增益", "dB"),
    ),
    AUDIO_MEDIA_STREAM(
        SettingsCategory.COMMON,
        "audio",
        SettingIconTone.PURPLE,
        { Glyphs.Headphones },
        listOf("音乐声道", "媒体声道", "试听"),
    ),

    // ── 连接 · 无线连接 ──────────────────────────────────────────
    PROTOCOL_MODE(
        SettingsCategory.CONNECTION,
        "wireless",
        SettingIconTone.BLUE,
        { Glyphs.ProtocolSwitch },
        listOf("连接协议", "自动", "华为 HiCar", "苹果 CarPlay", "切换协议"),
    ),
    CONNECT_ON_BLUETOOTH(
        SettingsCategory.CONNECTION,
        "wireless",
        SettingIconTone.GREEN,
        { Glyphs.Bluetooth },
        listOf("自动连接手机", "蓝牙自动回连", "上车自动连"),
    ),
    PROJECTION_RECOVERY(
        SettingsCategory.CONNECTION,
        "wireless",
        SettingIconTone.PURPLE,
        { Glyphs.AutoLink },
        listOf("无线 HiCar 断线恢复", "断线重连", "自动恢复"),
    ),
    WIRELESS_MODE(
        SettingsCategory.CONNECTION,
        "wireless",
        SettingIconTone.BLUE,
        { Glyphs.Hotspot },
        listOf("无线方式", "车机开热点", "5 GHz 直连", "车机自带热点", "热点名称", "热点密码"),
    ),
    CAR_HOTSPOT_BAND(
        SettingsCategory.CONNECTION,
        "wireless",
        SettingIconTone.TEAL,
        { Glyphs.RadioWave },
        listOf("车机热点频段", "2.4 GHz", "5 GHz", "热点"),
    ),
    CAR_HOTSPOT_AUTO(
        SettingsCategory.CONNECTION,
        "wireless",
        SettingIconTone.PURPLE,
        { Glyphs.HotspotAuto },
        listOf("自动打开车机热点", "热点自动开启", "ADB 热点"),
    ),
    SCAN_PAUSE(
        SettingsCategory.CONNECTION,
        "wireless",
        SettingIconTone.AMBER,
        { Glyphs.ScanPause },
        listOf("直连时暂停车机 WiFi 扫描", "Wi-Fi 扫描暂停", "防卡顿"),
    ),
    PROJECTION_WIFI_BAND(
        SettingsCategory.CONNECTION,
        "wireless",
        SettingIconTone.TEAL,
        { Glyphs.SignalThreshold },
        listOf("投屏 Wi-Fi 频段", "2.4 GHz", "5 GHz", "无线频段"),
    ),
    BLUETOOTH_ADDRESS(
        SettingsCategory.CONNECTION,
        "wireless",
        SettingIconTone.AMBER,
        { Glyphs.TagHex },
        listOf("车机蓝牙地址", "蓝牙 MAC", "手动蓝牙地址", "自动读取蓝牙地址"),
    ),

    // ── 连接 · 有线连接 ──────────────────────────────────────────
    WIRED_ONLY(
        SettingsCategory.CONNECTION,
        "wired",
        SettingIconTone.AMBER,
        { Glyphs.WiredMode },
        listOf("只用数据线连接", "USB 有线投屏", "关闭无线"),
    ),
    WIRED_MODE(
        SettingsCategory.CONNECTION,
        "wired",
        SettingIconTone.PINK,
        { Glyphs.CableRoute },
        listOf("有线连接方式", "有线模式", "TUN", "用户态协议栈", "免 VPN"),
    ),

    // ── 连接 · 多设备 ────────────────────────────────────────────
    MULTIDEVICE_ENABLE(
        SettingsCategory.CONNECTION,
        "multidevice",
        SettingIconTone.TEAL,
        { Glyphs.MultiPhone },
        listOf("多手机优先级自动降级", "多设备轮流投屏", "多手机"),
    ),
    MULTIDEVICE_TIMEOUT(
        SettingsCategory.CONNECTION,
        "multidevice",
        SettingIconTone.BLUE,
        { Glyphs.Hourglass },
        listOf("连接超时降级时间", "超时切换", "多手机"),
    ),
    MULTIDEVICE_PREFER_BT(
        SettingsCategory.CONNECTION,
        "multidevice",
        SettingIconTone.PURPLE,
        { Glyphs.StarCircle },
        listOf("优先已连接蓝牙的手机", "蓝牙在线优先", "多手机"),
    ),
    MULTIDEVICE_AUTOLEARN(
        SettingsCategory.CONNECTION,
        "multidevice",
        SettingIconTone.GREEN,
        { Glyphs.Bookmark },
        listOf("自动记住成功连接过的手机", "自动学习手机", "多手机"),
    ),
    MULTIDEVICE_LIST(
        SettingsCategory.CONNECTION,
        "multidevice",
        SettingIconTone.BLUE,
        { Glyphs.DeviceList },
        listOf("已保存的手机", "已配对手机", "优先级排序", "信任设备"),
    ),

    // ── 车辆 · 车机授权 ──────────────────────────────────────────
    HEAD_UNIT_AUTH(
        SettingsCategory.CAR,
        "car_auth",
        SettingIconTone.BLUE,
        { Glyphs.KeyShield },
        listOf("车机功能授权检测", "授权清单", "权限检测", "无障碍"),
    ),

    // ── 车辆 · 比亚迪 ────────────────────────────────────────────
    BYD_CALL_POPUP(
        SettingsCategory.CAR,
        "byd",
        SettingIconTone.BLUE,
        { Glyphs.CallBlock },
        listOf("屏蔽比亚迪原生来电浮窗", "来电弹窗适配", "比亚迪"),
    ),
    BYD_CLUSTER_SONG(
        SettingsCategory.CAR,
        "byd",
        SettingIconTone.PURPLE,
        { Glyphs.Dashboard },
        listOf("比亚迪仪表盘显示当前歌名", "仪表歌名", "比亚迪"),
    ),
    BYD_AMAP_YIELD(
        SettingsCategory.CAR,
        "byd",
        SettingIconTone.GREEN,
        { Glyphs.MapPin },
        listOf("投屏时停用车机高德", "高德避让", "比亚迪"),
    ),
    BYD_AMAP_RESTORE(
        SettingsCategory.CAR,
        "byd",
        SettingIconTone.TEAL,
        { Glyphs.MapReturn },
        listOf("投屏结束时恢复高德", "高德恢复", "比亚迪"),
    ),
    BYD_AMAP_MANUAL_RESTORE(
        SettingsCategory.CAR,
        "byd",
        SettingIconTone.AMBER,
        { Glyphs.UndoArrow },
        listOf("手动恢复车机高德", "恢复高德", "比亚迪"),
    ),

    // ── 车辆 · 方向盘与按键 ──────────────────────────────────────
    MEDIA_KEYS_MUSIC(
        SettingsCategory.CAR,
        "keys",
        SettingIconTone.GREEN,
        { Glyphs.Wheel },
        listOf("方向盘切歌与暂停", "媒体按键转发", "方向盘按键"),
    ),
    MEDIA_KEYS_VOICE(
        SettingsCategory.CAR,
        "keys",
        SettingIconTone.PURPLE,
        { Glyphs.VoiceSpark },
        listOf("转发方向盘语音键", "语音助手", "方向盘"),
    ),
    MEDIA_KEYS_VOICE_PRESET(
        SettingsCategory.CAR,
        "keys",
        SettingIconTone.BLUE,
        { Glyphs.GestureTap },
        listOf("语音键唤醒预设", "单击", "双击", "长按", "双击长按键"),
    ),
    MEDIA_KEYS_BLOCK_CAR_VOICE(
        SettingsCategory.CAR,
        "keys",
        SettingIconTone.PINK,
        { Glyphs.MicOff },
        listOf("投屏期间屏蔽原车语音", "小迪", "语音冲突"),
    ),
    MEDIA_KEYS_CALL(
        SettingsCategory.CAR,
        "keys",
        SettingIconTone.TEAL,
        { Glyphs.PhoneRing },
        listOf("方向盘接听与挂断通话", "通话按键", "挂断"),
    ),
    WHEEL_ACCESSIBILITY_SERVICE(
        SettingsCategory.CAR,
        "keys",
        SettingIconTone.AMBER,
        { Glyphs.Accessibility },
        listOf("方向盘物理按键无障碍服务", "无障碍服务", "ADB 重绑"),
    ),
    WHEEL_KEY_MAPPING(
        SettingsCategory.CAR,
        "keys",
        SettingIconTone.AMBER,
        { Glyphs.Keypad },
        listOf("自定义方向盘按键映射", "按键映射", "按键学习"),
    ),

    // ── 车辆 · 画面 ──────────────────────────────────────────────
    PERFORMANCE_TIER(
        SettingsCategory.CAR,
        "picture",
        SettingIconTone.PINK,
        { Glyphs.QualityPrism },
        listOf("投屏画质档位", "清晰度", "码率", "分辨率", "性能档位"),
    ),
    VIDEO_FPS(
        SettingsCategory.CAR,
        "picture",
        SettingIconTone.TEAL,
        { Glyphs.FrameRate },
        listOf("画面流畅度（帧率）", "帧率", "fps", "60 fps", "30 帧"),
    ),

    // ── 维护 · 诊断 ──────────────────────────────────────────────
    DIAG_REPORT_TOGGLE(
        SettingsCategory.TOOLS,
        "diagnostics",
        SettingIconTone.BLUE,
        { Glyphs.ShieldReport },
        listOf("允许诊断上报", "诊断上报", "脱敏上报"),
    ),
    DIAG_REPORT_NOW(
        SettingsCategory.TOOLS,
        "diagnostics",
        SettingIconTone.PURPLE,
        { Glyphs.UploadCloud },
        listOf("一键上报日志", "上报日志", "反馈问题"),
    ),
    DIAG_EXPORT_LOG(
        SettingsCategory.TOOLS,
        "diagnostics",
        SettingIconTone.GREEN,
        { Glyphs.ExportBox },
        listOf("导出诊断日志", "导出报告", "诊断"),
    ),
    DIAG_OPEN_FILES(
        SettingsCategory.TOOLS,
        "diagnostics",
        SettingIconTone.AMBER,
        { Glyphs.FolderOpen },
        listOf("打开日志目录", "文件管理", "归档日志"),
    ),
    DIAG_LAST_BOOT(
        SettingsCategory.TOOLS,
        "diagnostics",
        SettingIconTone.TEAL,
        { Glyphs.HistoryLog },
        listOf("上次开机结果", "开机诊断", "启动记录"),
    ),
    DIAG_AAC_FALLBACK(
        SettingsCategory.TOOLS,
        "diagnostics",
        SettingIconTone.PINK,
        { Glyphs.AudioCodec },
        listOf("已自动改用 AAC 的手机", "恢复 PCM", "音频回退"),
    ),

    // ── 维护 · 连接修复 ──────────────────────────────────────────
    ADB_AUTH(
        SettingsCategory.TOOLS,
        "repair",
        SettingIconTone.AMBER,
        { Glyphs.AdbConsole },
        listOf("本机网络 ADB 授权", "ADB 配对", "重配钥匙", "保活心跳"),
    ),
    ADB_SENTINEL(
        SettingsCategory.TOOLS,
        "repair",
        SettingIconTone.GREEN,
        { Glyphs.Radar },
        listOf("蓝牙唤醒后台哨兵", "哨兵", "后台保活"),
    ),
    RESTORE_WIFI_TOOL(
        SettingsCategory.TOOLS,
        "repair",
        SettingIconTone.BLUE,
        { Glyphs.WifiRestore },
        listOf("恢复车机 Wi-Fi", "WLAN", "打开 Wi-Fi"),
    ),
    RESTORE_WIFI_ON_EXIT(
        SettingsCategory.TOOLS,
        "repair",
        SettingIconTone.TEAL,
        { Glyphs.WiredNetworkSetup },
        listOf("退出后恢复车机 WiFi", "退出恢复 Wi-Fi", "自动恢复网络"),
    ),

    // ── 维护 · 扩展 ──────────────────────────────────────────────
    EXTENSION_DEFAULT_PROTOCOL(
        SettingsCategory.TOOLS,
        "extensions",
        SettingIconTone.GREEN,
        { Glyphs.CarLink },
        listOf("默认启动协议", "扩展协议", "HiCar", "CarPlay"),
    ),
    EXTENSION_RUNTIME_SWITCH(
        SettingsCategory.TOOLS,
        "extensions",
        SettingIconTone.PURPLE,
        { Glyphs.Puzzle },
        listOf("CarPlay 扩展", "扩展协议开关", "苹果投屏"),
    ),
    EXTENSION_CONNECTION_MODE(
        SettingsCategory.TOOLS,
        "extensions",
        SettingIconTone.AMBER,
        { Glyphs.VehicleTuning },
        listOf("扩展连接方式", "扩展管理", "CarPlay 模式"),
    ),

    // ── 维护 · 关于与开源 ────────────────────────────────────────
    CREDITS_ABOUT(
        SettingsCategory.TOOLS,
        "about",
        SettingIconTone.PINK,
        { Glyphs.Heart },
        listOf("关于 CarO", "开源致谢", "GPL", "OpenHC", "DiPlay"),
    ),

    // ── 日志与更新（独立整页分类，纳入跨分类搜索入口） ──────────────
    LIVE_LOGS_PAGE(
        SettingsCategory.LOGS,
        "logs",
        SettingIconTone.PINK,
        { Glyphs.LiveLog },
        listOf("实时日志", "日志", "脱敏", "清屏", "暂停", "导出", "log"),
    ),
    VERSION_UPDATE_PAGE(
        SettingsCategory.UPDATE,
        "update",
        SettingIconTone.TEAL,
        { Glyphs.DownloadTray },
        listOf("更新", "版本更新", "检查更新", "发布说明", "版本", "下载", "update"),
    ),
    ;

    fun glyph(): ImageVector = glyphProvider()

    fun gradient(): TileGradient = tone.gradient()
}

/**
 * 设置页跨分类搜索纯逻辑（JVM 可单测）：
 * - 支持多关键词空格分词（全部命中才返回 true）；
 * - 内置车机高频同义词别名，忽略大小写；
 * - [SettingsWidget] 行内过滤与搜索空态共用同一套匹配口径。
 */
internal object SettingsSearch {
    fun expandAliases(rawWord: String): List<String> {
        val word = rawWord.trim()
        if (word.isEmpty()) return emptyList()
        return when {
            word == "回连" || word == "重连" -> listOf(word, "断线恢复", "自动回连", "自动连接")
            word.equals("wifi", ignoreCase = true) || word.equals("wi-fi", ignoreCase = true) ->
                listOf("Wi-Fi", "WiFi", "WLAN")
            word == "主题" || word == "深浅" || word == "暗黑" || word == "日夜" ->
                listOf(word, "深浅色", "外观", "深色", "浅色")
            word == "声音" || word == "音频" || word == "音量" ->
                listOf(word, "声音", "音量", "声道", "麦克风", "音频")
            word.equals("byd", ignoreCase = true) -> listOf("BYD", "比亚迪")
            word.equals("ap", ignoreCase = true) -> listOf("AP", "热点")
            word.equals("log", ignoreCase = true) -> listOf("log", "日志")
            word.equals("update", ignoreCase = true) -> listOf("update", "更新", "版本")
            else -> listOf(word)
        }
    }

    fun matches(query: String, vararg terms: String?): Boolean {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return true
        val words = trimmed.split(Regex("\\s+")).filter { it.isNotEmpty() }
        return words.all { word ->
            val aliases = expandAliases(word)
            terms.any { term ->
                term != null && aliases.any { alias -> term.contains(alias, ignoreCase = true) }
            }
        }
    }

    fun filterCatalog(
        query: String,
        items: List<SettingsItemSpec> = SettingsItemSpec.entries,
    ): List<SettingsItemSpec> {
        if (query.isBlank()) return items
        return items.filter { spec ->
            matches(query, *spec.searchTerms.toTypedArray())
        }
    }
}

/** 复用既有 [AppUpdater.state] 推导左栏「更新」红点与副标题文案（不新造检查逻辑）。 */
internal object SettingsUpdateIndicator {
    fun hasUpdateDot(includeUpdater: Boolean, state: UpdateState): Boolean =
        includeUpdater && (
            state is UpdateState.Available ||
                state is UpdateState.Downloading ||
                state is UpdateState.ReadyToInstall
            )

    fun railSubtitleRes(includeUpdater: Boolean, state: UpdateState): Int = when {
        !includeUpdater -> R.string.settings_cat_update_rail
        state is UpdateState.ReadyToInstall -> R.string.settings_cat_update_rail_ready
        state is UpdateState.Available || state is UpdateState.Downloading -> R.string.settings_cat_update_rail_new
        else -> R.string.settings_cat_update_rail
    }
}
