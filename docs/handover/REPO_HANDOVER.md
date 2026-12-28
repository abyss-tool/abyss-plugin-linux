# REPO_HANDOVER · abyss-plugin-linux（Linux 运行环境插件交接档案）

> 建档：2026-12-29（主仓工程档案批次，联动 [主仓 PR #404](https://github.com/abyss-tool/Abyss-Tools/pull/404)，已合并至主仓 main `f59d2355`）｜ 快照：main `9edb0fc`（2026-12-28）

> 生效条件：本档案随本仓归档 PR 合并进入 main；合并前仅存在于 PR 分支 `docs/project-process-archive`。

## 1. 仓库定位

引擎级插件：自包含 Linux 运行环境——PRoot 用户态（Alpine，已落地）+ QEMU 完整系统 / UML（规划中）双执行域；统一 `RuntimeSession` 会话抽象；唯一持有 rootfs / 镜像 / 执行引擎与 Shizuku 授权；对外提供 `linux-runtime-v1`（稳定）与 `linux-runtime-v2`（协商 + 扩展点）能力。

## 2. 当前状态（2026-12-29 实测）

| 项 | 值 |
|---|---|
| 默认分支 | main；开放 PR 0 |
| 最新批次 | appearance-follow（abyss-appearance-v1 镜像 + 主题壳接管，PR #17；material3 1.4 Shapes API 适配） |
| 结构 | docs/ARCHITECTURE.md（本仓架构权威）· docs/substratum · app / domain-proot / domain-qemu / runtime-api / session / shizuku / probe / patches / tools |

## 3. 本仓材料与流程入口

- 架构：`docs/ARCHITECTURE.md`；基岩实验：`docs/substratum`；
- 独立 CI / 独立补丁通道（patches/）；发布走插件中心索引（Abyss-Plugins）；
- 与主壳解耦纪律：v1.4 解耦批次（主仓 feat/linux-plugin-decoupling-v1.4）。

## 4. 开放事项

无本仓待决事项（主仓侧开放项见主仓 NEXT_STEPS）。

## 5. 与主仓档案体系的联动

过程文件总索引在主仓 `docs/handover/ARCHIVE_INDEX.md`；本仓只存本仓材料；插件侧改动顺序遵守主仓 AGENTS.md「仓库矩阵」。

## 6. 变更记录

| 版本 | 日期 | 说明 |
|---|---|---|
| 0.1 | 2026-12-29 | 首版（主仓档案批次联动建档）。 |
| 0.2 | 2026-12-29 | 独立审查修正：主仓 PR 改为 Markdown 链接并标注合并状态；补生效条件。 |
