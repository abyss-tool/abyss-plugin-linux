#!/usr/bin/env python3
"""pr_guard.py —— PR 纪律守卫:对 PR diff 的新增行做红线扫描(四仓同构副本)。

只扫 PR 新增行(+ 行),存量代码零影响 —— 把 AGENTS.md 的成文纪律从
「评审自觉」升级为「CI 门禁」。本脚本自身可被 PR 修改,属仓库侧门禁的
固有边界(纪律工具,非安全边界);改动本脚本须在评审中显式说明。

规则(编号对应 AGENTS.md):
  R1 死点击族       —— 「收了 onClick 却从未接线」在本仓反复出现(入口卡/
                       插件卡/已装行/AssistChip 信息标签共 4+ 处)。新增行
                       出现空体 onClick / clickable 一律拒收 —— 空体指
                       `{}` 或「仅注释体」`{ /* 待接线 */ }`,做不了事的注释
                       体与真空体在运行时等价;四种写法全在扫描面:
                       `onClick = {}` / `onClick({})` / `clickable(...) {}` /
                       `clickable {}`(trailing lambda,本仓主流写法)。
                       不可交互改 StatusChip / 纯展示组件,可交互必须接线。
                       跨行空体(`onClick = {` 换行后直接 `}` / 仅注释体)由
                       scan_cross_line_empty 前瞻补扫(同一 hunk 连续新增行);
                       收尾 `}` 若属未改动上下文,`--unified=0` 看不到 → 不猜、不报。
  R2 渠道 URL 白名单 —— 渠道 URL 只认 AbyssChannels / MirrorCatalog
                       (AGENTS.md 模块纪律 4,运行时一律过白名单)。
                       覆盖二者全部 fetch 域:raw 直连、四个 ghproxy 系
                       反代前缀、raw 换 host 镜像,以及 Release 资产下载
                       路径(/releases/download/)。只认 URL 形态,裸 host
                       常量(白名单项本身)不误报。
                       allowlist:core/common/**(事实源本体)、
                       */src/test/** 与 */src/androidTest/**(夹具)、
                       vendor/**(第三方库快照)。
  R3 SDK 整组红线    —— targetSdk=28(ADR-003 SELinux 红线)/ minSdk=26 /
                       compileSdk=37;单点改动即红,升级须整组联动
                       (AGENTS.md 工具链节「勿单独升降」)。
                       两种拼写都算:`targetSdk = 29`(Gradle) 与
                       `android:targetSdkVersion="29"`(AndroidManifest,
                       AGP 未显式赋值时以它为准) —— 漏掉后者等于把红线
                       留给 manifest 单点改动。
                       allowlist:vendor(上游快照按上游取交集自钉 minSdk)。
  R4 玻璃 API 归口   —— vendored 玻璃库(com.kyant.backdrop)只允许
                       core:designsystem glass 包与 vendor 本体引用
                       (AGENTS.md 模块纪律 1:业务组件零感知底层库)。
  R5 语言目录红线   —— N-LANG-001 §3.3:app / core/* / feature/* 的
                       `src/main/kotlin/` 源集内禁止新增 .java / .cpp / .cc /
                       .c / .h / .hpp / .lua / .sh 文件。非 Kotlin 代码只允许
                       进 §3.1 白名单目录(plugin-sdk/plugin-api、core/bridge、
                       core/shell 资源、native/pty 等),否则 lang_budget
                       的目录归属校验同样会红。

用法:
  BASE_SHA=... HEAD_SHA=... python3 tools/pr_guard.py          # CI(PR 事件)
  python3 tools/pr_guard.py --title "feat(core): xx"           # 标题纪律(可选)
  git diff --unified=0 main...HEAD | python3 tools/pr_guard.py --diff   # 本地
"""
from __future__ import annotations

import os
import re
import subprocess
import sys

# ── 规则配置 ─────────────────────────────────────────────────────────────
# compileSdk 36 → 37（M3E 改版 U0 整组联动）：material3 1.5.0 / Compose
# 1.13.1 全家与传导的 core-ktx 1.19.0 的 aar-metadata 均要求 compileSdk
# ≥ 37（CI run #420 实证，13 条依赖同报）。属「升级须整组联动」范畴：
# 27 模块 compileSdk + 本表 + AGENTS.md 工具链行同批提交；targetSdk 28
# （ADR-003 SELinux 红线）与 minSdk 26 钉死不动。
SDK_PINS = {"targetSdk": 28, "minSdk": 26, "compileSdk": 37}

R2_EXCLUDE_PREFIXES = ("core/common/", "vendor/")
R2_TEST_MARKERS = ("/src/test/", "/src/androidTest/")
R3_EXCLUDE_PREFIXES = ("vendor/",)
# P8-D 收紧（2026-12-30）：允许范围由整个 core/designsystem/ 精确到规则文字
# 「glass 包 + vendor 本体」。designsystem 其余子包（如 theme/hud）直引同属
# 越界（存量 HudGlass.kt 已于 P8 合并批收口，此后按此口径防回潮）。
R4_GLASS_PREFIXES = (
    "core/designsystem/src/main/kotlin/com/abyss/tools/core/designsystem/glass/",
    "core/designsystem/src/test/kotlin/com/abyss/tools/core/designsystem/glass/",
)
R4_EXCLUDE_PREFIXES = R4_GLASS_PREFIXES + ("vendor/",)

# R1 空体族：`{}` 与「仅注释体」`{ /* 待接线 */ }` 在运行时同样毫无效果 ——
# 两种都要拒。构件（receiver）覆盖 onClick 与 clickable 的全部四种写法：
#   onClick = {}            onClick({})
#   clickable(...) {}       clickable {}          ← trailing lambda，本仓主流写法
# 逐行扫描的固有边界：跨行空体（`onClick = {` 换行 `}`）不在本规则范围。
RE_EMPTY_BODY = r"\{\s*(?:/\*.*?\*/\s*)?\}"
RE_EMPTY_ONCLICK = re.compile(
    rf"\bonClick\s*=\s*{RE_EMPTY_BODY}"
    rf"|\bonClick\s*\(\s*{RE_EMPTY_BODY}\s*\)"
    rf"|\bclickable\s*\([^)]*\)\s*{RE_EMPTY_BODY}"
    rf"|\bclickable\s*{RE_EMPTY_BODY}"
)

# R2 渠道域：AbyssChannels / MirrorCatalog 是唯一事实源，二者覆盖的全部
# fetch 域（raw 直连 + 四个 ghproxy 系反代前缀 + raw 换 host 镜像）与
# Release 资产下载路径。只认 URL 形态（https://<host>）—— 裸 host 字符串
# 常量（如 FetchHostPolicy 的白名单项）不是渠道 URL，不误报。
R2_CHANNEL_HOSTS = (
    "raw.githubusercontent.com",
    "raw.gitmirror.com",
    "ghfast.top",
    "ghproxy.net",
    "gh-proxy.com",
    "ghproxy.cn",
)
RE_CHANNEL_URL = re.compile(
    r"https?://(?:" + "|".join(re.escape(h) for h in R2_CHANNEL_HOSTS) + r")"
    r"|https?://github\.com/[^\s\"']*/releases/download/"
)
RE_SDK_PIN = re.compile(r"\b(targetSdk|minSdk|compileSdk)\s*=\s*\"?(\d+)\"?")
# AndroidManifest 的 `android:targetSdkVersion="29"` / `android:minSdkVersion="27"`
# 是同一红线的第二种拼写：AGP 在 Gradle 未显式赋值时以 manifest 为准，
# 只扫 .kts/.gradle/.toml 会把这半边门留给 PR。
RE_XML_SDK_PIN = re.compile(r"""android:(targetSdkVersion|minSdkVersion)\s*=\s*["'](\d+)["']""")
XML_SDK_KEY = {"targetSdkVersion": "targetSdk", "minSdkVersion": "minSdk"}

# 行首锚定：`// import com.kyant…` 之类注释文本不会被误判为 import 语句
#（scan() 入口另有 is_comment 整行排除，这里再收紧一层 —— 字符串内嵌
# "import com.kyant" 文本的同形绕过也一并排除）。
RE_BACKDROP_IMPORT = re.compile(r"^\s*import\s+com\.kyant\.backdrop\b")
# FQ 直引补扫：不经 import 的全限定类型引用 / typealias 转发（如
# `typealias X = com.kyant.backdrop.Backdrop`）——与 import 形态同罪。
# 注释行已被 is_comment 排除；字符串中的 FQ 文本无代码依赖，但业务模块
# 本就没有合法理由引用 vendored FQ 名，按违例处理（fail-closed）。
RE_BACKDROP_FQREF = re.compile(r"(?<![\w.])com\.kyant\.backdrop\.[A-Za-z]")

# R5 语言目录红线（N-LANG-001 §3.3）：app / core/* / feature/* 的 kotlin 源集
# 只允许 Kotlin。非 Kotlin 语言一律走 §3.1 白名单目录，从根上堵住「顺手在
# ViewModel 旁边放个 .java / .lua」的语言蔓延。
R5_FORBIDDEN_SUFFIXES = (".java", ".cpp", ".cc", ".cxx", ".c", ".h", ".hh",
                          ".hpp", ".lua", ".sh")
RE_R5_KOTLIN_SOURCE_SET = re.compile(
    r"^(?:app/src/main/kotlin|(?:core|feature)/[^/]+/src/main/kotlin)/"
)

TITLE_RE = re.compile(
    r"^(feat|fix|docs|style|refactor|perf|test|build|ci|chore|revert)"
    r"(\([a-z0-9:._/-]+\))?!?: .+"
)

RULE_MSG = {
    "R1": "R1 死点击族:onClick/clickable 收了空体 —— 点击无任何效果(本缺陷族历史上出现 4+ 次)。不可交互请改 StatusChip/纯展示组件;可交互请接线真实处理",
    "R2": "R2 渠道 URL 硬编码:raw/镜像/Release 资产 URL 仅允许 AbyssChannels/MirrorCatalog(core/common)与测试夹具 —— 业务代码一律走白名单(AGENTS.md 模块纪律 4)",
    "R3": "R3 SDK 整组红线:targetSdk=28(ADR-003 SELinux 红线)/minSdk=26/compileSdk=37,禁止单点改动 —— 升级须整组联动并过全量 CI(AGENTS.md 工具链节)",
    "R4": "R4 玻璃 API 越界:vendored 玻璃库(com.kyant.backdrop)仅限 core:designsystem glass 包与 vendor 本体 —— 业务组件经 designsystem glass 包(AGENTS.md 模块纪律 1)",
    "R5": "R5 语言目录红线:app/core/feature 的 src/main/kotlin 源集内禁止新增 .java/.cpp/.lua/.sh —— 非 Kotlin 代码只允许进 N-LANG-001 §3.1 白名单目录(plugin-sdk/plugin-api、core/bridge、core/shell 资源、native/pty 等)",
}


def parse_added_lines(diff_text: str):
    """解析 unified diff → [(path, new_line_no, code)]。只产出 + 行。"""
    path = None
    new_line = 0
    for line in diff_text.splitlines():
        if line.startswith("diff --git "):
            paths = diff_git_paths(line)
            path = paths[1] if paths else None
        elif line.startswith("@@"):
            m = re.match(r"@@ -\d+(?:,\d+)? \+(\d+)", line)
            new_line = int(m.group(1)) if m else 0
        elif line.startswith("\\"):  # \ No newline at end of file
            continue
        elif path is None:
            continue
        elif line.startswith("+") and not line.startswith("+++"):
            yield path, new_line, line[1:]
            new_line += 1
        elif line.startswith("-") and not line.startswith("---"):
            continue  # 删除行:新侧行号不动
        else:
            new_line += 1


# R1 跨行空体：`onClick = {` / `clickable {` 换行后直接以 `}` 收尾 —— 逐行
# 正则看不到跨行结构，此处补一遍「开括号行 → 后续新增行」的前瞻扫描。
# 边界：只在同一 hunk 内连续新增行判定；收尾 `}` 若属未改动上下文，无法
# 从 --unified=0 的 diff 里看到，仍不报（不猜）。
RE_R1_OPEN = re.compile(
    r"\bonClick\s*=\s*\{\s*$|\bclickable\s*(?:\([^)]*\))?\s*\{\s*$"
)


def scan_cross_line_empty(added: list[tuple[str, int, str]]) -> set[tuple[int, str]]:
    """跨行空体检测：返回 {(行号, 行文本前 80 字)} 违规集合。"""
    hits: set[tuple[int, str]] = set()
    total = len(added)
    for i, (path, line_no, code) in enumerate(added):
        low = path.lower()
        if not low.endswith((".kt", ".kts")) or is_comment(code):
            continue
        if not RE_R1_OPEN.search(code):
            continue
        prev = line_no
        for j in range(i + 1, min(total, i + 9)):
            p2, ln2, c2 = added[j]
            if p2 != path or ln2 != prev + 1:  # 跨 hunk / 跨文件：不猜
                break
            stripped = c2.strip()
            if stripped.startswith("}"):
                hits.add((line_no, code.strip()[:80]))
                break
            if stripped and not is_comment(stripped):
                break  # 有真实语句 → 不是空体
            prev = ln2
    return hits


def is_comment(code: str) -> bool:
    s = code.lstrip()
    return s.startswith(("//", "/*", "*", "*/"))


def scan_path(path: str) -> list[tuple[str, str]]:
    """路径级规则（与新增行数无关，每个文件只报一次）。"""
    violations: list[tuple[str, str]] = []
    # R5 语言目录红线
    if RE_R5_KOTLIN_SOURCE_SET.match(path) and path.lower().endswith(R5_FORBIDDEN_SUFFIXES):
        violations.append(("R5", f"{path}: kotlin 源集内的非 Kotlin 文件"))
    return violations


def scan(path: str, line_no: int, code: str) -> list[tuple[str, str]]:
    """返回 [(rule_id, detail)]。"""
    if is_comment(code):
        return []
    violations = []
    low = path.lower()

    # R1 死点击族(.kt/.kts)
    if low.endswith((".kt", ".kts")) and RE_EMPTY_ONCLICK.search(code):
        violations.append(("R1", code.strip()[:80]))

    # R2 渠道 URL 白名单(.kt/.kts,allowlist:core/common、测试源集、vendor)
    if (low.endswith((".kt", ".kts"))
            and not path.startswith(R2_EXCLUDE_PREFIXES)
            and not any(m in path for m in R2_TEST_MARKERS)
            and RE_CHANNEL_URL.search(code)):
        violations.append(("R2", f"{path}: {code.strip()[:70]}"))

    # R3 SDK 整组红线(.kts/.gradle/.toml;toml 值可带引号)
    # allowlist:vendor(上游快照按其上游取交集的 minSdk 自行钉值,宿主 app 才是红线对象)
    if low.endswith((".kts", ".gradle", ".toml")) and not path.startswith(R3_EXCLUDE_PREFIXES):
        for m in RE_SDK_PIN.finditer(code):
            key, val = m.group(1), int(m.group(2))
            if key in SDK_PINS and val != SDK_PINS[key]:
                violations.append(("R3", f"{path}: {key} = {val}(钉 {SDK_PINS[key]})"))
    # R3 的第二种拼写：AndroidManifest 的 uses-sdk 属性（AGP 未显式赋值时以它为准）
    if low.endswith(".xml") and not path.startswith(R3_EXCLUDE_PREFIXES):
        for m in RE_XML_SDK_PIN.finditer(code):
            key = XML_SDK_KEY[m.group(1)]
            val = int(m.group(2))
            if val != SDK_PINS[key]:
                violations.append(("R3", f"{path}: android:{m.group(1)}=\"{val}\"(钉 {SDK_PINS[key]})"))

    # R4 玻璃 API 归口(.kt,allowlist:glass 包 + vendor;P8-D 收紧 + FQ 直引补扫)
    if low.endswith(".kt") and not path.startswith(R4_EXCLUDE_PREFIXES):
        if RE_BACKDROP_IMPORT.search(code):
            violations.append(("R4", f"{path}: import com.kyant.backdrop"))
        elif RE_BACKDROP_FQREF.search(code):
            violations.append(("R4", f"{path}: com.kyant.backdrop 全限定直引"
                               "（typealias 转发 / 不经 import 的类型引用）"))

    return violations


# ── R6 工具链覆盖式回退（AGENTS.md 工具链节；出处 #114 事故复盘）────────────
# 事故形态（2026-12-05 `f8bdeaaa`）：业务提交从**修复之前的基线**长出来，合入时把
# `tools/` 整目录按旧内容写了回去 —— 一次改 33 文件、其中 7 个在 tools/、全部净删行。
# 六处门禁修复与自测基线全被回退，而 CI 依旧全绿（旧门禁本来就该绿）。
# 规则：tools/ 单文件净删 >= 30 行 **或** 删行 >= 20 行 → 必须显式说明
#       （PR 正文 `tools-rewrite: <理由>`）；整文件删除同样必须带理由。
#       只看净删会漏掉「删 39 行、加回 14 行」这种形态（#114 的 local_gate.sh
#       正是净删 25），故删行体量单独设阈；正常小改（如 +12/−17）仍在阈值下。
TOOLS_NET_DEL_THRESHOLD = 30
# 事故实测（#114 · f8bdeaaa）：`tools/local_gate.sh` +14/−39 —— 净删只有 25，
# 旧阈值 30 放行；加行把净删冲掉正是覆盖式回退的常见形态（旧内容被写回时
# 同样有 + 行）。故补一条「删行体量」判据：单文件删行 >= 20 也要理由。
TOOLS_DEL_THRESHOLD = 20
TOOLS_REWRITE_RE = re.compile(r"^\s*tools-rewrite:\s*(\S.{5,})$", re.MULTILINE)
BUSINESS_ROOTS = ("app/", "core/", "feature/", "plugin-")
BUSINESS_SOURCE_SETS = ("/src/main/", "/src/androidMain/", "/src/jvmMain/")


def unquote_git_path(raw: str) -> str:
    """还原 git 的 C 风格引号路径（`core.quotePath=true` 默认行为）。

    含非 ASCII / 空格 / 引号的路径会被 git 写成 `"a/中文.py"` 形态，其中非 ASCII
    字节以八进制转义（`\344\270\255`）。不还原的话，`diff --git` 头部正则
    匹配失败 → 该文件整条不进 `diff_file_stats`，R6（工具链净删 / 整文件删除）
    静默放行：把一个门禁脚本改名成中文名，覆盖式回退就不再被看见。
    """
    if not (raw.startswith('"') and raw.endswith('"')) or len(raw) < 2:
        return raw
    body = raw[1:-1]
    out = bytearray()
    simple = {"n": 10, "t": 9, "r": 13, "a": 7, "b": 8, "f": 12, "v": 11,
              '"': 34, "\\": 92}
    i = 0
    while i < len(body):
        ch = body[i]
        if ch == "\\" and i + 1 < len(body):
            nxt = body[i + 1]
            if nxt in "01234567" and i + 3 < len(body) + 1:
                out.append(int(body[i + 1:i + 4], 8))
                i += 4
                continue
            if nxt in simple:
                out.append(simple[nxt])
                i += 2
                continue
            out.extend(nxt.encode("utf-8"))
            i += 2
            continue
        out.extend(ch.encode("utf-8"))
        i += 1
    return out.decode("utf-8", "replace")


def diff_git_paths(line: str) -> tuple[str, str] | None:
    """`diff --git a/X b/Y` → (X, Y)，兼容两侧带引号的写法。"""
    rest = line[len("diff --git "):]
    idx = rest.rfind(' "b/')
    if idx == -1:
        idx = rest.rfind(" b/")
    if idx == -1:
        return None
    left = unquote_git_path(rest[:idx])
    right = unquote_git_path(rest[idx + 1:])
    if not left.startswith("a/") or not right.startswith("b/"):
        return None
    return left[2:], right[2:]

def diff_file_stats(diff_text: str) -> dict:
    """unified diff → {path: {"add": n, "del": n, "deleted": bool}}。"""
    files: dict = {}
    current = None
    for line in diff_text.splitlines():
        if line.startswith("diff --git "):
            paths = diff_git_paths(line)
            current = None
            if paths:
                current = files.setdefault(paths[1], {"add": 0, "del": 0, "deleted": False})
            continue
        if current is None:
            continue
        if line.startswith("deleted file mode"):
            current["deleted"] = True
        elif line.startswith("+++") or line.startswith("---"):
            continue
        elif line.startswith("+"):
            current["add"] += 1
        elif line.startswith("-"):
            current["del"] += 1
    return files


def is_business_source(path: str) -> bool:
    if not path.startswith(BUSINESS_ROOTS):
        return False
    if "/src/test/" in path or "/src/androidTest/" in path:
        return False
    return any(seg in path for seg in BUSINESS_SOURCE_SETS)


def tools_regression(files: dict, body: str) -> list:
    """R6：返回违规说明列表（空 = 通过）。"""
    has_reason = bool(TOOLS_REWRITE_RE.search(body or ""))
    biz = sorted(p for p in files if is_business_source(p))
    out: list = []
    for path, stat in sorted(files.items()):
        if not path.startswith("tools/"):
            continue
        net_del = stat["del"] - stat["add"]
        if stat["deleted"]:
            if not has_reason:
                out.append(f"{path}: 工具链文件被整文件删除，但 PR 正文没有 "
                           "`tools-rewrite: <理由>`（工具链只应显式下线）")
            continue
        if has_reason:
            continue
        big_del = stat["del"] >= TOOLS_DEL_THRESHOLD
        if net_del < TOOLS_NET_DEL_THRESHOLD and not big_del:
            continue
        mixed = (f"且本 PR 同时改动了业务源码（{'、'.join(biz[:3])}"
                 f"{'…' if len(biz) > 3 else ''}）") if biz else "本 PR 只动工具链"
        why = (f"净删 {net_del} 行" if net_del >= TOOLS_NET_DEL_THRESHOLD
               else f"删行 {stat['del']} 行（净删仅 {net_del}，被加行冲掉）")
        out.append(f"{path}: {why}（+{stat['add']}/−{stat['del']}），{mixed}。"
                   "工具链大额删行须拆成独立 PR 并在正文写 `tools-rewrite: <理由>` —— "
                   "覆盖式回退正是这么发生的")
    return out


def self_test() -> int:
    """规则回归自检:每条红线一个「必须报」+ 一个「不许报」样例。

    取值全部来自本仓真实写法(见各 case 注释),避免用臆造样例自证规则。
    """
    kt = "feature/onboarding/src/main/kotlin/X.kt"
    ds = "core/designsystem/src/main/kotlin/com/abyss/tools/core/designsystem/glass/Glass.kt"
    common = "core/common/src/main/kotlin/com/abyss/tools/core/common/AbyssChannels.kt"
    vendor_kts = "vendor/backdrop/build.gradle.kts"
    cases = [
        # R1 必须报(四种空体写法)
        (kt, 'Box(Modifier.clickable { }) { Text("x") }', "R1"),
        (kt, 'TierBadge(snapshot = s, onClick = {})', "R1"),
        (kt, 'Box(Modifier.clickable(enabled = true) { }) { Text("x") }', "R1"),
        (kt, 'Button(onClick = { /* 待接线 */ }) { Text("x") }', "R1"),
        # R1 不许报(真实接线的两种主流写法)
        (kt, ".clickable { expanded = !expanded }", None),
        (kt, 'TierBadge(snapshot = s, onClick = { onSelect(it) })', None),
        # R2 必须报(raw 直连 / 镜像反代 / Release 资产)
        (kt, 'val u = "https://raw.githubusercontent.com/abyss-tool/x/main/version.json"', "R2"),
        (kt, 'val u = "https://ghproxy.net/https://github.com/a/b/releases/download/v1/a.apk"', "R2"),
        (kt, 'val u = "https://gh-free.example/x"', None),
        # R2 不许报(白名单事实源本体 / 裸 host 常量 / 测试夹具)
        (common, 'val u = "https://raw.githubusercontent.com/abyss-tool/x/main/version.json"', None),
        ("core/update/src/main/kotlin/com/abyss/tools/core/update/HttpTransport.kt",
         '"raw.githubusercontent.com",', None),
        ("core/plugin/src/test/kotlin/Y.kt",
         'val u = "https://raw.githubusercontent.com/abyss-tool/x/main/index.json"', None),
        # R3 必须报(宿主 app 单点改动)
        ("app/build.gradle.kts", "targetSdk = 29", "R3"),
        ("app/src/main/AndroidManifest.xml", '<uses-sdk android:targetSdkVersion="29" />', "R3"),
        ("app/src/main/AndroidManifest.xml", '<uses-sdk android:minSdkVersion="27" />', "R3"),
        # R3 不许报(vendor 上游快照自钉 minSdk 21 / manifest 钉值正确)
        (vendor_kts, "minSdk = 21", None),
        ("app/src/main/AndroidManifest.xml", '<uses-sdk android:minSdkVersion="26" android:targetSdkVersion="28" />', None),
        # R4 必须报(业务 UI 直连) / 不许报(glass 包 + vendor 归口)
        (kt, "import com.kyant.backdrop.Backdrop", "R4"),
        (ds, "import com.kyant.backdrop.Backdrop", None),
        # P8-D 收紧：designsystem 非 glass 子包（theme/hud）同样越界
        ("core/designsystem/src/main/kotlin/com/abyss/tools/core/designsystem/theme/hud/HudGlass.kt",
         "import com.kyant.backdrop.Backdrop", "R4"),
        # glass 测试源集与 vendor 本体精确放行
        ("core/designsystem/src/test/kotlin/com/abyss/tools/core/designsystem/glass/GlassOpticsTest.kt",
         "import com.kyant.backdrop.Backdrop", None),
        ("vendor/backdrop/src/main/java/com/kyant/backdrop/Backdrop.kt",
         "val x: com.kyant.backdrop.LayerBackdrop? = null", None),
        # 注释里的 import 文本不算 import 语句（三类不混淆）
        (kt, "// import com.kyant.backdrop.Backdrop（迁移说明）", None),
        # FQ 直引绕过必须报（typealias 转发 / 不经 import 的类型引用）
        (kt, "typealias MyBackdrop = com.kyant.backdrop.Backdrop", "R4"),
        (kt, "val b: com.kyant.backdrop.Backdrop? = null", "R4"),
        # 门面别名是既定归口路径，不报
        (kt, "import com.abyss.tools.core.designsystem.glass.GlassBackdrop", None),
    ]
    failed = 0
    for path, code, expect in cases:
        got = [rule for rule, _ in scan(path, 1, code)]
        ok = (expect in got) if expect else (expect is None and not got)
        if not ok:
            failed += 1
            print(f"[self-test] ✗ 期望 {expect or '无违规'} 实际 {got or '无违规'}:({path}) {code}")
        else:
            print(f"[self-test] ✓ {expect or '无违规':<6} {code[:60]}")
    if failed:
        print(f"[self-test] ✗ {failed}/{len(cases)} 例不符 —— 规则回归失败", file=sys.stderr)
        return 1
    # R5 路径级规则：必须报 / 不许报
    path_cases = [
        ("core/common/src/main/kotlin/com/abyss/tools/core/common/Legacy.java", "R5"),
        ("feature/terminal/src/main/kotlin/com/abyss/tools/feature/terminal/policy.lua", "R5"),
        ("app/src/main/kotlin/com/abyss/tools/MainActivity.java", "R5"),
        ("plugin-sdk/plugin-api/src/main/java/com/abyss/tools/plugin/api/AbyssPlugin.java", None),
        ("core/shell/src/main/resources/shell/commands/battery.sh", None),
        ("native/pty/pty_jni.cpp", None),
        ("core/common/src/main/kotlin/com/abyss/tools/core/common/SemVer.kt", None),
    ]
    for path, expect in path_cases:
        got = [rule for rule, _ in scan_path(path)]
        ok = (expect in got) if expect else not got
        if not ok:
            failed += 1
            print(f"[self-test] ✗ 期望 {expect or '无违规'} 实际 {got}:({path})")
        else:
            print(f"[self-test] ✓ {expect or '无违规':<5} {path}")
    # R6 工具链覆盖式回退：diff 级用例（净删阈值 / 业务混入 / 显式理由 / 整文件删除）
    biz_path = "feature/x/src/main/kotlin/com/abyss/tools/feature/x/S.kt"
    r6_cases = [
        ("业务功能 PR 不碰工具链", {biz_path: {"add": 80, "del": 10, "deleted": False}}, "", False),
        ("工具链小改（净删 5）", {"tools/pr_guard.py": {"add": 12, "del": 17, "deleted": False}}, "", False),
        ("删行 19（两阈值下）+ 业务改动",
         {"tools/lang_budget.py": {"add": 2, "del": 19, "deleted": False},
          biz_path: {"add": 9, "del": 1, "deleted": False}}, "", False),
        ("#114 同款 +14/−39（净删 25，旧阈值放行）",
         {"tools/local_gate.sh": {"add": 14, "del": 39, "deleted": False}}, "", True),
        ("净删 30（阈值上）+ 业务改动",
         {"tools/lang_budget.py": {"add": 2, "del": 32, "deleted": False},
          biz_path: {"add": 9, "del": 1, "deleted": False}}, "", True),
        ("净删 210、只动工具链、无理由",
         {"tools/ui_text_budget.py": {"add": 123, "del": 333, "deleted": False}}, "", True),
        ("同上但带 tools-rewrite 理由",
         {"tools/ui_text_budget.py": {"add": 123, "del": 333, "deleted": False}},
         "refactor(tools): 重写\n\ntools-rewrite: 词法器重写，逐字节恢复自 f47dc6cb", False),
        ("整文件删除、无理由", {"tools/spec_lint.py": {"add": 0, "del": 120, "deleted": True}}, "", True),
        ("整文件删除、带理由", {"tools/spec_lint.py": {"add": 0, "del": 120, "deleted": True}},
         "chore: 下线\n\ntools-rewrite: 该门禁已并入 spec_lint_v2，显式下线", False),
        ("理由过短（<6 字符）视同未写",
         {"tools/lang_budget.py": {"add": 2, "del": 40, "deleted": False}}, "tools-rewrite: 修", True),
    ]
    for name, stats, body, expect_red in r6_cases:
        if bool(tools_regression(stats, body)) != expect_red:
            failed += 1
            print(f"[self-test] ✗ R6 {name}：期望{'红' if expect_red else '绿'}", file=sys.stderr)
        else:
            print(f"[self-test] ✓ R6 {name} → {'拦' if expect_red else '放'}")

    # 引号路径还原：git 对非 ASCII / 含空格路径写 `"a/tools/\346\243\200.py"`，
    # 解析不还原 → 文件不进 diff_file_stats → R6 静默放行（历史事故形态同款）
    quoted_diff = (
        'diff --git "a/tools/\\346\\243\\200\\346\\237\\245.py" '
        '"b/tools/\\346\\243\\200\\346\\237\\245.py"\n'
        "@@ -1,2 +1,1 @@\n-old\n-old2\n+new\n"
    )
    if "tools/检查.py" in diff_file_stats(quoted_diff):
        print("[self-test] ✓ 引号路径还原 → tools/检查.py")
    else:
        failed += 1
        print(f"[self-test] ✗ 引号路径未还原: {sorted(diff_file_stats(quoted_diff))}",
              file=sys.stderr)

    if failed:
        print(f"[self-test] ✗ R5 例不符 —— 规则回归失败", file=sys.stderr)
        return 1
    print(f"[self-test] ✓ {len(cases) + len(path_cases) + len(r6_cases)} 例全部符合预期")
    return 0


def main(argv: list[str]) -> int:
    # ── 可选:规则自检(python3 tools/pr_guard.py --self-test)──────────
    # 规则收口类改动必须能被回归验证:每条规则既有「必须报」也有「不许报」
    # 的样例。不自检即无法区分「规则修好了」与「规则彻底失灵」。
    if "--self-test" in argv:
        return self_test()
    # ── 可选:PR 标题纪律(插件仓无独立 pr-lint,合并入本守卫)──────────
    violations: list[str] = []
    title_checked = "--title" in argv
    if title_checked:
        idx = argv.index("--title")
        title = argv[idx + 1] if idx + 1 < len(argv) else ""
        if not TITLE_RE.match(title.strip()):
            violations.append(
                "::error::PR 标题不符合 Conventional Commits(AGENTS.md 提交纪律):"
                "要求 type(scope): 中文描述,type ∈ feat/fix/docs/style/refactor/perf/"
                f"test/build/ci/chore/revert。实际:{title!r}")
        else:
            print(f"[pr-guard] ✓ PR 标题合规:{title}")

    # ── 取 diff:环境变量(git)或 --diff(stdin);都没有则只做标题检查 ──
    base, head = os.environ.get("BASE_SHA", ""), os.environ.get("HEAD_SHA", "")
    diff_text = None
    if "--diff" in argv:
        diff_text = sys.stdin.read()
    elif base and head:
        r = subprocess.run(["git", "diff", "--unified=0", base, head],
                           capture_output=True, text=True)
        if r.returncode != 0:
            print(f"::error::git diff 失败:{r.stderr[:200]}", file=sys.stderr)
            return 2
        diff_text = r.stdout
    elif title_checked:
        pass  # title-only 模式(无 diff 输入)
    else:
        print(__doc__)
        return 2

    if diff_text is not None:
        counts: dict[str, int] = {}
        seen_paths: set[str] = set()
        added = list(parse_added_lines(diff_text))
        cross_line = scan_cross_line_empty(added)
        for path, line_no, code in added:
            path_rules = []
            if path not in seen_paths:
                seen_paths.add(path)
                path_rules = scan_path(path)
            line_hits = path_rules + scan(path, line_no, code)
            if (line_no, code.strip()[:80]) in cross_line:
                line_hits.append(("R1", code.strip()[:80] + " 〈跨行空体〉"))
            for rule, detail in line_hits:
                counts[rule] = counts.get(rule, 0) + 1
                # 行号缺省(二进制等)退化为文件级注解
                loc = f"file={path},line={line_no}" if line_no > 0 else f"file={path}"
                violations.append(f"::error {loc}::[pr-guard {RULE_MSG[rule]}] 样例:{detail}")
    else:
        counts = {}

    # R6：工具链覆盖式回退（需要 PR 正文，故走 env PR_BODY）
    if diff_text is not None:
        for msg in tools_regression(diff_file_stats(diff_text), os.environ.get("PR_BODY", "")):
            counts["R6"] = counts.get("R6", 0) + 1
            violations.append(f"::error::[pr-guard R6 工具链覆盖式回退] {msg}")

    if violations:
        print(f"[pr-guard] ✗ {len(violations)} 处红线违规:", file=sys.stderr)
        per_rule = " / ".join(f"{k}:{v}" for k, v in sorted(counts.items())) or "title"
        print(f"[pr-guard]   分布:{per_rule}", file=sys.stderr)
        for v in violations:
            print(v)
        return 1

    print("[pr-guard] ✓ PR 红线扫描通过"
          + ("(diff:死点击族/渠道 URL/SDK 整组/玻璃归口/语言目录/工具链回退)"
             if diff_text is not None else "(title-only)"))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
