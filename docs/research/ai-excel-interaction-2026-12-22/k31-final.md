# K31 Revision 2 最终连续短复审

- **Verdict：APPROVED**
- 复审者：`agent-2037`，`kimi-code/k3.1-pro`，独立于修订作者 `agent-2036`。
- 复审日期：2026-12-22（Asia/Shanghai）。
- 复审对象：`SPEC-K31.md`、`SUMMARY-K31.md`、`REVISION-2.md`，并对照 `K31-REVIEW.md` 与 `K31-REREVIEW.md` 的全部问题。
- 复审性质：连续短上下文**静态复审**。未运行浏览器、SpreadJS、项目测试或真实模型，未执行项不记为通过；本结论仅针对当前规格文本。

身份自证实际输出：

```json
{"agentId":"agent-2037","modelAlias":"kimi-code/k3.1-pro","usageAgentId":"agent-2037","usageModel":"kimi-code/k3.1-pro","usageTime":1797871450923}
```

## 1. 结论

Revision 2 已按此前最小修正闭合 R1/C3 与 R2/C4，且没有引入新的能力面、快照体系、事务或实施步骤。此前全部 **4 Critical / 5 Important / 4 Minor 均为 ADDRESSED**，未发现新增规格矛盾或过度设计。

本次批准的是当前收缩后的规格：注册数据表的非空记录值操作、非空记录追加、确定性填充、同表值复制、无空行排序、筛选、白名单结构读取和本地查找。公式、跨 sheet 写入、sheet 结构变更、任意验证写入、行插入/删除及 `delete_sheet` 均按各自边界关闭。

## 2. R1 / C3：空行保存往返已闭合 — ADDRESSED

**证据**：

- `SPEC §2.1` 明确 `REGISTERED_VALUES_V1` 是非空记录序列，全空行被跳过且后续位置压缩，不再宣称完整网格往返。
- `EMPTY_RECORD_POSITION_UNSUPPORTED` 统一适用于新增空记录、整行清空、操作后变全空、向既有空行写值占位及含空行排序，相关计划不得进入 `preview_ready`。
- 设值、清空、替换、填充和值复制均要求操作前后每条受影响记录非空；`append_rows` 要求每条新记录至少一个字段含非空 D2 值，任一新记录全空即拒绝整个计划。
- `SUMMARY §5.1、§6、§7` 与 SPEC 同步，未保留“空行位置可保存”的旧表述。

这与当前 `readRows` 跳过全空行的真实保存行为一致，浏览器执行成功与可持久化之间的边界现已自洽。

## 3. R2 / C4：插入/删除恢复问题已闭合 — ADDRESSED

**证据**：

- `insert_rows/delete_rows` 已从 `PlanOperation` 移除，请求返回 `RECOVERY_CONTRACT_UNSUPPORTED`，不再进入 `preview_ready`。
- 原“插入逆删除、删除逆插入并回写值”的恢复条款已删除，不再把值矩阵当成完整结构前置状态。
- 仅保留非空 `append_rows`；逆放只允许 `deleteRows` 删除本次末尾追加，并核对原非空记录序列，且明确该 API 不构成通用删除能力，任何关联状态无法证明时不得追加。
- 未扩张 Workbook、行属性或筛选快照，也未重新引入 `fromJSON` 回滚或全局 `undoManager.undo()` 作为 plan 恢复机制。

该处理通过关闭不可证明的操作消除恢复缺口，符合节制要求。

## 4. 全部旧项复核

| 项 | 最终判定 | 复核结论 |
| --- | --- | --- |
| C1 搜索/筛选/验证推断泄露 | ADDRESSED | D3/D4、随机 `localQueryId`、本地结果与无逐查询布尔回包保持不变，推断通道仍关闭。 |
| C2 既有验证规则泄露 | ADDRESSED | D0 仅限注册白名单，既有验证器内容仍属 D3，完整对象不外发。 |
| C3 保存表示越界 | ADDRESSED | 非空记录序列及全部空行拒绝规则已补齐。 |
| C4 撤销/恢复不可证 | ADDRESSED | 行插入/删除已关闭；纯值、排序、筛选及非空追加使用 plan/op 逆操作和后置核对。 |
| I1 后端权威与跨实例状态 | ADDRESSED | 认证、浏览器和保存权威分离；共享 Redis、TTL、CAS、generation/fence 与幂等语义未弱化。 |
| I2 常用记录流程 | ADDRESSED | 保留可保存、可恢复的非空 `append_rows`；未为凑齐行操作而保留不可证流程。 |
| I3 `delete_sheet` 过度设计 | ADDRESSED | 仍完全移除，无执行入口或恢复承诺。 |
| I4 剪贴板/日志/预览/恢复点 | ADDRESSED | 白名单投影、受控内存及切换/登出/销毁清理规则保持完整。 |
| I5 筛选确认 | ADDRESSED | `filter/unfilter/reset` 仍需显式确认，且只承诺本地视图。 |
| M1 重试确认 | ADDRESSED | 仅零修改允许同一确认的一次新 fence 重试，其他情况重新预览确认。 |
| M2 unknown 与停止出口 | ADDRESSED | 结局不明统一为 `partially_applied + outcomeUnknown=true`，停止语义明确。 |
| M3 SearchResult 总数/分页 | ADDRESSED | 单结果 API 与本地有界重复搜索、去重、续页和终止规则一致。 |
| M4 Zoho 取证边界 | ADDRESSED | 先前正文、脚本-only 与搜索摘要的证据边界保留准确。 |

## 5. 节制性与文本一致性

- `planGeneration/stateRevision/confirmationId/executionFence` 和共享 Redis CAS/TTL 保持既有必要职责，没有新增第二套锁、事务或数据库。
- 新增的 `EMPTY_RECORD_POSITION_UNSUPPORTED` 与 `RECOVERY_CONTRACT_UNSUPPORTED` 只是既有保存/恢复门控的明确错误语义，不构成新功能面。
- `append_rows` 与末尾 `deleteRows` 逆放的角色区分清楚，没有暗中恢复通用 `delete_rows`。
- 规格与 SUMMARY 对非空记录、空行拒绝和插入/删除关闭的表述一致；操作枚举、恢复表和覆盖矩阵一致。
- `fromJSON` Promise、17.1.5 固定版本及官方引用边界未改变。
- 文档仍不包含任务拆解、开发步骤或施工清单。

无需进一步规格修正，结论为 **APPROVED**。
