#!/usr/bin/env python3
"""
CarO 模块化热更 DEX 兼容性与瘦身主壳守门校验工具：
1. 直接解析 Release 主壳 APK 与各热更补丁（ui / hicar / carplay / carlink）的二进制 DEX 结构，
   零外部依赖、精准校验以下硬指标：
   - 瘦身主壳 APK 中严禁残留 HiCar 协议核心、CarPlay 引擎、jmdns、ZXing 或 Compose 运行时字节码；
   - 每个热更补丁 DEX 引用的所有外部类，都必须真实存在于「补丁自身 ∪ 主壳 APK classes*.dex ∪ android.jar」，
     从数学上杜绝真机运行时 NoClassDefFoundError！
   - 输出各补丁 DEX 体积、类数与引用覆盖报告。
"""

import argparse
import glob
import os
import struct
import sys
import zipfile


def read_uleb128(data: bytes, pos: int):
    result = 0
    shift = 0
    while True:
        b = data[pos]
        pos += 1
        result |= (b & 0x7F) << shift
        if (b & 0x80) == 0:
            break
        shift += 7
    return result, pos


def parse_dex_types(dex_bytes: bytes):
    """解析单个 DEX 文件的 (defined_types, referenced_types, method_count)。"""
    if len(dex_bytes) < 112 or not dex_bytes.startswith(b"dex\n"):
        raise ValueError("不是合法的 DEX 二进制文件")

    string_ids_size, string_ids_off = struct.unpack_from("<II", dex_bytes, 56)
    type_ids_size, type_ids_off = struct.unpack_from("<II", dex_bytes, 64)
    method_ids_size, _ = struct.unpack_from("<II", dex_bytes, 88)
    class_defs_size, class_defs_off = struct.unpack_from("<II", dex_bytes, 96)

    strings = []
    for i in range(string_ids_size):
        str_data_off = struct.unpack_from("<I", dex_bytes, string_ids_off + i * 4)[0]
        _, pos = read_uleb128(dex_bytes, str_data_off)
        end = dex_bytes.index(0, pos)
        strings.append(dex_bytes[pos:end].decode("utf-8", errors="replace"))

    types = []
    for i in range(type_ids_size):
        desc_idx = struct.unpack_from("<I", dex_bytes, type_ids_off + i * 4)[0]
        types.append(strings[desc_idx])

    defined = set()
    for i in range(class_defs_size):
        class_idx = struct.unpack_from("<I", dex_bytes, class_defs_off + i * 32)[0]
        defined.add(types[class_idx])

    referenced = set()
    for t in types:
        elem = t.lstrip("[")
        if elem.startswith("L") and elem.endswith(";"):
            referenced.add(elem)

    return defined, referenced, method_ids_size


def load_apk_dex(apk_path: str):
    defined = set()
    referenced = set()
    total_bytes = 0
    dex_count = 0
    with zipfile.ZipFile(apk_path, "r") as zf:
        for info in zf.infolist():
            if info.filename.startswith("classes") and info.filename.endswith(".dex"):
                raw = zf.read(info.filename)
                total_bytes += info.compress_size
                dex_count += 1
                d, r, _ = parse_dex_types(raw)
                defined.update(d)
                referenced.update(r)
    return defined, referenced, total_bytes, dex_count


def load_dir_dex(dex_dir: str):
    defined = set()
    referenced = set()
    total_raw = 0
    dex_files = sorted(glob.glob(os.path.join(dex_dir, "*.dex")))
    if not dex_files:
        raise ValueError(f"补丁目录中未找到 .dex 文件：{dex_dir}")
    for path in dex_files:
        raw = open(path, "rb").read()
        total_raw += len(raw)
        d, r, _ = parse_dex_types(raw)
        defined.update(d)
        referenced.update(r)
    return defined, referenced, total_raw, len(dex_files)


def load_android_jar_types(android_jar: str):
    types = set()
    with zipfile.ZipFile(android_jar, "r") as zf:
        for name in zf.namelist():
            if name.endswith(".class"):
                types.add("L" + name[:-6] + ";")
    return types


# Android 运行时内置但部分旧版 android.jar 存根未暴露的系统/隐藏类与编译期注解白名单
OPTIONAL_RUNTIME_PREFIXES = (
    "Ldalvik/annotation/",
    "Ljava/lang/invoke/",
    "Lsun/misc/",
    "Lorg/slf4j/impl/",
    "Landroidx/annotation/",
    "Lorg/jetbrains/annotations/",
    "Lkotlin/Metadata;",
    "Lkotlin/coroutines/jvm/internal/DebugMetadata;",
    "Landroid/os/SystemProperties;",
    "Landroid/view/DisplayListCanvas;",
    "Landroid/view/RenderNode;",
)


def is_optional_runtime_type(desc: str) -> bool:
    return any(desc.startswith(p) for p in OPTIONAL_RUNTIME_PREFIXES)


def main():
    parser = argparse.ArgumentParser(description="校验主壳瘦身边界与全部热更补丁 DEX 类引用兼容性")
    parser.add_argument("--shell-apk", required=True, help="Release 主壳 APK 路径")
    parser.add_argument("--android-jar", required=True, help="android.jar 路径")
    parser.add_argument("--patch", action="append", default=[], help="格式：module=dex_dir（可多次传入）")
    parser.add_argument("--forbid-shell-prefix", action="append", default=[], help="禁止出现在主壳 DEX 中的类前缀")
    parser.add_argument("--summary-md", default="", help="可选：将质检摘要追加到指定 Markdown 文件")
    args = parser.parse_args()

    android_types = load_android_jar_types(args.android_jar)
    shell_defined, _, shell_dex_comp, shell_dex_count = load_apk_dex(args.shell_apk)
    apk_size = os.path.getsize(args.shell_apk)

    pkg_counts = {}
    for cls in shell_defined:
        parts = cls[1:-1].split("/")
        key = "/".join(parts[:2]) if len(parts) >= 2 else parts[0]
        pkg_counts[key] = pkg_counts.get(key, 0) + 1
    top_pkgs = ", ".join(f"{k}:{v}" for k, v in sorted(pkg_counts.items(), key=lambda x: -x[1])[:8])

    errors = []
    report_lines = [
        "### 🧩 模块化热更与瘦身主壳 DEX 兼容校验",
        "",
        f"- **主壳 APK**：`{os.path.basename(args.shell_apk)}`（总大小 **{apk_size / 1024:.1f} KB**，"
        f"`classes*.dex` {shell_dex_count} 个，压缩后 {shell_dex_comp / 1024:.1f} KB，共 {len(shell_defined)} 个类）",
        f"- **主壳类分布 Top8**：`{top_pkgs}`",
    ]

    # 1. 守门检查：主壳严禁残留被抽离的协议/Compose 运行时/ZXing 类
    for prefix in args.forbid_shell_prefix:
        leaked = sorted(c for c in shell_defined if c.startswith(prefix))
        if leaked:
            errors.append(f"主壳 APK 违规残留 {prefix} 共 {len(leaked)} 个类（例如：{leaked[:5]}）")

    # 2. 逐个检查补丁的外部类引用是否 100% 满足
    available_base = shell_defined | android_types
    for item in args.patch:
        if "=" not in item:
            errors.append(f"--patch 参数格式非法：{item}")
            continue
        mod, dex_dir = item.split("=", 1)
        p_def, p_ref, p_raw, p_cnt = load_dir_dex(dex_dir)
        available = available_base | p_def
        missing = sorted(
            t for t in p_ref
            if t not in available and not is_optional_runtime_type(t)
        )
        status = "✅ 零缺失类" if not missing else f"❌ 缺失 {len(missing)} 个类"
        report_lines.append(
            f"- **补丁 `{mod}`**：{p_cnt} 个 DEX（未压缩 {p_raw / 1024:.1f} KB），"
            f"自带 {len(p_def)} 类、引用 {len(p_ref)} 类 → **{status}**"
        )
        if missing:
            sample = ", ".join(missing[:15])
            errors.append(f"补丁 [{mod}] 存在 {len(missing)} 个在主壳 APK 与 android.jar 中均找不到的外部引用类：{sample}")

    report_lines.append("")
    summary = "\n".join(report_lines)
    print(summary)
    if args.summary_md:
        with open(args.summary_md, "a", encoding="utf-8") as f:
            f.write(summary + "\n")

    if errors:
        print("\n::error::模块化热更 DEX 校验未通过：", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        sys.exit(1)

    print("ALL_HOTPATCH_DEX_CHECKS_PASSED")


if __name__ == "__main__":
    main()
