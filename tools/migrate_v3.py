#!/usr/bin/env python3
"""plugin.json v2 ⇄ v3 结构迁移（FR-017 / AC-018：幂等 + 可反向回滚）。

v3 契约族在 plugin.json 上只增加三个**顶层可选键**（旧宿主 `ignoreUnknownKeys` 天然忽略）：

  - `manifestVersion: 3`   —— 清单结构代际；
  - `negotiation`          —— 协商策略（缺省 `STRICT`，旧插件行为不变）；
  - `extensions: []`       —— 扩展声明（abyss-extension-v1）。

本脚本只搬动这三个键的**结构**（位置、缺省值、键序），不替任何插件合成能力描述符或
扩展声明 —— 那些是各插件自己的契约内容，必须人工评审后写入。

幂等：对同一文件连续执行 forward，结果逐字节一致（`--check` 即此断言）。
反向：backward 仅在 v3 增量全部为缺省值时才删除（ extensions 非空属于真实数据，
默认拒绝删除并退出非零；`--force` 才丢弃）—— 回滚不得静默丢数据。

用法：
  python3 tools/migrate_v3.py --forward plugin.json    # v2 → v3（就地写回）
  python3 tools/migrate_v3.py --backward plugin.json   # v3 → v2（仅缺省增量）
  python3 tools/migrate_v3.py --check plugin.json      # 断言已是 forward 的不动点
  python3 tools/migrate_v3.py --self-test
"""
from __future__ import annotations

import json
import sys
from collections import OrderedDict
from pathlib import Path

V3_KEYS = ("manifestVersion", "negotiation", "extensions")
DEFAULTS = {"manifestVersion": 3, "negotiation": "STRICT", "extensions": []}


def _dumps(data: dict) -> str:
    return json.dumps(data, ensure_ascii=False, indent=2) + "\n"


def forward(manifest: dict) -> OrderedDict:
    """v2 → v3：补齐三个顶层键并放到约定位置（version 之后 / capabilities 之后）。"""
    out: OrderedDict = OrderedDict()
    placed = set()
    for key, value in manifest.items():
        if key in V3_KEYS:
            continue  # 先摘掉旧位置的 v3 键，下面按约定位置重新放回
        out[key] = value
        if key == "version":
            out["manifestVersion"] = manifest.get("manifestVersion", DEFAULTS["manifestVersion"])
            placed.add("manifestVersion")
        if key == "capabilities":
            out["negotiation"] = manifest.get("negotiation", DEFAULTS["negotiation"])
            out["extensions"] = manifest.get("extensions", DEFAULTS["extensions"])
            placed.update(("negotiation", "extensions"))
    for key in V3_KEYS:
        if key not in placed:
            out[key] = manifest.get(key, DEFAULTS[key])
    return out


def backward(manifest: dict, *, force: bool = False) -> tuple[OrderedDict | None, str]:
    """v3 → v2：仅当 v3 增量全为缺省值时删除三键；否则返回 (None, 原因)。"""
    extensions = manifest.get("extensions", [])
    if extensions and not force:
        return None, f"extensions 非空（{len(extensions)} 条声明）—— 回滚会丢失扩展点数据，拒绝（需 --force）"
    negotiation = manifest.get("negotiation", "STRICT")
    if negotiation != "STRICT" and not force:
        return None, f"negotiation={negotiation!r} 非缺省值 —— 回滚会改变协商行为，拒绝（需 --force）"
    out: OrderedDict = OrderedDict((k, v) for k, v in manifest.items() if k not in V3_KEYS)
    return out, ""


def _self_test() -> int:
    v2 = OrderedDict([
        ("id", "abyss-plugin-x"), ("version", "1.0.0"), ("minHost", 2),
        ("capabilities", {"linux-runtime-v1": {"hostApi": 2}}), ("packageName", "com.x"),
    ])
    once = forward(v2)
    twice = forward(once)
    assert _dumps(once) == _dumps(twice), "forward 必须幂等（两次结果逐字节一致）"
    keys = list(once.keys())
    assert keys[keys.index("version") + 1] == "manifestVersion", keys
    assert keys[keys.index("capabilities") + 1] == "negotiation", keys
    assert once["manifestVersion"] == 3 and once["negotiation"] == "STRICT" and once["extensions"] == []
    # 反向可复原到 v2 基线（键序与内容逐字节一致）
    back, reason = backward(once)
    assert back is not None, reason
    assert _dumps(back) == _dumps(v2), "backward 应逐字节复原 v2 基线"
    # 非缺省增量：默认拒绝回滚（不得静默丢数据）
    rich = forward(dict(v2, negotiation="DEGRADE", extensions=[{"id": "a.b"}]))
    assert rich["extensions"] == [{"id": "a.b"}], "forward 不得改动已有扩展声明"
    back, reason = backward(rich)
    assert back is None and "extensions 非空" in reason, reason
    forced, _ = backward(rich, force=True)
    assert "extensions" not in forced and "negotiation" not in forced
    # 已是 v3 形态但键序不同 → forward 归位且幂等
    shuffled = OrderedDict([("extensions", []), ("id", "x"), ("version", "1.0.0"), ("manifestVersion", 3), ("negotiation", "STRICT")])
    assert _dumps(forward(shuffled)) == _dumps(forward(forward(shuffled)))
    print("[migrate_v3] ✓ 自检通过（forward 幂等 / backward 逐字节复原 / 非缺省增量拒绝回滚）")
    return 0


def main(argv: list[str]) -> int:
    if "--self-test" in argv:
        return _self_test()
    path = Path("plugin.json")
    if "--forward" in argv or "--check" in argv or "--backward" in argv:
        flag = next(a for a in argv if a in ("--forward", "--check", "--backward"))
        path = Path(argv[argv.index(flag) + 1]) if len(argv) > argv.index(flag) + 1 and not argv[argv.index(flag) + 1].startswith("--") else path
        raw = path.read_text(encoding="utf-8")
        manifest = json.loads(raw, object_pairs_hook=OrderedDict)
        if flag == "--forward":
            result = _dumps(forward(manifest))
            if result == raw:
                print(f"[migrate_v3] {path} 已是 v3 形态（无变化）")
                return 0
            path.write_text(result, encoding="utf-8", newline="\n")
            print(f"[migrate_v3] ✓ {path} 已迁移到 v3 形态（manifestVersion / negotiation / extensions）")
            return 0
        if flag == "--check":
            if _dumps(forward(manifest)) != raw:
                print(f"[migrate_v3] ✗ {path} 不是 forward 的不动点（键序或缺省键不符）", file=sys.stderr)
                return 1
            print(f"[migrate_v3] ✓ {path} 幂等检查通过")
            return 0
        result, reason = backward(manifest, force="--force" in argv)
        if result is None:
            print(f"[migrate_v3] ✗ {reason}", file=sys.stderr)
            return 1
        path.write_text(_dumps(result), encoding="utf-8", newline="\n")
        print(f"[migrate_v3] ✓ {path} 已回滚到 v2 形态")
        return 0
    print(__doc__, file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
