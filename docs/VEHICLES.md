# 车型适配接入说明（vehicles/）

CarO 采用三层结构：

```
base/          通用底座（原生安卓，不认车型、不认协议细节）
├─ app/        宿主：首页/设置/多协议协调器/车型与协议间数据中转
├─ platform/   解码/音频/麦克风/蓝牙/WiFi/USB/显示几何等通用能力
├─ contract/   两套插槽契约：协议契约（core/projection-api）+ 车型契约（base/contract/vehicle）
└─ tools/      联调探针（不进安装包）
protocols/     协议手指（只依赖 base/contract + base/platform）：hicar、carplay、carlink、carlife
vehicles/      车型适配（魔改安卓车机，只依赖 base/contract + base/platform）：byd、generic、新车型
```

## 依赖铁律

- `protocols/*` 不依赖 `vehicles/*`；`vehicles/*` 不依赖 `protocols/*`；
- 只有 `base/app` 同时握两套契约做中转（档位 → HiCar 506、歌名 → 仪表、方控 → 当前协议等）；
- `vehicles/*` 只依赖 `base/contract` 与 `base/platform`：不自带 ADB 钥匙（向 `VehicleHost.adb` 申请），
  不直接碰协议或扩展设置；
- 拿不到的能力一律返回 `null` / `Gear.UNKNOWN` / `OutputResult.Unsupported` 并写日志，**绝不伪造成功**。

## 车型契约八组（纯 JVM，见 `base/contract/vehicle`）

1. **识别与默认值**：`VehicleProvider.matches(VehicleFingerprint)`、`VehicleIdentity.defaultOf(VehicleSetting)`；
   优先级固定为 用户设置 > 车型默认 > 通用默认；
2. **显示**：`VehicleDisplay`（安全区 `safeInsetsPx`、DPI `preferredDpi`）。`MirrorFrameSpec` 仅保留接口兼容性，HiCar 镜像按悬浮窗可用区域布局；
3. **方控**：`VehicleWheelKeys`（厂商私有键码表、配对语音键去重、直通键、日志键名、系统广播翻译）；
4. **无障碍保活**：`AccessibilityKeepAlive`（真绑定状态、假绑定自愈、设置入口）；
5. **车辆信号**：`VehicleSignals`（档位/驻车/车速/昼夜快照与订阅，拿不到报未知）；
6. **车辆输出**：`VehicleOutputs`（仪表歌名 `ClusterSongOutput`、来电浮窗屏蔽租约 `CallPopupShield`、
   应用让位 `AppYieldOutput`；不支持返回 `Unsupported`）；
7. **生命周期**：`VehicleLifecycle`（开机广播、自启引导深链、点火熄火钩子）；
8. **网络**：`VehicleNetwork`（热点复用凭据、扫描暂停的车型差异）。

设置存储：偏好文件名与键名沿用存量值（车型适配自己保管访问层，底座通过 `Vehicle.currentSetting` 读取生效值，
不碰车型键名）；新增车型请勿修改既有键名。

## 新增一个车型

1. 复制 `vehicles/_template/` 为 `vehicles/<车型id>/`，修改 `build.gradle.kts` 的 `namespace`；
2. 实现 `VehicleProvider`（无参构造）与 `Vehicle`，按需实现八组能力；拿不到的能力返回 `null`；
3. 在 `src/main/resources/META-INF/services/org.caro.receiver.vehicle.api.VehicleProvider` 写入实现类全限定名；
4. 构建时启用：
   ```bash
   ./gradlew -Pcaro.vehicle=<车型id> :base:app:assembleDebug
   # 或环境变量 CARO_VEHICLE=<车型id>；多个车型用逗号分隔
   ```
   不传 `-Pcaro.vehicle` 时默认行为不变（内置比亚迪适配 + 通用安卓兜底）；
5. 运行时按指纹自动选择；设置项 `vehicle_override` 可手动覆盖车型（空 = 自动）。

模板目录不会被构建（Gradle 不会 include `_template`），只作为新车型起始骨架。

## 联调与日志

- 全量日志：点击、收发报文、车上数据、翻译过程（原始值 → 中性值 → 协议值 → ack）全部记录；
  脱敏只跟诊断页眼睛开关走，一键上报强制脱敏；
- 车型适配日志通过 `VehicleHost.log` 写入，日志 tag 与字段名保持稳定，不打印任何密钥或个人信息。
