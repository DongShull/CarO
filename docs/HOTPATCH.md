# OpenHC 车机模块化热更新（`.hcp`）架构与发版指南

OpenHC 现已内置**纯 Dex + JSON 配置模块化热更新引擎**（零 `.so` 原生库、零 QuickJS/布局引擎膨胀、保留 `targetSdk = 36` 与 `minSdk = 23` 全系车机兼容）。

## 一、核心安全与可靠设计

1. **纯内存动态加载（零明文落盘）**
   - **Android 8.0+（API 26+）**：通过子类优先的 `InMemoryDexClassLoader` 直接在内存字节缓冲区加载 `.dex`，明文代码绝不写盘。
   - **Android 6.0–7.1（API 23–25）**：在私有 `codeCacheDir` 写入并立刻 `setReadOnly()` 后由 `DexClassLoader` 加载。
   - **零 `.so` 硬拦截**：打包端（`:tools:hotpatch-cli`）与车机解包端（`HotPatchArchive`）双重拒绝任何 `.so` 及路径穿越（`../`）条目。
   - **子类优先覆盖**：扩展业务包（`io.github.gcbond.openhc.ext.*`）优先走补丁 ClassLoader，公共契约（`:core:projection-api` / `:platform` / `:core:*`）严格走主壳父类优先，既能覆盖主壳内置旧版扩展，又杜绝接口 `ClassCastException`。

2. **Ed25519 公钥验签 + 多密钥轮换 + 可选 AES-256-GCM**
   - 复用 `:core:auth` 同款轻量级 `org.bouncycastle.math.ec.rfc8032.Ed25519`，完全免疫车机 RTC 时钟错乱（不依赖证书有效期）。
   - 支持 `keyId` 多公钥轮换与 `revokedKeys` 远程吊销。
   - 可选配置 `HOTPATCH_AES_SECRET` 开启 AES-256-GCM 补丁加密（壳密钥片 + 发布盐派生 32 字节密钥，内存解密）。

3. **车机级防变砖保障**
   - **A/B 双槽位 + 同分区原子替换**：写入非活动槽同目录 `.tmp` → `fsync` → 原子 `renameTo`，提前检查目标分区剩余空间（至少预留 2 倍补丁大小 + 5 MB）。
   - **2 次崩溃自动看门狗回滚**：单模块冷启动加载连续失败 2 次自动拉黑该版本号并切回备份槽位或主壳内置兜底版本。
   - **投屏中安全互斥与行车保护**：HiCar / CarPlay 投屏活跃时绝不切槽，仅静默写入非活动备槽等待下次冷启动生效；自动检查探测到非 P 挡行车时静默跳过。
   - **应急救砖**：在 **「设置 → 热更与自检 → 重置所有热更模块」** 或 **首页底部设置栏长按**，均可一键清空全部 A/B 槽位退回纯净主壳。

---

## 二、一次性启用 CI 自动签名发布 `.hcp` 补丁

私钥**绝不进入 Git 仓库**（`tools/check_public_tree.py` 已拦截 `.hcp` / `.hcd` / `hotpatch.key`）。只需在本地或任意带 JDK 的机器生成一次 Ed25519 密钥对并存入 GitHub Secrets：

```bash
./gradlew --quiet :tools:hotpatch-cli:run --args="keygen"
```

命令会打印两行：

```text
HOTPATCH_ED25519_PRIV_B64=<32字节私钥Base64>
HOTPATCH_ED25519_PUB_B64=<32字节公钥Base64>
```

在 GitHub 仓库 **Settings → Secrets and variables → Actions → Secrets** 中新增：

| Secret 名称 | 必填 | 说明 |
| --- | --- | --- |
| `HOTPATCH_ED25519_PRIV_B64` | 是 | Ed25519 私钥 Base64；CI 会自动派生对应公钥打进主壳 APK，并用该私钥签发 `carplay-v<versionCode>.hcp` 与 `patches-catalog.json` |
| `HOTPATCH_AES_SECRET` | 可选 | 启用 `.hcp` AES-256-GCM 密文封装时的壳密钥片段 |

可选仓库 **Variables**（用于密钥轮换）：
- `HOTPATCH_KEY_ID`：当前签名密钥编号（默认 `k2026a`）。
- `HOTPATCH_PUBKEYS`：额外保留的旧公钥列表（格式 `k2025a:<pubB64>;k2025b:<pubB64>`），实现平滑轮换不断更。

配置完成后，每次发版流水线会自动：
1. 将自动推导的 Ed25519 公钥写入 APK 的 `BuildConfig.HOTPATCH_PUBKEYS`；
2. 把 `:extensions:carplay` 编译成最小化 `.dex`、打包为 `carplay-v<versionCode>.hcp`、用私钥签名并生成 `patches-catalog.json`；
3. 离线执行 `verify` 验签拆包门禁；
4. 自动上传至 **GitHub Releases** 并同步到 **Gitee 国内镜像 `patches/` 目录**（车机优先直连 Gitee，失败自动回退 GitHub 加速代理与直连）。

---

## 三、本地 CLI 命令参考

```bash
# 1. 生成密钥对
./gradlew :tools:hotpatch-cli:run --args="keygen"

# 2. 打包并签名单个模块
./gradlew :tools:hotpatch-cli:run --args="pack \
  --module carplay --version 335 --proto-version 1 --shell-min 332 \
  --dex-dir build/carplay-dex --out dist/carplay-v335.hcp --meta-out dist/meta-carplay.json \
  --providers io.github.gcbond.openhc.ext.carplay.OpenHcCarPlayExtensionProvider \
  --key-id k2026a --download-url https://... --gitee-url https://... --summary 修复无线重连"

# 3. 生成二进制差分包（.hcd）
./gradlew :tools:hotpatch-cli:run --args="diff --base old.hcp --target new.hcp --out carplay-334-to-335.hcd"

# 4. 汇总多模块清单
./gradlew :tools:hotpatch-cli:run --args="catalog --metas dist/meta-carplay.json --out dist/patches-catalog.json"

# 5. 离线校验
./gradlew :tools:hotpatch-cli:run --args="verify --patch dist/carplay-v335.hcp --meta dist/meta-carplay.json --pub-key-b64 <PUB>"
```
