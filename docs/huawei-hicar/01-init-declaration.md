# SDK 初始化 / 声明（官方）

原文：
- 初始化SDK(Linux): https://developer.huawei.com/consumer/cn/doc/development/HiCar-Guides/initialize-sdk-0000000000105632
- 深浅模式: https://developer.huawei.com/consumer/cn/doc/HiCar-References/day-night-mode-0000001153300356
- 驾驶位置: https://developer.huawei.com/consumer/cn/doc/HiCar-References/steering-wheel-position-0000001199459863
- 蓝牙启动HMI: https://developer.huawei.com/consumer/cn/doc/HiCar-Guides/bluetooth-hmi-app-0000001430747785
- 无线参数: https://developer.huawei.com/consumer/cn/doc/HiCar-Guides/setting-wireless-connection-parameters-0000001147240376
- 有线连接: https://developer.huawei.com/consumer/cn/doc/HiCar-Guides/wired-mode-connection-0000001051064574

要点：
- 初始化时机：车机上电、中控亮屏等用户用车时。Linux `HiCarInit(&CarConfig)`；Android `HiCarAdapter.init(context, CarConfig, HiCarInitCallback)` 成功后得 HiCarAdapter。
- CarConfig 四组：CarConnectInfo（厂商标识、蓝牙地址、连接方式）、CarDeviceInfo（品牌、深浅模式、驾驶位）、CarDisplayCapability（编码、帧率、屏幕物理尺寸）、CarFeatureInfo（型号、OS、CPU、存储、蓝牙/Wi-Fi 芯片）。
- 投屏参数：codecs 1=H264/2=H265；fps 默认30 范围20-60；gop -1=IPPP 或30-600；bitrate 默认5Mb/s 最小1 最大8，min/default/max 须同设；dpi 未设按分辨率+尺寸算，再不行默认320；screenWidth/Height 毫米；width/height 投屏像素。
- 深浅声明：`CarDeviceInfo.dayNightInfo` 取 "day"/"night"/"pending"(暂不定、后续动态上报)/"notsupport"(不支持)。导航元数据 517 依赖深浅支持声明，不支持则无法请求。
- 驾驶位置：`steeringWheelPos` 0=左舵 1=右舵，初始化上报，影响 DOCK 左右布局。
- 品牌文字：502 图标下方品牌文字在 SDK 初始化时设置（见 02 文件 502）。
- 蓝牙推荐：UUID FA87C0D0-AFAC-11DE-8A39-0800200C9A66 Secure RFCOMM；蓝牙类型 1032 或 1056；`startBluetoothRecommend()` + `CarListener.onShowStartPage` 拉连接页。
- 无线：初始化或运行时启用 `withSupportWireless(true)`；5G 信道默认 [36,40,44,48,149] 可设列表；BLE 发射功率 -128~127。
- 有线：USB NCM（不支持 AOA）；wwan0 网段默认 192.168.66.100~255，可用 `ro.hicar.wwan0.network` 指定；防火墙勿拦该网段。
- CarO 对应：无官方 SDK，初始化固定信息在连接协商/设备信息报文里，修改前先核对现有协议字段，不要照 SDK 结构体硬套。
