#!/usr/bin/env python3
"""列出 base/app 中带 protocolhost/core 直引文件的迁移批次：按对 base/app 非直引文件的依赖数分层。"""
from __future__ import annotations
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
MAIN = ROOT / "base/app/src/main/kotlin"
files = list(MAIN.rglob("*.kt"))
text = {p: p.read_text(encoding="utf-8", errors="replace") for p in files}
direct = {
    p for p in files
    if "org.caro.receiver.protocolhost" in text[p] or "org.caro.receiver.core." in text[p]
}
base_fqn = {p.relative_to(MAIN).with_suffix("").as_posix().replace("/", "."): p for p in direct}
for p in sorted(direct):
    s = text[p]
    app_imports = []
    for m in re.finditer(r"^import (org\.caro\.receiver\.[A-Za-z0-9_.]+)", s, re.M):
        fqn = m.group(1)
        if fqn.startswith(("org.caro.receiver.platform", "org.caro.receiver.contract", "org.caro.receiver.projection.api", "org.caro.receiver.vehicle.api")):
            continue
        if any(fqn == k or fqn.startswith(k + ".") for k in base_fqn):
            continue
        app_imports.append(fqn)
    print(f"{len(app_imports):3d}  {p.relative_to(ROOT)}")
