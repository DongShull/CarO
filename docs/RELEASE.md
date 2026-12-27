# CarO 打包、发布与应用内更新

本手册供接手当前源码工作区的 Agent 执行。所有命令在项目根目录运行。执行入口是 [tools/publish_gitee.py](../tools/publish_gitee.py)，签名和包内容检查见 [tools/verify_release_apk.py](../tools/verify_release_apk.py)。

> **发布红线**　先读 [安全审查规范](../SECURITY.md)。源码、附件和最终 APK 都要通过自动检查与人工复核。仅允许指定的诊断上报 token 和已批准的 CarO 连接身份。正式版和测试版均须内置该身份并启用 R8 全模式。其他敏感内容一律阻断。禁止恢复带作者标识的旧包名或旧证书。

## 1. 先把用户口令映射到操作

| 用户说 | 渠道参数 | 执行结果 |
| --- | --- | --- |
| 按照打包文件打包测试版 | `--channel test` | 本机签名构建，发布到 [测试版](https://gitee.com/Car_O/CarO/tree/master/测试版)，回读验证 |
| 打包正式版 | `--channel stable` | 本机签名构建，发布到 [正式版](https://gitee.com/Car_O/CarO/tree/master/正式版)，回读验证 |
| 只打包测试版，先不上传 | `--channel test` | 生成本地 APK 和 README 预览，省略 `--publish` |
| 只打包正式版，不发布 | `--channel stable` | 生成本地 APK 和 README 预览，省略 `--publish` |
| 发布刚才打好的包 | 沿用该包的渠道 | 校验指定 APK 后发布同一文件，省略 `--build` |
| 看看下一版、检查配置、先别打包 | 无 | 只读查询，不构建、不推送 |

当次用户明确限定的范围优先。每个新功能分支直接作为测试分支，不另建常驻测试分支。功能验收后合入 `main`，从 `main` 重新构建正式版。只说“打包”时按当前源码分支选择渠道。若目标与当前分支不同，先核对工作区，不擅自合并或通过参数绕过。官网分支不参与打包。普通合并或推送不自动发布。一次只执行用户指定的操作。不要顺带推送源码、创建标签、触发第二条 CI 发布、安装到车机或清理桌面旧包。

两个渠道都使用签名 Release、应用 ID `org.caro.receiver` 和同一正式证书。首次安装默认跟随包内渠道，用户可在「版本与更新」切换并保存所选渠道，只安装更高版本。旧应用 ID 需要单独安装新版，保留旧应用直到确认迁移完成。正式证书的 SHA-256 由 `tools/verify_release_apk.py` 中的 `CERT` 固定，两条渠道必须一致。Debug 和 `.beta` 共存包不能进入这两个目录。正式发版要用 `stable` 重新构建，不能把测试 APK 改名搬过去。

## 2. 发布前检查

1. 阅读 `git status --short`、`git diff`、`git diff --cached` 和近期提交，确认本次应包含的修改及未跟踪文件。构建读取当前工作区，保留用户修改。检查上次同渠道日志，避免重复或遗漏。
2. 确认本机有 JDK 17、Android SDK 36、Build Tools（含 `aapt2`、`apksigner`）、Git、Python 3.10+。留存步骤还需要 unzip 和 sha256sum。优先使用现有配置。将 `ANDROID_HOME` 设为当前机器的 SDK 目录，禁止把绝对路径写入仓库。
3. 核对下表中的文件和权限。新工作区可能缺少被 Git 忽略的 `local.properties`。只检查键名、路径是否可读和校验结果，禁止打印秘密值、提交私钥或把凭据写进更新日志。

| 用途 | 配置 |
| --- | --- |
| 正式签名 | `CARO_SIGNING` 或 `local.properties` 的 `caro.signing` 指向签名配置文件，含 `storeFile`、`storePassword`、`keyAlias`、`keyPassword` |
| 连接身份 | 使用 `CARO_IDENTITY_FILE` 或本机 `local.properties` 的 `caro.identity.file` 指向仓库外的单个原始 JSON 文件。缺失时停止，不使用示例或自行生成 |
| 发布 | 本机 Git 已保存的 Gitee 写入凭据，或独立的 `GITEE_TOKEN`，需能推送 `Car_O/CarO` 的 `master` |
| 日志上报 | 保持 `Car_O/caro-diagnostics` 和现有 token 配置。不要使用上报 token 发布 APK |
| 构建选项 | 保持已有扩展和致谢配置，确认未启用 `CARO_BETA_COEXIST` 或 `caro.betaCoexist`。发布脚本主动开启应用内更新 |

本机打包机密只放在仓库外的固定目录（如 `~/.config/caro-secrets`，目录内附 README），不留副本到临时目录或其他位置。新工作区在 `local.properties` 里指向该目录：`caro.signing=<机密目录>/signing.properties`，`caro.identity.file=<机密目录>/caro-identity.json`。更换时只替换该目录内的文件，并同步更新 `gradle.properties` 的 `caro.identitySha256` 或 `tools/verify_release_apk.py` 的 `CERT`。停用的材料移入该目录的 `retired/` 留档，不删除私钥。更换签名证书后已装用户无法覆盖升级，须由用户明确决定。

两条渠道都必须使用 `0004051E`、品牌与设备名均为 `CarO` 的指定文件。不要改写换行或重新格式化。构建和 APK 验收均比对批准的 SHA-256。严禁将文件提交源码仓库或另传附件。R8 会混淆代码，APK 内的 JSON 可被提取。

构建须保留 `android.enableR8.fullMode=true`、`android.enableResourceOptimizations=true`、`isMinifyEnabled=true`、`isShrinkResources=true` 和优化版 ProGuard 规则。运行 `python3 tools/test_privacy.py`。发布校验必须通过 R8 全模式标记、核心类混淆及反射入口检查。

### GitHub Actions 手动发布

进入 Actions 的「CarO 打包与发布」，点 Run workflow，选用已经审查过的分支。工作流只接受手动触发。选择 `main` 打正式版，选择带有该工作流的功能分支（如 `BYD10`）打测试版。官网分支和标签不参与。两个渠道共享发布队列，避免同时占号。

- 默认「检查配置」验证身份、证书、Gitee 推送端点和版本基线，不构建、不写入 Gitee。
- 「只打包」和「打包并发布」均须填写更新说明，多条用中文分号分隔。两者都执行 Release 单测、签名构建、APK 验收，APK 和更新说明在 Actions 保留 7 天。公开仓库的产物按公开文件处理。
- 「打包并发布」还会对同一 APK 复核版本、签名和渠道，推送至 Gitee 并公网回读。不要在推送结果未知时重跑。不要同时执行本机发布。

Actions Secrets 中的 `CARO_IDENTITY_B64` 和 `CARO_RELEASE_KEYSTORE_B64` 保存原文件的单行 Base64，`CARO_RELEASE_KEY_PASSWORD` 是签名库和别名 `caro` 共用的密码。`CARO_REPORT_TOKEN` 只用于诊断，`GITEE_TOKEN` 必须是独立的发布令牌。禁止把原值写进源码、日志或工作流输入。只授权可信维护者写入分支和执行工作流。

### 本机发布

4. 选定渠道后，在同一个 Bash 会话执行以下步骤。运行脚本从当前分支取值。如工具每次启动新 Shell，后续命令须重新设置变量或填入实际值。

```bash
set -euo pipefail
channel=$(python3 tools/release_channel.py)
case "$channel" in test|stable) ;; *) exit 2 ;; esac
git status --short
git diff --check
python3 tools/check_public_tree.py
python3 tools/test_publish_gitee.py
./gradlew :base:app:testReleaseUnitTest "-Pcaro.channel=$channel" --max-workers=3
version=$(python3 tools/publish_gitee.py --next-version)
printf '目标渠道 %s，预计版本 %s\n' "$channel" "$version"
work=$(mktemp -d)
notes="$work/notes.md"
printf '本次更新日志写入 %s\n' "$notes"
```

测试脚本使用临时仓库和模拟安装包。日志里的模拟发布成功不能作为真实发布凭证。任一步失败先定位原因，不带着失败结果发布。

## 3. 准备用户能读懂的更新日志

Agent 根据用户要求和实际改动自行编写 UTF-8 的 `$notes` 文件，每行一项，第一行放最重要的变化。已有用户指定文案时优先使用。下例仅演示格式，不要将示例自动沿用到以后版本。

```text
- 点击首页左上角的 CarO 图标或名称即可打开设置。
- 版本卡片显示当前更新渠道和本版更新内容。
```

不要写标题、历史版本、提交哈希、内部路径、账号凭据、隐藏标记或未经验证的实车结论。若没有足够信息确认改动，先核对发布历史和源码，仍无法确定再询问。不要用“优化体验”填充日志。

## 4. 选择一条命令执行

确认 `$notes` 已写入本版真实内容。以下命令互斥，执行一条即可。默认发布流程只需运行一次。

**打包测试版或正式版并发布**。使用第 2 步已经核对的渠道，脚本自动构建、校验、推送与回读。

```bash
test -s "$notes"
python3 tools/publish_gitee.py --build --channel "$channel" --notes "$notes" --publish
```

**只打包并预览**。仍需联网读取 Gitee 版本基线，不会向远端写入。预览的 README 输出到终端。

```bash
python3 tools/publish_gitee.py --build --channel "$channel" --notes "$notes"
```

以上两种构建的本地产物都是 `base/app/build/outputs/apk/release/app-release.apk`。下次构建可能覆盖它。只打包时将已校验的 APK 和对应日志一起留存到独立目录，向用户提供实际路径。可用以下命令核实渠道并留存，目录名包含渠道和随机后缀。

```bash
apk=base/app/build/outputs/apk/release/app-release.apk
test "$(unzip -p "$apk" assets/caro-channel.txt)" = "$channel"
mkdir -p "$HOME/CarO-releases"
out=$(mktemp -d "$HOME/CarO-releases/$channel.XXXXXXXX")
cp "$apk" "$out/app-release.apk"
cp "$notes" "$out/notes.md"
sha256sum "$out/app-release.apk"
```

**发布已有 APK**。将 `apk` 设为已确认的本地文件路径，使用与该包匹配的日志。先确认该版仍是远端下一版，不能仅靠改文件名修正版本或渠道。

```bash
python3 tools/publish_gitee.py "$apk" --channel "$channel" --notes "$notes" --publish
```

## 5. 理解版本号和车机更新流程

- [Gitee 发布仓库](https://gitee.com/Car_O/CarO) 使用 `master`。根 README 是渠道导航。每个渠道目录内有自己的 `README.md` 和历次 `CarO-0.3.N.apk`。源码仓库的 README 与发布仓库分开维护。
- 两个渠道共用递增序号。首版为 `0.3.100`，之后取两个目录已发布的最大序号加一，`versionCode = 3000 + N`。例如测试版 0.3.100、正式版 0.3.101、测试版 0.3.102。只预览不会占号。脚本每次执行都会重新读取远端，最终以实包和回读结果为准。达到 0.3.999 时停止，先确定新版本规则。
- 脚本校验内置渠道、包名、版本、签名和证书指纹，并拒绝未携带指定身份或未按要求混淆的包，生成 SHA-256 和字节数。APK 与对应目录的 README 在同一次 Git 提交中推送，保留另一渠道及旧版本。禁止强推。
- 车机仅访问 `https://gitee.com/Car_O/CarO/raw/master/<渠道目录>/README.md`。目录为 URL 编码后的“正式版”或“测试版”。保留唯一的 `CARO_UPDATE_BEGIN` 至 `CARO_UPDATE_END` 区块。脚本自动生成 `channel`、`versionName`、`versionCode`、`apk`、`url`、`apkSizeBytes`、`sha256`、`released`、`notes`。
- 更新卡片从“## 更新日志”下匹配“### v版本号 — 日期”的正文，优先展示第一条，详情展示本版内容。保留“## 安装说明”标题。下载后客户端再次校验大小、哈希、包名、版本、签名和渠道。已安装旧更新逻辑的车机首次需要手动安装对应渠道的新包。

## 6. 验收、失败处理与回报

发布成功必须看到脚本最后输出“已发布并校验”、公网 APK 链接及 SHA-256。脚本会重新下载 README 和 APK，核对正文及哈希。确认对应目录的版本与更新说明正确，另一渠道没有新增本版。未实际操作车机时，明确说明未做实车安装验证。

| 情况 | 处理 |
| --- | --- |
| 签名、身份、渠道或版本不匹配 | 修复配置后重新构建，保留签名检查。不要换密钥、改包名或绕过校验 |
| 网络错误、推送冲突、推送结果未知 | 先读远端两个目录，按目标版本和 SHA-256 判断是否已发布。若版本被其他包占用，重新取号构建 |
| 已推送但公网回读失败 | 保留本地 APK，核对远端提交、README、原始下载地址和哈希，等待缓存刷新后复验。不要直接重跑发布命令，否则可能多发一版 |
| 已发布版本有缺陷 | 在相同渠道发更高版本的修复包，不覆盖历史文件或回退版本号 |

向用户报告渠道、版本名、versionCode、更新摘要、测试结果、APK 路径或公网链接、SHA-256 和验证范围。只打包时明确写“未上传”。推送成功但回读失败时明确写“已推送，公网验证未通过”。
