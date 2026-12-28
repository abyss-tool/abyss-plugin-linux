#!/usr/bin/env python3
"""N-APR-001 · 外观跟随门禁（插件仓侧，abyss-appearance-v1）。

主仓 appearance_scope_gate.py 的插件半边：本仓契约镜像 / 字体资产 /
零裸调红线 / plugin.json 声明 / 诚实文案 / 客户端鉴权锚的静态防线。

  [M1] 契约镜像：AppearanceContract.kt 规范化哈希（去 package 行）必须
       命中 tools/fixtures/appearance_contract.sha256 —— 与主仓及另两个
       插件仓持有同一夹具值（四处同值，任一侧漂移即红）。
  [M2] 字体资产：11 个 OFL 子集哈希命中 tools/fixtures/appearance-fonts.hash
       （与主仓 core/designsystem 同资产）。
  [M3] 零裸调红线：app/src/main 全域禁 `isSystemInDarkTheme(` 与
       `dynamic*ColorScheme(`；`darkColorScheme(` / `lightColorScheme(` 仅
       appearance/AbyssAppearanceTheme.kt 唯一例外；旧主题入口（第二事实源）
       必须已由 AbyssAppearanceTheme 接管。
  [M4] plugin.json 声明 `"appearance": "abyss-appearance-v1"`。
  [M5] 诚实文案：状态条三态齐备（已同步 / 同步中 / 未跟随 + 错误码）。
  [M6] 客户端鉴权锚：authority 归属反查 + 宿主签名指纹 + parseAndValidate。

用法：
  python3 tools/appearance_follow_gate.py             # 正式校验（仓库根）
  python3 tools/appearance_follow_gate.py --self-test # 坏夹具必须逐条被拒
"""

from __future__ import annotations

import hashlib
import re
import sys
import tempfile
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent

# ── 本仓参数（三插件仓同构，仅此两处不同）───────────────────────────────
PLUGIN_PACKAGE = "com.abyss.plugin.linux"
LEGACY_THEME_SYMBOL = "fun AbyssTheme("

SRC_MAIN = "app/src/main"
APPEARANCE_DIR = f"{SRC_MAIN}/kotlin/{PLUGIN_PACKAGE.replace('.', '/')}/appearance"
PATH_CONTRACT = f"{APPEARANCE_DIR}/AppearanceContract.kt"
PATH_THEME = f"{APPEARANCE_DIR}/AbyssAppearanceTheme.kt"
PATH_CLIENT = f"{APPEARANCE_DIR}/AppearanceClient.kt"
PATH_CHIP = f"{APPEARANCE_DIR}/AppearanceStatusChip.kt"
PATH_PLUGIN_JSON = "plugin.json"

FONT_FILES = [
    "archivo_black.ttf", "baloo2_bold.ttf", "baloo2_extrabold.ttf", "baloo2_semibold.ttf",
    "jetbrainsmono_bold.ttf", "jetbrainsmono_medium.ttf", "jetbrainsmono_regular.ttf",
    "jetbrainsmono_semibold.ttf", "rajdhani_bold.ttf", "rajdhani_regular.ttf", "rajdhani_semibold.ttf",
]

errors: list[str] = []


def fail(msg: str) -> None:
    errors.append(msg)


def read(root: Path, rel: str) -> str | None:
    path = root / rel
    if not path.is_file():
        fail(f"  · 找不到 {rel}")
        return None
    return path.read_text(encoding="utf-8")


def sha256_file(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def normalized_contract_hash(text: str) -> str:
    lines = [line for line in text.splitlines() if not line.startswith("package ")]
    return hashlib.sha256("\n".join(lines).encode("utf-8")).hexdigest()


def check_mirror(root: Path) -> list[str]:
    """[M1] 契约镜像规范化哈希 + [M2] 字体资产。"""
    local: list[str] = []
    contract = read(root, PATH_CONTRACT)
    fixture = root / "tools/fixtures/appearance_contract.sha256"
    if contract is None or not fixture.is_file():
        local.append("  · [M1] 缺契约镜像或 tools/fixtures/appearance_contract.sha256（与主仓同值夹具）")
        return local
    expected = fixture.read_text(encoding="utf-8").split()[0].strip()
    if normalized_contract_hash(contract) != expected:
        local.append("  · [M1] 契约镜像与夹具不一致（改契约必须回主仓改事实源后四处同批同步）")
    fonts_fixture = root / "tools/fixtures/appearance-fonts.hash"
    if not fonts_fixture.is_file():
        local.append("  · [M2] 缺 tools/fixtures/appearance-fonts.hash")
        return local
    expected_fonts: dict[str, str] = {}
    for line in fonts_fixture.read_text(encoding="utf-8").splitlines():
        if line.strip():
            digest, _, rel = line.partition("  ")
            expected_fonts[Path(rel.strip()).name] = digest.strip()
    fonts_dir = root / f"{SRC_MAIN}/res/font"
    for name in FONT_FILES:
        path = fonts_dir / name
        if not path.is_file():
            local.append(f"  · [M2] 字体资产缺失：res/font/{name}")
        elif expected_fonts.get(name) != sha256_file(path):
            local.append(f"  · [M2] 字体资产哈希漂移：res/font/{name}（必须与主仓同资产）")
    return local


def check_no_bare_theme_api(root: Path) -> list[str]:
    """[M3] 零裸调红线 + 旧主题入口接管。"""
    local: list[str] = []
    src_root = root / SRC_MAIN
    if not src_root.is_dir():
        return [f"  · [M3] 找不到 {SRC_MAIN}"]
    for path in sorted(src_root.rglob("*.kt")):
        rel = path.relative_to(root).as_posix()
        text = path.read_text(encoding="utf-8")
        for banned in ("isSystemInDarkTheme(", "dynamicDarkColorScheme(", "dynamicLightColorScheme("):
            if banned in text:
                local.append(f"  · [M3] {rel} 出现裸调 {banned}（宿主快照是唯一外观事实源，N-APR-001 D-1）")
        if rel == PATH_THEME:
            continue
        for token in ("darkColorScheme(", "lightColorScheme("):
            if token in text:
                local.append(f"  · [M3] {rel} 出现 {token}（唯一例外：{PATH_THEME}）")
    theme = read(root, PATH_THEME)
    if theme is not None and "fun AbyssAppearanceTheme(" not in theme:
        local.append("  · [M3] AbyssAppearanceTheme 缺唯一主题入口")
    for legacy_file in ("ui/theme/Theme.kt", "ui/Components.kt", "ui/Dashboard.kt"):
        path = root / f"{SRC_MAIN}/kotlin/{PLUGIN_PACKAGE.replace('.', '/')}/{legacy_file}"
        if path.is_file() and LEGACY_THEME_SYMBOL in path.read_text(encoding="utf-8"):
            local.append(
                f"  · [M3] 旧主题入口 {LEGACY_THEME_SYMBOL} 仍存在于 {legacy_file}"
                "（双入口 = 第二事实源，必须换壳到 AbyssAppearanceTheme）",
            )
    return local


def check_manifest_declaration(root: Path) -> list[str]:
    """[M4] plugin.json appearance 声明。"""
    local: list[str] = []
    manifest = read(root, PATH_PLUGIN_JSON)
    if manifest is not None and '"appearance": "abyss-appearance-v1"' not in manifest:
        local.append('  · [M4] plugin.json 缺 "appearance": "abyss-appearance-v1" 声明')
    return local


def check_honest_chip(root: Path) -> list[str]:
    """[M5] 状态条三态 + [M6] 客户端鉴权锚。"""
    local: list[str] = []
    chip = read(root, PATH_CHIP)
    if chip is not None:
        for anchor in ("主壳外观已同步", "外观同步中", "未跟随主壳外观（原始主题）"):
            if anchor not in chip:
                local.append(f"  · [M5] 状态条缺诚实文案锚点：{anchor}")
    client = read(root, PATH_CLIENT)
    if client is not None:
        for anchor in (
            "resolveContentProvider",
            "GET_SIGNATURES",
            "HOST_PUBLISHER_SHA256",
            "parseAndValidate",
            "ContentObserver",
        ):
            if anchor not in client:
                local.append(f"  · [M6] 客户端缺鉴权 / 校验锚点：{anchor}")
    return local


CHECKS = [
    ("M1M2", check_mirror),
    ("M3", check_no_bare_theme_api),
    ("M4", check_manifest_declaration),
    ("M5M6", check_honest_chip),
]


def run_all(root: Path) -> list[str]:
    found: list[str] = []
    for _, fn in CHECKS:
        found.extend(fn(root))
    return found


def self_test() -> int:
    tmp = Path(tempfile.mkdtemp(prefix="appearance-follow-selftest-"))

    def write(rel: str, text: str) -> None:
        path = tmp / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")

    # 好 Contract + 错误夹具哈希 → M1 红；缺字体 / 裸调 / 缺声明 / 缺文案 → 各组红。
    contract = read(REPO_ROOT, PATH_CONTRACT)
    if contract is None:
        print("[self-test] ✗ 无法读取本仓契约（前置失败）", file=sys.stderr)
        return 1
    write(PATH_CONTRACT, contract)
    (tmp / "tools/fixtures").mkdir(parents=True, exist_ok=True)
    (tmp / "tools/fixtures/appearance_contract.sha256").write_text(
        "0" * 64 + "  tampered\n", encoding="utf-8")  # M1 红（夹具与镜像不一致）
    write(f"{SRC_MAIN}/kotlin/{PLUGIN_PACKAGE.replace('.', '/')}/legacy/Leak.kt",
          "val x = androidx.compose.foundation.isSystemInDarkTheme()\n")  # M3 红
    write(PATH_PLUGIN_JSON, "{\n}\n")  # M4 红
    write(PATH_CHIP, "package c\n")  # M5 红
    write(PATH_CLIENT, "package d\n")  # M6 红
    write(PATH_THEME, "package t\n// 无入口 → M3 红\n")

    found = run_all(tmp)
    hit_tags = {msg.split("]")[0].strip("· [") for msg in found if msg.strip().startswith("· [")}
    required = {"M1", "M2", "M3", "M4", "M5", "M6"}
    missing = required - hit_tags
    if missing:
        print(f"[self-test] ✗ 坏夹具未被拒（{sorted(missing)} 组失灵）：", file=sys.stderr)
        for msg in found:
            print(msg, file=sys.stderr)
        return 1
    print("[self-test] ✓ 坏夹具逐条被拒（M1~M6 全部命中）")
    return 0


def main() -> int:
    if "--self-test" in sys.argv:
        return self_test()
    found = run_all(REPO_ROOT)
    if found:
        print(f"[appearance-follow] ✗ {len(found)} 处违规：", file=sys.stderr)
        for msg in found:
            print(msg, file=sys.stderr)
        return 1
    print("[appearance-follow] ✓ 外观跟随链全部通过（M1 契约镜像 / M2 字体资产 / "
          "M3 零裸调与唯一入口 / M4 manifest 声明 / M5 诚实文案 / M6 客户端鉴权）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
