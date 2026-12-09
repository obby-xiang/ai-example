# AI Stream Refresh Anchor Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 修复流式回复中本地镜像不可用时刷新导致正文前缀丢失，同时不改变正常镜像续流和工具恢复语义。

**Architecture:** 仅调整前端恢复锚点选择。已有本地已应用帧锚点时继续差量续收；没有帧锚点但保留正文时沿用现有缺口策略；既没有帧锚点又没有正文时从 `0` 全量重放。重放必须复用现有工具物化/去重保护，不新增协议或状态机。

**Tech Stack:** Vue 3、Pinia、TypeScript、Vitest。

**Spec:** `<RUNTIME_LOG_DIR>/fix-verification-20261209/stream-refresh-loss.md`

## Global Constraints

- 只修改 `frontend/src/stores/ai.ts` 与最直接相关的前端测试。
- 正常有镜像续流、已有正文但缺帧锚点的旧镜像行为保持不变。
- 无本地正文时从 `0` 重放，不得把 `archiveMaxSeq` 冒充已接收位置。
- 工具帧不得因全量重放重复执行；正文不得重复拼接。
- 每次只运行一个具名 `it/test`，禁止整文件、循环、多测试或全量测试。
- 只能 Read + Edit 精确修改，前端禁止 IDEA 格式化。

## Review Focus

- 空宿主 + `archiveMaxSeq>0`：必须请求 `lastSeq=0` 并完整重放。
- 有本地正文但无 `appliedSeq`：继续从 `archiveMaxSeq` 差量恢复并保留缺口标记。
- 有 `appliedSeq`：始终以实际已应用序号续收。
- 全量重放含工具帧：沿用现有物化/已决工具守卫，不重复产生副作用。
- 归档真实裁剪后的绝对完整性：本次不扩展存储或协议，按现有缺口机制披露。

---

### Task 1: 无镜像恢复锚点

**Files:**
- Modify: `frontend/src/stores/ai.ts`
- Test: `frontend/tests/r2-midstream-refresh.spec.ts` 或施工者确认的最小现有恢复测试文件。

**Interfaces:**
- Consumes: `appliedSeqOfRun(...)`、`hasProgressMessage(host)`、`current.archiveMaxSeq`、现有 `reattachActive/resumeSnapshotStream`。
- Produces: 无新对外接口。

- [ ] **Step 1: 写空宿主无镜像恢复用例**

构造 `archiveMaxSeq>0`、没有 `appliedSeq`、没有本轮助手宿主或宿主无任何正文/工具进度，断言重连使用 `lastSeq=0`，并以现有服务端差量桩验证正文从头恢复且不重复。

- [ ] **Step 2: 单独运行并确认 RED**

Run: `npm test -- <测试文件> -t "<新用例完整名称>"`
Expected: 因实际使用 `archiveMaxSeq` 而 FAIL。

- [ ] **Step 3: 最小修复两处恢复锚点**

`restoreInFlightRound` 与挂起快照恢复统一遵循：有 `appliedSeq` 用实际序号；无 `appliedSeq` 但有本地进度才用 `archiveMaxSeq`；无本地进度用 `0`。复用现有重放工具守卫，不增加工具特判。

- [ ] **Step 4: 单独运行新用例确认 GREEN**

Run: 同一具名用例。
Expected: PASS，正文完整且不重复。

- [ ] **Step 5: 分别运行相邻保护用例**

分别选择一个“有 `appliedSeq` 差量续收”和一个“重放工具不重复执行/物化守卫”的既有具名用例，每次单独运行。不得一次运行多个测试。

- [ ] **Step 6: 构建、双审与交付**

Run: `npm run build`。
Expected: PASS。归档日志、功能逻辑变化清单和 NOT_RUN；独立 DeepSeek 复审后由 K3.1 Pro 终审，合入主分支后再次构建并提交推送。
