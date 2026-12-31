# 新车型适配模板（vehicles/_template）

复制本目录为 `vehicles/<车型id>/`（车型 id 只允许小写字母、数字、下划线、短横线），按以下步骤接入魔改安卓车机：

1. 修改 `build.gradle.kts` 的 `namespace` 为 `org.caro.receiver.vehicle.<车型id>`；
2. 实现 `org.caro.receiver.vehicle.api.VehicleProvider`（提供无参构造）与 `Vehicle` 八组能力；
   拿不到的能力返回 `null`，底座的通用兜底会如实按「不支持 / 未知」处理，绝不伪造成功；
3. 在 `src/main/resources/META-INF/services/org.caro.receiver.vehicle.api.VehicleProvider` 写入实现类全限定名，
   底座 `VehicleRuntime` 会用 `ServiceLoader` 自动发现；
4. 构建时用 `-Pcaro.vehicle=<车型id>`（或环境变量 `CARO_VEHICLE`）把本模块加入安装包；
   不传时默认行为不变（仍用内置比亚迪适配 + 通用安卓兜底）；
5. 运行时可被设置项 `vehicle_override` 手动覆盖（用户设置 > 车型默认 > 通用默认）。

完整接入说明与依赖边界见 [`docs/VEHICLES.md`](../../docs/VEHICLES.md)。
