# OpenHC 可插拔协议扩展架构说明

OpenHC 的核心永远是**纯净、轻量的华为 HiCar 协议栈**（`:core:nearby` / `:core:auth` / `:core:dmsdp` / `:core:hisight` / `:core:session`）。

为了在未来能够按需挂载其他车机互联协议（例如 Android Auto 或外置 MFi 芯片的 CarPlay），同时确保**随时一键切割、零代码残留、不污染华为 HiCar 核心**，仓库现已建立独立契约模块 `:core:projection-api` 与动态构建插槽。

---

## 1. 模块分层与隔离边界

```text
OpenHC/
├── core/
│   ├── common/              # 公共字节工具、加密原语、ADB 客户端
│   ├── projection-api/      # 【纯 JVM 契约层】零安卓依赖、零 HiCar 依赖
│   └── nearby / auth / dmsdp / hisight / session   # 华为 HiCar 核心（独立封闭）
├── platform/                # 共用硬件能力：VideoDecoder（已实现 ProjectionVideoSink）、
│                            # AudioPlayer、AudioFocusController、MicCapture、Wi-Fi、蓝牙、方向盘键
├── extensions/              # 可选扩展协议目录（默认空；随时可整体删除）
│   └── <扩展名>/            # 例如 extensions/android-auto/
└── app/                     # 宿主应用：ProjectionRegistry 通过 ServiceLoader 自动发现扩展
```

**关键隔离原则**：
1. `:app` **绝不直接 `import` 任何扩展协议的类名**，而是只依赖 `:core:projection-api`。
2. 扩展模块只允许依赖 `:core:projection-api` 和 `:platform`（复用视频硬解、音频焦点、热点/直连、蓝牙、麦克风），禁止反向依赖 `:core:hisight` / `:core:session`。
3. 宿主中的 `ProjectionRegistry` 通过 `ServiceLoader<ProjectionExtensionProvider>` 加载扩展，且对每个扩展的加载做了异常隔离——即便某个扩展初始化失败，也绝不影响核心 HiCar 的启动和投屏。

---

## 2. 如何接入一个新扩展协议

1. 新建目录 `extensions/<扩展名>/`（名称仅允许小写字母、数字、下划线或短横线，例如 `extensions/demo`），编写 `build.gradle.kts` 并依赖 `project(":core:projection-api")` 与 `project(":platform")`。
2. 实现 `ProjectionBackend`（视频帧直接喂给实现 `ProjectionVideoSink` 的 `VideoDecoder`，输入统一接收 `ProjectionInput`）。
3. 实现 `ProjectionExtensionProvider`（须提供无参构造，`protocol.builtIn` 必须为 `false`）。
4. 在扩展模块的 `src/main/resources/META-INF/services/io.github.gcbond.openhc.projection.api.ProjectionExtensionProvider` 中写入实现类的全限定名。
5. 打包时启用扩展：
   ```bash
   ./gradlew -Popenhc.extensions=<扩展名> :app:assembleRelease
   # 或通过环境变量：
   OPENHC_EXTENSIONS=<扩展名> ./gradlew :app:assembleRelease
   ```
   诊断日志中的 `BUILD_FEATURES` 会自动记录本次安装包启用的扩展列表（默认 `扩展协议=无(纯HiCar)`）。

---

## 3. 如何随时彻底切割扩展

无需修改 `:app`、`:platform` 或任何 HiCar 核心代码，只需二选一：
- **构建期关闭**：构建时不传 `-Popenhc.extensions`（或留空），Gradle 根本不会把 `:extensions:*` 加入工程依赖图，APK 回到 100% 纯净原版 HiCar；
- **源码级移除**：直接删除 `extensions/<扩展名>/` 文件夹即可，仓库其余代码零报错、零残留。
