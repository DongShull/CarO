package org.caro.receiver.protocolhost

import org.caro.receiver.core.dmsdp.ModemProbe
import android.content.Context
import android.content.SharedPreferences
import org.caro.receiver.platform.log.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 华为 HiCar 官方 DATA TYPE 全接口规范与实时状态注册表（按官方接口表逐项对照）：
 * 1) 写清每一项是什么、官方字段/值代表什么、车机原始值如何翻译为 HiCar 值（或反向映射）；
 * 2) 车机拿不到或手机未开放的状态，逐项明示「拿不到什么」「导致什么功能不能用」，绝不编造、绝不假装支持；
 * 3) 一旦车机/手机运行时提供该状态，自动切换为「可用」并生效，无需改代码重装；
 * 4) 所有状态更新写原始诊断日志，脱敏统一由诊断页「眼睛」开关控制。
 */
object ProtocolCapabilityRegistry {
    private const val TAG = "CarO-HiCarCaps"

    enum class Availability(val label: String) {
        AVAILABLE("可用"),
        WAITING("待数据/待连接"),
        MISSING_VEHICLE_SIGNAL("车机未提供"),
        MISSING_BACKEND("缺后台"),
        PHONE_NOT_OPENED("手机未开放"),
        RESERVED("预留"),
        UNSUPPORTED_BY_POLICY("形态不支持"),
    }

    data class Entry(
        val type: Int,
        val codeName: String,
        val title: String,
        val direction: String,
        val whatIsIt: String,
        val valueMeaning: String,
        val translationRule: String,
        val state: Availability,
        val missingSignal: String,
        val impact: String,
        val plugged: Boolean = true,
        val stepRaw: String = "暂无（等待车机/手机原始输入）",
        val stepTranslated: String = "暂无（等待翻译）",
        val stepSend: String = "未发送",
        val stepAck: String = "暂无 ACK/应答",
        val lastEvidence: String = "暂无运行记录",
        val updatedAt: String = "",
    )

    private val defaultEntries: List<Entry> = listOf(
        Entry(
            type = 2,
            codeName = "DATA_TYPE_HOTWORD",
            title = "语音唤醒（小艺）",
            direction = "车→手",
            whatIsIt = "通过加密控制通道主动唤醒或结束手机端华为小艺语音助手。",
            valueMeaning = "frontEndInfo.wakeType=\"buttonPress\"，intent=\"startVoiceRecognize\"（开始唤醒）或 \"stopVoiceRecognize\"（停止）。",
            translationRule = "方向盘语音键（比亚迪 304/312/327/328 或标准 231/219）双击窗口(380ms)命中 → 吞键拦小迪 → 发送 module=1/type=2 唤醒小艺；单击超时 → 放行小迪。",
            state = Availability.WAITING,
            missingSignal = "需已连接 HiCar 且在「按键」页开启语音键",
            impact = "未连接或未开语音键开关时无法由方向盘唤醒小艺；连接后自动可用",
        ),
        Entry(
            type = 500,
            codeName = "VEHICLE_CONTROL",
            title = "本地语音车控（空调/车窗/天窗/音量）",
            direction = "手→车+回",
            whatIsIt = "手机 HiCar 询问车机支持哪些车控能力，用于小艺语音控制原车空调、车窗、天窗和音量。",
            valueMeaning = "手机发 VehicleControlCapability；车机回 VehicleControlCapabilityResp（volume/airConditioner/skyLight/vehicleWindow 各字段 support=\"true\"|\"false\"）。",
            translationRule = "车机未开放安全车控写入权限 → CarO 明确回复全部项 support=\"false\"，绝不假装支持。",
            state = Availability.MISSING_VEHICLE_SIGNAL,
            missingSignal = "车机未开放空调/车窗/天窗/音量写入控制权限与官方车控契约",
            impact = "小艺语音无法控制原车空调、车窗和天窗；若未来车机提供官方车控能力可自动接管",
        ),
        Entry(
            type = 501,
            codeName = "DAY_NIGHT_MODE",
            title = "深浅模式（昼夜同步）",
            direction = "车→手",
            whatIsIt = "向手机同步车机当前日间/夜间主题，使 HiCar 导航与桌面随车机自动切换深浅色。",
            valueMeaning = "握手 InitialConfig：DAY_NIGHT_MODE=\"day\"|\"night\"|\"pending\"|\"notsupport\"；运行时变化：{\"dayNightMode\":\"day\"|\"night\"}。",
            translationRule = "CarO 当前主题 Palette.dark：false → \"day\"，true → \"night\"。501 插通时握手声明当前深浅态并变更去重上报（重插立即同步）；501 拔出时握手声明 \"notsupport\" 并阻断上报。",
            state = Availability.WAITING,
            missingSignal = "连接就绪后自动生效（握手声明 DAY_NIGHT_MODE + 运行时变化同步）",
            impact = "HiCar 导航与桌面随车机自动切换深浅色，同时满足 517 导航元数据前置声明",
        ),
        Entry(
            type = 502,
            codeName = "BRAND_ICON_DATA",
            title = "车机品牌与图标",
            direction = "手请求→车回PNG",
            whatIsIt = "连接成功后手机发 {\"brandIconData\":\"PNG\"} 请求车机品牌图标（点击图标可回原车桌面），品牌名称在初始化设备信息上报。",
            valueMeaning = "手→车：{\"brandIconData\":\"PNG\"}；车→手：sendBrandIconPng(pngBytes) 直接回复原始 PNG 二进制字节（非 JSON，须含 8 字节 PNG 魔数）。实车验证：手机 DMSDP 控制通道单帧超 ~2 KB 会失效并阻塞 506 ACK，故 CarO 统一限制为 ≤ 1,380 B 方形 8-bit 索引色 PNG（内置 6 套 1,020～1,344 B）；品牌名随握手 CAR_BRAND 下发（UTF-8 ≤ 64 B，拔出时发 \"notsupport\"）。",
            translationRule = "图标优先级：用户自定义（source=user）> 内置预设（source=preset，含 CarO 默认及比亚迪王朝/海洋/方程豹/腾势/仰望 5 套 ≤1.35 KB 索引色 PNG）> CarO 默认（source=default）；品牌名随握手 CAR_BRAND，默认 CarO，自定义后优先（source=user），支持一键恢复默认。",
            state = Availability.WAITING,
            missingSignal = "待手机连接后下发 {\"brandIconData\":\"PNG\"} 请求",
            impact = "HiCar 桌面展示品牌图标与品牌名，点击图标返回原车桌面且保持后台不断连",
        ),
        Entry(
            type = 503,
            codeName = "NAV_FOCUS",
            title = "导航焦点变化",
            direction = "双向协商",
            whatIsIt = "车机与手机协商导航互斥策略（navFocusPolicy），并在开始/结束导航时同步焦点状态。",
            valueMeaning = "策略协商：{\"navFocusPolicy\":1|2}（1=与投屏+手机均互斥，2=仅与投屏导航互斥允许手机导航共存）；焦点状态：{\"navFocus\":\"HICAR\"|\"HICAR_STOP\"|\"NATIVE\"|\"NATIVE_STOP\"}。",
            translationRule = "加密控制通道就绪后主动发送 {\"navFocusPolicy\":2}；收到手机 HICAR/HICAR_STOP 记录并联动高德停/恢复。车机端主动上报 NATIVE 导航焦点未接线（无原车导航焦点探针）。",
            state = Availability.WAITING,
            missingSignal = "待连接建立并完成 503 policy 协商",
            impact = "未收到 503 时仍按投屏连接状态自动停用/恢复原车高德",
        ),
        Entry(
            type = 504,
            codeName = "CALL_STATE_FOCUS",
            title = "通话状态焦点",
            direction = "双向（当前仅接手→车）",
            whatIsIt = "手机来电、接通、微信/VoIP 通话、挂断时通知车机，车机亦可上报 isCallAvailable，联动通话音频模式、麦克风路由与回声抑制。",
            valueMeaning = "手→车 callState：0=空闲/挂断，1=来电响铃，2=通话中，3=微信/VoIP通话中(鸿蒙4.x及以下)；车→手：{\"isCallAvailable\":true|false}。",
            translationRule = "手→车已接入：PhoneStateMessages 实时解析 callState(0/1/2/3) → 切换 MODE_IN_COMMUNICATION + 扬声器参考路由 + 下行感知回声抑制。车→手 sendCallAvailable 接口保留、数据源未接、该方向功能不可用（原因：车机未提供原车蓝牙通话占用状态探测源，绝不编造）。",
            state = Availability.WAITING,
            missingSignal = "手→车待手机来电/通话推送 504；车→手 sendCallAvailable 缺原车蓝牙通话占用数据源（接口保留、功能不可用）",
            impact = "手→车来电/通话/微信语音自动生效；车→手无法主动向手机上报原车蓝牙通话占用（isCallAvailable 不可用）",
        ),
        Entry(
            type = 505,
            codeName = "VOICE_STATE",
            title = "语音助手状态",
            direction = "手→车",
            whatIsIt = "手机小艺开始聆听/播报或结束时通知车机，用于音频焦点切换、AEC 通话模式联动与语音键去重。",
            valueMeaning = "{\"voiceState\":0|1}（0=IDLE 空闲，1=WAKEUP 唤醒在用）。",
            translationRule = "PhoneStateMessages 解析 voiceState → 联动进入/退出 MODE_IN_COMMUNICATION、开启下行感知回声抑制并协调音频焦点。",
            state = Availability.WAITING,
            missingSignal = "待小艺唤醒/结束时推送 505",
            impact = "无语音活动时待命；唤醒小艺时自动生效",
        ),
        Entry(
            type = 506,
            codeName = "DRIVING_MODE",
            title = "行驶/停车状态",
            direction = "车→手+ACK",
            whatIsIt = "向手机上报车辆当前处于停车(P档)还是行车状态，供 HiCar 决定是否锁定行车禁用类（带 P 标记）应用图标。",
            valueMeaning = "握手 InitialConfig：isOnlyParkAllow=\"1\"(仅停车可用娱乐应用，行车置灰禁点) / \"0\"(始终可用)；车→手 506：{\"drivingMode\":-1|0|1}（-1=不支持，0=行车，1=停车）；手→车 ACK：{\"errorCode\":100000}。",
            translationRule = "506 插通时握手声明 isOnlyParkAllow=\"1\"，实时读原车档位服务：1(P档)→1(停车)，2(R)/3(N)/4(D)→0(行车)；506 拔出时握手声明 isOnlyParkAllow=\"0\"，若在行车态中途拔出先发 drivingMode=-1 释放限制再切断。",
            state = Availability.WAITING,
            missingSignal = "需本机 ADB 5555 已授权且车机提供原车档位读数（isOnlyParkAllow 随连接握手生效）",
            impact = "插通 506 后非 P 档自动锁定带 P 标娱乐应用；拔出 506 后解除行车限制",
        ),
        Entry(
            type = 507,
            codeName = "CAR_STATE",
            title = "低油/低电/低压状态",
            direction = "车→手",
            whatIsIt = "车机向 HiCar 上报车辆低油量、低电量、胎压异常等车身告警（注意：507 不是歌名，歌名走 515！）。",
            valueMeaning = "官方字段：{\"isOilEmpty\":bool,\"isBatteryLow\":bool,\"isTpLow\":bool}（低油/低电/胎压低）。",
            translationRule = "实车确认比亚迪车机未开放油量/电量/胎压告警接口，保留通道监听与日志，绝不编造上报；车机提供后自动对接。",
            state = Availability.MISSING_VEHICLE_SIGNAL,
            missingSignal = "实车确认拿不到低油/低电/胎压数据（battery present=false level=0）",
            impact = "HiCar 不会弹出车机低油/低电/胎压联动提醒（不影响投屏与仪表 515 歌名）",
        ),
        Entry(
            type = 508,
            codeName = "SERVICE_CHANNEL",
            title = "车服务通道",
            direction = "双向",
            whatIsIt = "华为 CarKit 车服务应用与车机 HMI 之间的自定义数据与通道协商接口（收发接口与分发日志已接全，缺车企后台鉴权）。",
            valueMeaning = "官方字段（vehicle-service-access-0000001199330039）：serviceInfo{permission,carBrand,carModel,version}、dataToCar / dataToApp、requestService{requestInfo,serviceIp,clientIp,sessionId}、responseService{responseInfo,channelInfo,result:\"accept\",sessionId}（官方未明示 result 拒绝枚举字面值）。",
            translationRule = "已登记收发接口（sendServiceChannelInfo / DataToApp / Response）与分发解析；无车企后台鉴权与包名白名单且拒绝枚举未核实，收到 508 记完整原始报文与解析字段，不编造回包；拔出后阻断收发。",
            state = Availability.MISSING_BACKEND,
            missingSignal = "缺车企私有车服务后台与包名白名单鉴权（responseService.result 拒绝值未在公开文档明示，仅记日志不伪造回码）",
            impact = "无车企后台时无法完成私有车服务绑定与自定义数据通道建链，不影响投屏主流程",
        ),
        Entry(
            type = 509,
            codeName = "KEYCODE",
            title = "物理快捷键（509 通道）",
            direction = "车→手",
            whatIsIt = "通过 DMSDP 509 通道向手机发送车机物理快捷键，直接打开上次使用的地图/联系人/音乐应用或触发返回（与现有 UIBC 并行，默认拔出）。",
            valueMeaning = "官方字段（physical-shortcut-key-0000001153290432）：{\"KEYCODE\":\"NAVIGATION\"|\"TEL\"|\"MEDIA\"|\"BACK\"}（必选 string）。",
            translationRule = "支持在方向盘自定义学习中直接绑定「打开手机地图 / 音乐 / 电话」直发 509；509 插通时也会与普通 UIBC 并行上报（返回→BACK、接听→TEL、播放暂停→MEDIA）。",
            state = Availability.WAITING,
            missingSignal = "默认拔出（不改现有 UIBC 行为）；插通后按键触发发送（缺比亚迪方向盘独立物理导航键）",
            impact = "默认拔出不影响现有 UIBC 方向盘键；插通后按键同步发 509 打开对应应用或返回",
            plugged = false,
            stepSend = "默认拔出（插通后与 UIBC 并行发 509）",
        ),
        Entry(
            type = 510,
            codeName = "SENSOR_DATA",
            title = "车速/光照/惯导传感器数据",
            direction = "手请求→车上报",
            whatIsIt = "车机向手机地图上报实时车速、车内外光照、三轴加速度与陀螺仪，用于隧道惯导融合与自动昼夜。",
            valueMeaning = "service=\"sensorData\", subService=\"transmission\", command=0(请求)/1(上报), data={illumination:[内,外], speed:km/h, acc:[x,y,z], gry:[x,y,z]}, timestamp:ms；请求[1]/停止[-1]。",
            translationRule = "收到手机 510 请求原样记录全量日志；车→手 sendSensorData 接口保留、数据源未接、功能不可用（原因：车机未开放实时车速、车内外光照与三轴 IMU 数据源，绝不编造假值）。",
            state = Availability.MISSING_VEHICLE_SIGNAL,
            missingSignal = "车机未提供实时车速(speed)、车内外光照(illumination)与三轴 IMU(acc/gry)数据源（sendSensorData 接口保留、数据源未接、功能不可用）",
            impact = "510 车机传感器上报功能不可用；手机地图仅用手机自身 GPS/惯导定位，无法使用车机车速与隧道惯导融合",
        ),
        Entry(
            type = 511,
            codeName = "NET_SERVICE",
            title = "共享上网",
            direction = "双向",
            whatIsIt = "车机与手机之间的共享蜂窝网络协商通道（默认拔出不启用；插通后仅走 511 协议协商与全量日志观测，绝不改动车机路由或热点配置）。",
            valueMeaning = "官方字段（HUAWEI HiCar SDK API 参考 511）：请求 {\"service\":\"net\",\"subService\":\"internetShare\",\"command\":0,\"data\":{\"enable\":1|0}}；手机响应带 errorCode(100000成功/100002拒绝) 与 data{gateway,dns}；手机取消 command=1,data.enable=0，车机回 command=1,errorCode=100000。",
            translationRule = "投屏形态默认拔出不发起协商；插通时连接就绪/重插发送 enable=1 协商，收到手机 gateway/dns/errorCode 全量记日志，收到手机停止(command=1)回 errorCode=100000；拔出时发 enable=0 释放。严禁修改车机路由表与热点配置。",
            state = Availability.WAITING,
            missingSignal = "默认拔出（投屏形态不启用车机共享上网）；插通后仅协议协商，不改车机系统路由/热点",
            impact = "默认拔出不改变网络行为；插通后可实测 511 授权协商流程，不接管车机蜂窝/WiFi 路由",
            plugged = false,
            stepSend = "默认拔出（插通后发起 511 协商，不改路由/热点）",
        ),
        Entry(
            type = 514,
            codeName = "META_DATA_ABILITY",
            title = "元数据能力总开关",
            direction = "车→手+回",
            whatIsIt = "车机主动向手机声明想要哪些元数据（515/516/517/530/531 的总开关），手机回复各项是否开放。",
            valueMeaning = "请求：{\"RequestAAData\":<mask>}（不带 RequestCaller，对比亚迪原厂抓包）；位定义：MEDIA=1 / CALL=2 / NAVIGATION=4 / CALENDAR=8 / WEATHER=16 / INTELLIGENT=32 / IOT=64（1=仅媒体原厂默认，63=全请，0=关闭）；响应：{\"ResponseAAData\":{\"MEDIA\":bool,...}}。",
            translationRule = "经典/镜像/融合统一在 101 完成后 +500ms 首发 514（融合默认 63，经典和镜像默认 1，手动选择按模式保存）；经典/镜像未收到 ACK 时在 VideoStarted 补发一次；拔出 514 时先发 RequestAAData=0 停推再切断，重插立即补发。",
            state = Availability.WAITING,
            missingSignal = "需已连接 HiCar（手机 HiCar ≥ 13.2.0.390）",
            impact = "控制 515/516/517/530/531 元数据总开关；拔出后手机停止推送元数据",
        ),
        Entry(
            type = 515,
            codeName = "MEDIA_META_DATA",
            title = "音频元数据（歌名/歌手/封面/播放态）",
            direction = "手→车+回",
            whatIsIt = "手机推送当前播放曲目的歌名、歌手、专辑封面、播放状态与进度（实测融合档经加密 socket cmdId=5 下发，经典档 DMSDP module=1 从不下发），供融合桌面信息栏展示及比亚迪仪表盘歌名显示。",
            valueMeaning = "MediaData{Name, Artist, AlbumName, TotalTime, ElapsedTime, Status(0无任务/1停止/2暂停/3播放/6缓冲), AlbumArtIcon}；车机必回 {\"MediaDataResp\":{\"RespCode\":100000}}。",
            translationRule = "Status=3(播放)/6(缓冲) → playing=true，0/1/2 → playing=false；融合 socket 515 增量合并每秒进度帧与切歌封面帧，回 MediaDataResp=100000，实时渲染融合桌面信息栏（无真实数据不展示），曲目/状态变化同步推比亚迪仪表（source=11, UTF-16LE）。封面日志仅记字节数不记 base64 全文。",
            state = Availability.WAITING,
            missingSignal = "需 514 开放 MEDIA=true 且融合档建立 cmdId=5 通道（实测经典档手机不下发 515；HarmonyOS 5.0/5.1 另受系统限制）",
            impact = "收不到 515 时融合媒体信息栏隐藏且车机仪表盘无法显示 HiCar 歌名；收到后自动展示并推仪表",
        ),
        Entry(
            type = 516,
            codeName = "CALL_META_DATA",
            title = "通话元数据",
            direction = "手→车+回",
            whatIsIt = "手机推送通话联系人、号码、呼入/呼出方向与通话状态（需 514 开启且手机授权弹框同意；实测手机 514 mask=63 回 CALL=false 不开放，本项协议未改动）。",
            valueMeaning = "CallData{ContactName, RemoteNumber, Direction(1拨出/2接入), Status, CallApp...}；车机回 {\"CallDataResp\":{\"RespCode\":100000}}。",
            translationRule = "收到 516 立即回 CallDataResp=100000，原始报文落诊断日志（诊断页眼睛闭合自动脱敏号码与姓名，展开可见原文）。",
            state = Availability.PHONE_NOT_OPENED,
            missingSignal = "实测手机 514 回 CALL=false 不开放（需手机支持并在隐私授权弹框点击允许）",
            impact = "手机未开放时无精细通话元数据展示（不影响 504 基础通话音频）",
        ),
        Entry(
            type = 517,
            codeName = "NAV_META_DATA",
            title = "导航元数据（路名/转向箭头）",
            direction = "手→车",
            whatIsIt = "手机导航推送下一路口名称、距离与转向图标，用于车机仪表/HUD 导航卡片（实测手机 514 mask=63 强制回 NAVIGATION=false 不开放，本项协议未改动）。",
            valueMeaning = "导航转向元数据 JSON（type=create/update/remove，依赖 501 深浅声明，需花瓣/百度地图 HarmonyOS 5.1+）。",
            translationRule = "收到 517 立即完整记录诊断日志并置可用；车机仪表 CAN/SOMEIP 写入协议核实前不盲写 CAN。",
            state = Availability.PHONE_NOT_OPENED,
            missingSignal = "实测手机 514 回 NAVIGATION=false 不开放（且依赖 501 深浅声明与地图支持）",
            impact = "手机未开放时无导航元数据下发（不影响投屏地图画面与 503 导航焦点）",
        ),
        Entry(
            type = 518,
            codeName = "USERACTIVEDISCONNECT",
            title = "手机主动断开通知",
            direction = "手→车+回",
            whatIsIt = "用户在手机端主动点击断开 HiCar 时通知车机正常收尾，避免误触发自动重连。",
            valueMeaning = "{\"isUserDisconnect\":0|1}（0=手机发起主动断开，1=车机响应确认）。",
            translationRule = "收到 518 立即回复 {\"isUserDisconnect\":1}，随后触发有线/无线正常 teardown 断开与恢复高德，不报连接异常。",
            state = Availability.AVAILABLE,
            missingSignal = "无缺失（双向确认与正常断开已完整接入）",
            impact = "手机主动断开时平稳收尾并通知手机，无误报故障",
        ),
        Entry(
            type = 519,
            codeName = "VOICE_PROMPT",
            title = "语音提示音播报协商",
            direction = "双向",
            whatIsIt = "连接成功后手机询问车机是否支持本地播报小艺“滴”提示音，以及播报启停通知。",
            valueMeaning = "isVoicePromptSupport：1=手机询问，2=车机支持本地播“滴”，-1=车机不支持（由手机音频通道播）；voicePrompt：0=停止，1=开始。",
            translationRule = "收到 isVoicePromptSupport=1 立即按官方规范回复 {\"isVoicePromptSupport\":-1}，提示音由 HiCar 音频通道直接播放。",
            state = Availability.WAITING,
            missingSignal = "待连接后手机发 519 能力询问（收到即自动回复 -1 并置可用）",
            impact = "提示音由手机经 HiCar 音频通道正常播放，不受影响",
        ),
        Entry(
            type = 521,
            codeName = "OPERATE_SCREEN",
            title = "息屏/亮屏控制",
            direction = "手→车+回",
            whatIsIt = "手机 HiCar 查询车机屏幕息亮屏能力或语音下发息屏/亮屏指令。",
            valueMeaning = "官方字段（HUAWEI HiCar SDK API 参考 521）：能力查询 {\"queryScreenState\":\"state\"}，不支持回 {\"isSupportAbility\":-1}（支持回 1+screenState 1/2）；控制指令 {\"deviceScreenOper\":1亮屏|2息屏}，回 {\"response\":100000成功|100004失败}。",
            translationRule = "已核查全库无可用车机熄屏接口（仅 Service 持有 PARTIAL_WAKE_LOCK 保活）且无系统电源权限；收到 queryScreenState 按官方回 {\"isSupportAbility\":-1}，收到 deviceScreenOper 回 {\"response\":100004}，全量记日志；拔出阻断回复。",
            state = Availability.MISSING_VEHICLE_SIGNAL,
            missingSignal = "车机未授予第三方应用系统息屏/亮屏电源权限，且未发现可用车机熄屏接口（不盲调系统电源接口）",
            impact = "收到 521 请求如实按官方规范回复不支持/失败，不支持手机远程息屏亮屏",
        ),
        Entry(
            type = 522,
            codeName = "TAKE_PICTURE",
            title = "车机摄像头拍照",
            direction = "手→车+回",
            whatIsIt = "手机 HiCar 语音查询车机拍照能力或下发摄像头拍照指令（仅接报文并如实回不支持，不恢复摄像头/全景功能）。",
            valueMeaning = "官方字段（HUAWEI HiCar SDK API 参考 522）：能力查询 {\"service\":\"photo\",\"subService\":\"capability\",\"command\":0}，拍照指令 command=1+data.camera.position；不支持/失败回同 command + \"errorCode\":100004（成功 100000）。",
            translationRule = "用户已删除全景摄像头功能，CarO 不新增摄像头权限或全景代码；插通时收到 command=0/1 全量记日志并按官方回复 errorCode=100004，拔出后阻断回复。",
            state = Availability.MISSING_VEHICLE_SIGNAL,
            missingSignal = "全景与摄像头功能已按用户要求移除（本项仅接 522 报文回 100004，不恢复摄像头功能）",
            impact = "如实告知手机不支持车机摄像头拍照，不申请摄像头权限",
        ),
        Entry(
            type = 523,
            codeName = "VIRTUAL_MODEM",
            title = "HiCar 虚拟通话与顶部胶囊（virtualModem）",
            direction = "手→车+回",
            whatIsIt = "对照通话胶囊、蓝牙 HFP 和虚拟音频会话。",
            valueMeaning = "默认原厂 100003/showCallUI=0，展开选择其他应答。",
            translationRule = "仅回复 virtualModem capability，拔出强制原厂。",
            state = Availability.WAITING,
            missingSignal = "等待手机下发 523",
            impact = "切换后重连，出现回音或无声时选原厂再重连。",
        ),
        Entry(
            type = 524,
            codeName = "RESERVED_524",
            title = "官方预留通道 524",
            direction = "预留",
            whatIsIt = "华为官方预留、无定义（官方总表第 23 项空位，SDK 无实现）。",
            valueMeaning = "官方无定义、SDK 为空位，禁止编造字段与 ACK。",
            translationRule = "插通时分发层收到 524 仅记探针日志（module/type/长度/前 200 字节），不回编造 ACK；拔出后连日志探针也停，只记一条已中断。",
            state = Availability.RESERVED,
            missingSignal = "华为官方预留、无定义（第 23 项空位，仅探针记录）",
            impact = "无公开协议定义，不影响现有投屏；拔出后停止日志探针",
        ),
        Entry(
            type = 525,
            codeName = "RESERVED_525",
            title = "官方预留通道 525",
            direction = "预留",
            whatIsIt = "华为官方预留、无定义（官方总表第 24 项空位，SDK 无实现）。",
            valueMeaning = "官方无定义、SDK 为空位，禁止编造字段与 ACK。",
            translationRule = "插通时分发层收到 525 仅记探针日志（module/type/长度/前 200 字节），不回编造 ACK；拔出后连日志探针也停，只记一条已中断。",
            state = Availability.RESERVED,
            missingSignal = "华为官方预留、无定义（第 24 项空位，仅探针记录）",
            impact = "无公开协议定义，不影响现有投屏；拔出后停止日志探针",
        ),
        Entry(
            type = 526,
            codeName = "RESERVED_526",
            title = "官方预留通道 526",
            direction = "预留",
            whatIsIt = "华为官方预留、无定义（官方总表第 25 项空位，SDK 无实现）。",
            valueMeaning = "官方无定义、SDK 为空位，禁止编造字段与 ACK。",
            translationRule = "插通时分发层收到 526 仅记探针日志（module/type/长度/前 200 字节），不回编造 ACK；拔出后连日志探针也停，只记一条已中断。",
            state = Availability.RESERVED,
            missingSignal = "华为官方预留、无定义（第 25 项空位，仅探针记录）",
            impact = "无公开协议定义，不影响现有投屏；拔出后停止日志探针",
        ),
        Entry(
            type = 527,
            codeName = "RESERVED_527",
            title = "官方预留通道 527",
            direction = "预留",
            whatIsIt = "华为官方预留、无定义（官方总表第 26 项空位，SDK 无实现）。",
            valueMeaning = "官方无定义、SDK 为空位，禁止编造字段与 ACK。",
            translationRule = "插通时分发层收到 527 仅记探针日志（module/type/长度/前 200 字节），不回编造 ACK；拔出后连日志探针也停，只记一条已中断。",
            state = Availability.RESERVED,
            missingSignal = "华为官方预留、无定义（第 26 项空位，仅探针记录）",
            impact = "无公开协议定义，不影响现有投屏；拔出后停止日志探针",
        ),
        Entry(
            type = 528,
            codeName = "AA_APPS_LIST",
            title = "融合桌面应用列表",
            direction = "车请求→手回",
            whatIsIt = "融合桌面形态下车机主动请求应用清单（手机通过 cmdId=5 协商的通道下发列表，车机处理后发送 528 ReceiptAction 确认）。",
            valueMeaning = "车→手：{\"RequestData\":\"all\",\"RequestCaller\":\"<modelId>\",\"RequestCode\":-57}（无缓存 -57 / 有缓存 0）；type=17 收到 cmdId=5 手机端口后，车机绑 30000-59999 源端口先回 {\"cmdId\":\"5\",\"port\":车机源端口} 再连手机收 4B type+4B len+12B IV AES-GCM 帧。",
            translationRule = "融合档等 101 和能力、网络应答排队后请求列表，超时约 6 秒也会尝试。未收到应用时每 15 秒重试，最多 3 次；经典档仅在开启「经典档 528 探针」时发一次；镜像档不发。",
            state = Availability.WAITING,
            missingSignal = "需切换融合档连接，等待 type=17 cmdId=5 端口通告与加密 socket 列表帧",
            impact = "二轮用于实车激活融合态并坐实加密 socket App 列表明文字段，供融合网格页渲染",
        ),
        Entry(
            type = 529,
            codeName = "AA_APPS_OP",
            title = "融合桌面应用操作",
            direction = "车→手+回",
            whatIsIt = "融合桌面形态下由车机发起启动手机应用指令并接收执行回码。",
            valueMeaning = "车→手：{\"RequestApp\":{\"Action\":\"start\",\"AppPackage\":\"<包名>\"}}；手→车：RequestAppResp（RespCode 100000 成功，100001/100002 失败）。",
            translationRule = "点击融合应用图标发送启动请求，收到 529 回包全文记诊断日志并解析 RespCode。",
            state = Availability.WAITING,
            missingSignal = "等待点击应用图标后手机回复",
            impact = "启动融合桌面中的手机应用",
        ),
        Entry(
            type = 530,
            codeName = "SCENE_META_DATA",
            title = "场景元数据（日历/天气/情景）",
            direction = "手→车+回",
            whatIsIt = "手机推送日历日程、天气与情景智能卡片信息（融合档经加密 socket cmdId=5 下发，亦兼容 DMSDP module=1）。",
            valueMeaning = "ScenceData{Type(1日历/2天气/3情景智能), Status(0创建更新/1移除), Id, AppName, AppPackage, Title, MainText, SubText, OptText, BtnText, AppIcon, InfoImage, OptImage}；车机回 ScenceDataResp{RespCode:100000, Id, Type, CardClick:false}。",
            translationRule = "融合 socket 与 DMSDP 收到 530 均解析官方字段并按 Id 更新/移除本地场景状态，融合桌面信息区直接渲染天气(Type=2)与日历(Type=1)真实卡片（无数据不显示假数据），全量日志记关键文本与图片字节数（不打 base64），插通时回 ScenceDataResp=100000。",
            state = Availability.WAITING,
            missingSignal = "需 514 开放 CALENDAR/WEATHER/INTELLIGENT 且手机推送（实测 mask=63 下 WEATHER/INTELLIGENT=true，CALENDAR=false）",
            impact = "收到后保存场景状态并正常应答；未推送时保持空状态",
        ),
        Entry(
            type = 531,
            codeName = "MESSAGE_META_DATA",
            title = "消息元数据（授权弹框/低电/过热）",
            direction = "手→车+回",
            whatIsIt = "手机推送低电量(≤10%/5%)、手机过热通知或元数据隐私授权确认弹框（融合档经加密 socket cmdId=5 下发，亦兼容 DMSDP module=1）。",
            valueMeaning = "MessageData{Status(0创建更新/1移除), Type(1通知/2弹框), Id, Title, MainText, SubText, OptText, AppPackage, Button1..3, AppIcon, InfoImage}；通知回 {\"MessageDataResp\":{\"RespCode\":100000,\"Id\":...,\"Type\":...}}，弹框用户点击后回带 Button1/Button2/Button3 布尔值的 MessageDataResp。",
            translationRule = "融合 socket 与 DMSDP 收到 531 均解析官方字段（AppIcon/AppName/Title/MainText/SubText/OptText/Button1..3）并记全量日志（图标只记字节长度）；Type=1 通知或无按钮消息立即回 100000；Type=2 且带按钮的确认请求在融合桌面以全屏半透明遮罩+自绘模态弹框呈现，用户点击按钮后回官方 MessageDataResp（同一配对手机已记住的相同数据访问请求直接回允许，可在配对记录中撤销）；无确认需求不弹窗。",
            state = Availability.WAITING,
            missingSignal = "需 514 后由手机触发授权弹框/低电/过热消息时推送",
            impact = "融合档下可承接手机授权弹框确认并完成 531 官方回包流程",
        ),
        Entry(
            type = 532,
            codeName = "SCREEN_CAST_AUTHORIZED",
            title = "融合桌面切前后台与授权状态",
            direction = "手→车（原厂无回包）",
            whatIsIt = "融合桌面形态下手机发往车机的前后台切换与授权通知，支持 ProjectAction 与 AuthorizedData 双形态（兼容嵌套与字符串化 JSON）。",
            valueMeaning = "对照比亚迪 PhoneCar SDK（HicarDesktopSdk$1 + DesktopSdkManager.onAuthed）：ProjectAction{Background,RespCode}（true=回融合页 / false=拉投屏页）与 AuthorizedData{Authorized}（true=已授权回融合页 / false=未授权拉投屏页）；原厂 SDK 不发 532 回包。",
            translationRule = "收到 532 全量记原始报文、命中形态、解析值与揭/藏决定，按原厂不发 ProjectActionResp；Background=true 或 Authorized=true 回融合页隐藏投屏；Background=false 或 Authorized=false（非 529 点击启动中）无条件揭开投屏层，529 点图标启动中保留原首帧与过渡期揭层时序。",
            state = Availability.WAITING,
            missingSignal = "需切换融合档连接并待手机推送 532",
            impact = "控制融合桌面与投屏画面的自动切换及未授权拉起投屏页",
        ),
        Entry(
            type = 533,
            codeName = "FOREGROUND_APP",
            title = "前台娱乐应用通知",
            direction = "手→车+回",
            whatIsIt = "手机 HiCar 内打开或退出视频等应用时通知车机（逐分支对齐比亚迪 PhoneCar SDK HicarDesktopSdk$1 与 HiCarService.response533）。",
            valueMeaning = "{\"status\":1|0,\"appType\":\"video\"|...,\"appName\":\"包名\"}（1=进入前台，0=退出）；车机回字符串 RespCode：{\"RespCode\":\"100000\"}（成功）或 {\"RespCode\":\"-100000\"}（失败）。",
            translationRule = "对照原厂三分支：本机安装 com.huawei.maps.car.app 特判 targetDelayBuffer=30；否则 status=1 且 appType=video 置 targetDelayBuffer=5，非 video 或退出前台恢复 targetDelayBuffer=20；解析成功回 {\"RespCode\":\"100000\"}、畸形报文回 {\"RespCode\":\"-100000\"}；融合档 status=1 同步触发前台揭层。",
            state = Availability.WAITING,
            missingSignal = "待手机端在 HiCar 中打开视频类应用时推送 533",
            impact = "对齐原厂字符串 RespCode 与 com.huawei.maps.car.app / 非 video 决策分支，并联动融合揭层",
        ),
        Entry(
            type = 535,
            codeName = "CODEC_ABILITY",
            title = "视频流解码能力（动态帧率协商）",
            direction = "双向",
            whatIsIt = "手机先告知是否支持动态调帧(isSupport)，仅支持时车机可在拥塞降码率/恢复时经 sendCodecBlocking() 上报 isBlocking。",
            valueMeaning = "手→车：{\"isSupport\":true|false}；车→手：{\"isBlocking\":true|false}（仅 isSupport=true 且 535 插头连通时上报）。",
            translationRule = "收到 535 保存 isSupport；有线/无线视频拥塞控制器降码率时若 535 插头开启且 isSupport=true，经会话通道发送 {\"isBlocking\":true} 请求动态调帧，恢复稳态升码率时发送 {\"isBlocking\":false} 解除，全程记五步日志。",
            state = Availability.WAITING,
            missingSignal = "待手机端下发 535 isSupport=true 能力宣告",
            impact = "手机宣告 isSupport=true 后，视频解码阻塞降码率/恢复时自动上报 535 配合动态调帧；未宣告时仅使用码率自适应",
        ),
        Entry(
            type = 536,
            codeName = "WALLPAPER_536",
            title = "壁纸同步（536）",
            direction = "手→车（实测无下发）",
            whatIsIt = "手机壁纸同步通道；2026-12-22 实测切换壁纸时经典档与融合档手机均无 536 下发，本项未改动协议逻辑，仅规范页如实标注。",
            valueMeaning = "实测经典/融合均无下发，无实车样本。",
            translationRule = "保持默认透传探针，不编造请求或响应。",
            state = Availability.PHONE_NOT_OPENED,
            missingSignal = "2026-12-22 实测切壁纸时经典/融合均无 536 下发",
            impact = "无手机壁纸同步数据，不影响经典/融合桌面正常显示",
        ),
        Entry(
            type = 537,
            codeName = "FOREGROUND_APP_CHANGE_DATA",
            title = "前台应用变化（HarmonyOS 4.0+）",
            direction = "手→车",
            whatIsIt = "HarmonyOS 4.0+ 手机切换前台投屏应用时下发的通知。",
            valueMeaning = "前台应用变化 JSON。",
            translationRule = "收到 537 完整记录诊断日志并更新状态。",
            state = Availability.WAITING,
            missingSignal = "待 HarmonyOS 4.0+ 手机切换应用时推送 537",
            impact = "未推送不影响基础投屏与 533 视频检测",
        ),
        Entry(
            type = 542,
            codeName = "NAV_RELAY",
            title = "导航接力（542）",
            direction = "手→车+回",
            whatIsIt = "手机将目的地经纬度与地址流转至车机导航（对照比亚迪 PhoneCar SDK HicarHandoffSdk$4 与 HiCarService.responseMapHandoff）。",
            valueMeaning = "手→车：{\"latitude\":double,\"longitude\":double,\"address\":\"名称|详细地址\"}；车→手：{\"errorCode\":\"100000\"}（字符串）。",
            translationRule = "插通时收到 542 全量记原始 payload 与解析坐标/地址，按原厂回复 {\"errorCode\":\"100000\"}，并在融合桌面信息栏展示目的地与一键跳转地图导航按钮；拔出阻断回复与展示。",
            state = Availability.WAITING,
            missingSignal = "待手机触发导航接力推送 542",
            impact = "收到手机导航接力地址后可在融合桌面一键跳转车机本地地图导航",
        ),
        Entry(
            type = 545,
            codeName = "RESET_SDK_DATA",
            title = "重置 SDK 缓存数据（545）",
            direction = "手→车（原厂无回包）",
            whatIsIt = "手机通知车机清空融合应用列表等本地 SDK 缓存并重新同步（对照华为 SDK DmsdpAdapter.dataReceive 0x47ec96 handleResetSdkData）。",
            valueMeaning = "单向触发通知（无回包）。",
            translationRule = "插通时收到 545 清空 528 应用列表内存与磁盘缓存、清空内存图标缓存，全量日志记录清理前后条目数，并刷新融合桌面重新全量拉取 528 列表；拔出后阻断清理。",
            state = Availability.WAITING,
            missingSignal = "待手机触发 545 重置指令",
            impact = "避免融合应用列表与图标缓存脏数据长期残留",
        ),
        Entry(
            type = 546,
            codeName = "DATA_TYPE_SMALL_WINDOW_STATE",
            title = "镜像与独立投屏",
            direction = "双向",
            whatIsIt = "手机下发的小窗状态消息。",
            valueMeaning = "stateCode 和字符串化 JSON 的 stateData。",
            translationRule = "镜像回应尺寸与首帧通知，按手机授权切换独立应用。拔出后停止当前镜像连接。",
            state = Availability.WAITING,
            missingSignal = "待手机推送 546",
            impact = "联动镜像窗口、全屏控制和安全蒙层。",
        ),
        Entry(
            type = 550,
            codeName = "VIRTUAL_KEY_EVENT",
            title = "投屏虚拟导航键（550）",
            direction = "车→手",
            whatIsIt = "融合投屏的主页键直接返回车机应用网格；返回、经典主页、多任务与快捷设置通过 550 虚拟键发给手机，可在方向盘自定义学习里自由绑定任意按键。",
            valueMeaning = "0 返回、1 主页、2 多任务、3 快捷设置，四项均已开放给方向盘自定义学习。",
            translationRule = "方向盘自定义学习（返回 / 主页 / 多任务 / 快捷设置）接入 550，转为 HiSight 虚拟键（UIBC 类别 3，事件 2/3/4/5，坐标均为 0）；不劫持车机底栏返回键。",
            state = Availability.WAITING,
            missingSignal = "等待方向盘或系统返回/主页操作",
            impact = "优先发送已协商的虚拟键，写入后 800ms 无 532 或前台变化时补发普通按键。关闭或手机未选回虚拟键时直接发普通按键。",
        ),
        Entry(
            type = 555,
            codeName = "MEDIA_CONTROL",
            title = "媒体控制（555 通道）",
            direction = "车→手",
            whatIsIt = "HarmonyOS 4.0+ / HiCar 14.2.0.380+ 扩展的媒体控制指令接口，与现有 UIBC 切歌通道并行（默认拔出）。",
            valueMeaning = "官方字段（HUAWEI HiCar SDK API 参考 555）：{\"command\":\"play\"|\"pause\"|\"playNext\"|\"playPrevious\"|\"setLoopMode\"|\"seekTo\"|\"toggleFavorite\",\"parameter\":{}}；seekTo 可带 mediaSeekToPosition(ms) 或 progressPercentage(0.0..100.0)。",
            translationRule = "方向盘媒体键→555 并行映射（仅 555 插通时发送，现有 UIBC 切歌路径完全不动）：87→playNext、88→playPrevious、126→play、127→pause、85→按 515 当前播放态切 pause/play；发送与手机回包全量记日志。",
            state = Availability.WAITING,
            missingSignal = "默认拔出（不改现有 UIBC 切歌）；插通且连接 HarmonyOS 4.0+ / HiCar ≥14.2.0.380 手机后按键触发",
            impact = "默认拔出不影响 UIBC 切歌；插通后提供 555 并行媒体控制通道",
            plugged = false,
            stepSend = "默认拔出（插通后与 UIBC 并行发 555）",
        ),
        Entry(
            type = 556,
            codeName = "MEDIA_PLAYBACK_STATE",
            title = "媒体播放状态与播控能力查询（556）",
            direction = "车→手+回",
            whatIsIt = "HarmonyOS 4.0+ / HiCar 14.2.0.380+ 媒体播放态与可用播控指令注册/查询接口，响应仅对照 515 记录，绝不覆盖 515 仪表链路（默认拔出）。",
            valueMeaning = "请求：{\"MediaDataReq\":{\"action\":\"registerMediaControlCommandChange\"|\"unregisterMediaControlCommandChange\"}}；响应：{\"validCommands\":{\"isCanPlayPrevious\",\"isCanPlayNext\",\"isCanPlay\",\"isCanLoopMode\",\"isCanFavor\",\"isCanSeek\"},\"playbackState\":{\"loopMode\":0..4,\"isFavorite\":bool}}。",
            translationRule = "默认拔出；556 插通时在 101 后、切歌（515 换曲/555 切歌）及重插时发送注册/查询，拔出时发 unregister 释放；收到 556 响应全量解析并与最近 515 元数据对照记日志，不覆盖 515 仪表歌名。",
            state = Availability.WAITING,
            missingSignal = "默认拔出；插通且连接 HarmonyOS 4.0+ / HiCar ≥14.2.0.380 手机后查询并接收回包",
            impact = "默认拔出不发查询；插通后可观测手机支持的播控能力/循环/收藏状态并与 515 对照，不影响仪表歌名",
            plugged = false,
            stepSend = "默认拔出（插通后在连接与切歌时查询 556）",
        ),
        Entry(
            type = 561,
            codeName = "QUERY_REMAINING_561",
            title = "未公开通道 561（queryRemaining 探针）",
            direction = "手→车（仅探针）",
            whatIsIt = "2026-12-22 无线融合实测观测到手机发 561 {\"queryRemaining\":{}}；华为公开文档（止于 556）与比亚迪 PhoneCar-SongPlus SDK 均未查到定义与回包格式，仅做探针日志记录，绝不编造回包。",
            valueMeaning = "实测入包：{\"queryRemaining\":{}}；字段语义与回包格式在华为公开文档与比亚迪 SDK 中均未查到。",
            translationRule = "插通时分发层收到 561 全量记录原始 payload 与顶层键名，不发送编造回包；拔出后停止探针日志并记一条已中断。",
            state = Availability.RESERVED,
            missingSignal = "华为公开文档与比亚迪 SDK 均未查到 561 queryRemaining 字段定义与回复格式（仅探针）",
            impact = "未回包不影响投屏与融合桌面，等待查明官方定义后再按规范对接",
        ),
    )

    private val lock = Any()
    private val map = LinkedHashMap<Int, Entry>().apply {
        defaultEntries.forEach { put(it.type, it) }
    }
    private val pluggedMap = ConcurrentHashMap<Int, Boolean>().apply {
        defaultEntries.forEach { put(it.type, it.plugged) }
    }
    private val plugListeners = CopyOnWriteArrayList<(Int, Boolean) -> Unit>()
    @Volatile
    private var prefs: SharedPreferences? = null
    private val _entries = MutableStateFlow(defaultEntries)
    val entries: StateFlow<List<Entry>> = _entries.asStateFlow()

    @Volatile
    var modemProbe = ModemProbe.STOCK
        private set

    fun selectModemProbe(mode: ModemProbe) {
        modemProbe = mode
        prefs?.edit()?.putString("modem_probe", mode.name)?.apply()
    }

    fun init(context: Context) {
        val sp = context.applicationContext.getSharedPreferences("hicar_interface_plugs", Context.MODE_PRIVATE)
        prefs = sp
        val saved = sp.getString("modem_probe", null)
        modemProbe = ModemProbe.values().firstOrNull { it.name == saved }
            ?: ModemProbe.STOCK
        val now = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date())
        val unpluggedTypes = ArrayList<Int>()
        synchronized(lock) {
            for ((type, entry) in map) {
                val plugged = sp.getBoolean("plug_$type", entry.plugged)
                pluggedMap[type] = plugged
                if (!plugged) {
                    unpluggedTypes += type
                    map[type] = entry.copy(
                        plugged = false,
                        stepSend = if (!entry.plugged && !sp.contains("plug_$type")) {
                            entry.stepSend
                        } else {
                            "已阻断（插头已拔出，未传给手机）"
                        },
                        updatedAt = now,
                    )
                } else if (!entry.plugged) {
                    map[type] = entry.copy(
                        plugged = true,
                        stepSend = "已插通，等待下次触发发送",
                        updatedAt = now,
                    )
                }
            }
            _entries.value = map.values.toList()
        }
        if (unpluggedTypes.isNotEmpty()) {
            runCatching { Log.i(TAG, "[插拔开关] 启动加载已拔出项：$unpluggedTypes（共 ${unpluggedTypes.size} 项已中断）") }
        }
    }

    /** 查询该项插头是否连通（默认 true=插通；false=拔出阻断，拿到车数据也不传给手机）。 */
    fun isPlugged(type: Int): Boolean = pluggedMap[type] ?: true

    /** 输出关键能力项当前插拔状态摘要，供连接建立/就绪日志一次性留痕。 */
    fun plugSummary(types: IntArray = intArrayOf(2, 502, 504, 505, 506, 514, 515, 523, 528, 529, 532)): String =
        types.joinToString(" ") { type -> "$type=${if (isPlugged(type)) "通" else "断"}" }

    fun addPlugListener(listener: (Int, Boolean) -> Unit) {
        plugListeners += listener
    }

    fun removePlugListener(listener: (Int, Boolean) -> Unit) {
        plugListeners -= listener
    }

    /** 切换单项插头开关（插上/连通 ↔ 拔出/断开），持久化并写诊断日志。 */
    fun setPlugged(type: Int, plugged: Boolean) {
        val now = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date())
        val updated = synchronized(lock) {
            val cur = map[type] ?: return
            pluggedMap[type] = plugged
            runCatching { prefs?.edit()?.putBoolean("plug_$type", plugged)?.apply() }
            val next = cur.copy(
                plugged = plugged,
                stepSend = if (plugged) "已重新插通，等待下次触发发送" else "已阻断（插头已拔出，拿到车数据也不传手机）",
                stepAck = if (plugged) cur.stepAck else "未发送（插头断开）",
                lastEvidence = if (plugged) "插头已插上（连通放行）" else "插头已拔出（中断阻断，不传手机）",
                updatedAt = now,
            )
            map[type] = next
            _entries.value = map.values.toList()
            next
        }
        runCatching {
            Log.i(
                TAG,
                "[插拔开关] Type $type(${updated.codeName}) ${if (plugged) "插上/连通" else "拔出/断开"}" +
                    " -> ${if (plugged) "放行：允许车机↔手机收发与联动" else "阻断：CarO 即使拿到车数据也不传手机"}",
            )
        }
        for (listener in plugListeners) {
            runCatching { listener(type, plugged) }
        }
    }

    /** 一键将全部接口恢复插通。 */
    fun plugAll() {
        val changed = ArrayList<Int>()
        val now = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date())
        synchronized(lock) {
            val editor = prefs?.edit()
            for ((type, entry) in map) {
                if (!entry.plugged) {
                    changed += type
                    pluggedMap[type] = true
                    editor?.putBoolean("plug_$type", true)
                    map[type] = entry.copy(
                        plugged = true,
                        stepSend = "已重新插通，等待下次触发发送",
                        lastEvidence = "一键全部插通（恢复放行）",
                        updatedAt = now,
                    )
                }
            }
            runCatching { editor?.apply() }
            if (changed.isNotEmpty()) _entries.value = map.values.toList()
        }
        if (changed.isNotEmpty()) {
            runCatching { Log.i(TAG, "[插拔开关] 一键全部插通：恢复 ${changed.size} 项 $changed") }
            for (type in changed) {
                for (listener in plugListeners) runCatching { listener(type, true) }
            }
        }
    }

    /** 认证选中镜像并不代表 546 已经收到窗口消息。诊断只记录归纳后的状态。 */
    fun updateMirror(event: org.caro.receiver.core.session.SessionEvent.MirrorChanged) {
        val state = event.state
        val mode = when {
            state == null -> "本次协商未启用镜像"
            !event.windowUpdate -> "已协商镜像，等待手机窗口消息"
            state.secure -> "隐私遮挡"
            state.independent -> "独立投屏"
            else -> "手机镜像"
        }
        val availability = when {
            state == null -> Availability.PHONE_NOT_OPENED
            event.windowUpdate -> Availability.AVAILABLE
            else -> Availability.WAITING
        }
        update(546, availability, mode, missingSignal = if (event.windowUpdate) "已收到窗口状态" else mode,
            stepTranslated = mode)
    }

    fun update(
        type: Int,
        state: Availability,
        evidence: String,
        missingSignal: String? = null,
        impact: String? = null,
        stepRaw: String? = null,
        stepTranslated: String? = null,
        stepSend: String? = null,
        stepAck: String? = null,
    ) {
        val now = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date())
        val updated = synchronized(lock) {
            val cur = map[type] ?: return
            val next = cur.copy(
                state = state,
                missingSignal = missingSignal ?: cur.missingSignal,
                impact = impact ?: cur.impact,
                stepRaw = stepRaw ?: cur.stepRaw,
                stepTranslated = stepTranslated ?: cur.stepTranslated,
                stepSend = stepSend ?: cur.stepSend,
                stepAck = stepAck ?: cur.stepAck,
                lastEvidence = evidence,
                updatedAt = now,
            )
            map[type] = next
            _entries.value = map.values.toList()
            next
        }
        runCatching {
            Log.i(
                TAG,
                "type=$type(${updated.codeName}) plug=${if (updated.plugged) "通" else "断"} state=${updated.state.label} " +
                    "evidence=$evidence | raw=${updated.stepRaw} -> translated=${updated.stepTranslated} -> " +
                    "send=${updated.stepSend} -> ack=${updated.stepAck}",
            )
        }
    }

    /** 根据 514 ResponseAAData 实时刷新 515/516/517/530 的手机开放状态。 */
    fun markWritten(type: Int) {
        synchronized(lock) {
            val entry = map[type] ?: return
            if (!entry.plugged || !entry.stepSend.startsWith("等待写入")) return
            map[type] = entry.copy(
                stepSend = entry.stepSend.replaceFirst("等待写入", "已写入本地传输层"),
                state = if (type == 511 || type == 514 || type == 528 || type == 529 || type == 556) entry.state else Availability.AVAILABLE,
            )
            _entries.value = map.values.toList()
        }
        runCatching { Log.i(TAG, "type=$type 已写入本地传输层（手机响应另记）") }
    }

    /** 格式化 514 响应 7 项能力解析行（缺键记 absent，绝不补 false）。 */
    fun formatMeta514AbilitiesLine(abilities: Map<String, Boolean>): String {
        val keys = listOf("MEDIA", "CALL", "NAVIGATION", "CALENDAR", "WEATHER", "INTELLIGENT", "IOT")
        val fields = keys.joinToString(" ") { key ->
            val v = abilities.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
            "$key=${v?.toString() ?: "absent"}"
        }
        return "514 abilities $fields"
    }

    fun applyMetaDataAbilities(abilities: Map<String, Boolean>, rawPreview: String, txToRxMs: Long? = null) {
        val abilitiesLine = formatMeta514AbilitiesLine(abilities)
        val rttPart = txToRxMs?.let { " txToRx=${it}ms" } ?: ""
        update(
            type = 514,
            state = Availability.AVAILABLE,
            evidence = "RECV 514 payload=$rawPreview | $abilitiesLine$rttPart",
            missingSignal = "无缺失（手机已响应 514 ResponseAAData）",
            impact = "已按手机返回的能力表刷新 515/516/517/530 状态",
            stepRaw = "RECV 514 $rawPreview",
            stepTranslated = "$abilitiesLine$rttPart",
            stepAck = "RECV $abilitiesLine$rttPart",
        )
        fun reflect(type: Int, keys: List<String>, label: String, unavailableImpact: String) {
            val found = keys.firstNotNullOfOrNull { k -> abilities.entries.firstOrNull { it.key.equals(k, ignoreCase = true) }?.value }
            if (found == true) {
                update(
                    type = type,
                    state = Availability.WAITING,
                    evidence = "514 已开放 $label=true，等待手机推送",
                    missingSignal = "514 已开放，等待手机推送数据（收到后自动可用）",
                    stepAck = "514 能力确认 $label=true",
                )
            } else if (found == false) {
                update(
                    type = type,
                    state = Availability.PHONE_NOT_OPENED,
                    evidence = "514 返回 $label=false",
                    missingSignal = "手机 514 未开放 $label（如未授权或 HarmonyOS 版本不支持）",
                    impact = unavailableImpact,
                    stepAck = "514 能力确认 $label=false",
                )
            }
        }
        reflect(515, listOf("MEDIA"), "MEDIA", "手机不推送音频元数据，仪表盘无法显示 HiCar 歌名")
        reflect(516, listOf("CALL"), "CALL", "手机未开放通话元数据（需手机弹框授权）")
        reflect(517, listOf("NAVIGATION"), "NAVIGATION", "手机未开放导航元数据，仪表盘/HUD 无法显示转向卡")
        val sceneOpen = listOf("CALENDAR", "WEATHER", "INTELLIGENT").any { k ->
            abilities.entries.firstOrNull { it.key.equals(k, ignoreCase = true) }?.value == true
        }
        val sceneKnown = listOf("CALENDAR", "WEATHER", "INTELLIGENT").any { k ->
            abilities.keys.any { it.equals(k, ignoreCase = true) }
        }
        if (sceneKnown) {
            update(
                type = 530,
                state = if (sceneOpen) Availability.WAITING else Availability.PHONE_NOT_OPENED,
                evidence = "514 场景开放=$sceneOpen",
                missingSignal = if (sceneOpen) "514 已开放场景，等待推送" else "手机 514 未开放日历/天气/情景元数据",
                stepAck = "514 能力确认 场景=$sceneOpen",
            )
        }
    }

    fun resetForTest() {
        synchronized(lock) {
            prefs = null
            modemProbe = ModemProbe.STOCK
            map.clear()
            pluggedMap.clear()
            plugListeners.clear()
            defaultEntries.forEach {
                map[it.type] = it
                pluggedMap[it.type] = it.plugged
            }
            _entries.value = map.values.toList()
        }
    }
}
