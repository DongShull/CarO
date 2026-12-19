# 数据交互总览（官方）

原文：
- Guides: https://developer.huawei.com/consumer/cn/doc/HiCar-Guides/data-interaction-0000001192952815
- References: https://developer.huawei.com/consumer/cn/doc/HiCar-References/data-interaction-0000001199330031

要点：
- 两类接口：①非 JSON 固定信息，SDK 初始化时上报（驾驶位置、车机类型等）；②JSON 请求/响应可变信息（车速、行驶状态等），用 Data Type 区分。
- Android SDK：收 `CarListener::onDataReceive(String deviceId, int dataType, byte[] data)`；发 `HiCarAdapter::sendCarData(int dataType, byte[] data)`。
- Linux SDK：收 `DataReceive(deviceId,idLen,dataType,data,dataLen)`；发 `HiCarSendData(handle, CarDataType, data, size)`。
- CarO 等价物：加密控制通道 module 1 / type=DATA TYPE，JSON UTF-8，`sendRecord(1,type,payload)`，接收 `DmsdpSession.onDeviceRecord` 分发（见清单）。

## DATA TYPE 全表（36 项，到 556 为止，无 560/570）

| # | 名称 | 值 | 含义 | HiCar App 起 | 手机系统起 |
|---|---|---|---|---|---|
|1|DATA_TYPE_HOTWORD|2|车机侧唤醒语音|10.1.0.710|EMUI 10.1|
|2|DATA_TYPE_VEHICLE_CONTROL|500|空调/车窗/天窗控制|10.1.0.710|EMUI 10.1|
|3|DATA_TYPE_DAY_NIGHT_MODE|501|深浅模式|10.1.0.710|EMUI 10.1|
|4|DATA_TYPE_BRAND_ICON_DATA|502|品牌名称及图标|10.1.0.710|EMUI 10.1|
|5|DATA_TYPE_NAV_FOCUS|503|导航焦点|11.0.1.350|EMUI 10.1|
|6|DATA_TYPE_CALL_STATE_FOCUS|504|通话状态|11.0.1.350|EMUI 10.1|
|7|DATA_TYPE_VOICE_STATE|505|语音状态|11.0.1.350|EMUI 10.1|
|8|DATA_TYPE_DRIVING_MODE|506|行驶状态|11.0.1.350|EMUI 10.1|
|9|DATA_TYPE_CAR_STATE|507|低油低电低压|11.0.1.350|EMUI 10.1|
|10|DATA_TYPE_SERVICE_CHANNEL|508|车服务通道|11.0.1.350|EMUI 11.0|
|11|DATA_TYPE_KEYCODE|509|物理快捷键|11.0.1.350|EMUI 10.1|
|12|DATA_TYPE_SENSOR_DATA|510|传感器数据|12.2.0.320|EMUI 11.0|
|13|DATA_TYPE_NET_SERVICE|511|共享上网|11.1.0.330|EMUI 11.0|
|14|DATA_TYPE_META_DATA_ABILITY|514|元数据能力|13.2.0.390|HarmonyOS 2.0|
|15|DATA_TYPE_MEDIA_META_DATA|515|音频元数据|13.2.0.390|HarmonyOS 2.0|
|16|DATA_TYPE_CALL_META_DATA|516|通话元数据|13.2.0.390|HarmonyOS 3.0|
|17|DATA_TYPE_NAV_META_DATA|517|导航元数据|13.2.0.390|HarmonyOS 2.0|
|18|DATA_TYPE_USERACTIVEDISCONNECT|518|主动断开通知|11.2.0.360|EMUI 10.1|
|19|DATA_TYPE_VOICE_PROMPT|519|语音提示音播报|11.2.0.360|EMUI 10.1|
|20|DATA_TYPE_OPERATE_SCREEN|521|息屏/亮屏|11.2.0.360|EMUI 10.1|
|21|DATA_TYPE_TAKE_PICTURE|522|摄像头拍照|11.2.0.360|EMUI 10.1|
|22-26|预留|||||
|27|DATA_TYPE_AA_APPS|528|融合桌面应用列表|14.2.0.150|HarmonyOS 3.1|
|28|DATA_TYPE_AA_APP_OPERATION|529|融合桌面应用操作|14.2.0.150|HarmonyOS 3.1|
|29|DATA_TYPE_SCENE_META_DATA|530|场景元数据|14.2.0.150|HarmonyOS 2.0|
|30|DATA_TYPE_MESSAGE_META_DATA|531|消息元数据|14.2.0.150|HarmonyOS 2.0|
|31|DATA_TYPE_SCREEN_CAST_AUTHORIZED|532|融合桌面 前后台切换|14.2.0.150|HarmonyOS 3.1|
|32|DATA_TYPE_FOREGROUND_APP|533|前台娱乐应用|13.1.0.510|HarmonyOS 3.1|
|33|DATA_TYPE_CODEC_ABILITY|535|视频流解码能力|14.2.0.150|HarmonyOS 4.0|
|34|DATA_TYPE_FOREGROUND_APP_CHANGE_DATA|537|前台应用|14.2.0.380|HarmonyOS 4.0|
|35|DATA_TYPE_MEDIA_CONTROL|555|媒体控制|14.2.0.380|HarmonyOS 4.0|
|36|DATA_TYPE_MEDIA_PLAYBACK_STATE|556|播放状态及播控指令|14.2.0.380|HarmonyOS 4.0|
