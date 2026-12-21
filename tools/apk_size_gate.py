#!/usr/bin/env python3
"""APK 体积门禁（apk_size_gate · AC-022 / §7 性能基线）：签名前产物 ≤ 300MB，并输出逐组件清单。

随包载荷（PRoot 引擎 + Alpine 根文件系统）与代码 / 原生库分栏列出 —— 「APK 体积 /
首次下载量 / 运行时内存」三栏互不混算（SRS-106 AC-009）。超限即红灯，不产出残缺包。

用法：
  python3 tools/apk_size_gate.py app/build/outputs/apk/debug/app-debug.apk
  python3 tools/apk_size_gate.py --self-test
"""
from __future__ import annotations

import sys
import tempfile
import zipfile
from pathlib import Path

MAX_MB = 300
BUCKETS = (
    ("assets/engine/", "随包引擎"),
    ("assets/rootfs/", "随包根文件系统"),
    ("assets/licenses/", "许可文本"),
    ("lib/", "原生库"),
    ("classes", "DEX 代码"),
    ("res/", "资源"),
)


def bucket_of(name: str) -> str:
    for prefix, label in BUCKETS:
        if name.startswith(prefix):
            return label
    return "其它"


def summarize(apk: Path) -> tuple[int, dict[str, int], list[tuple[str, int]]]:
    total = 0
    buckets: dict[str, int] = {label: 0 for _, label in BUCKETS}
    buckets["其它"] = 0
    entries: list[tuple[str, int]] = []
    with zipfile.ZipFile(apk) as archive:
        for info in archive.infolist():
            total += info.file_size
            buckets[bucket_of(info.filename)] += info.file_size
            entries.append((info.filename, info.file_size))
    entries.sort(key=lambda e: -e[1])
    return total, buckets, entries


def report(apk: Path, max_mb: int = MAX_MB, annotate: bool = True) -> int:
    size = apk.stat().st_size
    total, buckets, entries = summarize(apk)
    limit = max_mb * 1024 * 1024
    print(f"[apk_size_gate] {apk.name}：APK 文件 {size / 1024 / 1024:.2f} MB（上限 {max_mb} MB）· 解压后 {total / 1024 / 1024:.2f} MB")
    for label, used in buckets.items():
        if used:
            print(f"  {label:<10} {used / 1024 / 1024:>8.2f} MB")
    print("  最大的 5 个条目：")
    for name, used in entries[:5]:
        print(f"    {used / 1024 / 1024:>8.2f} MB  {name}")
    if size > limit:
        prefix = "::error::" if annotate else "[apk_size_gate] ✗ "
        print(f"{prefix}APK 体积 {size / 1024 / 1024:.2f} MB 超过 {max_mb} MB 上限", file=sys.stderr)
        return 1
    print(f"[apk_size_gate] ✓ 体积门禁通过（{size / 1024 / 1024:.2f} MB ≤ {max_mb} MB）")
    return 0


def _self_test() -> int:
    with tempfile.TemporaryDirectory() as tmp:
        apk = Path(tmp) / "sample.apk"
        with zipfile.ZipFile(apk, "w") as archive:
            archive.writestr("assets/engine/proot", b"\0" * (2 * 1024 * 1024))
            archive.writestr("assets/rootfs/alpine.tar.gz", b"\0" * (4 * 1024 * 1024))
            archive.writestr("lib/arm64-v8a/libabyss_linux_pty.so", b"\0" * (512 * 1024))
            archive.writestr("classes.dex", b"\0" * (256 * 1024))
        total, buckets, entries = summarize(apk)
        assert total == (2 + 4) * 1024 * 1024 + 512 * 1024 + 256 * 1024, total
        assert buckets["随包引擎"] == 2 * 1024 * 1024 and buckets["原生库"] == 512 * 1024
        assert entries[0][0] == "assets/rootfs/alpine.tar.gz"
        assert report(apk, max_mb=10) == 0
        assert report(apk, max_mb=1, annotate=False) == 1, "超限必须红灯"
    print("[apk_size_gate] ✓ 自检通过（分栏统计 / 超限红灯）")
    return 0


def main(argv: list[str]) -> int:
    if "--self-test" in argv:
        return _self_test()
    if not argv:
        print(__doc__, file=sys.stderr)
        return 2
    max_mb = MAX_MB
    if "--max-mb" in argv:
        max_mb = int(argv[argv.index("--max-mb") + 1])
    return report(Path(argv[0]), max_mb)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
