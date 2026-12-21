#!/usr/bin/env python3
"""扩展声明门禁（abyss-extension-v1 · FR-002 / AC-002 / AC-016）。

校验 plugin.json 的 `extensions[]`（宿主 ExtensionRegistry 发现的事实源，经插件中心
索引签名后下发）。规则与宿主 / 底座两侧的 Kotlin 契约
（`runtime-api/.../ExtensionContract.kt`、主仓 `core:plugin` 的扩展模型）逐条镜像，
本脚本即 Python 侧的「测试夹具即通道契约镜像」：

  - 类型白名单**封顶 10 种**：新增类型必须走 ADR 评审（防扩展点膨胀）；
  - 槽位白名单 6 个，且槽位必须接受该类型（`X_EXT_SLOT_DENIED`）；
  - id 形态 `^[a-z0-9]+(-[a-z0-9]+)*(\\.[a-z0-9]+(-[a-z0-9]+)*)*$` 且全局唯一；
  - `requiresFeatures` ⊂ 已登记特性（11 项）、`requiresCapabilities` 为能力 id 形态；
  - `version` 为 SemVer、`rank` ∈ 0..1000、`minHostApi` ≥ 1、标题 ≤ 40 字符；
  - 每个槽位的声明数 ≤ maxEntries（超出由宿主按 rank 截断并写诊断，清单侧直接拒收）。

用法：
  python3 tools/extension_point_lint.py                # 校验 plugin.json
  python3 tools/extension_point_lint.py --self-test    # 规则自检（坏样例必须逐条命中）
"""
from __future__ import annotations

import json
import re
import sys
from pathlib import Path

SCHEMA = "abyss-extension-v1"

# ── 类型白名单（与 ExtensionPointType 逐项一致）────────────────────────
TYPES = (
    "NAV_ENTRY", "WORKSPACE_PANEL", "TERMINAL_BACKEND", "FILE_SYSTEM", "DISPLAY_BRIDGE",
    "PORT_FORWARDER", "SNAPSHOT_STORE", "TASK_STEP", "SETTINGS_SECTION", "THEME_CONTRIB",
)

# ── 槽位白名单（与 SlotDescriptor.DEFAULT 逐项一致：槽位 → 接受的类型 / 上限）──
SLOTS: dict[str, tuple[tuple[str, ...], int]] = {
    "nav": (("NAV_ENTRY",), 8),
    "workspace": (("WORKSPACE_PANEL", "DISPLAY_BRIDGE"), 12),
    "panel": (("WORKSPACE_PANEL", "FILE_SYSTEM", "SNAPSHOT_STORE"), 12),
    "terminal": (("TERMINAL_BACKEND",), 4),
    "settings": (("SETTINGS_SECTION", "THEME_CONTRIB"), 16),
    "service": (("PORT_FORWARDER", "TASK_STEP"), 32),
}

# ── 特性全集（Feature 枚举 11 项）─────────────────────────────────────
FEATURES = (
    "EXEC", "PTY", "FILE_IO", "PKG_INSTALL", "PORT_FORWARD", "VNC", "SNAPSHOT",
    "RESIDENT_SESSION", "REAL_KERNEL", "PRIVATE_NETSTACK", "SERVICE_LIFECYCLE",
)

ID = re.compile(r"^[a-z0-9]+(-[a-z0-9]+)*(\.[a-z0-9]+(-[a-z0-9]+)*)*$")
SLOT = re.compile(r"^[a-z][a-z0-9-]*$")
SEMVER = re.compile(r"^\d+\.\d+\.\d+$")
CAPABILITY_ID = re.compile(r"^[a-z0-9-]+-v[0-9]+$")
MAX_RANK = 1000
MAX_TITLE = 40
MAX_ICON_KEY = 64
MAX_ACTIVITY = 255
REQUIRED = ("id", "type", "provides", "slot", "version")


def validate_extensions(extensions, *, where: str = "extensions") -> list[str]:
    """返回错误列表（空 = 通过）。入参须为 list；每个条目为 dict。"""
    errors: list[str] = []
    if not isinstance(extensions, list):
        return [f"{where} 应为数组（abyss-extension-v1）→ {type(extensions).__name__}"]
    seen: set[str] = set()
    per_slot: dict[str, int] = {}
    for index, item in enumerate(extensions):
        loc = f"{where}[{index}]"
        if not isinstance(item, dict):
            errors.append(f"{loc} 应为对象 → {item!r}")
            continue
        ext_id = item.get("id")
        for field in REQUIRED:
            if not item.get(field):
                errors.append(f"{loc} 缺少必填字段 {field}")
        if not isinstance(ext_id, str) or not ID.match(ext_id):
            errors.append(f"{loc}.id 形态非法 → {ext_id!r}（推荐以插件 id 为前缀）")
        elif ext_id in seen:
            errors.append(f"{loc}.id 重复 → {ext_id}（X_EXT_DUPLICATE_ID）")
        else:
            seen.add(ext_id)
        ext_type = item.get("type")
        if ext_type not in TYPES:
            errors.append(f"{loc}.type 未登记 → {ext_type!r}（X_EXT_TYPE_UNKNOWN，白名单封顶 10 种）")
        slot = item.get("slot")
        if not isinstance(slot, str) or not SLOT.match(slot) or slot not in SLOTS:
            errors.append(f"{loc}.slot 不在槽位白名单 → {slot!r}（X_EXT_SLOT_DENIED）")
        elif ext_type in TYPES and ext_type not in SLOTS[slot][0]:
            errors.append(f"{loc} 槽位 {slot} 不接受类型 {ext_type}（X_EXT_SLOT_DENIED）")
        else:
            per_slot[slot] = per_slot.get(slot, 0) + 1
        provides = item.get("provides")
        if not isinstance(provides, str) or not provides.strip():
            errors.append(f"{loc}.provides 应为非空字符串")
        version = item.get("version")
        if not isinstance(version, str) or not SEMVER.match(version):
            errors.append(f"{loc}.version 非法 SemVer → {version!r}")
        features = item.get("requiresFeatures", [])
        if not isinstance(features, list) or any(f not in FEATURES for f in features):
            errors.append(f"{loc}.requiresFeatures 含未登记特性 → {features!r}")
        caps = item.get("requiresCapabilities", [])
        if not isinstance(caps, list) or any(not isinstance(c, str) or not CAPABILITY_ID.match(c) for c in caps):
            errors.append(f"{loc}.requiresCapabilities 应为能力 id 数组 → {caps!r}")
        rank = item.get("rank", 0)
        if not isinstance(rank, int) or isinstance(rank, bool) or not 0 <= rank <= MAX_RANK:
            errors.append(f"{loc}.rank 应为 0..{MAX_RANK} 的整数 → {rank!r}")
        min_host = item.get("minHostApi", 3)
        if not isinstance(min_host, int) or isinstance(min_host, bool) or min_host < 1:
            errors.append(f"{loc}.minHostApi 应为正整数 → {min_host!r}")
        for field, limit in (("title", MAX_TITLE), ("iconKey", MAX_ICON_KEY), ("activity", MAX_ACTIVITY)):
            value = item.get(field, "")
            if not isinstance(value, str) or len(value) > limit:
                errors.append(f"{loc}.{field} 应为 ≤{limit} 字符的字符串 → {value!r}")
    for slot, count in per_slot.items():
        if count > SLOTS[slot][1]:
            errors.append(f"{where} 槽位 {slot} 声明 {count} 个，超过上限 {SLOTS[slot][1]}（X_EXT_SLOT_FULL）")
    return errors


def validate_manifest(manifest: dict) -> list[str]:
    """plugin.json 级校验：manifestVersion / negotiation / extensions。"""
    errors: list[str] = []
    version = manifest.get("manifestVersion")
    if version is not None and version != 3:
        errors.append(f"plugin.json.manifestVersion 应为 3 → {version!r}")
    negotiation = manifest.get("negotiation")
    if negotiation is not None and negotiation not in ("STRICT", "DEGRADE", "PROVISIONAL"):
        errors.append(f"plugin.json.negotiation 应为 STRICT / DEGRADE / PROVISIONAL → {negotiation!r}")
    extensions = manifest.get("extensions")
    if extensions is not None:
        errors.extend(validate_extensions(extensions))
    return errors


def _self_test() -> int:
    """坏样例逐条必须命中；好样例零错误。"""
    good = {
        "id": "abyss-plugin-linux.terminal", "type": "TERMINAL_BACKEND", "provides": "pty",
        "slot": "terminal", "version": "1.0.0", "requiresFeatures": ["PTY"],
        "requiresCapabilities": ["linux-runtime-v2"], "rank": 0,
    }
    assert validate_extensions([good]) == [], "好样例不应报错"
    assert validate_extensions([dict(good), dict(good)])[0].endswith("（X_EXT_DUPLICATE_ID）")
    cases = [
        ({"type": "ROOT_SHELL"}, "X_EXT_TYPE_UNKNOWN"),
        ({"slot": "workspace"}, "X_EXT_SLOT_DENIED"),
        ({"slot": "Nav"}, "X_EXT_SLOT_DENIED"),
        ({"id": "Bad Id"}, "形态非法"),
        ({"version": "1.0"}, "SemVer"),
        ({"rank": 5000}, "rank"),
        ({"requiresFeatures": ["ROOT"]}, "未登记特性"),
        ({"requiresCapabilities": ["linux"]}, "能力 id 数组"),
        ({"provides": ""}, "非空字符串"),
        ({"title": "x" * 41}, "title"),
        ({"minHostApi": 0}, "minHostApi"),
    ]
    for patch, needle in cases:
        errors = validate_extensions([dict(good, **patch)])
        assert errors and any(needle in e for e in errors), f"坏样例未命中 {patch!r} → {errors}"
    assert validate_extensions("not-a-list")[0].startswith("extensions 应为数组")
    overflow = [dict(good, id=f"a.b{i}") for i in range(5)]  # terminal 槽上限 4
    assert any("X_EXT_SLOT_FULL" in e for e in validate_extensions(overflow))
    assert validate_manifest({"manifestVersion": 3, "negotiation": "DEGRADE", "extensions": [good]}) == []
    assert validate_manifest({"manifestVersion": 2, "negotiation": "MAYBE"})
    print("[extension_point_lint] ✓ 自检通过（类型白名单 10 / 槽位 6 / 坏样例 11 类逐条命中）")
    return 0


def main(argv: list[str]) -> int:
    if "--self-test" in argv:
        return _self_test()
    manifest = json.loads(Path("plugin.json").read_text(encoding="utf-8"))
    errors = validate_manifest(manifest)
    if errors:
        print(f"[plugin-ci] ✗ 扩展声明 {len(errors)} 处校验失败：", file=sys.stderr)
        for e in errors:
            print(f"  - {e}", file=sys.stderr)
        return 1
    count = len(manifest.get("extensions") or [])
    print(f"[plugin-ci] ✓ 扩展声明校验通过（{SCHEMA} · {count} 个扩展点 · 类型白名单 {len(TYPES)} 种 · 槽位 {len(SLOTS)} 个）")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
