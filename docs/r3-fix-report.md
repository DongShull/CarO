# R3 全修与前端 UI 整体重构记录（v0.3.63 前置）

基线：`origin/main` 241d3cf4（v0.3.63）。工作分支从上一会话分支合并 v0.3.63 后继续，未 push、未合并 main、未发版。

## A. 前端 UI 对版（ui-final.html 为唯一视觉标准）

| 页面/状态 | 落地内容 | 代码级对版 |
|---|---|---|
| 顶栏 | 双弧 Logo + CarO + 自动回连徽章 + 琥珀提示胶囊（超长跑马灯，点击看全文）+ 主题单图标 + 设置 | 是 |
| 首页左卡 | 0.3.40 八态主视觉 `LinkTotem/LinkHero`：空闲、插线、扫码（二维码+放大六位码）、连接中三步、配对、投屏、警告、断开、恢复 | 是 |
| 首页右栏 | 自动回连/车机声音/画质档位/开机自启四紧凑开关 + 车机信息面板（设备/显示与投屏/无线网络/蓝牙 四组两列） | 是 |
| 配色 | 墨蓝炭黑底、品牌蓝 #4D6BFE、语义状态色、深浅双主题、低饱和图标磁贴、径向环境光 | 是 |
| 设置页 | 五分类（通用/连接/车辆/维护/日志）+ 侧栏图标磁贴 + 搜索图标展开 + 侧栏更新卡双渠道（稳定/测试，仅 Gitee） | 是 |
| 日志页 | 详情区撑满、标题栏右侧来源/筛选/工具下拉、一键上报、脱敏开关不关菜单 | 是 |
| 启动动画 | 系统启动屏 + 双弧汇聚 1.6s、流光/圆点/涟漪、低内存/省电降级、浅色启动不闪深色 | 是 |
| Root 标识 | Logo 中环变绿 #30D158，外环/中心保持品牌蓝；桌面 Root 别名随检测结果同步 | 是 |
| 二维码/配对码 | 二维码 4 模块标准静区、按可用尺寸铺满；六位码放大到 72dp 级别 | 是 |
| 旧 UI 清理 | 删除 `BridgeHero.kt`/`CockpitGlass.kt`、Bridge 色板/字符串与旧 Bridge 命名的扫描/配对覆盖层；`grep Bridge` 无残留 | 2dfadb46 |

说明：本轮为代码级对版与编译/单测验证，未真机截图；视觉像素级验收仍需在 1280×720、1024×600、844×390 三种车机屏上复核。

## B. r3-audit 逐项

### P0

| 问题 | 修法 | 提交 | 验证 |
|---|---|---|---|
| VideoStats `interFrameJitterMaxNs` 不清零，一次抖动后码率/帧率/分辨率永久锁死 | 窗口重置补清零；补窗口重置单测 | 54582332 + 03611d22 | `VideoStatsAndPolicyTest` 通过 |

### P1

| 问题 | 修法 | 提交 | 验证 |
|---|---|---|---|
| UI 左卡仍是桥梁 | 删除 BridgeHero，八态连接卡重做 | 624ca9ff | 代码级对版；旧组件 grep 无残留 |
| 更新元数据白名单只有 gitee.com，raw 302 到 CDN 被拒 | 白名单补 `raw.giteeusercontent.com`（实测 302 host），清单/安装包/校验和共用；报错区分用途 | 5309e1d3、9d298d8d | `AppUpdaterTest` 覆盖 CDN 302、拒绝陌生 host；curl 实测 main/beta 均 302 到该 host 后 200 |
| 通话尾音抑制被持续包刷新，整通静默 | 抑制窗从置位时刻起算，包不再刷新；16k 单声道仅在语音焦点下判通话 | 4d592e26 | `AudioOutputLimitsTest` 通过 |
| HFP 隔离被虚拟 Modem ready 永久门控 | Modem 12s 未就绪按失败放行 HFP；就绪态在通话/下行结束复位 | 76976412 | 平台编译 + HFP 既有单测通过 |
| 5GHz Root 开关在 AUTO 下等价无-op | 开关真正忽略劣化、每次决策清劣化；硬件不支持仍回退 | e47491ee | 代码级；设置文案明示 |
| 弱信号降档匹配不到热点/直连链路 | Root 读 `iw station dump` 的 RSSI 兜底，10s 刷新；仍保留客户端 Network 匹配 | 33538128 | `ProjectionWifiQualityTest` 通过 |
| Root 64KB 输出上限 bug 使大命令整单失败 | 超限后继续读并丢弃，不再负长度 write；多 su 候选逐个尝试 | 33538128 | `RootPolicyTest` 通过；编译 |
| WiFi 省电只认 managed、依赖 iw 无反馈 | 支持 managed/AP/P2P；设置页回显 iw 是否可用 | 33538128、e47491ee | 编译；文案反馈 |
| Root 检测每冷启动弹授权 | 仅曾开过 Root 选项才冷启动探测；进设置页才懒检测；加“重新检测” | 33538128 | 代码级 |
| 有线音画被无线 380ms 下限拖偏 | `forTier(wireless=false)` 减去 310ms 缓冲，HIGH 目标 120ms；补单测 | 08de3ef8 | `AudioDeepBufferAndVideoActivityTest` 通过 |
| 回连扫描无总期限 | 扫描 60s 总预算，超时 ReconnectFailed；加密 SDP 通道也学习 | 2e0e53da | `WirelessReceiverSessionTest` 新增用例通过 |
| 麦克风看门狗不换源/3 次封顶/无退避/异常停摆 | 全零轮换 VOICE_COMMUNICATION/MIC；退避 0.5→8s；30s 后重置额度；异常捕获 | 019db31b | `MicWatchdogPolicyTest` 通过 |
| 扬声器/通信设备选择未做 | 通话时 API31+ 选 TYPE_BUILTIN_SPEAKER，老系统 isSpeakerphoneOn，退出恢复 | d5ce3f84 | 编译；既有音频单测 |
| 基准合成 P95 误杀 / HEVC 拖累 HiCar | P95 容差 1.5x 且要求全帧；HiCar 只按 AVC 定档；排除 .secure | 1f8c9c3f | `DecodeBenchmarkPolicyTest` 通过 |
| 批9 跳过 2 项 | AES-CTR 已在 core:common 复用 ECB/密钥流缓冲，无每包分配；身份驻留快照涉及认证状态机重构，未强改（见下） | — | 代码复核 |

### P2 / 新 bug（已修）

| 问题 | 修法 | 提交 |
|---|---|---|
| 通话退出无条件踩回旧 mode | 仅仍处于 IN_COMMUNICATION 时恢复 | d5ce3f84 |
| 通话模式每秒重设日志 | 已在通信模式时直接返回，不重复 set/log | d5ce3f84 |
| AGC 句间停顿增益泵动吞字 | 下降也限速 0.02/块，峰值仍由 coerce 限幅 | 51d4cd14 |
| AGC 录音后挂载可能不生效 | AGC 提前到 startRecording 前创建 | 5db2caab |
| 虚拟 Modem ready 粘滞 / speaker 宣告与解码不一致 | 下行停止复位 ready；speaker 统一 AAC 解码 | 76976412 |
| 铃声态音量键调到媒体流 | RINGTONE 未接通调 STREAM_RING | 20690cdf |
| 手动 60fps 仍被降分辨率 | reduceResolution 仅在 automatic 时生效 | d3c519c9 |
| Surface A→B 切换黑屏等关键帧 | 优先 switchOutput 无缝切换，失败才 teardown | ef7092c1 |
| 更新退避期手动重试/渠道切换静默 | 手动检查立即执行；切渠道作废旧检查并立即重查；失败自动排下一次；退避字段 volatile | 9a618cdf |
| 浅色冷启动闪深色 / 启动动画 alpha 串扰 | Starting 主题引用主题色；drawArc 重置 alpha | 29a83e49 |
| 日志脱敏开关关闭菜单 | 切换后保持菜单 | 4a6f1579 |
| Root 绿环桌面图标不同步 | 检测完成即同步别名 | 51f2d022 |
| 更新报错都叫“元数据” | 按清单/安装包/校验和区分 | 9d298d8d |

## C. 验证

- `./gradlew test :app:lintDebug :app:assembleDebug -Pcaro.allowDebugSignedRelease=true`：全量单测通过，Lint 0 error / 163 warning（baseline 过滤 39），Debug APK 产出（28MB）。
- Gitee 重定向实测：`gitee.com/DongShul/openhc-releases/raw/{main,beta}/latest.json` 均 302 → `raw.giteeusercontent.com` → 200。
- latest.json 真实字段形状单测：稳定渠道不推预发布，测试渠道能检测到 0.3.62。
- 代码级对版清单见 A 节；未真机截图，未 push/合并 main/发版。

## D. 明确未做/设计债务（不假报全修）

1. **大类拆分**：WirelessController 仍约 2318 行、ConnectionController 约 1256 行、SettingsScreen 约 1254 行。拆分涉及状态所有权与协程作用域迁移，风险高于本轮收益，保留。
2. **collectAsState → collectAsStateWithLifecycle 全量迁移**：仍有约 69 处，涉及所有设置分区；逐文件迁移可与后续 UI 迭代一起做。
3. **FGS 共享租约、Palette 单例、轮询分散**：属架构级重构，未动。
4. **批9 待配对身份驻留快照**：需要认证状态机安全释放信号，改动面大；本轮未强改。
5. **AES-CTR 小包热路径**：`core:common` 已复用 4KB 密钥流/计数器缓冲，未发现每包分配；未新增真机基准。
6. **HFP 熔断后本会话不再隔离、verify 循环**：超时放行已缓解，熔断语义保留。
7. **AEC 不可用时软件增益恒 1、NS 压人声**：产品取舍，未改。
8. **虚拟 Modem portReady 端口未绑定时不回复、feed 未校验来源 IP**：协议边界改动风险高，未动。
9. **回连 startWithDial 次路径、离线误判 Stale、扫描撞 PBAP/MAP/HFP**：主回连路径已加总预算，次路径与蓝牙栈行为未改。
10. **批13 P2**：拥塞恢复仍一步回满；校准多次降档冷却未拉长；设置页重测未做投屏中互斥；无线 310ms 抖动缓冲固定；CarPlay 扩展未接校准/拥塞。均为大改或需真机数据。
11. **CarPlay 弱信号降档、API<29**：未接入。
12. **Root 5GHz 非系统级锁频**：仅强制偏好并清劣化，不做分区/系统配置修改（保持可逆、无不可逆系统改动）。
13. **Root 蓝牙 dumpsys/系统日志**：可读性取决于 ROM，已加“未读到”提示，但无法保证各车机有数据。
14. **UI 像素级**：未真机截图；布局阈值与文案已按原型对版，实际字体/裁切需三档车机屏复核。

## E. r3-audit 逐项完整矩阵（P0/P1/P2）

状态：FIXED=已修并验证；PARTIAL=部分修复；DOC=明确未修并说明原因。

| ID | 问题 | 修法/结论 | 提交 | 验证 |
|---|---|---|---|---|
| P0-1 | VideoStats `interFrameJitterMaxNs` 不清零 | 窗口重置清零 + 单测 | 54582332, 03611d22 | VideoStatsAndPolicyTest |
| P1-1 | 首页左卡仍是桥梁 | 八态连接卡替换并删除 BridgeHero | 624ca9ff, 2dfadb46 | 代码级对版；grep |
| P1-2 | 更新元数据 CDN 被拒 | 白名单补 raw.giteeusercontent.com；错误分用途 | 5309e1d3, 9d298d8d | AppUpdaterTest + curl 302 |
| P1-3 | 通话尾音抑制自我延续 | 抑制窗固定从置位起算 | 4d592e26 | AudioOutputLimitsTest |
| P1-4 | HFP 被 Modem ready 永久门控 | 12s 超时放行；ready 复位 | 76976412 | 编译 + HFP 逻辑 |
| P1-5 | 5GHz Root 开关 AUTO 下无-op | 强制 5GHz 并清劣化；硬件不支持仍回退 | 33538128, e47491ee | 代码级 |
| P1-6 | 弱信号匹配不到热点/直连 | Root station dump 兜底 | 33538128, 5035d9c4 | ProjectionWifiQualityTest |
| P1-7 | Root 64KB 输出上限 bug | drain-and-discard，禁止负长度 write | 33538128 | RootPolicyTest |
| P1-8 | WiFi 省电只认 managed/依赖 iw | 支持 managed/AP/P2P；回显 iw；读回校验 | 33538128, e47491ee, c3ac6ace | 编译 + 文案 |
| P1-9 | Root 单候选/每冷启动弹授权 | 多候选、曾开过才冷启动、懒检测、重新检测 | 33538128 | RootPolicyTest |
| P1-10 | 有线音画被 380ms 下限拖偏 | 有线减 310ms，HIGH 目标 120ms | 08de3ef8 | AudioDeepBufferAndVideoActivityTest |
| P1-11 | 回连扫描无总期限 | 60s 总预算；加密 SDP 学习 | 2e0e53da | WirelessReceiverSessionTest |
| P1-12 | 麦克风看门狗不换源/封顶/退避/异常 | 换源、0.5→8s 退避、30s 重置、异常捕获 | 019db31b | MicWatchdogPolicyTest |
| P1-13 | 扬声器通信设备选择未做 | API31+ 通信设备，老系统 speakerphone | d5ce3f84 | 编译 + 既有音频单测 |
| P1-14 | 基准合成 P95 误杀/HEVC 拖累 | 1.5x 容差、只按 AVC、排除 secure | 1f8c9c3f | DecodeBenchmarkPolicyTest |
| P1-15 | 批9 待配对身份驻留快照 | DOC：需认证状态机安全释放信号，未强改 | — | — |
| P1-16 | 批9 AES-CTR 小包密钥流分配 | 复核 core:common 已复用缓冲，无每包分配；未加真机基准 | — | 代码复核 |
| B1 | 通话退出无条件踩回旧 mode | 仅仍为 IN_COMMUNICATION 时恢复 | d5ce3f84 | 编译 |
| B2 | 通话模式每秒刷日志 | 重试保留，日志限频 10s | 52c7c1ef | 编译 |
| B3 | 尾音抑制 | 同 P1-3 | 4d592e26 | 单测 |
| B4 | 16k 单声道媒体误判通话 | 仅语音焦点下判通话 | 4d592e26 | 单测 |
| B5 | HFP 门控 | 同 P1-4 | 76976412 | 编译 |
| B6 | 麦克风自愈 | 同 P1-12 | 019db31b | 单测 |
| B7 | AGC 泵动吞字 | 下降限速 0.02/块 | 51d4cd14 | CallMicGainTest |
| B8 | Modem ready 粘滞 | 通话/下行结束复位；HFP 超时放行 | 76976412 | 编译 |
| B8b | portReady port=0 / feed 来源校验 | DOC：协议边界改动风险高，未改 | — | — |
| B9 | 回连扫描最坏 4~6 分钟 | 同 P1-11；加密通道学习 | 2e0e53da | 单测 |
| B9b | startWithDial 次路径/离线 Stale/撞 profile | DOC：主回连已覆盖，次路径未改 | — | — |
| B10 | 铃声态音量键调错流 | RINGTONE 调 STREAM_RING | 20690cdf | 编译 |
| B11 | Surface A→B 切换黑屏 | 优先无缝 switchOutput | ef7092c1 | 编译 |
| B12 | 更新退避期手动/渠道静默 | 手动立即、切渠道作废旧检查、自动重试 | 9a618cdf | AppUpdaterTest |
| C3 | 校准反复降档振荡 | 降档次数拉长冷却 60/120/240s | 890463c8 | VideoPerformanceCalibratorTest |
| C4 | 设置页重测可在投屏中跑 | DOC：需全局会话互斥，未改 | — | — |
| C5 | 基准三处偏差 | AVC/HEVC、secure 已修；“任一解码器过档”保留 | 1f8c9c3f | 单测 |
| C6 | 拥塞恢复一步跳满 | DOC：分步会延长 30fps；手动 60fps 降分辨率已修 | d3c519c9 | 编译 |
| C7 | 无线抖动缓冲固定 310ms | DOC：自适应需真机数据，未改 | — | — |
| C8 | 扩展协议未接校准/拥塞 | DOC：CarPlay 独立路径，未改 | — | — |
| D1 | 更新 CDN host | 同 P1-2 | 5309e1d3 | 单测 + curl |
| D2 | 退避期渠道/手动 | 同 B12 | 9a618cdf | 单测 |
| D3 | loadChannel 竞态 | 只读一次，检查先于 load 不丢偏好 | 9a618cdf | 编译 |
| D4 | 浅色启动闪深色 | Starting 主题引用主题色 | 29a83e49 | 资源检查 |
| D5 | 启动动画 alpha 串扰 | drawArc 重置 alpha | 29a83e49 | 编译 |
| D6 | 顶栏提示区恒占固定宽 | 保留：与 ui-final 固定宽度一致，避免布局跳动 | — | — |
| D7 | 注释/死代码滞后 | 设置注释、更新链注释已改；GitHub 旧解析保留供单测 | 624ca9ff, 259a0f0a | grep |
| D8 | 日志脱敏开关关菜单 | 保持菜单 | 4a6f1579 | 编译 |
| E1 | Root 诊断失败零反馈/remember 无 key | 未读到提示 + key | 33538128 | 编译 |
| E2 | 桌面绿环图标不同步 | 检测完成即同步 | 51f2d022 | 编译 |
| E3 | 保活/省电失败无 UI 状态 | PARTIAL：读回校验失败回滚所有权；未加 Toast | c3ac6ace | 编译 |
| E4 | root/弱信号零单测 | RootPolicyTest/ProjectionWifiQualityTest | 33538128, 5035d9c4 | 单测 |
| E5 | 基准样片 12.6MB + 启动即跑 | DOC：未压缩/未延后，保留现状 | — | — |
| E6 | lint baseline 沉底 | DOC：baseline 保留，本轮新增代码无 error | — | lint |
| E7 | carplay CI 不跑 lint | 加入 :extensions:carplay:lintDebug | 259a0f0a | CI 配置 |
| E8 | 弱信号 null RSSI/IPv6/Handler | 保留旧样本、去 scope、主线程 Handler | 5035d9c4 | 编译 |
| F1-F7 | 大类拆分/collectAsState/FGS 租约/Palette 单例/轮询 | DOC：架构级重构，未动 | — | — |

## F. 二轮追加修复（覆盖前文“未修”条目）

| 项 | 问题 | 修法 | 提交 | 验证 |
|---|---|---|---|---|
| B8b | 虚拟 Modem 本地端口未就绪仍发 OPTIONS/SETUP；下行不校验来源端口 | `portReady` 对 port=0 直接返回；SocketRunner 把 UDP 来源端口带到 `DmsdpSession`/`VirtualModemSession`；SETUP 200 记住手机 `client_port`，`feed` 只接受该端口（非协商端口只记一次并丢弃） | `4549c1bc` | `test` 全绿；Modem 单测通过 |
| B9b | startWithDial 次路径不用记住通道；蓝牙离线也把通道误判 Stale | startWithDial 支持 `rememberedChannel`，失败后仍走 SDP/加密回退；`ReconnectChannelStale` 仅在蓝牙开启时删通道 | `c3dba64e` | `WirelessReceiverSessionTest.startWithDialUsesRememberedChannelBeforeSdpFallback` 通过 |
| 批9 | 待配对身份驻留内存、不进快照、无安全释放信号 | TrustStore 增加 `releasePendingIdentity`，待配对身份按引用计数共享；认证会话 `finish()`（成功/失败）释放，最后一个会话结束即丢弃 | `8b20182b` | `PendingIdentityReleaseTest` 2 例通过 |
| C4 | 设置页重测可在投屏中跑，第二路硬解抢资源 | `ensureDecodeBenchmark(force=true)` 在 telemetry.active 时拒绝；设置页 Toast 提示 | `ebb59737` | 编译 + 单测 |
| C8 | CarPlay 未接设备档位/校准/弱信号 | 用 `ActiveDeviceTier.effectiveMaxFpsFor()` 与 `allow60Fps` 封顶 fps；弱 Wi-Fi（RSSI≤-80）压到 30fps、分辨率压到 1280 级别 | `5583680f` | CarPlay 扩展编译 + 97 单测 |
| C8 限制 | AirPlay 码率由手机控制，未做运行中拥塞降码率 | 仅在会话建立时按档位/信号定 fps+分辨率，运行中不做 AirPlay 私有参数协商 | — | 明确保留 |
| D7 | 更新链仍保留 GitHub API/Atom/ghfast 死代码与代理构建参数 | 删除解析/代理/候选函数、常量与对应单测；删除 `caro.updateProxyOrigin` 构建参数与 CI 输入 | `1bae8bab` | 更新链单测通过；grep 无 `ghfast`/`GitHub Releases` 主链路 |
| E5 | 基准样片 12.6MB、启动即跑抢硬解 | 6 个样片重编码 CRF30/32（保持 1080p60/1080p30/720p30 与 120/60 帧），13MB→3.1MB；启动改为 2 分钟后且避开投屏 | `584761ad` | ffprobe 核对分辨率/帧数；APK 减小 |
| AEC | AEC 不可用时软件增益恒 1，对方听不清 | 无 AGC 且无 AEC 时允许 1.6x 有界增益，噪声门+峰值限幅保留 | `ba740f98` | `CallMicGainTest.aecUnavailableStillGetsBoundedSoftwareGain` 通过 |
| F1-F7 | 大类过大、职责混杂 | 最小安全拆分：设置左栏 `NavCategoryItem` → `SettingsRail.kt`；`pickControlPort` → `ControlPortPicker.kt`；`phoneName` → `WirelessBluetoothQuery.kt`，行为不变 | `f5a08a9e` | 全量测试通过 |
| F1-F7 限制 | WirelessController/ConnectionController/SettingsScreen 主体、collectAsState 全量迁移、FGS 租约、Palette 单例、轮询分散 | 仍属大重构，本轮只做无行为变化的最小拆分 | — | 明确保留 |

## G. 二轮最终验证

```bash
./gradlew test :app:lintDebug :app:assembleDebug \
  --console=plain -Pcaro.extensions=carplay -Pcaro.allowDebugSignedRelease=true
./gradlew :extensions:carplay:lintDebug -Pcaro.extensions=carplay
```

- 全量单测：**1807 例，0 失败/0 错误/0 跳过**
  - app 478
  - platform 480
  - core 742
  - carplay 97
  - tools 10
- app Lint：**0 error / 163 warning**（baseline 过滤 39 + 1 hint）
- CarPlay Lint：**0 error / 84 warning**
- Debug APK：`app/build/outputs/apk/debug/app-debug.apk`
  - 28,593,602 字节
  - SHA-256 `25721d405cbf27927ccfd7fe263ecb95b72128333e33662bdbb2986e6fb7fe73`

### 模拟器截图（未完成，如实说明）

按要求尝试了 1280×720 / 1024×600 / 844×390 三档模拟器截图，但本机模拟器不稳定：
- KVM 模式能启动到 `sys.boot_completed=1`，随后 QEMU CPU/main loop 线程挂死并崩溃；
- TCG 软件模式长时间停留在 `device offline`；
- 按“不要耗时间”的指示停止尝试，**未生成截图，也未声称已做像素级裁切核对**。

因此 UI 验收仍为代码级对版 + 编译/单测；真机/模拟器三档截图需在稳定模拟器环境补做。
