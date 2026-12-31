# CarO 可插拔协议扩展架构说明

CarO 的核心永远是**纯净、轻量的华为 HiCar 协议栈**（`:protocols:hicar:nearby` / `:protocols:hicar:auth` / `:protocols:hicar:dmsdp` / `:protocols:hicar:hisight` / `:protocols:hicar:session`）。

为了在未来能够按需挂载其他车机互联协议（例如 Android Auto 或外置 MFi 芯片的 CarPlay），同时确保**随时一键切割、零代码残留、不污染华为 HiCar 核心**，仓库现已建立独立契约模块 `:base:contract:projection-api` 与动态构建插槽。

---

## 1. 模块分层与隔离边界

```text
CarO/
├── protocols/hicar/
│   ├── common/              # 公共字节工具、加密原语、ADB 客户端
│   ├── projection-api/      # 【纯 JVM 契约层】零安卓依赖、零 HiCar 依赖
│   └── nearby / auth / dmsdp / hisight / session   # 华为 HiCar 核心（独立封闭）
├── base/platform/                # 共用硬件能力：VideoDecoder（已实现 ProjectionVideoSink）、
│                            # AudioPlayer、AudioFocusController、MicCapture、Wi-Fi、蓝牙、方向盘键
├── extensions/              # 可选扩展协议目录（默认空；随时可整体删除）
│   └── <扩展名>/            # 例如 extensions/android-auto/
└── base/app/                     # 宿主应用：ProjectionRegistry 通过 ServiceLoader 自动发现扩展
```

**关键隔离原则**：
1. `:base:app` **绝不直接 `import` 任何扩展协议的类名**，而是只依赖 `:base:contract:projection-api`。
2. 扩展模块只允许依赖 `:base:contract:projection-api` 和 `:base:platform`（复用视频硬解、音频焦点、热点/直连、蓝牙、麦克风），禁止反向依赖 `:protocols:hicar:hisight` / `:protocols:hicar:session`。
3. 宿主中的 `ProjectionRegistry` 通过 `ServiceLoader<ProjectionExtensionProvider>` 加载扩展，且对每个扩展的加载做了异常隔离——即便某个扩展初始化失败，也绝不影响核心 HiCar 的启动和投屏。

---

## 2. 如何接入一个新扩展协议

1. 新建目录 `protocols/<扩展名>/`（名称仅允许小写字母、数字、下划线或短横线，例如 `protocols/demo`），编写 `build.gradle.kts` 并依赖 `project(":base:contract:projection-api")` 与 `project(":base:platform")`。
2. 实现 `ProjectionBackend`（视频帧直接喂给实现 `ProjectionVideoSink` 的 `VideoDecoder`，输入统一接收 `ProjectionInput`）。
   - 如需在「设置 → 诊断」里自动拥有独立筛选按钮（例如未来接入 **ICCOA CarLink** 时的 `[CarLink]`）并与 App 运行日志分离，只需在 `ProjectionProtocol.logProfile` 中声明 `ProjectionLogProfile(channelId, badge, tagPrefixes)`，并可按需覆写 `ProjectionBackend.formatDiagnosticLine(tag, message)` 提供专属中文语义解析；无需改动 `:base:app` 诊断界面任何代码。
3. 实现 `ProjectionExtensionProvider`（须提供无参构造，`protocol.builtIn` 必须为 `false`）。
4. 在扩展模块的 `src/main/resources/META-INF/services/org.caro.receiver.projection.api.ProjectionExtensionProvider` 中写入实现类的全限定名。
5. 打包时启用扩展：
   ```bash
   ./gradlew -Pcaro.extensions=<扩展名> :base:app:assembleRelease
   # 或通过环境变量：
   CARO_EXTENSIONS=<扩展名> ./gradlew :base:app:assembleRelease
   ```
   诊断日志中的 `BUILD_FEATURES` 会自动记录本次安装包启用的扩展列表（默认 `扩展协议=无(纯HiCar)`）。

---

## 3. 如何随时彻底切割扩展

无需修改 `:base:app`、`:base:platform` 或任何 HiCar 核心代码，只需二选一：
- **构建期关闭**：
  - GitHub Actions 网页手动打包：取消勾选 **「包含 CarPlay 扩展模块」**（或将仓库 Variable `CARO_INCLUDE_CARPLAY` 设为 `false`）；
  - 本地命令行：构建时不传 `-Pcaro.extensions`（或留空），Gradle 根本不会把 `:protocols:*` 加入工程依赖图，APK 回到 100% 纯净原版 HiCar；
- **源码级移除**：直接删除 `protocols/<扩展名>/` 文件夹即可，仓库其余代码与 CI 流水线零报错、零残留；
- **运行时一键熔断**：在车机 App 进入 **设置 → 扩展协议**，关闭对应扩展开关即可立刻停止会话、释放全部无线/蓝牙/音频资源，并在首页隐藏入口。

---

## 4. CarPlay 扩展凭据安全注入（零凭据入库）

`:protocols:carplay` 基于 GPL-3.0 协议的 DiPlay / xcertplay 纯 Kotlin 核心（已剔除 C/JNI、HUD 与 UI 外壳），**仓库与公开代码树禁止存放任何 `.p7b` / `.pk8` 私有凭据文件**（`tools/check_public_tree.py` 会强制拦截）。

如需在自己的 GitHub Actions 构建中为 CarPlay 扩展注入运行凭据，请在自己仓库的 **Settings → Secrets and variables → Actions** 中新增两个 Repository Secrets（Base64 编码）：
- `CARPLAY_MFI_CERT_B64`：扩展凭据证书的 Base64 内容
- `CARPLAY_MFI_KEY_B64`：扩展凭据私钥的 Base64 内容

构建阶段流水线会在临时隔离目录解码并打入安装包，打包结束后立即通过 `if: always()` 清理临时文件；若未配置这两个 Secrets，安装包依然正常编译且华为 HiCar 完全不受影响。
