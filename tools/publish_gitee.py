"""Publish a signed CarO APK and its README in one fast-forward commit."""
import argparse
import datetime
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import time
from urllib.request import urlopen
from urllib.parse import quote
from zipfile import ZipFile

from verify_release_apk import CERT, verify_release_apk
from release_channel import current_channel
from check_public_tree import check_content, main as audit_source

ROOT = Path(__file__).resolve().parents[1]
PAGE = "https://gitee.com/Car_O/CarO"
FOLDERS = {"stable": "正式版", "test": "测试版"}


def raw(channel):
    return PAGE + "/raw/master/" + quote(FOLDERS[channel])


def check_channel(apk, channel):
    with ZipFile(apk) as archive:
        if archive.read("assets/caro-channel.txt").decode().strip() != channel:
            raise ValueError("安装包内置渠道与目标目录不一致")



def application_id():
    text = (ROOT / "gradle.properties").read_text(encoding="utf-8")
    match = re.search(r"^caro\.applicationId=([A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+)$", text, re.M)
    if not match:
        raise ValueError("发布前请在 gradle.properties 设置 caro.applicationId")
    check_content(match[1].encode(), "应用 ID")
    return match[1]


def next_patch(repo):
    latest = 99
    for channel, folder in FOLDERS.items():
        path = repo / folder
        if path.is_symlink() or (path / "README.md").is_symlink():
            raise ValueError("拒绝读取符号链接")
        previous = (path / "README.md").read_text(encoding="utf-8")
        if "暂未发布" in previous.splitlines() and not list(path.glob("*.apk")):
            continue
        versions = re.findall(r"^versionName: 0\.3\.(\d+)$", previous, re.M)
        if len(versions) != 1 or f"channel: {channel}" not in previous.splitlines():
            raise ValueError(f"请检查{folder} README")
        patch = int(versions[0])
        if not (path / f"CarO-0.3.{patch}.apk").is_file() or not 100 <= patch < 999:
            raise ValueError(f"{folder}安装包缺失或版本号超出范围")
        latest = max(latest, patch)
    return latest + 1


def render(previous, patch, notes, size, sha, sdk, channel):
    version = f"0.3.{patch}"
    name = f"CarO-{version}.apk"
    url = f"{raw(channel)}/{name}"
    date = datetime.datetime.now(datetime.timezone(datetime.timedelta(hours=8))).date()
    lines = []
    for line in notes.splitlines():
        line = line.strip()
        if line.startswith(("<details>", "### 📦", "## 历史版本")):
            break
        if not line or line.startswith(("#", ">", "|", "**正式版", "**测试预发布版")):
            continue
        if "CARO_UPDATE_" in line or "<!--" in line or "-->" in line:
            raise ValueError("日志包含保留标记")
        lines.append(line if line.startswith("- ") else "- " + line)
    if not lines:
        raise ValueError("缺少本版更新说明")
    history = previous.split("## 更新日志\n", 1)[1].split("\n## ", 1)[0].strip()
    if "暂未发布" in previous.splitlines():
        history = ""
    footer = previous.split("## 安装说明", 1)[1]
    doc = f"""# CarO {FOLDERS[channel]}

## 最新版本

**v{version}**（{date}） · Android API {sdk}+

[下载 {name}]({url}) · {size:,} 字节

SHA-256 `{sha}`

<!-- CARO_UPDATE_BEGIN
channel: {channel}
versionName: {version}
versionCode: {3000 + patch}
apk: {name}
url: {url}
apkSizeBytes: {size}
sha256: {sha}
released: {date}
notes: {lines[0].removeprefix("- ")}
CARO_UPDATE_END -->

## 更新日志

### v{version} — {date}
""" + "\n".join(lines)
    if history:
        doc += "\n\n" + history
    doc += "\n\n## 安装说明" + footer
    if len(doc.encode()) > 512 * 1024:
        raise ValueError("README 超出客户端读取上限，请先归档旧日志")
    return doc


def verify_remote(doc, name, sha, channel):
    for attempt in range(6):
        try:
            with urlopen(f"{raw(channel)}/README.md?t={time.time_ns()}", timeout=20) as response:
                if response.read() != doc.encode():
                    raise ValueError("README 尚未同步")
            with urlopen(f"{raw(channel)}/{name}", timeout=60) as response:
                if hashlib.sha256(response.read()).hexdigest() != sha:
                    raise ValueError("APK 校验失败")
            return
        except (OSError, ValueError) as error:
            if attempt == 5:
                raise RuntimeError("已经推送，公网回读失败，请检查仓库，勿重复发版") from error
            time.sleep(5)


def check_reported_version(config, version, code):
    # 只比较版本字段，禁止输出含诊断配置的完整 BuildConfig。
    source = config.read_text(encoding="utf-8")
    if (not re.search(r'^\s*public static final String VERSION_NAME = "' + re.escape(version) + r'";$', source, re.M)
            or not re.search(r"^\s*public static final int VERSION_CODE = " + str(code) + ";$", source, re.M)):
        raise ValueError("自报版本与目标版本不一致")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path, nargs="?")
    parser.add_argument("--channel", choices=FOLDERS, default=os.environ.get("CARO_CHANNEL"))
    parser.add_argument("--notes", type=Path)
    parser.add_argument("--publish", action="store_true")
    parser.add_argument("--build", action="store_true", help="按远端版本递增，在本机执行正式构建")
    parser.add_argument("--next-version", action="store_true", help="仅输出下一版本号")
    args = parser.parse_args()
    channel = args.channel
    if args.build or args.apk or args.publish:
        expected = current_channel()
        if channel and channel != expected:
            parser.error(f"当前分支只能发布 {expected}，请核对源码分支")
        channel = expected
    if args.build and args.apk:
        parser.error("--build 与已有 APK 不能同时使用")
    if (args.publish or args.build or args.apk) and not args.notes:
        parser.error("请用 --notes 指定本版更新日志")
    with tempfile.TemporaryDirectory() as tmp:
        repo = Path(tmp) / "repo"
        env = dict(os.environ, GIT_TERMINAL_PROMPT="0")
        if env.get("GITEE_TOKEN"):
            ask = Path(tmp) / "askpass"
            ask.write_text("""#!/bin/sh
case "$1" in
  *Username*) echo "${GITEE_USER:-Car_O}" ;;
  *) printf '%s' "$GITEE_TOKEN" ;;
esac
""")
            ask.chmod(0o700)
            env.update(GIT_ASKPASS=str(ask), LC_ALL="C")
        subprocess.run(["git", "clone", "-q", "--depth=1", "-b", "master", PAGE + ".git", repo], env=env, check=True)
        patch = next_patch(repo)
        version, code = f"0.3.{patch}", 3000 + patch
        if args.next_version:
            print(version)
            return
        print(f"下一版 {version} ({code})", flush=True)
        if not args.apk and not args.build:
            if args.publish:
                parser.error("请指定 APK 或 --build")
            return
        expected_package = application_id()
        folder = repo / FOLDERS[channel]
        readme = folder / "README.md"
        previous = readme.read_text(encoding="utf-8")
        notes = args.notes.read_text(encoding="utf-8")
        check_content(notes.encode(), "本版更新日志")
        if audit_source():
            raise ValueError("源码审查未通过，禁止发布")
        if not os.environ.get("ANDROID_HOME"):
            raise ValueError("请设置 ANDROID_HOME 指向本机 Android SDK")
        sdk = Path(os.environ["ANDROID_HOME"])
        tools = max((p for p in (sdk / "build-tools").iterdir() if re.fullmatch(r"\d+\.\d+\.\d+", p.name)),
                    key=lambda p: tuple(map(int, p.name.split("."))))
        apk = args.apk
        if args.build:
            subprocess.run(["./gradlew", ":base:app:assembleRelease", f"-Pcaro.versionName={version}",
                            f"-Pcaro.versionCode={code}", "-Pcaro.giteeOwner=Car_O", "-Pcaro.giteeRepo=CarO",
                            f"-Pcaro.channel={channel}", "-Pcaro.includeUpdater=true", "--max-workers=3"], cwd=ROOT, check=True,
                           env=dict(os.environ, ANDROID_HOME=str(sdk)))
            check_reported_version(ROOT / "protocols/hicar/host/build/generated/source/buildConfig/release/org/caro/receiver/protocol/hicar/host/BuildConfig.java", version, code)
            apk = ROOT / "base/app/build/outputs/apk/release/app-release.apk"
        name = f"CarO-{version}.apk"
        target = folder / name
        if target.exists() or target.is_symlink() or readme.is_symlink():
            raise ValueError("拒绝覆盖已发布的文件或符号链接")
        shutil.copyfile(apk, target)
        check_channel(target, channel)
        meta = verify_release_apk(target, str(tools / "aapt2"), str(tools / "apksigner"), True, version, code, expected_package)
        if meta["certificateSha256"] != CERT:
            raise ValueError("签名与车机正式版不一致")
        sha = hashlib.sha256(target.read_bytes()).hexdigest()
        doc = render(previous, patch, notes, target.stat().st_size, sha, meta["minSdk"], channel)
        check_content(doc.encode(), "发布 README")
        readme.write_text(doc, encoding="utf-8")
        if not args.publish:
            print(doc)
            return
        for command in [["add", "--", target.relative_to(repo), readme.relative_to(repo)],
                        ["-c", "user.name=CarO Release", "-c", "user.email=release@caro.local", "commit", "-m", f"CarO {FOLDERS[channel]} {version}"],
                        ["push", "origin", "HEAD:master"]]:
            subprocess.run(["git", *command], cwd=repo, env=env, check=True)
        verify_remote(doc, name, sha, channel)
        print(f"已发布并校验 {raw(channel)}/{name} SHA-256 {sha}")


if __name__ == "__main__":
    main()
