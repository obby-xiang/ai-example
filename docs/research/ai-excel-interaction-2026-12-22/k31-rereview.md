# K31 Revision 1 连续短复审

- **Verdict：CHANGES_REQUIRED**
- 复审者：`agent-2037`，`kimi-code/k3.1-pro`，独立于修订作者 `agent-2036`。
- 复审日期：2026-12-22（Asia/Shanghai）。
- 复审对象：`SPEC-K31.md`、`SUMMARY-K31.md`、`REVISION-1.md`，并逐项对照 `K31-REVIEW.md` 的 4 Critical / 5 Important / 4 Minor。
- 复审性质：连续短上下文**静态复审**。未运行浏览器、SpreadJS、项目测试或真实模型，未执行项不记为通过。

身份自证实际输出：

```json
{"agentId":"agent-2037","modelAlias":"kimi-code/k3.1-pro","usageAgentId":"agent-2037","usageModel":"kimi-code/k3.1-pro","usageTime":1797870419512}
```

## 1. 总体结论

Revision 1 对 13 项问题中的 **11 项已形成实质修正**。特别是：

- D3/D4 分类及 `localQueryId` 关闭了搜索、筛选、验证结果的自适应推断通道，不再只依赖删除 `foundString`。
- `REGISTERED_VALUES_V1` 将公式、跨 sheet 写入、sheet 结构变更和任意验证写入明确排除，避免以组件 API 成功冒充可持久化。
- `delete_sheet` 完全移除，没有继续保留高风险能力清单。
- 全局栈顶撤销不再作为 plan 恢复依据；纯矩形值操作开始采用 plan/op 逆操作及后置核对。
- `planGeneration/stateRevision/confirmationId/executionFence` 分别承担内容版本、CAS 状态版本、确认幂等和执行/重试隔离，职责不同；共享 Redis、TTL 和 CAS 是跨实例所需的最小运行契约，**不属于过度设计**。
- 规格仍未包含任务拆解、开发步骤或施工清单；字段及逆操作定义属于行为契约，不构成实施方案。

仍有两项原 Critical 未完全闭合：**空行保存语义**和**行结构操作的完整恢复**。因此本次不能批准。

## 2. 此前 13 项逐项判定

| 项 | 判定 | 复审依据与最小修正 |
| --- | --- | --- |
| **C1 搜索/筛选/验证推断泄露** | **ADDRESSED** | `SPEC §3.2、§10、§12、§13` 将坐标、计数、空结果、布尔答案、局部对照及哈希全部限制在本地；AI/计划域只收到无内容语义状态和随机 `localQueryId`。替换绑定本地快照，不再向 AI 返回匹配集合。该设计能阻止连续候选查询形成结果 oracle。 |
| **C2 既有验证规则泄露** | **ADDRESSED** | D0 已收缩为注册 schema 批准的验证元数据；既有列表、公式、来源和提示文案归入 D3，完整 `getDataValidator` 对象仅限本地。`set_validation` 当前不开放，避免新规则保存丢失。 |
| **C3 操作超出保存表示** | **NOT_ADDRESSED** | 公式、跨 sheet、sheet 结构和验证写入已明确排除，但 `REGISTERED_VALUES_V1` 尚未处理全空行被保存链跳过的问题。见 R1。 |
| **C4 撤销/恢复不可证** | **NOT_ADDRESSED** | 纯值范围、排序和筛选恢复契约显著改善；`insert_rows/delete_rows` 仍把值矩阵误当完整结构前置状态，未覆盖引用调整和关联状态。见 R2。 |
| **I1 后端权威与跨实例状态** | **ADDRESSED** | 认证身份、浏览器事实和保存权威已分离；共享 Redis、既定 TTL、CAS、generation/fence 和幂等约束完整。任意服务实例处理计划元数据与浏览器独占实际执行的边界表述准确。 |
| **I2 缺少记录行流程** | **ADDRESSED** | 已加入 `append_rows/insert_rows/delete_rows` 及 17.1.5 签名和逆操作，常用流程缺口已补。其开放资格仍需受 R1/R2 收缩，不能将“已写入枚举”视为全部可执行。 |
| **I3 `delete_sheet` 过度设计** | **ADDRESSED** | 操作枚举和执行入口均移除，不再设计依赖扫描、恢复或持久化承诺，符合节制要求。 |
| **I4 剪贴板/日志/预览/恢复点** | **ADDRESSED** | D3/D4 仅限受控内存，事件和异常只投影白名单标量；`pasteData`、撤销栈、原始异常及 JSON 禁止输出。切换、登出、销毁和计划终止时的 DOM/闭包清理已明确。 |
| **I5 筛选确认不一致** | **ADDRESSED** | `filter/unfilter/reset` 全部需要计划、预览和显式确认，并明确仅本地视图、不承诺持久化或共享；0 行只作为本地结果。 |
| **M1 重试确认不一致** | **ADDRESSED** | 仅零修改且版本/权限/TTL 不变时允许同一 confirmationId 的一次明确重试，使用新 executionFence 和递增 stateRevision；其他情况重新预览确认。 |
| **M2 unknown 与停止出口** | **ADDRESSED** | 结局不明统一为 `partially_applied + outcomeUnknown=true`；零修改停止、部分修改和无法核实的终态区分完整。 |
| **M3 SearchResult 总数/分页** | **ADDRESSED** | 已明确单次 search 只返回一个结果，本地有界重复搜索、去重、续页及终止条件均补齐，派生集合只供本地。 |
| **M4 Zoho 取证边界** | **ADDRESSED** | `SUMMARY §2.4` 已如实记录先前正文、本次脚本-only 和 WebSearch 摘要的证据边界，不再把未独立复核内容提升为强结论。 |

## 3. 未闭合项与最小修正

### R1（对应 C3）：`REGISTERED_VALUES_V1` 未定义全空行/空记录的保存语义

**证据**：当前 `frontend/src/utils/excel.ts:453-504` 的 `readRows` 仅在 `hasValue=true` 时加入记录，全空行会被跳过；`SpreadGrid.vue:496-502` 的 `collectRows` 直接使用该结果。因而当前保存的是**非空记录序列**，不是保留所有行位置的完整网格。

**问题**：Revision 1 声明追加/插入/删除行及排序后的行值集合可完整往返，但以下操作会产生不同结果：

- 新增空白行在保存后消失，后续行位置被压缩；
- 整行清空在保存效果上等同于删除该记录，而不是保留空记录；
- 含空行的插入、删除和排序不能保持原行位置语义。

这使“保存表示完整往返”的声明对常见值操作仍不成立。

**最小修正**：在 §2 将 `REGISTERED_VALUES_V1` 明确定义为“非空记录序列”，并增加以下资格约束：

- 新增记录保存前至少有一个非空字段；依赖保留空白行位置的计划直接拒绝；
- 整行清空必须在预览中明确其持久化效果等同于删除记录，否则拒绝；
- 插入、删除和排序若依赖空行占位或空行位置，当前不开放，不能用浏览器行号变化证明保存一致。

### R2（对应 C4）：行插入/删除的逆操作没有覆盖结构副作用

**位置**：`SPEC-K31.md:504-518`。

**问题**：`insert_rows/delete_rows` 不只是修改一个值矩阵：

- 行移动可改变其他单元格或 sheet 对移动区域的公式引用；§14.2 只明确拒绝受影响范围公式、跨 sheet 引用或可能重算，未明确引用重写及其恢复。
- 被删行可能带有个别验证、样式、批注、行高、合并或其他行属性；`addRows + setArray` 只恢复值。
- 行插入/删除还可能影响当前筛选和可见性，但 §14.3 没有要求为这些操作同时保存并恢复关联筛选状态。

因此，“当前匹配 after 即删除/插入并回写值”不能证明完整恢复。继续扩展快照字段会重新引入过度设计，不符合只保留常用且可证明流程的目标。

**最小修正**：当前仅保留 `append_rows`（同时满足 R1 的非空记录要求），将 `insert_rows/delete_rows` 标为 `RECOVERY_CONTRACT_UNSUPPORTED`，在能够统一处理引用调整及所有受影响行/视图状态前不得进入 `preview_ready`。纯值范围、排序和筛选可沿用现有逆操作契约，但须先满足 R1；无需新增另一套 Workbook 快照或 `fromJSON` 回滚。

## 4. 节制性与一致性复核

| 审查点 | 结论 |
| --- | --- |
| `REGISTERED_VALUES_V1` | 单档案、服务端声明和不支持即拒绝的方向正确；补全非空记录语义即可，无需再增加 profile。 |
| planGeneration / stateRevision | 分别标识不可变内容版本和 CAS 状态版本，能防止旧响应覆盖新状态，保留合理。 |
| confirmationId / executionFence | 分别绑定用户确认和具体执行/重试，解决跨实例幂等及零修改重试，保留合理；无需新增第二套锁或事务。 |
| 共享 Redis CAS / TTL | 与项目跨实例、无业务数据库运行数据和失效不放行要求一致，未引入额外基础设施或新功能面。 |
| 保存不支持项 | 公式、跨 sheet、sheet 结构和任意验证写入已明确排除；空行位置及 insert/delete 行结构副作用按 R1/R2 继续排除。 |
| 撤销自洽 | 纯值矩阵恢复方向正确；行结构恢复目前不完整，收缩操作比扩大快照更节制。 |
| 旧值推断泄露 | D3/D4 禁令、随机 localQueryId、无逐查询布尔结果和本地快照绑定已真正关闭该通道。 |
| 常用流程 | 设值、清空、追加非空记录、确定性填充、同表值复制、排序、筛选和本地查找已覆盖；无需为凑齐 insert/delete 行而牺牲可恢复性。 |
| 不含实施方案 | 未发现任务拆解、开发步骤或施工清单；REVISION-1 仅记录修订和静态核对边界。 |

## 5. 批准条件

只需完成两项范围修正，不必重写整个规格：

1. 将 `REGISTERED_VALUES_V1` 明确为非空记录序列，并拒绝或显式标记所有空行位置敏感操作。
2. 当前关闭 `insert_rows/delete_rows`，保留满足非空记录要求的 `append_rows`，直至行结构副作用能够用同一套、不过度扩张的恢复契约证明。

在此之前维持 **CHANGES_REQUIRED**。
