# Abyss Substratum（深渊基岩）· 方案文档

> 来源：元宝《Abyss 子仓库与扩展点方案》（https://yb.tencent.com/s/L0Zbdc4a5JEa），2026-12-21 拉取并改编入库。
> 落地代码以本仓 `main` 为准；进度台账见 abyss-tool/Abyss-Tools#345。

| 文档 | 角色 | 效力 |
|---|---|---|
| [01-设计规格.md](01-设计规格.md) | 六层栈架构、接口契约、扩展点经济、UI 槽位、迁移路径、分期 DoD、FR-001~020 | **设计单一事实源**（§0.5 列出与元宝原方案的 6 处改进） |
| [02-验收规格.md](02-验收规格.md) | AC-001~023 判据、测试矩阵、追溯矩阵、放行规则 | 验收单一事实源（§0.5 列出各 AC 的落地状态） |
| [03-深度研究报告.md](03-深度研究报告.md) | 现状盘点、对两个方向的逐条批判、风险与四轮审查 | 研究底稿（摘要与 §1.7 的过时基线已修订） |
| `figs/` | 六层架构 / 会话状态机 / 分期路线 / 扩展点经济 | 配图 |

## 与代码的对应关系

| 契约 | 代码 | 门禁 |
|---|---|---|
| 能力描述符 / 域注册表 / 协商 | `runtime-api/.../CapabilityDescriptor.kt`、`CapabilityNegotiator.kt` | `tools/capability_compat.py`（v1 冻结基线 + v2 夹具镜像） |
| 扩展点类型 / 声明 / 槽位 | `runtime-api/.../ExtensionContract.kt` | `tools/extension_point_lint.py` |
| 常驻子态 / 有界重启 | `runtime-api/.../ResidentModels.kt`、`session/.../ResidencyEngine.kt` | `SessionGateMatrixTest`（10 态 × 13 操作） |
| 错误码分级 | `runtime-api/.../AbyssErrorCodes.kt` | `V3ErrorCodesTest` |
| plugin.json v2 ⇄ v3 迁移 | — | `tools/migrate_v3.py --check`（幂等） |
| APK 体积 | — | `tools/apk_size_gate.py`（≤ 300MB，逐组件清单） |

契约夹具：`tools/tests/fixtures/`（`capability-v1.json` 为冻结基线，`capability-v3.json` 为 v2 描述符镜像，
`abyss-extension-v1.json` 与主仓 `core:plugin` 的夹具逐字节一致）。
