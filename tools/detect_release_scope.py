#!/usr/bin/env python3
"""
根据 git 改动目录自动判断本次发布模式（全量出包 vs 纯热更）以及需要重新编译的补丁模块集合。

目录映射规则：
  - ui      : patches/ui/
  - hicar   : patches/hicar/, core/nearby/, core/auth/, core/dmsdp/, core/hisight/, core/session/
  - carplay : extensions/carplay/
  - carlink : extensions/carlink/（仅当源码存在该模块时纳入）
  - 忽略项  : docs/, *.md, LICENSE, NOTICE, .gitignore（纯文档改动不会强制升级主壳）
  - 主壳/公共: 其余任意路径（如 app/, core/host-api/, core/common/, core/hotpatch/, core/projection-api/,
              platform/, tools/, gradle/, *.gradle.kts, .github/workflows/）→ 强制全量发版（壳 APK + 全模块补丁）
"""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import urllib.request
from pathlib import Path
from typing import Dict, List, Optional, Sequence, Set, Tuple


MODULE_ORDER = ["ui", "hicar", "carplay", "carlink"]

MODULE_PREFIXES: Dict[str, Tuple[str, ...]] = {
    "ui": ("patches/ui/",),
    "hicar": (
        "patches/hicar/",
        "core/nearby/",
        "core/auth/",
        "core/dmsdp/",
        "core/hisight/",
        "core/session/",
    ),
    "carplay": ("extensions/carplay/",),
    "carlink": ("extensions/carlink/",),
}

IGNORED_DOC_PREFIXES = ("docs/",)
IGNORED_DOC_FILES = {"README.md", "CHANGELOG.md", "SECURITY.md", "LICENSE", "NOTICE", ".gitignore"}


def available_modules(repo_root: Path) -> List[str]:
    mods: List[str] = []
    if (repo_root / "patches/ui/build.gradle.kts").is_file():
        mods.append("ui")
    if (repo_root / "patches/hicar/build.gradle.kts").is_file():
        mods.append("hicar")
    if (repo_root / "extensions/carplay/build.gradle.kts").is_file():
        mods.append("carplay")
    if (repo_root / "extensions/carlink/build.gradle.kts").is_file():
        mods.append("carlink")
    return mods


def git_run(args: Sequence[str], cwd: Path) -> Optional[str]:
    try:
        out = subprocess.check_output(["git", *args], cwd=str(cwd), stderr=subprocess.DEVNULL, text=True)
        return out.strip()
    except Exception:
        return None


def resolve_diff_base(repo_root: Path) -> Tuple[Optional[str], str]:
    prev_tag = git_run(["describe", "--tags", "--abbrev=0", "--match", "v[0-9]*", "HEAD~1"], repo_root)
    if prev_tag:
        return prev_tag, f"相对上一发版标签 {prev_tag}"
    prev_commit = git_run(["rev-parse", "--verify", "HEAD~1"], repo_root)
    if prev_commit:
        return prev_commit, "相对上一提交 HEAD~1"
    return None, "无历史基线"


def list_changed_files(repo_root: Path, base_ref: str) -> List[str]:
    out = git_run(["diff", "--name-only", f"{base_ref}..HEAD"], repo_root)
    if not out:
        return []
    return [line.strip() for line in out.splitlines() if line.strip()]


def classify_paths(paths: Sequence[str], valid_mods: Sequence[str]) -> Tuple[bool, List[str], List[str]]:
    """返回 (shell_changed, touched_modules_ordered, shell_trigger_files)。"""
    touched: Set[str] = set()
    shell_files: List[str] = []
    valid_set = set(valid_mods)

    for raw in paths:
        path = raw.replace("\\", "/")
        while path.startswith("./"):
            path = path[2:]
        if not path:
            continue
        matched_mod: Optional[str] = None
        for mod, prefixes in MODULE_PREFIXES.items():
            if mod in valid_set and any(path.startswith(p) for p in prefixes):
                matched_mod = mod
                break
        if matched_mod is not None:
            touched.add(matched_mod)
            continue
        if path in IGNORED_DOC_FILES or any(path.startswith(p) for p in IGNORED_DOC_PREFIXES) or path.endswith(".md"):
            continue
        shell_files.append(path)

    ordered = [m for m in MODULE_ORDER if m in touched and m in valid_set]
    return (len(shell_files) > 0, ordered, shell_files)


def fetch_online_catalog_modules(url: str) -> Optional[Set[str]]:
    if not url:
        return None
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "CarO-CI-ScopeDetector/1.0"})
        with urllib.request.urlopen(req, timeout=8) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        patches = data.get("patches")
        if not isinstance(patches, list):
            return None
        return {str(p.get("module", "")).strip() for p in patches if p.get("module")}
    except Exception:
        return None


def main() -> int:
    parser = argparse.ArgumentParser(description="按改动目录自动识别全量发版或模块化热更范围")
    parser.add_argument("--repo-root", default=".")
    parser.add_argument("--event-name", default="push")
    parser.add_argument("--ref-type", default="branch")
    parser.add_argument("--manual-hotpatch-only", default="false")
    parser.add_argument("--manual-patch-modules", default="")
    parser.add_argument("--prev-catalog-url", default="")
    parser.add_argument("--github-output", default=os.environ.get("GITHUB_OUTPUT", ""))
    args = parser.parse_args()

    repo_root = Path(args.repo_root).resolve()
    all_mods = available_modules(repo_root)
    manual_hotpatch = args.manual_hotpatch_only.strip().lower() == "true"
    manual_mods_raw = args.manual_patch_modules.strip()

    hotpatch_only = False
    target_mods = list(all_mods)
    reason = "默认全量发布（壳 APK + 全模块热更补丁）"

    if args.event_name == "workflow_dispatch":
        if manual_hotpatch:
            hotpatch_only = True
            if not manual_mods_raw or manual_mods_raw.lower() == "all":
                target_mods = list(all_mods)
                reason = "手动触发纯热更发版（全模块补丁）"
            elif manual_mods_raw.lower() == "auto":
                base_ref, base_desc = resolve_diff_base(repo_root)
                changed = list_changed_files(repo_root, base_ref) if base_ref else []
                _, touched, _ = classify_paths(changed, all_mods)
                target_mods = touched if touched else list(all_mods)
                reason = f"手动触发纯热更（自动识别{base_desc}改动模块：{','.join(target_mods)}）"
            else:
                requested = [m.strip().lower() for m in manual_mods_raw.split(",") if m.strip()]
                filtered = [m for m in MODULE_ORDER if m in requested and m in all_mods]
                target_mods = filtered if filtered else list(all_mods)
                reason = f"手动触发纯热更（指定模块：{','.join(target_mods)}）"
        else:
            hotpatch_only = False
            target_mods = list(all_mods)
            reason = "手动触发全量发布（壳 APK + 全模块补丁）"
    elif args.event_name == "push" and args.ref_type == "tag":
        hotpatch_only = False
        target_mods = list(all_mods)
        reason = "标签触发全量发布（壳 APK + 全模块补丁）"
    elif args.event_name == "push":
        base_ref, base_desc = resolve_diff_base(repo_root)
        if not base_ref:
            hotpatch_only = False
            target_mods = list(all_mods)
            reason = "首次发布无基线，执行全量发布"
        else:
            changed = list_changed_files(repo_root, base_ref)
            shell_changed, touched, shell_files = classify_paths(changed, all_mods)
            if not shell_changed and touched:
                online_mods = fetch_online_catalog_modules(args.prev_catalog_url)
                if online_mods is None:
                    hotpatch_only = False
                    target_mods = list(all_mods)
                    reason = f"仅改动补丁目录（{','.join(touched)}），但线上尚无基础清单，自动执行全量首发"
                else:
                    missing_online = [m for m in all_mods if m not in online_mods and m not in touched]
                    merged_targets = [m for m in MODULE_ORDER if m in set(touched) | set(missing_online)]
                    hotpatch_only = True
                    target_mods = merged_targets
                    extra_note = f"（补齐线上缺失模块：{','.join(missing_online)}）" if missing_online else ""
                    reason = f"自动识别纯热更（{base_desc}仅改动 {','.join(touched)}，主壳未变）{extra_note}"
            elif shell_changed:
                sample = ", ".join(shell_files[:3]) + (" 等" if len(shell_files) > 3 else "")
                hotpatch_only = False
                target_mods = list(all_mods)
                reason = f"检测到主壳或公共层改动（{sample}），自动执行全量发布"
            else:
                hotpatch_only = False
                target_mods = list(all_mods)
                reason = f"{base_desc}未命中特定补丁目录，执行全量发布"
    else:
        # pull_request 等验证场景默认全量检查
        hotpatch_only = False
        target_mods = list(all_mods)
        reason = "PR 验证模式（检查全部模块）"

    target_csv = ",".join(target_mods)
    hotpatch_str = "true" if hotpatch_only else "false"

    print(f"[detect_release_scope] hotpatch_only={hotpatch_str} target_patch_modules={target_csv} reason={reason}")
    if args.github_output:
        with open(args.github_output, "a", encoding="utf-8") as fh:
            fh.write(f"auto_hotpatch_only={hotpatch_str}\n")
            fh.write(f"target_patch_modules={target_csv}\n")
            fh.write(f"scope_reason={reason}\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
