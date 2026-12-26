# 🐧 Linux 运行环境（abyss-plugin-linux）

> 深渊工具的引擎级插件：自包含 Linux 运行环境 —— PRoot 用户态（已落地，复用
> Android 内核的 Alpine 用户空间）+ QEMU 完整系统 / UML 真内核（规划中）执行域，
> 统一 `RuntimeSession` 会话抽象，唯一持有 rootfs / 镜像 / 执行引擎与 Shizuku 授权。
> 对外提供 `linux-runtime-v1`（稳定）与 `linux-runtime-v2`（协商 + 扩展点）两个能力。

状态：**v0.6.0 · 面板完善 + 常驻服务进程原语**（HOST_API v3 契约族；`minHost = 2`，
旧宿主仍可安装并使用 v1 能力）。设计规格见 [docs/substratum/](docs/substratum/README.md)，
进度台账见 [Abyss-Tools#345](https://github.com/abyss-tool/Abyss-Tools/issues/345)。

## 定位

- **唯一引擎持有方**：应用构建器等消费方经宿主 `PluginBroker` 中介依赖本插件
  （`depends` 声明 + `SessionGrant`），永不直连。
- **执行域**：`PROOT_USERLAND`（默认，已落地）；`QEMU_VM` / `UML_GUEST` 为规格已声明、
  引擎尚未随版本提供的域 —— 能力描述符以 `implemented = false` 如实标注，打开会话会
  返回带错误码的人话结论，不假装可用。
- **能力协商**：宿主 API 不足时不再一律硬拒，`negotiation = DEGRADE` 会给出稳定档能力清单
  （`X_NEG_HOST_API_DEGRADED`）；未提供的特性点名拒绝。
- **扩展点**：本插件以 `plugin.json.extensions[]`（`abyss-extension-v1`）向宿主声明五个面板：
  环境状态 / 交互终端 / 软件包 / 文件 / 关于与许可。宿主经 `ACTION_EXTENSION_OPEN` +
  `extensionId` 可直接打开对应面板。
- **Shizuku 统一授权**：本插件一次授权（per-app），消费方不再单独申请。

## 仓库结构

```
plugin.json                插件 manifest（v3：manifestVersion / negotiation / extensions + 双能力描述）
assets/index.json          abyss-asset-v1 资产清单（rootfs / 镜像 / 工具链，当前为空）
patches/index.json         数据补丁通道（仅小数据，abyss-plugin-patches-v1）
docs/substratum/           方案文档（设计规格 / 验收规格 / 深度研究报告 / 配图）
docs/ARCHITECTURE.md       架构（三进程边界、执行域、模块地图、v3 契约族）
tools/                     门禁与迁移脚本（见下）
tools/tests/fixtures/      契约夹具（v1 冻结基线 / v2 描述符镜像 / 扩展声明样例）
:app / :runtime-api / :session / :asset / :probe / :shizuku /
:domain-proot / :domain-qemu   Gradle 模块
```

详细路线见 [ROADMAP.md](ROADMAP.md)。

## 面板与运行链路（v0.6.0）

安装本插件后，在插件中心打开「Linux 运行环境」即可进入面板。面板有五个页签：

- **状态**：首屏一句话结论（就绪 / 降级 / 受阻 / 安装中）、内置 PRoot 引擎与 Alpine 根文件系统是否就绪、
  存储占用、当前执行宿主（应用沙箱 / Shizuku / 受阻）及自检结论、执行域清单（已落地 / 规划分行如实标注）、
  Shizuku 授权入口、apk 镜像源切换、「优先使用 Shizuku」「保留会话工作区」开关与终端字号，以及「重置环境」。
- **终端**：真·终端模拟器（VT100 / xterm 子集：颜色、光标定位、清屏、备用屏幕，vim / htop 可用）。
  行列数按屏幕宽度自动计算并同步 PTY；软键盘直接输入，附加按键栏提供 ESC / Tab / Ctrl 锁存 / 方向键 /
  翻页 / 粘贴；上下拖动查看回滚历史；装了 bash 自动用 bash（登录 shell）。宿主不支持 PTY 时降级为单命令模式。
- **软件包**：`apk` 的可视化操作 —— 更新索引、搜索（名称 / 版本 / 描述）、安装、卸载、已安装列表与全部升级。
- **文件**：浏览会话工作区（容器内 `/workspace`），经系统文档选择器多选导入、导出文件、目录打包导出（tar.gz），
  新建目录、重命名、删除、属性与文本预览。
- **关于**：版本与组件许可。

### 常驻服务进程（供消费方插件使用）

v0.6 起 `ILinuxSession` 追加 `startProcess / getProcess / stopProcess / listProcesses`（追加在 `close` 之后，
既有事务号不变）。常驻进程不占用会话的串行 exec 槽位、不设超时、自成进程组，关闭会话时整组回收；
每个进程保留有界日志尾部。`linux-runtime-v2` 描述符中 PRoot 域的 `SERVICE_LIFECYCLE` 已转为已实现；
会话持有 `EXEC` 特性即可调用。手机变服务器等消费方据此在容器里托管 nginx / Python / Node 等长驻服务。

终端、软件包、文件三个面板共用同一个本地会话工作区：在「文件」里导入的文件会立刻出现在
终端的 `/workspace` 里。设置（镜像源等）会持久保存，进程被系统回收后不会回到默认值。

### 一次会话是怎么跑起来的

1. **安装载荷**：首次启动把 APK 内的 PRoot 引擎与根文件系统解包到应用私有目录，整包 sha256
   校验通过才落盘（「重置环境」会清除它们并在下次启动重新解包）。
2. **宿主自检**：先在应用沙箱内拉起引擎执行一次 `echo`；成功就用沙箱（支持交互终端）。沙箱内
   ptrace 被系统拦截时，改由 Shizuku 的 ADB shell 身份部署同一份载荷并代为派生进程（不支持
   交互终端）。两者都不可用时，面板给出带错误码的恢复指引。
3. **能力协商与打开会话**：其他插件经深渊工具主壳申请会话，主壳签发有效期不超过 300 秒的
   grant；底座按 v3 能力描述符协商（域是否已实现、特性是否提供、宿主 API 是否满足）后开会话。
4. **执行命令**：命令以 argv 数组传入，工作目录限定在会话工作区（容器内 `/workspace`）；
   同一会话同时只运行一个命令，输出超限会如实标注为已截断。

## 门禁与迁移工具（全部带 `--self-test`，已接入 CI）

| 工具 | 作用 |
|---|---|
| `tools/validate_plugin.py` | manifest / CHANGELOG / 补丁通道一致性；v3 字段；v1 描述冻结；扩展声明 |
| `tools/extension_point_lint.py` | `abyss-extension-v1` 扩展声明：类型白名单（10）/ 槽位白名单（6）/ 形态 |
| `tools/capability_compat.py` | v1 描述与冻结基线逐字节一致、v2 描述符与夹具一致、未知键前向兼容 |
| `tools/migrate_v3.py` | plugin.json v2 ⇄ v3 结构迁移（幂等、可反向；非缺省增量拒绝回滚） |
| `tools/apk_size_gate.py` | APK ≤ 300MB，输出随包载荷 / 原生库 / DEX 分栏体积清单 |

本仓不做本地编译验证：编译与单测以 GitHub Actions `Plugin CI` 为准。

### 验证范围

CI 覆盖编译、JVM 单元测试（含 10 态 × 13 操作的会话门禁全矩阵）、插件清单 / 扩展声明 /
契约兼容 / 体积门禁。PRoot 在真机上的运行表现（各 ROM 的 ptrace 策略、Shizuku 授权流程、
PTY 交互、`apk` 联网）需要在设备上验证。
