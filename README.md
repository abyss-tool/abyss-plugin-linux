# 🐧 Linux 运行环境（abyss-plugin-linux）

> 深渊工具的引擎级插件：自包含 Linux 运行环境 —— PRoot 用户态（复用
> Android 内核的 Alpine 用户空间）+ QEMU 完整系统（自带 Linux 内核）
> 双执行域，统一 `RuntimeSession` 会话抽象，唯一持有 rootfs / 镜像 /
> 执行引擎与 Shizuku 授权，对外提供 `linux-runtime-v1` 能力。

状态：骨架期（v0.2.0 · HOST_API v2）。规格依据 `Abyss-Tools` 仓
`docs/abyss-specs/11-Linux插件解耦/`（ADR-100 / ARC-100~103 /
LIN-001~005 / DC-100~102 等 23 份子规格）。

## 定位

- **唯一引擎持有方**：应用构建器等消费方经宿主 `PluginBroker` 中介依赖
  本插件（`depends` 声明 + 受限 `ILinuxSession` 代理），永不直连。
- **双执行域**：`PROOT_USERLAND`（冷启动 ≤8s）默认；`QEMU_VM`（冷启动
  ≤180s）为显切换的兼容域。切域 = 关旧会话 + 开新会话（用户确认）。
- **资产通道**：rootfs / 镜像 / 工具链走 `abyss-asset-v1` 大资产通道
  （分卷 sha256 + 整像 sha256 + 断点续传 + 8GB 配额），与
  `abyss-patch-v1` 数据补丁通道严格分离。
- **Shizuku 统一授权**：本插件一次授权（per-app），消费方不再单独申请。

## 仓库结构

```
plugin.json                插件 manifest（v2：provides/depends/capabilities/assetChannel）
assets/index.json          abyss-asset-v1 资产清单（rootfs / 镜像 / 工具链）
patches/index.json         数据补丁通道（仅小数据，abyss-plugin-patches-v1）
tools/                     validate_plugin / validate_assets / make_patch / publish_patch
docs/ARCHITECTURE.md       架构（底座章节自 app-builder 迁入 + 双执行域扩写）
:app / :runtime-api / :session / :asset / :probe / :shizuku /
:domain-proot / :domain-qemu   Gradle 模块（见 docs/ARCHITECTURE.md 模块地图）
```

详细路线见 [ROADMAP.md](ROADMAP.md)；设计规格见主仓规格集。

## 面板与运行链路（v0.4.0）

安装本插件后，在插件中心打开「Linux 运行环境」即可进入面板。面板有三个页签：

- **状态**：内置 PRoot 引擎与 Alpine 根文件系统是否就绪、当前执行宿主（应用沙箱 / Shizuku / 受阻）及自检结论、Shizuku 授权入口、apk 镜像源切换、「优先使用 Shizuku」与「保留会话工作区」开关。
- **终端**：一个直接读写 PTY 的交互终端，可以输入命令、发送 Ctrl-C、清屏和重连。
- **关于**：版本与组件许可。

### 一次会话是怎么跑起来的

1. **安装载荷**：首次启动把 APK 内的 PRoot 引擎与根文件系统解包到应用私有目录，整包 sha256 校验通过才落盘。
2. **宿主自检**：先在应用沙箱内拉起引擎执行一次 `echo`；成功就用沙箱（支持交互终端）。沙箱内 ptrace 被系统拦截时，改由 Shizuku 的 ADB shell 身份部署同一份载荷并代为派生进程（不支持交互终端）。两者都不可用时，面板给出带错误码的恢复指引。
3. **打开会话**：其他插件经深渊工具主壳申请会话，主壳签发有效期不超过 300 秒的 grant；插件用 grant 打开会话后，可以执行命令、读写工作区文件，或在支持 PTY 的宿主上打开终端。
4. **执行命令**：命令以 argv 数组传入，工作目录限定在会话工作区（容器内 `/workspace`）；同一会话同时只运行一个命令，输出超限会如实标注为已截断。

### 验证范围

CI 覆盖编译、JVM 单元测试、插件清单与许可门禁。PRoot 在真机上的运行表现（各 ROM 的 ptrace 策略、Shizuku 授权流程、PTY 交互）需要在设备上验证。
