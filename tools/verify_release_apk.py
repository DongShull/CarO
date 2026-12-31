#!/usr/bin/env python3
"""安装包完整性、权限、体积与签名守门员：

在发布到 GitHub Releases 前，强制对构建出的正式 APK 做校验：
1. `aapt2 dump badging`：核对 applicationId、versionName、versionCode、minSdkVersion，且禁止 debuggable；
2. `aapt2 dump permissions`：提取完整权限清单并校验禁用权限（如纯离线版禁止出现 REQUEST_INSTALL_PACKAGES）；
3. ZIP / DEX 结构自检：仅准许指定的 CarO 身份和上报 token，确认 ADB 辅助入口类
   `HotspotSwitchMain` 与 `ScanSwitchMain` 未被 R8 误裁；
4. `apksigner verify --verbose --print-certs`：核对 APK 签名有效，提取证书 SHA-256 指纹（配置了正式密钥时禁止 Debug 证书）；
5. 计算 dist 目录下全部 APK 的 SHA-256 校验和，生成 `checksums.txt`、`apk-metadata.json` 与中文质检报告 `apk-qa-report.md`。
"""
import argparse
import hashlib
import json
import re
import subprocess
import zipfile
from pathlib import Path

from check_public_tree import check_apk, check_content


CERT = "61d389f1b4c69db3decb3ddcaaaf47f74cd7b45e7a2cb2c3c7e0cf16133e9db0"


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def extract_permissions(aapt2: str, apk: Path) -> list[str]:
    out = subprocess.check_output([aapt2, "dump", "permissions", str(apk)], text=True)
    perms = sorted(set(re.findall(r"uses-permission:\s*name='([^']+)'", out)))
    return perms


def verify_release_apk(
    apk: Path,
    aapt2: str,
    apksigner: str,
    require_release_cert: bool,
    expected_version: str,
    expected_code: int,
    expected_package: str,
    forbidden_permissions: list[str] | None = None,
) -> dict:
    badging = subprocess.check_output([aapt2, "dump", "badging", str(apk)], text=True)
    pkg_match = re.search(r"^package: (.+)$", badging, re.MULTILINE)
    if not pkg_match:
        raise ValueError(f"无法读取 APK 包头信息：{apk}")
    fields = dict(re.findall(r"(\w+)='([^']*)'", pkg_match.group(1)))
    check_content(fields.get("name", "").encode(), "应用 ID")
    if fields.get("name") != expected_package:
        raise ValueError(f"包名异常：实际 {fields.get('name')}，期望 {expected_package}")
    if "application-debuggable" in badging:
        raise ValueError("正式版 Release APK 不允许带 application-debuggable 标记")
    if expected_version and fields.get("versionName") != expected_version:
        raise ValueError(f"APK 内置 versionName={fields.get('versionName')} 与目标版本 {expected_version} 不一致")
    if expected_code > 0 and int(fields.get("versionCode", "0")) != expected_code:
        raise ValueError(f"APK 内置 versionCode={fields.get('versionCode')} 与目标编码 {expected_code} 不一致")

    sdk_match = re.search(r"^(?:minSdkVersion|sdkVersion):'(\d+)'", badging, re.MULTILINE)
    if sdk_match is None:
        raise ValueError("APK 缺少 minSdkVersion")

    permissions = extract_permissions(aapt2, apk)
    for forbidden in forbidden_permissions or []:
        if forbidden in permissions:
            raise ValueError(f"权限裁剪校验失败：APK 仍包含被禁止的权限 {forbidden}")

    check_apk(apk, require_identity=True)
    with zipfile.ZipFile(apk, "r") as zf:
        names = set(zf.namelist())
        dex_blobs = [zf.read(n) for n in names if n.startswith("classes") and n.endswith(".dex")]
        markers = [json.loads(m) for blob in dex_blobs
                   for m in re.findall(rb"~~R8(\{[^}]+\})", blob)]
        if not any(m.get("r8-mode") == "full" and m.get("compilation-mode") == "release"
                   and m.get("pg-map-id") for m in markers):
            raise ValueError("未检测到 R8 Release 全模式混淆，禁止发布")
        for original in (b"IdentityLoader", b"AppUpdateLogic", b"ModelIdPolicy"):
            if any(b"/" + original + b";" in blob for blob in dex_blobs):
                raise ValueError("核心类未混淆，禁止发布")
        required_classes = [b"HotspotSwitchMain", b"ScanSwitchMain"]
        vehicles_dir = Path(__file__).resolve().parent.parent / "vehicles"
        for marker in sorted(vehicles_dir.glob("*/release-required-classes.txt")):
            required_classes.extend(
                line.strip().encode() for line in marker.read_text(encoding="utf-8").splitlines() if line.strip()
            )
        for required_cls in required_classes:
            if not any(required_cls in blob for blob in dex_blobs):
                raise ValueError(f"R8 裁剪检查失败：classes.dex 中缺少 {required_cls.decode()}")

    sig_out = subprocess.check_output(
        [apksigner, "verify", "--verbose", "--print-certs", str(apk)],
        text=True,
    )
    for line in sig_out.splitlines():
        if "certificate DN:" in line:
            check_content(line.encode(), "签名证书主体")
    cert_match = re.search(
        r"(?:Signer #1|V2 Signer|V3 Signer):? certificate SHA-256 digest: ([0-9a-fA-F]{64})",
        sig_out,
    )
    if cert_match is None:
        raise ValueError("无法提取 APK 签名证书 SHA-256 指纹")
    if require_release_cert and "CN=Android Debug" in sig_out:
        raise ValueError("正式发版必须使用正式签名密钥，拒绝 Android Debug 证书")

    if require_release_cert and cert_match[1].lower() != CERT:
        raise ValueError("签名不属于当前项目，拒绝发布")

    return {
        "applicationId": fields["name"],
        "versionName": fields["versionName"],
        "versionCode": int(fields["versionCode"]),
        "minSdk": int(sdk_match.group(1)),
        "hasIdentity": True,
        "certificateSha256": cert_match.group(1).lower(),
        "isDebugCert": "CN=Android Debug" in sig_out,
        "permissions": permissions,
        "releaseSizeBytes": apk.stat().st_size,
    }


def render_qa_report(meta: dict, prev_size_bytes: int, size_warn_kb: int, build_summary: str) -> str:
    size_bytes = int(meta["releaseSizeBytes"])
    size_mb = f"{size_bytes / (1024 * 1024):.2f} MB（{size_bytes:,} 字节）"
    delta_line = "首次对比（无历史基线）"
    size_warning = ""
    if prev_size_bytes > 0:
        delta = size_bytes - prev_size_bytes
        delta_kb = delta / 1024.0
        pct = (delta / prev_size_bytes) * 100.0
        sign = "+" if delta >= 0 else ""
        delta_line = f"{sign}{delta_kb:.1f} KB（{sign}{pct:.2f}%，对比上一版 {prev_size_bytes / (1024 * 1024):.2f} MB）"
        if delta_kb >= size_warn_kb:
            size_warning = f"\n> ⚠️ **体积提醒**：本次正式包比上一版增大了 `{delta_kb:.1f} KB`（超过 `{size_warn_kb} KB` 阈值），请确认是否引入了预期外的大依赖或资源。\n"

    perms = meta.get("permissions") or []
    short_perms = [p.removeprefix("android.permission.") for p in perms]
    perm_md = "、".join(f"`{p}`" for p in short_perms) if short_perms else "无"

    lines = [
        "### 🛡️ APK 自动化质检报告",
        "",
        "| 检查项 | 结果 |",
        "| :--- | :--- |",
        f"| 包名（Application ID） | `{meta['applicationId']}` |",
        f"| 版本号 / Code | `v{meta['versionName']}`（`{meta['versionCode']}`） |",
        f"| 正式包体积 | {size_mb} |",
        f"| 体积变化 | {delta_line} |",
        f"| 最低系统 | Android API {meta['minSdk']}+ |",
        f"| 连接参数内置 | {'✅ 已内置' if meta['hasIdentity'] else '❌ 未内置'} |",
        f"| 签名证书 | {'✅ 正式签名' if not meta['isDebugCert'] else '⚠️ Debug 测试签名'}（`{meta['certificateSha256'][:16]}…`） |",
        f"| 权限总数 | {len(perms)} 项 |",
    ]
    if build_summary:
        lines.append(f"| 动态打包配置 | {build_summary} |")
    if size_warning:
        lines.append(size_warning)
    lines.extend(
        [
            "",
            "<details>",
            f"<summary>展开查看本次 APK 完整权限清单（共 {len(perms)} 项）</summary>",
            "",
            perm_md,
            "",
            "</details>",
            "",
        ]
    )
    return "\n".join(lines)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dist-dir", type=Path, required=True)
    parser.add_argument("--release-apk", type=Path, required=True)
    parser.add_argument("--aapt2", required=True)
    parser.add_argument("--apksigner", required=True)
    parser.add_argument("--expected-version", default="")
    parser.add_argument("--expected-code", type=int, default=0)
    parser.add_argument("--expected-package", required=True)
    parser.add_argument("--forbid-permission", action="append", default=[])
    parser.add_argument("--prev-size-bytes", type=int, default=0)
    parser.add_argument("--size-warn-kb", type=int, default=250)
    parser.add_argument("--build-summary", default="")
    parser.add_argument("--out-qa-report", type=Path, default=None)
    parser.add_argument("--require-release-cert", action="store_true")
    args = parser.parse_args()

    meta = verify_release_apk(
        args.release_apk,
        args.aapt2,
        args.apksigner,
        args.require_release_cert,
        args.expected_version,
        args.expected_code,
        expected_package=args.expected_package,
        forbidden_permissions=args.forbid_permission,
    )

    apks = sorted(args.dist_dir.glob("*.apk"))
    checksum_lines: list[str] = []
    files_meta: list[dict] = []
    for apk in apks:
        if apk != args.release_apk:
            check_apk(apk)
        digest = sha256_file(apk)
        checksum_lines.append(f"{digest}  {apk.name}")
        files_meta.append(
            {
                "name": apk.name,
                "size": apk.stat().st_size,
                "sha256": digest,
            }
        )

    (args.dist_dir / "checksums.txt").write_text("\n".join(checksum_lines) + "\n", encoding="utf-8")
    meta["files"] = files_meta
    (args.dist_dir / "apk-metadata.json").write_text(
        json.dumps(meta, indent=2, ensure_ascii=False) + "\n",
        encoding="utf-8",
    )
    if args.out_qa_report is not None:
        qa_md = render_qa_report(meta, args.prev_size_bytes, args.size_warn_kb, args.build_summary)
        args.out_qa_report.write_text(qa_md, encoding="utf-8")
    print(
        f"APK 校验通过：{meta['applicationId']} {meta['versionName']} ({meta['versionCode']})，"
        f"体积={meta['releaseSizeBytes']} 字节，权限={len(meta['permissions'])} 项，"
        f"连接参数={'已内置' if meta['hasIdentity'] else '未内置'}，证书指纹={meta['certificateSha256'][:16]}…"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
