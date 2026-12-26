# 🐧 Linux 运行环境 · 路线图

> 对齐 Abyss Substratum（深渊基岩）分期 M0–M4：先冻结契约、再下沉内核与接入执行域、
> 然后把消费方迁到扩展点、最后做运维收口。设计规格见 `docs/substratum/01-设计规格.md`；
> 跨仓进度台账见 [Abyss-Tools#345](https://github.com/abyss-tool/Abyss-Tools/issues/345)。

- [x] **v0.4 PRoot 域运行链路**（2026-12-06）：随包载荷（PRoot 引擎 + Alpine 3.22.8）→ 宿主自检
  （应用沙箱 / Shizuku uid 2000 双宿主）→ `LinuxSessionImpl`（exec / PTY / 文件读写）→ 面板终端
- [x] **v0.5 Abyss Substratum M0 · 契约冻结**（2026-12-21）：
  - [x] v3 契约族：`CapabilityDescriptor` / `DomainDescriptor` / `CapabilityNegotiator`；
    `linux-runtime-v1` 与 `linux-runtime-v2` 并存，v1 描述冻结不变，`minHost` 保持 2
  - [x] `abyss-extension-v1`：十类扩展点 / 六槽位；本插件声明五个面板扩展点，
    `ACTION_EXTENSION_OPEN` 路由；新增软件包与文件面板
  - [x] 常驻为 READY 子态：`ResidentMeta` / `SessionGate` 常驻三操作 / `ResidencyEngine`
    有界重启；10 态 × 13 操作门禁全矩阵单测
  - [x] 错误码分级 `X_EXT_* / X_NEG_* / X_RES_*`；执行域增 `UML_GUEST`、特性增 4 项
  - [x] 门禁：`extension_point_lint` / `capability_compat` / `migrate_v3` / `apk_size_gate`
  - [x] 安装 → 启动 → 运行走查修复：设置持久化、未登记错误码、终端重试与自动滚动、重置环境
  - [ ] 发布 v0.5.0 APK 并滚动插件中心索引（修复「索引 0.4.0 / 实际 Release 0.3.0」漂移）
- [x] **v0.6 面板完善 + 常驻服务进程**（2026-12-26）：
  - [x] 终端模拟器（`:session` 的 `TerminalEmulator` / `TerminalInput`：VT100 / xterm 子集、宽字符、
    备用屏幕、SGR；面板按网格逐行绘制，行列数自动同步 PTY，附加按键栏与回滚历史）
  - [x] 常驻服务进程原语：`startProcess / getProcess / stopProcess / listProcesses`，
    `SERVICE_LIFECYCLE` 在 PRoot 域落地
  - [x] 软件包面板结构化（更新索引 / 搜索 / 安装 / 卸载 / 全部升级）与文件面板增强
    （多选导入 / 目录打包导出 / 重命名 / 删除 / 属性 / 预览）
  - [x] 修复 `RuntimeKernel.descriptor()` 漏传特性全集导致所有会话打不开的缺陷
- [ ] **v0.6 M1 · 内核下沉与执行域接入**
  - [ ] QEMU 完整系统域：TCG arm64 引擎、qcow2 镜像资产、9p / virtiofs 工作区挂载、
    VNC 回环 + 随机口令、快照与 `ResourceLimits` 打通
  - [ ] UML 真内核域：内核 + ext4 磁盘走资产通道、独立网络栈、无快照的显式说明
  - [ ] 常驻会话与端口转发引擎：FGS 承载 + 心跳重签 grant + 按域转发（QEMU `hostfwd` /
    UML 独立栈 / PRoot 高位端口）+ 有界重启
  - [ ] 大资产通道：`assets/index.json` 首批条目（镜像 / 工具链）
- [ ] **v0.7 M2/M3 · 扩展点经济与消费方迁移**
  - [ ] 应用构建器三路径注册为 `TASK_STEP`；产物校验作为可复用步骤
  - [ ] 图形桥接 `DISPLAY_BRIDGE`（PRoot 域不注册并给出原因）
  - [ ] 触发器总线联动（`session.ready` / `build.done` / `port.mapped` / `grant.revoked`）
- [ ] **v0.8 M4 · 运维收口**
  - [ ] 资产差量（vcdiff）与配额 LRU 清理审计
  - [ ] 灰度 / 回滚演练；遥测最小化（默认关闭、opt-in）

## 已知风险清单（落地时逐项验证 · PLAN-101）

- [ ] ColorOS 15/16 ptrace 约 1 分钟被杀 → Shizuku uid2000 上下文 + 探测降级链（LIN-001 C-8 / LIN-005）
- [ ] 荣耀 MagicOS 严格 SELinux 拒绝 ptrace → 同上；不无限重试
- [ ] QEMU TCG 无硬件加速，图形体验受限 → 默认不切域、如实提示、推荐 headless（LIN-002）
- [ ] UML 约 384MB 常驻内存 → 低内存机型需真机核验（LIN-006）
- [ ] 数 GB 镜像下载中断 → 分卷断点续传 + 配额 + 存储预检（LIN-003）
- [ ] Binder 死亡 / grant 竞态 → DeathRecipient 双向注册 + TTL + 撤销（ARC-102 FR-006/007）

## 坦白清单（不阻塞放行，须在发布说明标注）

- UML 域常驻内存与冷启动在真机的真实表现
- QEMU TCG 图形帧率与输入延迟量级
- ColorOS / MagicOS 的 ptrace 策略在 targetSdk 升级后的变化
- 16KB 页对齐对 `libproot` / QEMU / UML 原生库的重链成本
