#!/usr/bin/env python3
"""契约兼容门禁（capability_compat · FR-001 / AC-001 / AC-018）。

守护 v3 契约族的兼容纪律：**v1 描述逐字节不变，v2 描述只增不减**。

  1. `capabilities["linux-runtime-v1"]` 必须与冻结基线 `tools/tests/fixtures/capability-v1.json`
     语义等价 —— 旧宿主 / 旧消费方读到的 v1 描述永远和 v2 时代一致；
  2. `capabilities["linux-runtime-v2"]` 必须与 `capability-v3.json` 夹具语义等价
     （夹具即契约镜像，DC-010；底座 Kotlin 侧单测读同一份夹具）；
  3. v2 描述的结构不变式：域 ≥ 1、coldStartMs > 0、plannedFeatures ∩ features = ∅、
     协商策略在枚举内、auth.mediator = PluginBroker、grantTtlSec ≤ 300；
  4. 含未知键的夹具（`capability-unknown-keys.json`）必须通过同一套结构校验
     —— `ignoreUnknownKeys` 前向兼容不是嘴上说说。

用法：
  python3 tools/capability_compat.py                # 校验 plugin.json 与夹具
  python3 tools/capability_compat.py --self-test    # 规则自检（坏数据必须被拒）
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

FIXTURES = Path("tools/tests/fixtures")
V1_BASELINE = FIXTURES / "capability-v1.json"
V3_FIXTURE = FIXTURES / "capability-v3.json"
UNKNOWN_KEYS = FIXTURES / "capability-unknown-keys.json"
NEGOTIATION = ("STRICT", "DEGRADE", "PROVISIONAL")


def structural_errors(desc, *, where: str = "linux-runtime-v2") -> list[str]:
    """v2 描述符的结构不变式（镜像 CapabilityDescriptor.init 的断言）。"""
    errors: list[str] = []
    domains = desc.get("domains")
    if not isinstance(domains, list) or not domains:
        return [f"{where}.domains 至少声明 1 个执行域"]
    ids = [d.get("id") for d in domains]
    if len(set(ids)) != len(ids):
        errors.append(f"{where}.domains id 重复 → {ids}")
    if desc.get("negotiation") is not None and desc["negotiation"] not in NEGOTIATION:
        errors.append(f"{where}.negotiation 应在 {NEGOTIATION} 内 → {desc['negotiation']!r}")
    auth = desc.get("auth")
    if not isinstance(auth, dict) or auth.get("mediator") != "PluginBroker":
        errors.append(f"{where}.auth.mediator 必须为 PluginBroker（插件间永不直连）")
    elif not isinstance(auth.get("grantTtlSec"), int) or not 0 < auth["grantTtlSec"] <= 300:
        errors.append(f"{where}.auth.grantTtlSec 应 ≤300 → {auth.get('grantTtlSec')!r}")
    elif auth.get("shizuku") != "ownAuth":
        errors.append(f"{where}.auth.shizuku 必须为 ownAuth")
    if not isinstance(desc.get("hostApi"), int) or desc["hostApi"] < 3:
        errors.append(f"{where}.hostApi 应为 ≥3（v3 契约族）→ {desc.get('hostApi')!r}")
    union: set[str] = set()
    for d in domains:
        did = d.get("id")
        features = d.get("features")
        planned = d.get("plannedFeatures", [])
        if not isinstance(d.get("coldStartMs"), int) or d["coldStartMs"] <= 0:
            errors.append(f"{where}.domains[{did}].coldStartMs 应为正整数")
        if not isinstance(features, list) or not features:
            errors.append(f"{where}.domains[{did}].features 不得为空")
            continue
        overlap = set(features) & set(planned)
        if overlap:
            errors.append(f"{where}.domains[{did}] plannedFeatures 与 features 重叠 → {sorted(overlap)}")
        union |= set(features) | set(planned)
    declared = desc.get("features")
    if isinstance(declared, list) and not union <= set(declared):
        errors.append(f"{where}.features 全集缺少域声明特性 → {sorted(union - set(declared))}")
    return errors


def check(manifest: dict) -> list[str]:
    errors: list[str] = []
    capabilities = manifest.get("capabilities") or {}
    v1 = capabilities.get("linux-runtime-v1")
    baseline = json.loads(V1_BASELINE.read_text(encoding="utf-8"))
    if v1 is None:
        errors.append("plugin.json 缺少 capabilities[linux-runtime-v1]（v1 描述必须原样保留）")
    elif v1 != baseline:
        errors.append("capabilities[linux-runtime-v1] 与冻结基线不一致 —— v1 描述只允许逐字节不变（AC-001 兼容期纪律）")
    v2 = capabilities.get("linux-runtime-v2")
    if v2 is None:
        errors.append("plugin.json 缺少 capabilities[linux-runtime-v2]（v3 契约族描述符）")
    else:
        errors.extend(structural_errors(v2))
        if v2 != json.loads(V3_FIXTURE.read_text(encoding="utf-8")):
            errors.append("capabilities[linux-runtime-v2] 与夹具 capability-v3.json 不一致（夹具即契约镜像，DC-010）")
    for key in ("PROOT_USERLAND", "QEMU_VM"):
        if v2 is not None and key not in {d.get("id") for d in v2.get("domains", [])}:
            errors.append(f"capabilities[linux-runtime-v2].domains 必须含 {key}")
    unknown = json.loads(UNKNOWN_KEYS.read_text(encoding="utf-8"))
    errors.extend(structural_errors(unknown, where="capability-unknown-keys.json"))
    provided = {p.get("capability") for p in manifest.get("provides", [])}
    for cap in capabilities:
        if cap not in provided:
            errors.append(f"capabilities[{cap}] 未在 provides[] 声明")
    return errors


def _self_test() -> int:
    good = json.loads(V3_FIXTURE.read_text(encoding="utf-8"))
    assert structural_errors(good) == [], structural_errors(good)
    bad_cases = [
        (lambda d: d.update(domains=[]), "至少声明 1 个"),
        (lambda d: d["domains"][0].update(coldStartMs=0), "coldStartMs"),
        (lambda d: d["domains"][0].update(plannedFeatures=["EXEC"]), "重叠"),
        (lambda d: d.update(negotiation="MAYBE"), "negotiation"),
        (lambda d: d["auth"].update(mediator="Direct"), "mediator"),
        (lambda d: d["auth"].update(grantTtlSec=301), "grantTtlSec"),
        (lambda d: d.update(hostApi=2), "hostApi"),
    ]
    import copy
    for mutate, needle in bad_cases:
        broken = copy.deepcopy(good)
        mutate(broken)
        errors = structural_errors(broken)
        assert errors and any(needle in e for e in errors), f"坏数据未被拒 → {needle}: {errors}"
    print("[capability_compat] ✓ 自检通过（结构不变式 7 类坏数据逐条命中）")
    return 0


def main(argv: list[str]) -> int:
    if "--self-test" in argv:
        return _self_test()
    manifest = json.loads(Path("plugin.json").read_text(encoding="utf-8"))
    errors = check(manifest)
    if errors:
        print(f"[plugin-ci] ✗ 契约兼容 {len(errors)} 处校验失败：", file=sys.stderr)
        for e in errors:
            print(f"  - {e}", file=sys.stderr)
        return 1
    print("[plugin-ci] ✓ 契约兼容校验通过（v1 描述与冻结基线一致 · v2 描述符与夹具一致 · 未知键前向兼容）")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
