# CarO v15 UI 收尾验收

基线为批 3 的 `4229aaa`。以定稿原型的桥梁、六分类、深色终端和大 Logo 版本卡为准。

## 图标盘点

设置项沿用源码中的 `SettingsItemSpec` 标识，便于逐项定位。图标统一使用 24×24 画布、2.1 单位圆头圆角线。彩色徽标继续使用 Palette 渐变，线条比例从 52% 提到 56%。Dock 关闭态保留去饱和背景和语义色，移除了对整个徽标的二次降透明度。

入口按操作计数，例如有线和无线状态下的「重新进入投屏」是同一入口。导航箭头、状态提示和同一操作的不同布局会在全仓文本搜索中多次出现。设置摘要与搜索结果引用同一个目录项。动态扩展按 CarPlay 的功能 ID 选图标，旧列为原循环池按已知顺序的分配。未知扩展开关保留有文案的控件行。

```text
入口数量 109 图标数量 117
批 3 共用 {'CarChip': 2, 'Ethernet': 2, 'Eye': 2, 'EyeOff': 2, 'FullScreen': 2, 'Gear': 2, 'Globe': 2, 'Monitor': 2, 'Moon': 2, 'Plug': 5, 'Power': 2, 'Signal': 2, 'Sliders': 2, 'Speaker': 2, 'Sun': 2, 'UiScale': 2, 'Wifi': 5}
批 4 共用 {}

```

用 `git grep -n -o -E 'Glyphs\.[A-Za-z]+' <提交> -- app/src/main/kotlin/io/github/dongshull/caro/ui/` 分别提取两版引用，再按下表归并同一入口，对每个图标名计数。批 3 有 17 个图标名跨入口复用，批 4 为 0。全局提示符另可用同一命令核查原始出现次数。维护、日志和更新在批 3 已经分别用 Wrench、Document、UpdateArrow，表中同时标出更早的复用记录。

| 入口／设置项 | 批 3 图标 | 批 4 图标 | 曾共用 |
| --- | --- | --- | --- |
| 通用 | Gear | Gear | 是 |
| 连接 | Wifi | Wifi | 是 |
| 车辆 | Car | Car | 否 |
| 维护 | Wrench | Wrench | 是，批 3 前 |
| 日志 | Document | Document | 是，批 3 前 |
| 更新 | UpdateArrow | UpdateArrow | 是，批 3 前 |
| THEME_MODE | Moon | Appearance | 是 |
| FULL_SCREEN | FullScreen | ImmersiveScreen | 是 |
| UI_SCALE | UiScale | DisplayDensity | 是 |
| DYNAMIC_LAUNCHER_ICON | AppGrid | AppGrid | 否 |
| BOOT_MODE | Power | BootLaunch | 是 |
| BOOT_SILENT | QuietBoot | QuietBoot | 否 |
| BT_SILENT_AUTO_FULLSCREEN | ExpandFrame | ExpandFrame | 否 |
| BYD_AUTOSTART | ShieldCheck | ShieldCheck | 否 |
| BYD_ADB_REPAIR | BoltTool | BoltTool | 否 |
| OVERLAY_PERMISSION | Layers | Layers | 否 |
| INSTALL_UNKNOWN_PERMISSION | PackageBox | PackageBox | 否 |
| SYSTEM_AUTOSTART | Rocket | Rocket | 否 |
| AUDIO_ENABLED | Speaker | MediaRouting | 是 |
| AUDIO_CALL_VOL_MANAGE | VolumeWave | VolumeWave | 否 |
| AUDIO_MUSIC_BASELINE | MusicNote | MusicNote | 否 |
| AUDIO_CALL_BASELINE | PhoneCall | PhoneCall | 否 |
| AUDIO_MIC_ENABLED | Microphone | Microphone | 否 |
| AUDIO_DROP_BT_MUSIC | BluetoothOff | BluetoothOff | 否 |
| AUDIO_DROP_BT_CALL | PhoneOff | PhoneOff | 否 |
| AUDIO_DELAY | TimerClock | TimerClock | 否 |
| AUDIO_NAV_STREAM | NavArrow | NavArrow | 否 |
| AUDIO_NAV_GAIN | Equalizer | Equalizer | 否 |
| AUDIO_MEDIA_STREAM | Headphones | Headphones | 否 |
| PROTOCOL_MODE | ProtocolSwitch | ProtocolSwitch | 否 |
| CONNECT_ON_BLUETOOTH | Bluetooth | Bluetooth | 否 |
| PROJECTION_RECOVERY | AutoLink | AutoLink | 否 |
| WIRELESS_MODE | Hotspot | Hotspot | 否 |
| CAR_HOTSPOT_BAND | RadioWave | RadioWave | 否 |
| CAR_HOTSPOT_AUTO | HotspotAuto | HotspotAuto | 否 |
| SCAN_PAUSE | ScanPause | ScanPause | 否 |
| PROJECTION_WIFI_BAND | Signal | SignalThreshold | 是 |
| BLUETOOTH_ADDRESS | TagHex | TagHex | 否 |
| WIRED_ONLY | Plug | WiredMode | 是 |
| WIRED_MODE | CableRoute | CableRoute | 否 |
| MULTIDEVICE_ENABLE | MultiPhone | MultiPhone | 否 |
| MULTIDEVICE_TIMEOUT | Hourglass | Hourglass | 否 |
| MULTIDEVICE_PREFER_BT | StarCircle | StarCircle | 否 |
| MULTIDEVICE_AUTOLEARN | Bookmark | Bookmark | 否 |
| MULTIDEVICE_LIST | DeviceList | DeviceList | 否 |
| HEAD_UNIT_AUTH | KeyShield | KeyShield | 否 |
| BYD_CALL_POPUP | CallBlock | CallBlock | 否 |
| BYD_CLUSTER_SONG | Dashboard | Dashboard | 否 |
| BYD_AMAP_YIELD | MapPin | MapPin | 否 |
| BYD_AMAP_RESTORE | MapReturn | MapReturn | 否 |
| BYD_AMAP_MANUAL_RESTORE | UndoArrow | UndoArrow | 否 |
| MEDIA_KEYS_MUSIC | Wheel | Wheel | 否 |
| MEDIA_KEYS_VOICE | VoiceSpark | VoiceSpark | 否 |
| MEDIA_KEYS_VOICE_PRESET | GestureTap | GestureTap | 否 |
| MEDIA_KEYS_BLOCK_CAR_VOICE | MicOff | MicOff | 否 |
| MEDIA_KEYS_CALL | PhoneRing | PhoneRing | 否 |
| WHEEL_ACCESSIBILITY_SERVICE | Accessibility | Accessibility | 否 |
| WHEEL_KEY_MAPPING | Keypad | Keypad | 否 |
| PERFORMANCE_TIER | QualityPrism | QualityPrism | 否 |
| VIDEO_FPS | FrameRate | FrameRate | 否 |
| DIAG_REPORT_TOGGLE | ShieldReport | ShieldReport | 否 |
| DIAG_REPORT_NOW | UploadCloud | UploadCloud | 否 |
| DIAG_EXPORT_LOG | ExportBox | ExportBox | 否 |
| DIAG_OPEN_FILES | FolderOpen | FolderOpen | 否 |
| DIAG_LAST_BOOT | HistoryLog | HistoryLog | 否 |
| DIAG_AAC_FALLBACK | AudioCodec | AudioCodec | 否 |
| ADB_AUTH | Terminal | AdbConsole | 否 |
| ADB_SENTINEL | Radar | Radar | 否 |
| RESTORE_WIFI_TOOL | WifiRestore | WifiRestore | 否 |
| RESTORE_WIFI_ON_EXIT | Ethernet | WiredNetworkSetup | 是 |
| EXTENSION_DEFAULT_PROTOCOL | CarLink | CarLink | 否 |
| EXTENSION_RUNTIME_SWITCH | Puzzle | Puzzle | 否 |
| EXTENSION_CONNECTION_MODE | Sliders | VehicleTuning | 是 |
| CREDITS_ABOUT | Heart | Heart | 否 |
| LIVE_LOGS_PAGE | LiveLog | LiveLog | 否 |
| VERSION_UPDATE_PAGE | DownloadTray | DownloadTray | 否 |
| 首页设置 | Gear | SettingsMenu | 是 |
| Dock 全屏 | FullScreen | FullScreen | 是 |
| Dock 投屏声音 | Speaker/SpeakerOff | Speaker/SpeakerOff | 是 |
| Dock 界面缩放 | UiScale | UiScale | 是 |
| Dock 电源 | Power | Power | 是 |
| 车机信息 | CarChip | CarChip | 是 |
| 更多设置 | Sliders | Sliders | 是 |
| 首页多手机 | Phone | Phone | 否 |
| 深浅色快捷切换 | Sun/Moon | Sun/Moon | 是 |
| 重新进入投屏 | Monitor | Monitor | 是 |
| HiCar 开始无线连接 | Wifi | StartWireless | 是 |
| 扩展开始无线连接 | Wifi | JoinWireless | 是 |
| 扩展开始有线连接 | Plug | StartCable | 是 |
| 使用有线备选 | Plug | SwitchToCable | 是 |
| 已插线启动 | Plug | WiredReady | 是 |
| 等待插线入口 | Plug | WiredWaiting | 是 |
| 设置搜索 | Search | Search | 否 |
| 清空搜索 | Close | Close | 否 |
| 设置返回 | Back | Back | 否 |
| 终端脱敏 | Eye/EyeOff | Eye/EyeOff | 是 |
| 终端暂停／继续 | Pause/Play | Pause/Play | 否 |
| 终端清空 | Trash | Trash | 否 |
| 热点密码可见性 | Eye/EyeOff | PasswordVisible/PasswordHidden | 是 |
| 扫码网络提示 | Wifi | ScanNetwork | 是 |
| 主机网络徽标 | Wifi/Ethernet/Signal/Globe | NetworkWifi/Ethernet/Signal/Globe | 是 |
| CarPlay 平滑渲染节拍 | Globe | VideoCadence | 是 |
| CarPlay 无线断线自动重连 | CarChip | ReconnectRadio | 是 |
| CarPlay HEVC 画面编码 | Compass | VideoCodec | 否 |
| CarPlay 导航播报压低原车音频 | Tune | NavigationDucking | 否 |
| CarPlay 车机 GPS 转发 | Sun | GpsForwarding | 是 |
| CarPlay 原厂通话通道 | Monitor | CallAudioRoute | 是 |
| CarPlay 声明自动深浅色 | Check | AutomaticAppearance | 否 |
| CarPlay 导航投射 HUD | Alert | NavigationHud | 否 |

## 全局抛光

- 首页四种 Dock 磁贴共用渐变徽标样式，增加小尺寸线条占比，改善关闭态可读性。首页设置、连接启动和有线动作分别使用专属图形。
- 桥梁的光流、呼吸圈、塔灯和站点动画在 Canvas 绘制阶段读取相位。空闲或低性能档不创建循环时钟，低性能档保留静态告警提示。自动化测试覆盖层未改，帧开销结论来自状态读取位置和转场条件，未做真机帧率量测。
- 844×390 首轮截图发现 Dock 被挤出首屏。超矮宽屏为 2×2 磁贴和车机信息行预留空间，主卡按剩余高度测量，常规状态将辅助信息与操作并排。超矮屏扫码态将停止按钮放到桥旁，三步说明与六位码在二维码旁水平展开。
- 设置六分类继续使用现有分组、开关和分段选择。搜索框的图标、占位文案提高对比度，搜索和清除图标随 UiScale 调整。日志的状态切换、清空和脱敏动作与热点密码可见性区分。
- 主题外硬编码检查命令如下。批 3 匹配 27 行，其中 26 行为桥梁内的设备绘制圆角，1 行为矢量黑色底色。本批后匹配 0 行。设备绘制圆角保留原型坐标单位并纳入主题令牌，基础 Palette 色值与 XML Logo/桌面组件资源承载自身的颜色定义。

```sh
git grep -nE 'CornerRadius\([0-9]|RoundedCornerShape\([0-9]|Color\((0[xX]|[0-9])|Color\.(Black|White|Red|Green)' HEAD -- 'app/src/main/kotlin/io/github/dongshull/caro/ui/*.kt' ':!**/Theme.kt'
```

## 清理

- 单独提交移除了旧 `WirelessScanContent`、`WirelessStatusBody` 和私有链上的正文帮助函数 `BodyText`，现行 `BridgeScanOverlay`、`QrPinLayout` 和连接码渲染继续由首页使用。
- 移除了无入口的旧 `VersionUpdateCard`、`VersionUpdateDialog`、`VersionKeyValue`、`OfflineVersionCard`、旧卡状态映射，以及失去调用的 `Compass` 和 `Tune`。设置页沿用 `VersionUpdatePage`，其版本检查、下载与安装入口保留。
- 先用 `git grep -n -w` 查每个组件符号、相关资源和测试，再核查私有调用链。没有删除或弱化测试。 `IdleConnectionGlyph.kt` 已由批 2 的 `15c6586` 删除。
- `CockpitLinkTotem.kt` 由 `ProjectionScreen` 的首帧和恢复等状态浮层调用，保留。XML 资源扫描检查了 Kotlin/Java 的 `R.type.name` 和 XML 的 `@type/name`，15 种 drawable 名和 10 个颜色名均能找到引用，保留。
- 删除 23 个已确认随旧调用链失去引用的字符串。全仓静态扫描还发现 178 个无直接引用的历史字符串候选，如 `home_card_badge_auto_off`、`home_tile_clarity`、`settings_log_actions`、`settings_update_summary`。这些未在本批逐个追溯来源，保留待定。

- `settings_update_tab`
- `update_action_close`
- `update_action_download`
- `update_badge_checking`
- `update_badge_downloading`
- `update_badge_failed`
- `update_badge_idle`
- `update_badge_latest`
- `update_badge_offline_build`
- `update_card_version`
- `update_dialog_changelog_title`
- `update_dialog_current`
- `update_dialog_latest`
- `update_dialog_title`
- `update_sub_available`
- `update_sub_checking`
- `update_sub_downloading_direct`
- `update_sub_downloading_gitee`
- `update_sub_downloading_proxy`
- `update_sub_failed`
- `update_sub_idle`
- `update_sub_latest`
- `update_sub_ready`

## 源码改动行数

| 文件 | 增加 | 删除 |
| --- | ---: | ---: |
| BridgeHero.kt | 57 | 90 |
| ExtensionsSettingsSection.kt | 19 | 14 |
| Glyphs.kt | 33 | 18 |
| HardwareInfoCard.kt | 1 | 1 |
| HomeCockpitCards.kt | 54 | 6 |
| HomeControlDock.kt | 4 | 5 |
| HomeScreen.kt | 5 | 4 |
| HostNetworkBadge.kt | 1 | 1 |
| SettingsCatalog.kt | 10 | 10 |
| SettingsScreen.kt | 5 | 5 |
| Theme.kt | 20 | 1 |
| VersionUpdateCard.kt | 0 | 707 |
| WirelessScreen.kt | 28 | 91 |
| WirelessSettingsSection.kt | 1 | 1 |
| strings_ui.xml | 0 | 23 |

## 构建与单测

同一 Android SDK 下执行 `./gradlew :app:assembleDebug :app:testDebugUnitTest`。批 3 由独立检出实跑，批 4 在本工作区实跑。计数汇总自 `app/build/test-results/testDebugUnitTest/TEST-*.xml`。

| 版本 | assembleDebug | 测试套件 | 通过 | 失败 | 错误 | 跳过 |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| 批 3 4229aaa | 通过 | 72 | 464 | 0 | 0 | 0 |
| 批 4 a2ededb | 通过 | 72 | 464 | 0 | 0 | 0 |

## 提交

- `d7d4fea` 重绘入口线性图标并按功能区分设置与首页
- `409ba1b` 抛光桥梁动画、图标对比度与设置搜索框
- `c0ffe77` 清理无引用旧扫码与更新组件及资源
- `09c606e` 接通矢量图标的主题底色令牌
- `2f43d2d` 修复超矮横屏扫码态控制坞被挤出首屏
- `a2ededb` 压紧超矮屏扫码面板并保留六位连接码

## 模拟器截图

Android 36 模拟器通过现有 Debug 预览入口产生图像，分辨率为 PNG 原始像素。连接状态、二维码和更新版本均为预览数据。

| 分辨率 | 页面 | 文件 |
| --- | --- | --- |
| 1280×720 | 首页空闲 | [polish_idle.png](../ui-screenshots/polish_idle.png) |
| 1280×720 | 首页等待扫码 | [polish_scan.png](../ui-screenshots/polish_scan.png) |
| 1280×720 | 首页连接中 | [polish_connecting.png](../ui-screenshots/polish_connecting.png) |
| 1280×720 | 首页投屏中 | [polish_projecting.png](../ui-screenshots/polish_projecting.png) |
| 1280×720 | 设置通用 | [polish_settings_common.png](../ui-screenshots/polish_settings_common.png) |
| 1280×720 | 设置连接 | [polish_settings_connection.png](../ui-screenshots/polish_settings_connection.png) |
| 1280×720 | 设置车辆 | [polish_settings_vehicle.png](../ui-screenshots/polish_settings_vehicle.png) |
| 1280×720 | 设置维护 | [polish_settings_maintenance.png](../ui-screenshots/polish_settings_maintenance.png) |
| 1280×720 | 设置日志 | [polish_settings_logs.png](../ui-screenshots/polish_settings_logs.png) |
| 1280×720 | 设置更新 | [polish_settings_update.png](../ui-screenshots/polish_settings_update.png) |
| 1024×600 | 首页等待扫码，深色 | [polish_1024x600_scan.png](../ui-screenshots/polish_1024x600_scan.png) |
| 1920×1200 | 首页投屏中，浅色 | [polish_1920x1200_projecting.png](../ui-screenshots/polish_1920x1200_projecting.png) |
| 844×390 | 首页等待扫码，浅色 | [polish_844x390_scan.png](../ui-screenshots/polish_844x390_scan.png) |

1280×720 另临时采集了准备、断开、恢复、等待插线、USB 授权、手机确认、有线配对、有线投屏、USB 调试警告及重插警告十态，检查了桥面、状态文案、提示环与动作区。设置截图检查了分类选中状态、可见行的图标、开关、分段、终端、版本卡及车辆／更新权限横幅。较长分类的右栏继续独立滚动。1024×600 扫码与 1920×1200 投屏检查了底栏和主按钮。

## 验证范围与待定

- 户外亮度、实车低性能档帧耗、系统 USB 授权弹窗和真实手机扫码成功率未量测。系统权限弹窗由系统负责绘制，这次检查了应用内提示与文字和按钮排布。
- 1280×720 的六分类出图使用了深色，浅色抽样覆盖两个首页分辨率。语言、字体放大及全部设置折叠项的组合未穷举。
- 主题色令牌和既有矢量图标中的语义轮廓继续复用。仅改变共用或需区分的路径和全套笔画，未逐一路径替换已符合原型的轮廓。

844×390 复拍使用最终 APK，二维码、三条说明、六位码、停止搜索、四块磁贴和车机信息行均在首屏内。其余归档画面采自调整超矮屏布局前的 APK，超矮屏专用布局分支未在这些画面触发。
