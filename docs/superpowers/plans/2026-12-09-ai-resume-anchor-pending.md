# AI Resume Anchor and Pending Card Repair Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development. Steps use checkbox syntax.

**Goal:** 修复历史宿主使用 archiveMaxSeq 跳过 post-park 内容，以及 req 标记缺失导致交互待决卡无法重建。

**Architecture:** appliedSeq 优先；缺失时使用同一宿主持久工具物化边界，无可靠边界从0重放并沿用帧/toolCallId去重，archiveMaxSeq不再冒充本端已收位置。CONFIRM/GF等交互卡以权威PENDING+kind重建，自动工具仍要求req=true，不重复执行。

**Tech Stack:** TypeScript、Pinia、Vue、Vitest。

**Spec:** K3 后端链审查P1及原post-park分析；证据 `<RUNTIME_LOG_DIR>/fix-verification-20261209/refresh-matrix-r2/`。

## Global Constraints

- 仅改前端恢复锚点/交互卡重建和直接测试，不改后端/协议。
- 自动FRONTEND工具缺req的后端补发不在本批伪称覆盖。
- 每次只运行一个具名it；禁止整文件、多测试、循环或全量。
- 只能Read+Edit，禁止IDEA格式化前端。

## Review Focus

- 历史park宿主无appliedSeq：从最后物化工具seq续收，不跳过后续正文/卡。
- 无可靠物化边界：从0重放且正文/工具不重复。
- req=false的CONFIRM/GF交互PENDING卡仍重建；迟到请求帧按id合并。
- 自动FRONTEND工具req=false仍不驱动，不重复副作用。
- appliedSeq与持久物化边界取大、recoveryGap和队列语义保持。

### Task 1: 锚点与交互待决卡

**Files:**
- Modify: `frontend/src/stores/ai.ts`
- Test: 最直接现有resume/snapshot测试文件

- [ ] 分别写post-park历史宿主、无物化边界0重放、req=false交互卡、req=false自动工具四个故障用例并单独RED。
- [ ] 最小实现物化边界优先及交互kind重建，保留现有去重和自动工具守卫。
- [ ] 各用例分别GREEN，再分别验证appliedSeq优先、持久物化取大、迟到请求帧不重复。
- [ ] `npm run build`；归档功能逻辑变化，DeepSeek独立复审、K3终审后合入并真实复测。
