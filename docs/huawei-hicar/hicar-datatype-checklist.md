# HiCar DATA TYPE 全清单与 CarO 一对一修法（给 agy）

日期：2026-12-15。依据：华为官方 developer.huawei.com《数据交互-HiCar App与车机间接口》DATA TYPE 表（36 项）、《应用元数据》开发步骤、《行驶状态》《音频元数据》《语音状态》《深浅模式》《场景元数据》《前台应用》《车机视频流解码能力》接口页。CarO 现状核本地克隆 main `9a4f1e4a` + byd-fix 分支实车日志（506 NoSuchMethodException、507/515 无推送）。

## 先说清三件错位（根因）

1. **507 不是歌名**。官方：507 = `DATA_TYPE_CAR_STATE` 低油低电低压状态（车机→手机）。歌名是 **515 音频元数据**。CarO 代码把媒体元数据 type 写死 507（`DmsdpSession.kt` companion `TYPE_MEDIA_METADATA = 507`），且 `BydClusterSongController.onMetadata` 注释写「type 507」——等一辈子等不到。
2. **515 不会自己来，必须先发 514 请求**。官方流程：车机 `sendCarData(dataType=514)` 查询/请求可开放元数据类型 → HiCar App 立即回 514 响应（可开放类型+开放状态）→ 满足条件（通话类需用户弹框授权）后手机才开始推 515/516/517/530/531。CarO 从未发 514，所以手机不推 515，仪表无数据源。这就是「没推过来拿什么推仪表」的答案：先声明请求，数据才来。
3. **515 解析器其实已写好，只差 type 号和状态映射**。`parseMediaMetadata` 已按官方 515 格式解析 `MediaData.Name/Artist/Status`，但：type 写 507 应改 515；Status 映射错——官方 0 无任务/1 停止/2 暂停/3 播放/6 缓冲，代码把 1 当播放（`statusPrim.intOrNull == 1 || == 3`），应只认 3（6 缓冲按播放或暂停需定，见下）；收到后没回 `MediaDataResp.RespCode=100000`（官方必选响应）。

## 通道与声明方式（CarO 自写 DMSDP 对应关系）

- 官方 SDK：车机发 `HiCarAdapter::sendCarData(dataType, byte[])`，收 `CarListener::onDataReceive(deviceId, dataType, data)`，JSON 报文按 Data Type 区分。
- CarO 等价物：加密控制通道设备记录 **module 1 / type=DATA TYPE**，JSON UTF-8。已有先例：501 `sendDayNightMode`（`{"dayNightMode":"day"|"night"}`）、type 2 语音唤醒。发送走 `sendRecord(1, type, payload)`；接收在 `DmsdpSession.onDeviceRecord` 分发，未认的落 `UnhandledDeviceData`（上层 `ReceiverSession.kt:704` 处理）——**探针期先把 Unhandled 的 module/type/前 200 字节打日志**，514/515/531 等消息以已核实的字段定义为准，不许编造字段。
- 「声明」分两类：①初始化固定信息（非 JSON，如深浅模式支持位 `dayNightInfo`、品牌、驾驶位置）在 SDK 初始化时上报，CarO 对应连接协商/设备信息报文，修改前先核对现有协议字段；②JSON 请求类（514 元数据能力、500 车控能力询问、535 isSupport）连接后按需发/回。

## 全表（方向：车→手 / 手→车；CarO 现状：✅已接 ⚠️半接 ❌未接 🚫不做）

| Type | 名称 | 方向 | 关键字段（官方） | 声明/触发 | CarO 现状 | 缺什么 |
|---|---|---|---|---|---|---|
| 2 | HOTWORD 语音唤醒 | 车→手 | wakeType/intent 等 | 按键触发 | ✅ sendVoiceWakeup | 单击小迪/双击小艺逻辑（用户已定） |
| 500 | VEHICLE_CONTROL 空调车窗 | 手→车+回 | VehicleControlCapability/Resp、respCode success/fail | 手机询问能力，车机回支持项 | ❌ | 暂缓；要做先回能力不支持，别假装 |
| 501 | DAY_NIGHT_MODE 深浅 | 车→手 | dayNightMode: day/night | 初始化声明支持位+变化上报 | ✅ sendDayNightMode 有线无线均接 | 核初始化支持位是否已报（517 导航元数据依赖它） |
| 502 | BRAND_ICON_DATA 品牌 | 初始化 | 品牌名/图标 | 初始化固定信息 | ⚠️ 未核 | 核对协商字段，不单独做 |
| 503 | NAV_FOCUS 导航焦点 | 手→车 | 导航焦点变化 | 手机通知 | ❌ 落 Unhandled | 探针日志先看有没有来；可用于投屏停高德判断 |
| 504 | CALL_STATE_FOCUS 通话状态 | 手→车 | callState 0挂断/1来电/2通话中 | 手机通知 | ✅ PhoneStateMessages 解析 | — |
| 505 | VOICE_STATE 语音状态 | 手→车 | voiceState 0空闲/1唤醒 | 手机通知 | ✅ 已解析 | 用于单击/双击去重：双击后 505=1 时拦小迪 |
| 506 | DRIVING_MODE 行驶状态 | 车→手+ack | drivingMode -1不支持/0行车/1停车；ack errorCode=100000 | 连接后主动上报+变化更新；无 ack 1秒重发3次 | ⚠️ byd-fix 已加发送+手动测试，但档位反射 NoSuchMethodException 跳过未发 | 修档位方法名（实机确认 getGearboxAutoModeType/isParking 真名）；ack 接收分发；重发逻辑验 |
| 507 | CAR_STATE 低油低电 | 车→手 | 低油/低电/低压状态 | 车机上报 | ❌ 且被误用为歌名 | 先把歌名改 515；507 本体暂缓（电车低电可后做） |
| 508 | SERVICE_CHANNEL 车服务通道 | 双向 | — | — | ❌ | 不做 |
| 509 | KEYCODE 物理快捷键 | 车→手 | 键码 | 按键触发 | ⚠️ 走 UIBC 通用按键包，非 509 | 方向盘已通，不动；模式键靠映射学习 |
| 510 | SENSOR_DATA 传感器 | 车→手 | 车速等传感器 | 车机上报 | ❌ | 暂缓 |
| 511 | NET_SERVICE 共享上网 | 双向 | — | — | ❌ | 不做 |
| **514** | **META_DATA_ABILITY 元数据能力** | **车请求→手响应** | 请求报文/响应报文（本地摘录缺少 JSON 示例，字段未逐字核对） | **连接后车机主动发请求，这是 515/516/517/530/531 的总开关** | ❌ **从未发** | **P0：连接加密就绪后发 514 请求；514 响应落分发打日志；按官方示例或兼容性测试核实字段，不许编** |
| **515** | **MEDIA_META_DATA 音频元数据** | **手→车+回 RespCode** | MediaData{Name,Artist,TotalTime,ElapsedTime,AlbumName,AlbumArtIcon/URL,Status 0/1/2/3/6,AppName,AppPackage,Lyric(HarmonyOS6)}；回 MediaDataResp{RespCode 100000/100001}；播放中每1s推 ElapsedTime | 先 514 请求+开放状态确认；播放状态变化时推 | ⚠️ 解析器现成但 type 写 507、Status 映射错、无 RespCode 回复、无 514 前置 | **P0：type 507→515；Status 只认 3=播放（6 缓冲定为播放中不断卡）；回 RespCode；接 BydClusterSongController 推仪表；1s 进度报文只更新进度不刷仪表** |
| 516 | CALL_META_DATA 通话元数据 | 手→车+回 RespCode | CallData{ContactName,RemoteNumber,Direction 1拨出/2接入,Status,CallStartTimestamp,CallID,CallApp,NumberMarktype,ReleaseCause} | 514 请求后，531 弹框用户授权后才推 | ❌ | P2；来电浮窗屏蔽可用，先 514+531 通了再说 |
| 517 | NAV_META_DATA 导航元数据 | 手→车 | 路名/转向箭头，type create/update(1s)/remove | 514 请求；依赖 501 深浅支持声明；仅花瓣/百度地图 HarmonyOS5.1+ | ❌ | P2；仪表转向卡数据源，先核手机地图支持 |
| 518 | USERACTIVEDISCONNECT 主动断开 | 手→车 | 断开通知 | 手机通知 | ❌ 落 Unhandled | P1 小：收到记日志+走正常断开，别当异常 |
| 519 | VOICE_PROMPT 语音提示音 | 手→车 | 播报通知 | 手机通知 | ❌ | 暂缓 |
| 521 | OPERATE_SCREEN 息屏亮屏 | 手→车 | — | 手机通知 | ❌ | 不做 |
| 522 | TAKE_PICTURE 摄像头拍照 | 手→车 | — | 手机请求 | 🚫 | 不做（全景已按用户要求弃） |
| 528/529 | AA_APPS 融合桌面应用 | 双向 | 应用列表/操作 | 融合桌面形态 | ❌ | 不做（CarO 是投屏形态非融合桌面） |
| 530 | SCENE_META_DATA 场景元数据 | 手→车+回 RespCode | ScenceData{Type 1日历/2天气/3情景,Status 0更新/1移除,Id,Title,MainText,SubText,BtnText}；回 ScenceDataResp{RespCode,CardClick,Id,Type} | 先 514 请求 | ❌ | P2；天气/日历上车机首页可做，先 514 |
| 531 | MESSAGE_META_DATA 消息元数据 | 手→车+回 RespCode | 弹框/低电量(≤10%/5%各一次)/过热；**含元数据授权弹框** | 先 514；融合桌面需车机自绘授权弹框，智慧桌面手机弹 | ❌ | **P1：至少收下打日志+回 RespCode；授权弹框不处理则 516 等隐私类永远不推** |
| 532 | SCREEN_CAST_AUTHORIZED 前后台切换 | 手→车+回 | Background 字段；回 ProjectActionResp{RespCode} | 融合桌面 | ❌ | 不做 |
| 533 | FOREGROUND_APP 前台娱乐应用 | 手→车+回 RespCode | status 1/0、appType 固定 video、appName 包名；回 RespCode 100000/-100000 | 手机通知 | ❌ 落 Unhandled | P1 小：收下回 RespCode+日志；视频前台可调音频缓存 |
| 535 | CODEC_ABILITY 解码能力 | 手 isSupport→车；车 isBlocking→手机 | isSupport bool；isBlocking bool（阻塞降帧/恢复） | 手机先告知支持，车机阻塞时上报 | ❌ | P1：播放卡顿正相关（输入12fps丢91帧已记清单）；先收 isSupport 打日志，阻塞上报等卡顿定夺 |
| 537 | FOREGROUND_APP_CHANGE_DATA | 手→车 | 前台应用变化 | 手机通知，HarmonyOS4.0+ | ❌ | 暂缓，533 先行 |
| 555 | MEDIA_CONTROL 媒体控制 | 车→手（方向待核实） | 字段定义待核实 | HarmonyOS4.0+ | ❌ 现走 UIBC 按键包且已通 | 不动现有切歌链；字段核实前不许编 |
| 556 | MEDIA_PLAYBACK_STATE 播放状态查询 | 车查询→手响应（方向待核实） | 字段定义待核实 | HarmonyOS4.0+ | ❌ | 同上，515 通了基本够用 |

注：560/570 官方表里不存在（表到 556 为止，522 后 528 起，537 后跳 555）。用户口头说的 560/570 无此 type，不要加。

版本门槛：514/515 需 HiCar App 13.2.0.390+ / HarmonyOS 2.0+；但官方元数据支持表：HarmonyOS 3.X/4.X 音频支持、**5.0 全不支持、5.1 音频不支持**、6.0+ 支持。用户手机系统版本须先确认——若 5.0/5.1，515 官方就不推，仪表歌名只能走别的源（如蓝牙 AVRCP/MediaSession），别白等。

## 一对一修法（agy 照此顺序，一项一提交，集中编译）

1. **探针日志**：`onDeviceRecord` 未认分支 + `ReceiverSession` Unhandled 处，统一打 `module/type/长度/前200字节`（脱敏：516 号码类只打长度）。验收：实车连接+放歌+切歌，日志能看到手机实际推了哪些 type。
2. **515 改号**：`TYPE_MEDIA_METADATA 507→515`；`BydClusterSongController` 注释同步；Status 映射改 3=播放、6=播放中（缓冲不断卡）、其余非播放；解析成功回 `{"MediaDataResp":{"RespCode":100000}}`（结构待对照官方字段表与兼容性测试结果核实）；ElapsedTime-only 报文不触发仪表刷新。验收：单测覆盖官方字段样例。
3. **514 请求**：控制通道加密就绪（有线+无线两路）后发 module1/type514 请求报文。**本地摘录缺少请求 JSON 示例。先查阅官方《元数据能力》API 原文，确认结构后再实现，禁止编造字段**；514 响应分发打日志存开放状态。验收：实车日志见 514 响应，之后放歌见 515 到达。
4. **506 档位源**：实机 adb 确认 BYDAutoGearboxDevice 真实方法名/签名（已坐实值 P=1/R=2/N=3/D=4、isParking），改反射调用；连接先发一次、变化再发、无 ack（errorCode=100000）1 秒重发 3 次；手动测试按钮保留。验收：D 档带 P 图标不可点、P 档可点，日志见 ack。
5. **531/533 收下回 RespCode**：分发加两 type，解析打日志（531 授权弹框类先只记录不自绘，等 514 响应形态确认），回 RespCode=100000。验收：日志见报文、无 Unhandled 刷屏。
6. **518 主动断开**：收到记日志走正常断开流程。验收：手机主动断开不报异常。
7. **535 isSupport**：收下打日志存状态；isBlocking 上报先不接（等播放卡顿用户定夺）。验收：日志见 isSupport 值。
8. 暂缓不做：500/508/511/521/522/528/529/532/537/555/556 及 516/517/530（514 通后再排）。

每项验收都以实车日志+用户可见结果为准（歌名上仪表、P 图标放行），单测绿不算通。
