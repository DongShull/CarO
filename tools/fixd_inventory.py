#!/usr/bin/env python3
"""BYD10 批D真拆分盘点脚本：统计 base/app 对 HiCar 实现/核心的直引与反向引用文件。"""
from __future__ import annotations

import re
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
APP_MAIN = ROOT / "base/app/src/main"
EXTS = {".kt", ".java"}

DIRECT_PATTERNS = {
    "protocolhost": re.compile(r"org\.caro\.receiver\.protocolhost\."),
    "core": re.compile(r"org\.caro\.receiver\.core\."),
    "dmsdp": re.compile(r"\bdmsdp\b|org\.caro\.receiver\.core\.dmsdp"),
    "hisight": re.compile(r"\bhisight\b|org\.caro\.receiver\.core\.hisight"),
}
TYPE_DECL = re.compile(
    r"^\s*(?:public\s+|internal\s+|private\s+)?(?:data\s+|sealed\s+|enum\s+|abstract\s+|open\s+|value\s+)*"
    r"(?:class|interface|object)\s+([A-Za-z_][A-Za-z0-9_]*)",
    re.M,
)


def source_files() -> list[Path]:
    return sorted(
        p for p in APP_MAIN.rglob("*")
        if p.is_file() and p.suffix in EXTS and "build" not in p.parts
    )


def main() -> None:
    files = source_files()
    text_by_file = {p: p.read_text(encoding="utf-8", errors="replace") for p in files}

    category_hits = {k: 0 for k in DIRECT_PATTERNS}
    direct_files: set[Path] = set()
    for p, s in text_by_file.items():
        hit_file = False
        for key, pattern in DIRECT_PATTERNS.items():
            n = len(pattern.findall(s))
            category_hits[key] += n
            if n:
                hit_file = True
        if hit_file:
            direct_files.add(p)

    # 精确直引口径：org.caro.receiver.protocolhost.* + org.caro.receiver.core.*
    exact = re.compile(r"org\.caro\.receiver\.(?:protocolhost|core)\.")
    exact_hits = sum(sum(1 for line in s.splitlines() if exact.search(line)) for s in text_by_file.values())
    exact_files = {p for p, s in text_by_file.items() if exact.search(s)}

    direct_types: set[str] = set()
    for p in exact_files:
        direct_types.update(TYPE_DECL.findall(text_by_file[p]))

    adapter_files: list[Path] = []
    reverse_files = []
    for p, s in text_by_file.items():
        if p in exact_files:
            continue
        referenced = sorted(t for t in direct_types if re.search(r"\b" + re.escape(t) + r"\b", s))
        if referenced:
            if "hostadapter" in p.parts:
                adapter_files.append(p)
            else:
                reverse_files.append((p, referenced))

    print("== BYD10 批D 真拆分盘点 ==")
    print(f"base/app 源码文件数: {len(files)}")
    print("分类直引统计（含重复/注释/字符串，仅作参考）:")
    for key in ("protocolhost", "core", "dmsdp", "hisight"):
        print(f"  {key}: {category_hits[key]}")
    print(f"精确直引处数(protocolhost+core): {exact_hits}")
    print(f"精确直引文件数: {len(exact_files)}")
    print(f"反向引用文件数: {len(reverse_files)}")
    print(f"适配器文件数(单列): {len(adapter_files)}")
    print("\n-- 精确直引文件 --")
    for p in sorted(exact_files):
        print(f"  {p.relative_to(ROOT)}")
    print("\n-- 反向引用 HiCar 宿主/核心类型文件 --")
    for p, refs in reverse_files:
        print(f"  {p.relative_to(ROOT)}: {', '.join(refs[:12])}{' …' if len(refs) > 12 else ''}")


if __name__ == "__main__":
    main()
