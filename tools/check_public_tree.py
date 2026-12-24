#!/usr/bin/env python3
"""公开代码树检查：仓库里不许出现凭据（见 SECURITY.md）。

连接参数 caro-identity.json、安装包签名配置、证书、密钥库、私钥都不进仓库。
检查已跟踪文件和未忽略的新文件，发现问题按类别汇总并以非 0 退出。CI 在构建前跑，本地提交前也可以跑。
"""
from collections import Counter
import hashlib
import json
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

# 证书、密钥库、私钥、安装包：一律不进仓库（含 .p7b/.pk8）。
BLOCKED_SUFFIXES = {".jks", ".keystore", ".p12", ".pfx", ".pk8", ".p7b", ".pem", ".key", ".apk", ".aab"}
# 连接参数文件、本机配置；名字里带 signing.properties 的签名配置。
BLOCKED_NAMES = {"caro-identity.json", "openhc-identity.json", "local.properties", "identity.pk8", "certificate.p7b"}
BLOCKED_NAME_PARTS = ("signing.properties", "offline-mfi")
PRIVATE_KEY_BLOCK = re.compile(rb"-----BEGIN (?:[A-Z0-9 ]+ )?PRIVATE KEY-----")
# 只有这份示例可以带连接参数的结构，而且密钥必须是全零占位值。
EXAMPLE = "docs/identity.example.json"
ZERO_BASE64 = re.compile(r"^A+=*$")


# 规则只返回类别，不能将命中原文写入终端或 CI 日志。
RULES = {
    "用户主目录绝对路径": rb"(?i)(?:/(?:home|Users)/[\w.-]+/|/root/\w|[a-z]:[\\/]+Users[\\/]+[\w.-]+)",
    "含认证信息的 URL": rb"(?i)https?://[^\s/:@]+:[^\s/@]+@",
    "访问凭据": rb"(?:gh[pousr]_[A-Za-z0-9]{30,}|github_pat_[A-Za-z0-9_]{35,}|AKIA[A-Z0-9]{16}|xox[baprs]-[A-Za-z0-9-]{20,})",
    "明文凭据赋值": rb"""(?i)\b(?:[a-z_]*(?:password|passwd|api_?key|access_?token|private_?key|client_?secret)|username|token|secret)["']?\s*[:=]\s*["']([^"'$\r\n]{3,})["']""",
    "个人邮箱": rb"(?i)[\w.+-]+@(?:gmail|qq|163|126|hotmail|outlook|icloud|foxmail)\.com\b",
    "连接密钥": rb"""(?i)["'](?:rootKey|constA|constB)["']\s*:\s*["'][A-Za-z0-9+/]{16,}={0,2}["']""",
    "PEM 私钥": PRIVATE_KEY_BLOCK.pattern,
}
PATTERNS = {key: re.compile(value) for key, value in RULES.items()}


# 仅保存旧作者标识的摘要，匹配包名、路径及签名证书中的独立账号段。
LEGACY_OWNER_DIGEST = "414c7bebf2851b7b1e1aa7342f3c2f9df14dbc8dbe88095abd325ecc5ba366e8"
OWNER_WORD = re.compile(rb"(?<![a-zA-Z0-9])[a-zA-Z]{9}(?![a-zA-Z0-9])")


def report_token():
    config = (ROOT / "base/app/build.gradle.kts").read_bytes()
    match = re.search(rb'val diagnosticsToken: String = [^;]{0,400}?\?: "([a-f0-9]{32})"', config)
    return match[1] if match else None


REPORT_TOKEN = report_token()


def content_problems(data, *, allow_report=False):
    if REPORT_TOKEN and REPORT_TOKEN in data and not allow_report:
        yield "诊断凭据出现在非上报位置"
    if any(hashlib.sha256(m[0].lower()).hexdigest() == LEGACY_OWNER_DIGEST for m in OWNER_WORD.finditer(data)):
        yield "含历史作者账号标识"
    for label, pattern in PATTERNS.items():
        for match in pattern.finditer(data):
            if label == "连接密钥" and re.search(rb"AAAAAAAAAAAAAAAAAAAAAA==", match[0]):
                continue
            if label == "明文凭据赋值" and match[0] == b'KEY_CAR_HOTSPOT_PASSWORD = "car_hotspot_password"':
                continue
            if label == "明文凭据赋值" and match[1] in (b"PRIVATE_SENTINEL", b"0123456789abcdef0123456789ABCDEF"):
                continue
            yield label
            break


def check_content(data, kind, *, allow_report=False):
    problems_found = sorted(set(content_problems(data, allow_report=allow_report)))
    if problems_found:
        raise ValueError(kind + "未通过隐私检查：" + "、".join(problems_found))


IDENTITY_ASSET = "assets/caro-identity.json"


def approved_identity(data):
    pin = re.search(r"^caro\.identitySha256=([a-f0-9]{64})$",
                    (ROOT / "gradle.properties").read_text(), re.M)
    if not pin or hashlib.sha256(data).hexdigest() != pin[1]:
        return False
    return json.loads(data).get("host") == {
        "modelId": "000405", "subModelId": "1E", "brand": "CarO", "deviceName": "CarO",
    }


def check_apk(apk, *, require_identity=False):
    import zipfile
    with zipfile.ZipFile(apk) as archive:
        entries = archive.namelist().count(IDENTITY_ASSET)
        if entries > 1 or (require_identity and entries != 1):
            raise ValueError("发布包必须且只能包含一份 CarO 0004051E 身份")
        for entry in archive.infolist():
            if entry.filename == IDENTITY_ASSET:
                if not require_identity or entry.file_size > 65536 or not approved_identity(archive.read(entry)):
                    raise ValueError("APK 身份与批准的 CarO 0004051E 文件不一致")
                continue
            path = entry.filename.replace("\\", "/").lower()
            if blocked_path(path) or path.endswith((".env", ".log", ".pcap", ".pcapng")):
                raise ValueError("APK 含身份文件、凭据或本地数据，禁止发布")
            check_content(path.encode(), "APK 条目名")
            data = archive.read(entry)
            dex = bool(re.fullmatch(r"classes[0-9]*\.dex", path))
            check_content(data, "APK 内容", allow_report=dex)
            if b"\x00" in data:
                check_content(data.replace(b"\x00", b""), "APK 宽字符内容", allow_report=dex)


def blocked_path(path):
    path = path.lower()
    name = Path(path).name
    return (name in BLOCKED_NAMES or any(part in path for part in BLOCKED_NAME_PARTS)
            or Path(path).suffix in BLOCKED_SUFFIXES or name == ".env" or name.startswith(".env.")
            or name in {"id_rsa", "id_ed25519", ".netrc", ".git-credentials"})


def tracked_files():
    out = subprocess.check_output(["git", "ls-files", "--cached", "--others", "--exclude-standard", "-z"], cwd=ROOT)
    return [p for p in out.decode("utf-8").split("\0") if p]


def problems(path):
    if not (ROOT / path).exists() and not (ROOT / path).is_symlink():
        return
    if blocked_path(path):
        yield "文件类型禁止提交"
    yield from content_problems(path.encode())
    file = ROOT / path
    if file.is_symlink():
        yield "需要审查符号链接"
        return
    if not file.is_file():
        return
    yield from source_content(path, file.read_bytes())


def source_content(path, data):
    if path == "base/app/build.gradle.kts" and REPORT_TOKEN:
        data = data.replace(b'?: "' + REPORT_TOKEN + b'"', b'?: ""', 1)
    yield from content_problems(data)
    # 连接参数文件是 JSON：只查 JSON，代码和测试里提到字段名不算。
    if Path(path).suffix.lower() == ".json" and b'"nearbyKeys"' in data:
        if path != EXAMPLE:
            yield "是连接参数文件（带 nearbyKeys），只有示例文件可以有"
        else:
            keys = json.loads(data.decode("utf-8")).get("nearbyKeys") or {}
            if not keys or not all(ZERO_BASE64.match(str(v)) for v in keys.values()):
                yield "示例文件里的密钥必须是全零占位值"


def main():
    found = [(path, why) for path in tracked_files() for why in set(problems(path))]
    # 暂存区可能与工作区不同，避免漏掉已暂存、随后仅在本地清除的秘密。
    staged = subprocess.check_output(["git", "diff", "--cached", "--name-only", "--diff-filter=ACMR", "-z"], cwd=ROOT)
    for raw in staged.split(b"\0"):
        if raw:
            path = raw.decode()
            data = subprocess.check_output(["git", "show", ":" + path], cwd=ROOT)
            found.extend((path, why) for why in source_content(path, data) if (path, why) not in found)
    for why, count in Counter(why for _, why in found).items():
        print(f"{why}：{count} 个文件（已隐藏路径和命中值）", file=sys.stderr)
    if found:
        print(f"发现 {len(found)} 处隐私或凭据问题，见 SECURITY.md。", file=sys.stderr)
        return 1
    print("自动规则未命中，仍须人工审查个人信息及二进制内容。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
