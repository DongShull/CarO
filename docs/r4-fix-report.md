# CarO r4 修复矩阵

本矩阵汇总 app、core/platform 与首页 UI 批次。全仓扫尾叠加在 `bddb91ea` 之后。以 `66704e6e`（v0.3.63）为基准。会话工作区原先位于 `9600e1a3`，本批专用分支从干净工作区对齐到指定提交。本地 `main` 保持在 `9600e1a3`。

核验方式为逐项读代码、检查调用和引用、查看提交差异以及运行 `git diff --check`。按本批要求，编译、单测、assemble、lint、真机验证、推送、合并和发版均未执行。“已修”指代码和生产调用已静态核验。真车、截图及集中构建待后续验证。

## app 非 UI P1

| 条目 | 真伪核实 | 修法与生产证据 | 提交 | 未修原因或验证边界 | 状态 |
| --- | --- | --- | --- | --- | --- |
| 关蓝牙音乐隔离后 HFP 仍被断，子开关隐藏 | 部分属实。HiCar 有线和无线以及 CarPlay 新会话均经过 `CarBluetoothMusicDrop.start → skipReason(enabled)`，原有会话则持有启动时快照，关闭设置不会停止已排队的断开，界面藏起 HFP 选项 | `AudioSettingsSection → AudioPreferences.dropCarBluetoothMusic → stopForDisabledSetting → endSessionLocked` 取消排队隔离并根据恢复日志重连。子项保持可见，主开关关时显示为禁用。CarPlay 下发 HFP 设置时同步检查主开关 | `4a7d076d`、`68fc8db3` | 车型是否支持蓝牙 Profile 重连由 ROM 决定，待实车验证 | 已修 |
| AUTO 开机不自动选择协议 | 属实。开机入口读历史默认协议，和自动模式的蓝牙识别规则不同 | 经可信开机 Intent 先走已有多手机优先级。单设备 AUTO 查实际 USB，Apple 走有线 CarPlay，无 HiCar USB 时通过 `startAutomaticBootWireless → resolveBluetoothProtocol → startSingleProtocolWithMac` 选择已在线的 iPhone，未命中交给 HiCar 原有前台自动流程 | `9e792fe3` | ROM 若限制在线蓝牙快照，仍依赖后续 ACL 广播 | 已修 |
| Root Wi-Fi 省电只处理一个接口 | 属实。旧实现选择一个接口并持有单个所有权标记 | `RootWifi.reconcile` 遍历 `iw dev` 枚举的有效接口，分别读回省电状态和维护所有权，兼容旧单接口记录。冷启动探测完成、有线以外的前台服务入场和 Root 设置操作都可触发 | `4131683a` | 不支持 `iw` 或接口不支持省电命令时由 ROM 限制，断开的接口保留记录供再次出现时恢复 | 已修 |
| Root 冷启动早期静默失效 | 属实。早期频段决策在探测完成前会跳过已保存偏好，全部关闭时也可能跳过遗留恢复 | `RootOptions.projectionWifiBand` 在探测期间使用已保存频段。CarPlay 选项下发和 HiCar 无线组网直接调用该入口。存在遗留所有权即触发冷启动探测，设置中的重新探测同时恢复 Wi-Fi、白名单与图标。su 超时和失败有日志 | `40df3e81`、`b6774338`、`d1609047` | 待验证实际车机的 su 授权和频段切换 | 已修 |
| 看门狗撤销用户关闭且与电池白名单争用 | 属实。定期巡检会重写无障碍和后台权限，蓝牙哨兵唤醒也会加入白名单 | `PermissionWatchdog.runSweep` 改为报告无障碍绑定并恢复应用连接租约。移除自动补权与旧无障碍名单写回分支及相应测试。哨兵只唤醒，`LocalAdbManager` 检测脚本内容后替换旧版本。向导移除失去消费者的安全设置写权限。保留用户主动触发的车机修复 | `15dd1471`、`ca5cda04`、`510d401c` | 已运行的旧哨兵在应用能连上本机 ADB 并完成替换前仍执行旧脚本 | 已修 |
| 自动主题在静态夜间 ROM 恒深色 | 属实。未收到变化时仍把初始夜间位当成实时信号，主题切换入口也有同样问题 | 启动、配置变化、时钟事件走 `MainActivity.syncTheme → AppSettings.resolveDark`，识别到配置翻转才跟随车机昼夜，否则使用日出日落。两处主题切换入口沿用同一实时信号 | `c8aa5567`、`0ec7cdb4` | 待真机验证静态 ROM 及首次日夜变更 | 已修 |
| 更新渠道切换竞态 | 属实。旧任务可在检查代次后回写状态，也会清掉当前任务的 checking | `selectChannel → checkNowInternal → startCheck` 在串行临界区捕获代次和渠道，结果、退避、checking 只由当前任务发布，旧定时器验证代次 | `72df4899` | 旧 HTTP 请求由已有连接与读超时回收 | 已修 |
| Beta 共存切稳定必失败并无限重试 | 属实。清单请求后把包名差异作为可重试网络失败 | 共存包启动时固定 `BETA_COEXIST` 对应渠道，UI 不提供稳定切换，生产 API 同样拦截 | `1a8330fb` | 稳定版通过独立包更新 | 已修 |
| 安装通道假成功 | 属实。Intent 能解析和启动就提前返回成功，Session 也缺回调截止时间 | UI 发起 `PackageInstaller.Session`。接收器按会话 ID 处理确认、取消、失败和成功，等回调超时释放并导出。删除旧安装 Intent 分支和专供它使用的 FileProvider | `c270cb63`、`0c8fb594` | 等待回调窗口在提交会话时开启，写入会话的 I/O 仍由系统控制。进程死亡后的安装状态未重新关联 | 已修 |
| 归档写失败静默丢行且不自愈 | 属实。打开失败和写失败均曾吞掉，writer 失效后持续丢行 | `LogRecorder.writeLine → SessionLogArchiver.onRawLine` 记录失败、关闭坏 writer、按 15 秒退避重开并在正文标记跳过的行数。归档状态通过诊断设置订阅显示 | `cfa1629c` | 写失败期间原始日志可另行导出，正文欠写行不从原始环形文件回填 | 已修 |
| 公共日志目录看到半成品 | 属实。旧归档同步直接截断公共文件 | MediaStore 在 pending 项完整写入后才发布，并检查更新行数。应用目录临时写完再重命名，当前段和轮转段失败有独立重试 | `a755cc63`、`89657c40` | MediaStore 可能为同名段分配系统重名后缀，归档状态仍显示逻辑段名 | 已修 |
| 崩溃处理可能死锁 | 属实。异常处理器同步等待文件锁、归档锁和公共存储 I/O | 删除自定义同步崩溃处理器，保留 Android 默认处理及冷启动 `saveCrashBuffer` 采集上次崩溃。暂无新日志时保留已有崩溃文件 | `97db07f5` | ROM 关闭 crash 缓冲时仍可能取不到上次崩溃堆栈 | 已修 |
| 一键上报只传当前日志段 | 属实。上报前只读当前归档正文 | 两个诊断入口均调 `DiagnosticsReporter.send → snapshotForReport`，包含当前段尾部、最近两段尾部和上次崩溃，上限明确，统一脱敏后生成相同本地副本和上报正文。失败有日志、结果和退避 | `843e9f01`、`980c2260` | 摘要异常计数仍按当前段，正文按预算截取 | 已修 |
| 启动预热一处失败全停 | 属实。同一线程、同一 try 承担采集、恢复、ADB、看门狗和认证缓存预热 | `CaroApp.onCreate` 分开调度独立的预热与恢复工作，记录各自失败。共享恢复入口分开处理扫描、热点、比亚迪应用与扩展恢复 | `f9eb6d02`、`d04d0ba6` | 未测真机冷启动资源竞争 | 已修 |
| 导出的 MainActivity 可伪造启动 Intent | 部分属实。开机和小组件已有一次性令牌，弹屏与 USB 声明未验证 | `BootStart.surfaceIntent → ConnectionLaunchToken → MainActivity.authorizeLaunch`，USB 使用系统设备表确认实际设备并要求系统 USB 授权。手动停止仍由原抑制层处理 | `959d2da6` | 普通 launcher 启动、系统恢复当前任务和已有 USB 授权的前台识别仍可工作，设备验证不是调用方身份认证 | 已修 |
| 权限 asked 在弹窗前落盘导致永不再问 | 属实。有线与无线通知，以及有线录音，在申请前写永久位 | 有线、扩展和无线走 ActivityResult；返回后才写有界退避，旧永久位退出决策。申请异常、取消和等待超时有日志或可见状态，连接可以重试 | `aef3eb33`、`90da4b39`、`e9b91380`、`775aae22` | 系统拒绝进一步弹窗时须到应用详情授权。超时取消连接等待，系统权限界面由 Android 控制 | 已修 |
| 授权向导判定不一致 | 属实。自定义方向盘绑定漏算，且比亚迪 ADB OFF 在复检与升级启动的解释不同 | `HeadUnitAuthChecker.inspect` 使用与方向盘服务相同的 `anyEnabled`，启动和复检共用比亚迪判定。向导申请错误与回调超时进入可见状态并短退避 | `896aa7de`、`e92009ab`、`df9fee9d` | 首次向导主动选择稍后，仍按原行为记录已展示版本，设置可复检 | 已修 |
| 前台服务类型按权限而非设置 | 属实。HiCar 和扩展都只按系统权限判断 | `ConnectionService/WirelessService → startAudioForeground` 加宿主麦克风开关。扩展服务同时检查麦克风设置和活动后端的定位转发策略，CarPlay 策略使用实际 GPS 转发偏好 | `52f5ac9c`、`f828ce06` | FGS 类型在服务入场计算，投屏中的切换按现有会话设置生效时机处理 | 已修 |

## app P2

| 条目 | 真伪核实 | 修法与生产或删除证据 | 提交 | 未修原因或验证边界 | 状态 |
| --- | --- | --- | --- | --- | --- |
| 死设置与假接线 | 属实。Clarity 仅有定义、残留导入及测试。旧深浅色写入接口、向导布尔字段、Advanced 偏好和看门狗弹窗冷却函数无生产读取 | 删除 Clarity 定义、导入和同名测试，删除其余无调用的定义与对应测试。旧偏好键有有效迁移消费者的原样保留。设置定义与生产读取以 `rg` 交叉核对 | `1ecb4b1e`、`510d401c`、`0c8fb594` | 这里只确认了已识别的 app 非 UI 死设置；附件未提供所称 app P2 子报告或完整符号清单 | 已删 |
| AUTO 有线失败后永久降级 | 属实。持久布尔标志永久参与 `WiredRoutePolicy.decide` | 有线失败回调 `onWiredState → deferTunAfterFailure` 使用进程内 60 秒退避，下一次有线选路到期后重新探测授权和 TUN。切档清理旧标志 | `531caa4b` | 待验证真机自动回连的下一次建链 | 已修 |
| 首次更新检查之后不复查 | 属实。自动检查只接受 Idle | `HostNetworkMonitor.refresh → AppUpdater.checkIfNeeded` 在线时允许刷新超过 30 分钟的结果，同时保留安装和下载状态 | `abea13d6` | 依赖回前台、在线变化或打开更新设置触发，无独立常驻轮询 | 已修 |
| 导出返回假成功或留下半成品 | 属实。MediaStore 不验证发布结果，旧系统直接写目标 | APK 和诊断日志都要求发布结果为 1，旧系统先写临时文件。APK 返回系统实际文件名，导出失败设置 5 秒重试等待 | `c3a2a187`、`7a4774c9`、`6039e335` | 手工诊断导出返回可见失败并允许手动重试，未统一加退避。旧系统 APK 导出到应用外部目录 | 已修 |
| 更新下载失败重试太快或校验失败缺日志 | 属实。校验失败结果可见，快速点击无退避 | 下载异常和校验失败统一进入 `Failed`，记录原因并限制同版本 5 秒内再次下载 | `9df99bbd` | 退避后由车主重新点击，取消下载独立处理 | 已修 |
| Root/启动细节 | 核实了重试仅恢复电池、Root 无结果日志、注册失败静默、一个恢复失败影响后续 | Root 重试执行两类恢复，白名单读回不明保留所有权。启动注册失败有日志，各恢复步骤隔离 | `b6774338`、`d1609047`、`d04d0ba6` | Root 电池恢复依赖下次进程启动、手工重试或开关操作；无定时强制改写系统状态 | 已修 |
| 麦克风开关先写偏好，授权拒绝仍开启 | 属实 | `AudioSettingsSection` 成功回调才写入启用，拒绝有反馈。主页、前台服务和会话继续读取同一持久设置 | `2935feea` | 设置入口已在本轮增加超时与代次隔离，见 UI P2 | 已修 |
| 修改的设置页存在本地旧副本 | 属实 | 音频、Root 开关和协议模式监听 SharedPreferences，滑杆仅在手势期间保存草稿 | `4a7d076d`、`a7a229b6`、`b6774338` | 本轮另对首页和主要设置入口做了迁移，见 UI P2 行 | 已修 |
| 全局回调与异常扫尾 | 部分完成。主界面的有线/扩展授权、无线授权、授权向导以及 APK 安装接入超时；相关启动、归档、上报、更新及 Root 失败有可见状态或日志 | 上述对应生产路径均已核实。连接授权 ActivityResult 超时清理等待，安装结合 Session ID | `90da4b39`、`775aae22`、`df9fee9d`、`c270cb63` | 未替换全仓回调；ActivityResult 晚到结果没有按单个注册代次区分，旋转和旧 ROM 行为仍需验证 | 未修（见原因） |

## 本轮 UI 复核

| 条目 | 真伪核实与当前生产证据 | 状态 | 提交 | 未修原因或验证边界 |
| --- | --- | --- | --- | --- |
| P0 车机信息卡空白 | 属实。核对 `HomeScreen` 的纵向滚动、`CockpitControlDock → HardwareInfoCard → CardBox` 的约束，两处垂直权重都已移除。卡内横向列仍按宽度分配 | 已修 | `5f89ddad` | 待真机截取宽屏与窄屏 |
| P0 空读数伪装为分组标题 | 属实。四组标题独立传入，`HardwareGroup → HardwareField` 对每个字段渲染，空值显示占位。设备轮询异常首次出现时进入诊断日志 | 已修 | `3eae15ca`、`81cd18be`、`aed405c8` | 待实车验证首轮采样 |
| P1 扫码双栏不可达、PIN 尺寸算法假接线 | 属实。旧的高度门槛在纵向滚动里一直不成立。现在 `PrimaryCockpitCard → WirelessPrimaryContent → LinkScanPanel` 按卡片内宽选择，460dp 起走双栏。两种布局实际调用 `QrPinLayout.planWideSplit/plan`，连接码独占全宽并以实际位数和可用宽度限幅 | 已修 | `a7fcdc83` | 较窄卡片使用堆叠。六位 PIN 的 136dp 上限需要足够宽度，实际尺寸待车机对版 |
| P1 多手机首页入口 | 指定基准已有生产调用，`git blame 66704e6e` 指向 `616156077`。当前 `HomeScreen → HomeMultiDeviceBar` 仍传递实际投屏状态 | 已修（基准已接线） | `616156077` | 待真机验证多设备会话 |
| P1 搜索触发 Root 或更新网络副作用 | Root 属实。先匹配后组合，搜索态只有用户主动点击才探测 Root。更新副作用在指定基准已隔离，`CrossCategorySearchResults` 的 UPDATE 分支只渲染跳转行，`VersionUpdatePage` 在打开更新页后组合。宿主网络刷新有独立检查入口 | 已修 | `0f6aa700`、`c78698329` | 搜索仍复用各分类的设置行。其他系统读取或生命周期监听需按各自功能核查 |
| P1 开机自动打开和蓝牙静默互斥 | 部分属实。基准两方向已有执行分支，设置页会在系统操作失败时按旧状态继续写另一个模式。当前 `BootStart.setEnabled` 读回确认，模式选择成功后才更改蓝牙静默，首页与设置订阅同一变化源 | 已修 | `d793c10f`、`01fe3355`、`c9920184` | OEM 对接收器启停限制待实车验证，失败写日志 |
| P1 Muted 对比度 | 属实。按 sRGB 相对亮度复算，旧色在深卡、白底和浅背景分别为 3.93、3.36、2.84。新色在深分段背景与浅分段背景分别为 5.02、5.17 | 已修 | `7ece6aae` | 计算针对实色背景，透明叠层和实车显示待视觉校验 |
| P1 Dock 磁贴算法假接线 | 属实。`CockpitControlDock → resolveDockTileLayout` 读取实际 Dock 内宽，标准及大平板 900dp 起一行四格。小于 326dp 保留逐行回退 | 已修 | `d79ab548` | 待真机检查磁贴文字及空间 |
| P1 顶栏状态徽章算法假接线 | 属实。`HomeScreen → topStatusBadge → resolveTopStatusBadge → HomeTopBar`，扩展协议活动和手动停止也从真实状态选择徽章 | 已修 | `c0636547` | 待真机检查窄顶栏和扩展状态过渡 |
| P1 无障碍重启引导未调用 | 属实。比亚迪首页闲置时等 3 秒，让系统先绑定，再按方向盘/蓝牙静默设置和恢复存储判断是否提示。按钮由用户主动打开，需要时观察真实绑定，30 秒退出等待状态 | 已修 | `8cdb816d`、`bfc52e3c`、`aed405c8` | 需比亚迪车机断电重启验证。是否实际绑定由系统决定 |
| P2 设置本地副本 | 属实。无线、开机、声音、画面、频段、比亚迪、恢复 Wi-Fi、手填地址、AAC 回退、有线档位、方向盘映射、扫描暂停和热点设置改为订阅原配置。保留输入框和拖动草稿 | 已修（所列入口） | `01fe3355`、`d793c10f`、`616ab282`、`de2780da`、`0cf99836`、`44e57d67`、`7132b8cc`、`d52037ad`、`929f8094`、`265bf20a`、`38c9f6b2`、`bfc3abbb` | 设置 UI 用 rg 检查从偏好直接初始化的同一行 remember 本地状态，结果无匹配。此表达式无法证明跨模块、多行和间接副本全部清零 |
| P2 非法选项显示成第一项 | 属实。扩展协议和模式保留查找结果，`Segmented` 仅对范围内索引显示选中。产品明确规定的持久值迁移及默认策略仍适用 | 已修 | `a1f75c8c` | 附件没有其余非法值的键和复现条件 |
| P2 死代码 | 属实。用 rg 确认 Kotlin 生产和测试不再引用 `fillHeight` 与 `PictureSettingsSection`。旧首页占高分支、旧全量画面组合均删除，无从属测试 | 已删 | `5e80943b`、`eaa2c962` | 其他附件未列符号的死代码无法按原子项确认 |
| P2 触控区小于 48dp | 属实。扩大设置搜索清除、帮助入口、分段项高度、日志操作按钮的量度 | 已修（所列入口） | `f304df7a` | 极窄时分段项受父级宽度限制。附件未列其余控件，需真机坐标和焦点遍历 |
| P2 投屏浮层无名焦点 | 属实。等待浮层和解码告警曾用空点击拦截穿透。改为指针拦截，实际取消、停止、返回及重试按钮仍有各自语义 | 已修 | `57a2b92e` | 待触屏及方向键验证 |
| P2 动画门控不全 | 属实。告警文本滚动遵循动画设置，静态模式下连接图标不创建无限动画。核对多手机和诊断点已有档位门控 | 已修（所列入口） | `6f44e9d2`、`d2e88ef6` | 全部动画及极限机型帧时间未进行运行测量 |
| P2 设置麦克风拒绝后仍开启或等待无恢复 | 前批已移除先写后问。本轮两处申请共用单入口，超时恢复可操作状态并更新 launcher 代次，旧结果不能再写麦克风设置 | 已修 | `2935feea`、`9ba8a815`、`53ba5d6c` | 屏幕旋转、重入和系统拒绝行为待验证 |


## core/platform P1

本批叠加在应用批次 `51101056` 之后，`66704e6e` 为其祖先。验证采用源码、调用者和静态差异检查。按本批要求，未编译、未运行单测、assemble 或 lint。

| 条目 | 真伪核实 | 修法与资源释放路径 | 提交 hash | 未修原因或验证边界 | 状态 |
| --- | --- | --- | --- | --- | --- |
| 音频焦点升级覆盖旧请求，拒绝时误报丢焦点 | 属实。Android 请求映射曾先写新对象，策略把升级拒绝当首次拒绝 | `AudioFocusController.request` 按系统结果接管新回调、放弃被替换请求，旧回调按身份过滤。失败保留旧请求和音量并还原策略的 gain。主动放弃或会话关闭释放当前请求。延迟授予以单调时间 30 秒为限，到期撤销，后续新请求可再申请 | `974aa6cd`、`35b8c97b` | 系统拒绝或抛异常时记录日志。系统音频服务以及旧版焦点 API 对升级的实际行为待真机验证 | 已修 |
| HiSight advisory 无回包堵住保活和关键帧恢复 | 属实。按请求类别去重但原先无到期，晚回包淘汰记录也有窗口上限 | `ReceiverSession.onTick` 通过真实 HiSight 层发保活、关键帧提示和 PLAY。advisory 以单调时间 3 秒为限，下次触发或处理应答时过期清理并记日志。晚到或重复的 advisory 应答跳过，正式协商仍按待应答 CSeq 解析 | `66920ea5` | 视频停流自动恢复仍沿用 3 次预算和 3.5 秒间隔，耗尽后按 15 秒保活。首帧和正式协商沿用宿主截止时间。运行期码率提示仍有原参数去重 | 已修 |
| WiFi Direct 回调无超时 | 属实。建组、查组和中途拆组等待会挂起。旧版指定信道已有超时，收尾拆组超时可能跳过信道恢复 | `WirelessController → WifiDirectGroupOwner`。建组和查组回调 3 秒，中途拆组 1.5 秒。过期作废回调，未就绪时上报失败并尝试拆组，已就绪监视在超时后用网卡地址确认。停止取消待执行消息、释放蜂窝请求，收尾拆组最多等 1.5 秒，再给旧版恢复信道最多 3 秒并退出工作线程 | `a0ccba41`、`e6020b17` | WifiP2pManager 没有撤回已受理 createGroup 的独立 API，超时后用拆组与关闭 Channel 恢复。极端系统拒绝拆组时记录失败，下次启动先检查残留组 | 已修 |
| 用户态 UDP 解绑泄漏字节预算 | 属实。`unbindUdp` 从队列删报文却未扣字节，随后空队列的 `takeDatagrams` 会提前返回 | 解绑时遍历移除目标端口报文并归还其实际载荷字节，其他端口队列仍按原预算计数。正常取走全部报文仍清零 | `1e16287c` | 待集中运行多端口交错收发验证 | 已修 |
| MicCapture 启停共锁，HAL 阻塞导致全局占用不释放 | 属实。创建 AudioRecord、启停和释放曾在状态锁下执行，进程占用只能等 HAL 调用结束 | `MicInput → MicCapture.start` 启动移入后台，调用方最多等 3 秒。取消时禁止发布晚到采集并归还该实例的占用令牌。停止和释放动作在状态锁外由领取资源的一方执行，`close` 总等待 1 秒，超时记录状态并比较实例身份归还令牌。迟到的旧实例不能清除后继采集的令牌 | `a321d556` | 超时归还的是应用层占用。永久卡在 OEM 调用中的线程和原生录音资源由系统控制，只有 HAL 返回后才能完成释放 | 已修 |
| DMSDP 控制音频分桶淘汰造成孤儿播放器 | 属实。容量淘汰直接删桶，播放端依赖数据会话结束事件释放 | `SpeakerSession` 淘汰和关闭时带实际分桶会话 ID 与 PCM 统计发 `AudioEvent.Ended`。`AudioOutput.stopSession` 从活跃表和快查缓存移除对应各路，关闭播放器并撤回出声计数。下一包可创建新会话 | `bb2c647a` | 格式变更继续通过 ParametersChanged 关闭旧会话 | 已修 |
| TCP FIN_WAIT_2 和 CLOSE_WAIT 无限占用连接表 | 属实。旧定时器覆盖重传、零窗口探测和 TIME_WAIT，两个半关闭态无截止时间 | `TcpConnection` 进入半关闭时排 60 秒定时，过期先结束连接再通知 `UserSpaceStack.onTick` 回收连接表、监听 backlog 和待 accept 项，保留关闭原因给 USB 执行器。正常收到 FIN 或完成本机关闭时进入原有状态，不继续沿用半关闭定时 | `4d37f0e4` | 本项给两个指定状态加截止时间。其他状态保留原协议与所有者控制 | 已修 |

## core/platform P2

| 条目 | 真伪核实 | 修法与生产或删除证据 | 提交 hash | 未修原因或验证边界 | 状态 |
| --- | --- | --- | --- | --- | --- |
| tuning 接线不全 | 属实。`AudioOutput` 切档只下发水位，队列削峰时间沿用创建时参数。非媒体倍率也绕开配置上限 | `AudioOutput` 在同一锁内选择视频模式及切档参数，经 `AudioPlayer.updateTuning → AudioJitterQueue.updateThresholds` 同步队列水位与时序。倍率由各路播放器配置统一封顶 | `4fcf6d84`、`61021c67` | 当前音轨的构造选项仍由建轨时决定。档位切换不重建音轨 | 已修 |
| AAC 超限或累计解码失败后永久无声 | 部分属实。输入不足曾一直丢帧只记首次，累计解码失败会结束播放器。宿主对致命事件已有摘除逻辑 | `AudioOutput → AudioPlayer.decode` 对 8–64 KiB 的合法输入按容量需求重建。超限丢单帧并周期记日志。取得输入缓冲有固定重试预算，连续 5 次解码失败后等待 2 秒再由新帧触发重建 | `9c78d1a8` | 无法解码的载荷仍会丢弃。MediaCodec 同步构造、停止与释放由系统控制 | 已修 |
| VideoDecoder 占位尺寸 | 属实。SPS 显示尺寸可能裁剪，原先用显示尺寸建 ImageReader 且复用时不比尺寸 | 解码配置和丢失视图的两条生产路径使用 SPS 编码尺寸，尺寸变化或 Surface 无效时按原配置任务的清理顺序重建占位。系统启动尝试沿用每次 2 秒限制，Surface 等待沿用 500 毫秒。迟到的启动异常记日志 | `e8e5cd94` | 需用带裁剪 SPS 和投屏中切换分辨率的流验证具体解码器 | 已修 |
| SocketRunner 写后关闭丢数据 | 部分属实。基准已有写队列排空和 3 秒默认兜底，写完后直接全关可能遇到对端还有入向数据 | `SessionAction.Close → ConnectionResource` 排空后发送 FIN，收尾读到 EOF 且写已完成时关闭。等待期间消费并丢弃对端尾部数据。超过 `stopGraceMillis` 强制关闭并记录未排空的情况。启动回调失败显式记录 | `7405ba35` | 截止时允许中止积压写。成功写入内核和发 FIN 不能证明手机应用已处理 | 已修 |
| 回连广播 GATT 添加服务无回调超时 | 属实。后续服务及广播依赖上一条 GATT 回调 | `ReconnectBeacon → BeaconGattServer` 每次添加最多等 3 秒。回调按当前服务和待处理请求核对，关闭取消计时，超时关闭服务端并用 onFailed 走已有纯广播回退 | `26b69722` | 同步系统调用的返回和 Android 主线程调度仍由系统控制 | 已修 |
| 旁查：LE 配对入口的 GATT 和广播回调 | 属实。加服务与启动广播共用异步启动链，缺最终截止时间 | `LePairingSession → LePairingPeripheral` 给启动链 5 秒。超时关闭 GATT，尝试停止正在启动的广播，晚到成功再停一次。失败经 onFailed 返回会话 | `d2ead79e` | Android 配对确认画面由系统和车主管理，本项限制的是入口启动 | 已修 |
| 旁查：回连 BLE 广播无启动回调 | 属实。启动失败只依靠蓝牙栈报告 | `ReconnectBeacon → BleBeacon` 3 秒后取消、返回可重试失败，晚到成功再停。手动停止撤销计时 | `1a4e8d3b` | 已在广播的实例按会话生命周期停止 | 已修 |
| RFCOMM 失败不关闭 | 部分属实。IOException 和权限异常原先关闭了 socket，其他运行时异常和 connect 无回包没有统一终止，失败状态可继续留在客户端对象上 | `WirelessController → RfcommClient` 以 10 秒限制取设备到 connect 完成。失败和超时原子封闭客户端、清空待写队列、摘下并后台关闭待连接 socket。迟到的连接不交付，协议仍走 onConnectFailed 原恢复链 | `2beac07b` | 读循环和已连接的空闲写队列由连接所有者关闭，现有写排空上限为 1.5 秒 | 已修 |
| Coordinator 注册和异步切换竞态 | 属实。挂回调前即公开后端，注销先从表中删除。HiCar 的 stop/yield 会异步排队，基准仍立刻启动目标 | `ProjectionRegistry → ProjectionCoordinator` 注册挂监听后才发布，失败回滚。注销停止失败或仍活跃时保留登记。切换在其他后端继续活跃时返回 Busy，不让目标与旧后端并占资源 | `0ceef977` | 异步让出完成后由现有主界面或多设备调用方重试。未把绕过协调器的独立自动启动入口并入该事务 | 已修 |
| 死代码：档位微特效开关 | 属实。表项只通到无人读取的 `DeviceProfile` 属性 | 移除属性、档位字段和三个默认值。没有从属单测 | `48f84850` | 现有 `enableUiAnimations` 有界面生产消费者 | 已删 |
| 死代码：蓝牙旧连接态判断 | 属实。`linkUp` 只在断言中调用。生产用 `linkConnected`，仅认可已连 | 删除旧函数、相关断言及只服务于该断言的导入 | `d5189feb` | 保留有生产调用的已连判断 | 已删 |
| 死代码：PCM 单字节序探针 | 属实。`meanAbsDelta` 无生产或测试调用 | 删除该探针。音频解包继续使用 `looksLikePcm` 的双字节序单遍扫描 | `6b3f479a` | 无对应单测和引用 | 已删 |
| 死代码：用户态 TCP 废弃辅助函数 | 属实。`rewindTo`、`snapshotLength`、`bufferedForWindow`、`TcpHeader.writeChecksum` 无消费者 | 移除定义和多余导入。生产通过现有重传逻辑、通告窗口计算和栈的 IPv4 伪首部校验路径工作 | `2343f8b2` | 无对应单测和引用 | 已删 |
| 假接线：车机主动 Nearby WiFi 断开请求 | 属实。`requestWifiDisconnect` 仅被单测和 README 引用，不在生产收尾链 | 删除请求方法、只服务于它的应答状态及事件，并删相应测试和说明引用。继续回应手机主动发来的断开请求 | `145eeaac` | 生产收尾继续使用原会话和连接关闭动作 | 已删 |
| 附件其余 P2 组 | 无法逐条核实。附件称 18 组，但只点明 8 类并以“等”结尾，无其余组名、位置或明细 | 上表单列了通过源码实际核实的旁查问题。源码扫描中仅供协议测试的探针和公开库 API 无法仅凭调用次数判定为审查所指的假接线 | — | 缺少完整 18 组条目，无法确认其余原项已覆盖。全仓系统等待和未触及的设置页亦不作通过结论 | 未修（见原因） |

## 本轮跨模块复核及未闭环项

| 条目 | 真伪核实与当前生产证据 | 状态 | 提交 | 未修原因或验证边界 |
| --- | --- | --- | --- | --- |
| 启动、Root、蓝牙与前台服务 | 沿 `MainActivity.authorizeLaunch → handleLaunch → startAutomaticBootWireless` 复查 AUTO 和来源校验。核对 `CaroApp → RootWifi.reconcile`、`PermissionWatchdog.runSweep`、`AudioPreferences → CarBluetoothMusicDrop.stopForDisabledSetting` 及两类前台服务实际读取启用条件 | 已修 | 见 app 非 UI P1 各行 | 开机广播、Root 授权和实际蓝牙 Profile 依赖 OEM |
| 更新和诊断 | 沿 `AppUpdater.selectChannel/checkNowInternal/startCheck` 核对代次，`ApkInstallReceiver` 核对会话 ID 和超时。沿 `LogRecorder → SessionLogArchiver` 核对写失败后退避，沿 `DiagnosticsReporter → snapshotForReport` 核对历史片段进入正文 | 已修 | 见 app 非 UI P1/P2 各行 | 系统安装中进程被杀后仍无会话重新关联。Android 存储和安装行为待执行验证 |
| core/platform 资源与回调 | 对照各行继续追踪了 `HiSightReceiver.expireAdvisoryLocked`、`AudioFocusPolicy` 延迟焦点计时、`WifiDirectGroup` 建组/查组/拆组等待、`MicCapture.start/close`、`UserSpaceStack.unbindUdp/onTick`、`SpeakerSession → AudioEvent.Ended`，以及 BLE/GATT、RFCOMM 的启动/关闭路径。CarPlay 的 P2P 和本地热点等待另有 `WifiP2pGroupManager.await` 与 `LocalOnlyHotspotManager.awaitStart` | 已修（点名链路） | 见 core/platform 各行，另有 `e5c5c8ca` | OEM 同步调用阻塞、晚回调与断电恢复仍须运行验证。协调器以外的启动事务边界见对应 P2 行 |
| 新发现的比亚迪授权修复回调等待 | 属实。设置按钮在旧回调缺失时一直禁用。页面等到 120 秒显示失败并解除等待，离开页面失效令牌，迟到结果无法更新新请求的状态 | 已修（界面等待） | `edd912c9` | 现有后台 ADB 操作仍按控制器的握手/读超时收尾，页面超时不撤回已交给车机的操作 |
| 211 处异常吞没的全仓结论 | `git grep -n runCatching 66704e6e -- app/src/main` 为 211 行，本轮结束 `rg -n runCatching app/src/main` 为 203 行。首页、无障碍、录音设置、投屏昼夜和码率/关键帧请求的失败现有日志或状态。诊断剪贴板失败由调用方显示结果。计数包含已有异常处理的安全降级 | 未修（全量） | `81cd18be`、`9ba8a815`、`a4b456c3`、`bfc52e3c`、`9e425583`、`e5c5c8ca`、`aed405c8` | 仍有未逐一分类的既有分支，如 `DeviceProfile` 硬编能力探测、`ExtensionSnapshotRefresher` 回调、扩展前台服务资源释放。不能从匹配行数推断剩余静默异常数 |
| 系统回调和取消的全仓结论 | 有线/扩展授权、无线授权与授权向导均查到 120 秒等待退出，APK 安装按 Session ID，设置麦克风另有代次。附件点名的 Wi-Fi Direct、GATT、HiSight 与 Mic HAL 有上面的调用链证据 | 未修（全量） | `90da4b39`、`775aae22`、`df9fee9d`、`c270cb63`、`53ba5d6c`，及 core/platform 对应行 | MainActivity、无线授权及向导的落后 ActivityResult 仍需逐入口做授权请求代次隔离。系统设置页与系统授权对话框由平台控制 |
| UI、app、core 未随附件提供的细项 | 附件 UI P2 引用子报告，app 标题写 19 条要点，core 写 18 组 P2。当前附件只有摘要和示例，仓库 r4 矩阵已列出能识别的条目 | 未修（明细缺失） | — | 无子报告、组名或符号，无法建立其余原项的逐一映射 |
| 真机和截图闭环 | 布局、焦点、工况与截图须在运行界面核对 | 未修（验证待执行） | — | 本轮约束为只做源码及静态差异检查，集中构建和设备验证待后续 |
| 批次并行及集中编译问题 | 本轮串行提交，检查 `git log`、`git diff --check`、源码调用和已删引用 | 已修（本轮交付流程） | 见本轮各代码提交 | 按要求保留集中构建，运行验证仍待安排 |

## DiLink3 日志修复与集中验证

本节叠加在静态复核链尖 `b1610f64`。以上 75 条为前四批的静态核实记录。本节的日志现象取自 2026-12-13 DiLink3 摘要。有线日志 1121 中，0.3.62 为 HIGH 1920×990@60、9,000 kbps，0.3.63 为 LOW 1280×660@30、4,000 kbps。

| 问题 | 根因及生产调用链 | 修法 | 提交 | 验证方式及边界 |
| --- | --- | --- | --- | --- |
| 首页 Dock 编译失败 | `HomeScreen → CockpitControlDock` 的内层 Column 作用域屏蔽外层布局约束 | 在 `BoxWithConstraints` 中取实际宽度，供内层磁贴布局使用 | `ab5a7f68` | Debug Kotlin 编译与 lint |
| CarPlay 认证后超时单测偶发失败 | 环回测试收到首条配对响应前已经用完 250ms 测试时限 | 预生成客户端密钥，给握手留出 2s，认证成功后仍等待超过该门限 | `9fce4644` | `AirPlayTimeoutsTest` 全量执行 |
| P0 长期锁 LOW | `DeviceProfile.ensureDecodeBenchmark → DecodeBenchmark.run → DeviceProfilePolicy.classify`。无结果曾被当作 LOW，缺少基准时也强制保守档 | 15 秒超时并丢弃迟到结果，按历史实测或硬件能力估档。测量值按指纹和时间校验，空结果与 LOW 不进入持久基准缓存。设置入口重测成功后即时发布 | `3cb80e1d` | 判档、校准保留、缓存时效单测。DiLink3 的实际测量值与帧率待运行确认 |
| 无线投屏中插 USB 无法切有线 | `MainActivity → ConnectionController.checkPlug` 确认接入后曾拒绝切换无线会话 | 实际插线走 `WirelessController.handoffToWired → maybeFinish → ConnectionController.onUsbAttached`。重枚举沿用拔插闸门，清除已有手动停止需确认实际插线，调度前复查同一 USB 设备仍存在 | `6ffef66c` | 闸门单测。HiCar 真机拔插、重枚举和权限流程待验证。Apple/扩展协议的交接仍使用既有路径 |
| 有线 Surface 反复重建 | `ProjectionView → VideoDecoder.setSurface`。有线设置也禁用了占位输出，视图销毁会立即拆解码器。焦点恢复可重复设置已隐藏的系统栏 | 有线启用占位输出和热换。热换失败先撤销无效输出，合并重建并在新 Surface 稳定 150ms 后请求关键帧，解码器沿用既有卡死恢复。焦点恢复时按栏可见性处理 | `f403d914`、`cf22c8ff` | 恢复回调代次、解码与重放策略单测。新热换路径需真车验证，90px 导航栏和昼夜变更与具体销毁事件的对应关系需要运行时追踪 |
| 通话 AGC 读回无效 | `MicCapture → CallMicGain → PCM` 已有软件补偿，旧日志只说硬件未启用，过峰时会硬削波形 | 读回后记录实际 AGC 路径，复用现有软件算法。软件 RMS 目标 -20dBFS，无 AEC 时增益封顶 1.6×，瞬态整块衰减到 -3dBFS | `79b561ec` | 增益曲线、瞬态波形比例、两极限幅单测 |
| 虚拟 Modem 建流失败信息不足 | `VirtualModemSession → ReceiverSession`。绑定、请求、响应与两路音频状态缺少统一记录 | 记录 256/512 通道、阶段、响应码及绑定与协商超时原因。关超时通道，等待手机新 OPTIONS 重新建流。分类进入 `DiagnosticsReporter` 摘要 | `1ee32ca7` | DMSDP 建流与超时分类单测。HFP 等待超时后按原策略放行，手机是否重发与本次通话能否恢复待真车验证 |
| 普通延迟统计被标异常 | `AudioOutput → DiagnosticsLogPipeline`。周期统计带累计欠载，文本分类每次重复标异常 | 保留周期 I 级统计。新增丢弃达到 40ms 或新增欠载达到 1 次发 W，放空与播放器失败仍发 W | `e303d241` | 诊断分类单测覆盖历史累计值和 W 级日志 |
| Choreographer Slow dispatch | `HardwareInfoCard.produceState → readHardware` 的五秒采样本来就在 IO。旧实现仍在 Compose 或主线程格式化部分读数并写采样失败日志 | 把本次采样的信道、运行时长格式化和异常日志放进 IO。主线程发布读数 | `c703e20a` | 源码复核主线程边界。13 次 Slow dispatch 的来源需要帧追踪，现有日志摘要无法归因给车机信息卡 |
| 扩展快照隔离单测在注册时退出 | `ProjectionCoordinator.register` 现在会先验证状态，测试在夹具注册前就抛异常 | 测试夹具注册成功后再启用故障，继续验证生产刷新器隔离故障后端 | `048052b9` | `ProjectionRegistryIsolationTest` |
| HiSight API 23 签名检查失败 | 待应答记录的 Kotlin 数据类生成 `Long.hashCode(long)`，该静态方法需要 API 24 | 用普通私有类保存应答类别和截止时间，调用方只使用字段 | `9050a417` | `:core:hisight:animalsnifferMain` 与 HiSight 单测 |


### 未完成项

- DiLink3 真机拔插、Surface 热换、AGC 听感、通话关键阶段和 60fps 上屏验证待执行。没有提供带栈或线程时间线的原始 trace，无法把 13 次 Slow dispatch 或 20 次 Surface 丢失逐次对应到导航栏、焦点或昼夜事件。
- 本批插线接管覆盖 HiCar。有线 CarPlay 与其他扩展协议仍遵循各自现有的互斥策略。
- 四批静态矩阵仍保留全仓异常、授权回调及附件未提供细目等未闭环项。真机和截图由后续批次验收。

### 最终集中验证结果

- 代码链尖 `9050a417`，以 `b1610f64` 为本批起点。最终 Gradle 调用成功。全量 JVM 与 Android Debug 单测实际执行，1,819/1,819 通过，0 跳过。包含 CarPlay、桌面工具及蓝牙探针两种 Debug 风味。
- Android CI 对应的 Debug lint（app、platform、CarPlay）合计 0 error，现有 baseline 保留。7 个 core 模块的 AnimalSniffer API 23 签名检查全部通过。
- `assembleDebug` 成功。启用 CarPlay 的 `app/build/outputs/apk/debug/app-debug.apk` 为 23,238,513 字节（22.16 MiB），使用仓库默认调试版本元数据 0.3.0/300。
- 矩阵 86 行（前四批 75 行，本批 11 行），118 个去重提交引用均可从本批历史到达。本地分支完成交付，未推送、未合并、未发版。
