# 开发审查账本每日归档 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 按日期归档开发审查记录，缩减当前 JSON，同时保持完整逻辑历史、严格前缀和指纹防复用。

**Architecture:** 当前文件保存归档索引和当天记录，历史日期保存到不可变 JSON 文件。门禁从 Git index 或提交树读取归档并重建逻辑历史；迁移前提交继续使用 v3/v2，迁移及以后使用 v4。

**Tech Stack:** Node.js 内置测试、现有 `check-d6-sync` 门禁、JSON、Git worktree。

**Spec:** `AGENTS.md`；`docs/delivery/development-standards.md`；用户最新裁定“按天，不按周”；K3 审查结论 `agent-7tond5nl`。

## Global Constraints

- 只能单点运行测试，每个测试先 RED 后 GREEN，禁止整文件或批量测试。
- 生产脚本和文档只用 Read+Edit；首版账本可用 Read 连续块和 Write 完整重建，禁止脚本或正则批量修改。
- pre-commit 从 Git index 读取，CI 从 commit/parent tree 读取；禁止用工作区替代。
- 归档记录内容、顺序和 fingerprint 不变；父归档按字节不可变，索引只能追加。
- 保留主控已加入 AGENTS 的 worktree 及时清理规则。

## Review Focus

- 首次迁移：493 条父记录必须成为 494 条当前逻辑历史的严格前缀。
- 日期切换：当前文件出现两个日期必须拒绝，先归档历史日期。
- 历史兼容：无归档索引时直接 v3→v2，不得先执行 v4 单日校验。
- 防降级：任一侧有归档索引时只允许 v4，v4 命中后禁止降级。
- 数据完整性：缺失、孤儿、乱序、改写归档和重复 fingerprint 均失败关闭。

---

### Task 1: 将部分门禁实现从周粒度调整为日粒度

**Files:**
- Modify: `scripts/ci/check-d6-sync.mjs`
- Test: `scripts/ci/check-d6-sync.test.mjs`

- [x] 逐项审查停止时已有的部分 diff，把 week/ISO 周/YYYY-Www 精确改为 date/YYYY-MM-DD，不保留周归档协议。
- [x] 索引项为 `{date,path,count}`，路径为 `docs/delivery/development-standards-review-archive/YYYY-MM-DD.json`。
- [x] 日期取 `reviewedAt` 字符串前 10 位；索引严格递增，当前 reviews 只允许一个日期且晚于最后归档日期。
- [x] 逐个完成首次迁移、同日追加、跨日归档正例 RED/GREEN。
- [x] 逐个完成归档改写、fingerprint 复用、索引乱序/路径/count、缺失/孤儿、跨日未清理 RED/GREEN。
- [x] 单点验证无索引直接 v3→v2、v3/v4 共用测试排除规则、v3 混合测试文件回退、v4 命中禁降级。

### Task 2: 规范与计划

**Files:**
- Modify: `AGENTS.md`
- Modify: `docs/delivery/development-standards.md`
- Modify: `scripts/githooks/README.md`
- Modify: `scripts/README.md`
- Create: `docs/superpowers/plans/2026-12-12-standards-review-daily-archive.md`

- [x] 写明每日第一次提交前手动归档历史日期，当前文件只留当天。
- [x] 写明索引 schema、逻辑历史、归档不可变、v4/v3/v2 边界和旧脚本不能检查迁移提交。
- [x] 保留并审查 worktree 使用后及时删除与 prune、存在未合入内容不得强删的规则。

### Task 3: 首版数据迁移

**Files:**
- Create: `docs/delivery/development-standards-review-archive/YYYY-MM-DD.json`（25 个实际有记录的日期）
- Modify: `docs/delivery/development-standards-review.json`

- [x] Read 分页定位日期边界并完整读取记录块，不用脚本改写。
- [x] Write 25 个日期归档，共 493 条，记录内容、顺序和 fingerprint 不变。
- [x] Write 当前文件，写入 25 项索引，迁移时 reviews 暂为空，不添加空日期归档。
- [x] 只读核对迁移前后 493 条逐项一致，索引 count 总和为 493。

### Task 4: 集成、审查与提交

- [x] 在 current 追加一条 2026-12-12 的 v4 迁移审查记录，逻辑历史总数 494。
- [x] 对暂存区逐文件逐 hunk 审查，执行 standards、check-docs、diff check；check-docs 只允许既有 4 个历史命中。
- [ ] 独立 DeepSeek 复审后交 K3 终审；通过才中文提交、合入和推送。
- [ ] 合入后及时清理已完成的 worktree，并继续先前暂停的筛选、AiTools 和调研合入批次。
