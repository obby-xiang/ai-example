# AI History Mirror Merge Repair Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement task-by-task. Steps use checkbox syntax.

**Goal:** 修复 history 滞后或缺段时当前轮正文、工具卡、状态及筛选草稿被覆盖或丢弃，同时保持正常 history 权威、去重和状态单调。

**Architecture:** 沿用 `buildHistoryMessages → mergeMirrorInFlightRound → canMergeMirrorRoundParts/mergeToolPartState`，不增加卡类型分支或第二套状态机。history 完整时继续权威；history 未完整覆盖时保留镜像事实并集中合并字段。

**Tech Stack:** TypeScript、Pinia、Vue、Vitest。

**Spec:** K3 已确认的 targeted-history-merge 与 targeted-queue-filter 分析，证据位于 `<RUNTIME_LOG_DIR>/fix-verification-20261209/refresh-matrix-r2/`。

## Global Constraints

- 仅改前端恢复合并生产代码、直接测试和本计划。
- 不改后端、协议、存储结构，不处理队列/取消/锚点（后续批次）。
- 每次只运行一个具名 it；禁止整文件、多测试、循环或全量。
- 只能 Read + Edit，禁止 IDEA 格式化前端。

## Review Focus

- 完成轮 history 滞后：镜像当前轮不得整条消失。
- pending/旧 args 不得压住 succeeded/新 args；合法 history 更完整时不得被旧镜像反写。
- 无 segments 时保留工具段，顺序未知标 recoveryGap，不伪造 seq。
- name 占位与 args 空占位可回退镜像真值；start_export 等专用卡识别不退化。
- seq=null 的筛选段带本地草稿时不得被跳过，同 toolCallId 不重复。
- stopped/unconfirmed/submittedValues/decision 及 requiresAction 终态语义保持。

### Task 1: 统一同轮恢复合并

**Files:**
- Modify: `frontend/src/stores/ai.ts`
- Test: 最直接现有恢复测试文件，或一个聚焦的新 `frontend/tests/ai-refresh-recovery-merge.spec.ts`

- [ ] 分别写 D1 完成轮 history 滞后、D2 状态/字段旧值覆盖、D3 无 segments 工具段、D4 name/args、D5 筛选 seq=null 本地草稿五个具名 it；每个单独运行确认 RED。
- [ ] 在现有合并链最小修复：同 run 完整性门禁、覆盖比较、legacy 工具段保留、集中 name/args 优先级、带本地事实段保留。
- [ ] 五个用例分别单独 GREEN，再分别单独运行一个完整 history 权威用例和一个按 toolCallId 去重/不复活 requiresAction 用例。
- [ ] `npm run build`；归档每份日志、功能逻辑变化清单及 NOT_RUN，DeepSeek 独立复审、K3 终审后合入推送。
