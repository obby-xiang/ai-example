# D21 前端纯提交包归属说明

- 仓库：`<repo>`
- HEAD 基线：`25d259e1c8c0a37f3cc1e3c462f17b38c40c5cee`
- 外部包根：`<d21-frontend-pure-root>/`
- 生成产物：
  - `pure-d21-frontend.diff`（`head/frontend` → `d21-only/frontend`，51 files）
  - `pure-d21-frontend.stat`
  - `remediation-d21-protocol-frontend-report.md`（外部更新版；同内容副本另置于 `review-packages/remediation-d21-protocol-frontend-report.md`）
  - 本文件：`review-packages/remediation-d21-frontend-pure-package.md`

## 目录与基线

```
<d21-frontend-pure-root>/
├── head/frontend/             # 从仓库 HEAD 复制的前端基线（sse.ts + 全部 tests）
├── d21-only/frontend/         # 仅叠加 D21 协议与 wire fixture 的副本
├── pure-d21-frontend.diff     # head/frontend 与 d21-only/frontend 的差异
├── pure-d21-frontend.stat     # 同范围 stat
├── remediation-d21-protocol-frontend-report.md  # 外部更新版报告
└── review-packages/
    ├── remediation-d21-frontend-pure-package.md  # 本文件
    └── remediation-d21-protocol-frontend-report.md  # 报告同内容副本
```

说明：`pure-d21-frontend.diff` 的路径形式为 `a/head/frontend/...` 与 `b/d21-only/frontend/...`，按仓库相对路径审查时以 `frontend/...` 为根；当前工作区未被本打包操作修改或 git 暂存。

## 归属与范围

### 1. 生产代码 `frontend/src/types/sse.ts`

保留（D21 协议）：

- `SseFrameBase` 增加 `tabId: null`、`conversationId: string`、`version: number`；
- `hasNullTabId`、`hasValidChatEnvelope` 严格校验：`tabId` 必须自有点且为 `null`、`conversationId` 非空字符串、`version` 为有限整数，正常帧 `> 0`，唯一 `version=0` 例外为 `type='error' && unconfirmed===true`；`toSseFrame` 失败关闭；
- `ConversationSnapshot`、`ConversationDelta` 增加 `tabId: null`，`toConversationSnapshot`/`toConversationDelta` 要求 `tabId` 存在且为 `null`，返回结果显式保留 `tabId: null`；
- 不改变 record 构造、不默认补 null、不做旧协议兼容。

剔除（Track B 并行改动，不进入 D21 pure 包）：

- `CONVERSATION_MESSAGE_SCOPED_KINDS` 中新增的 `'frontend_tool_result'`；
- `CONVERSATION_NON_MESSAGE_KINDS` 中删除的 `'frontend_tool_result'`（pure 包恢复 HEAD 原位置）；
- `validNonMessagePayload` 中删除的 `frontend_tool_result` `toolCallId` 校验（pure 包恢复 HEAD 原校验）。
- 以上属于并行消息身份（Track B）的归类/校验功能变化，与 D21 `tabId/conversationId/version` 无关；`d21-only` 已按 HEAD 还原，已确认 `pure-d21-frontend.diff` 的生产 diff 不含 `frontend_tool_result`。

### 2. 测试与 fixture（仅 D21 协议与显式 wire fixture）

pure 包包含以下 D21 修改测试（47 个）与新增测试 helper（3 个）：

- 直接 D21/wire 入口：`d21-multi-tab-boundary.spec.ts`、`b6-batch2b-api.spec.ts`、`sse-parser-boundary.spec.ts`、`ai-reasoning-frame.spec.ts`、`ai-identity-fixture.ts`；
- 显式字段适配与测试 helper：`d21-wire-fixture.ts`、`d21-wire-store-fixture.ts`、`d21-wire-parts-fixture.ts`、`aie2e-helpers.ts`；
- 受影响既有 wire/canonical fixture 测试：
  `ai-approved-fixes.spec.ts`、`ai-form-unsubmitted-draft.spec.ts`、`ai-frontend-tool-serial.spec.ts`、`ai-p03-frontend-tool-cancel-window.spec.ts`、`ai-panel-batch7a.spec.ts`、`ai-panel-parts-render.spec.ts`、`ai-panel-scroll-follow.spec.ts`、`ai-panel-session-expiry.spec.ts`、`ai-replay-decided-tool-guard.spec.ts`、`ai-round-guard-bound.spec.ts`、`ai-round-start-evidence-and-tool-submit.spec.ts`、`ai-round-terminal-residue.spec.ts`、`ai-session-status-envelope.spec.ts`、`ai-start-job-sync.spec.ts`、`ai-tenant-identity-headers.spec.ts`、`ai-upload-handoff.spec.ts`、`aie2e-stream.spec.ts`、`b1-suspend-disconnect.spec.ts`、`b3-sse-stage-timeout.spec.ts`、`b6-batch2b-store.spec.ts`、`b6-frontend-error-routing.spec.ts`、`b6-frontend-heartbeat-fix.spec.ts`、`b6-frontend-review-fix.spec.ts`、`b6-frontend-timing-fix.spec.ts`、`export-filter-ai-panel.spec.ts`、`frontend-tool-result-terminal.spec.ts`、`gf-draft.spec.ts`、`gf-form-queue.spec.ts`、`job-structured-id.spec.ts`、`limits-matrix.spec.ts`、`park-request-tool-start-order.spec.ts`、`parts-double-write.spec.ts`、`parts-reducer.spec.ts`、`publish-conflict-resultview.spec.ts`、`r166-gate-link.spec.ts`、`r166b-fixes.spec.ts`、`rg-round-panel.spec.ts`、`rg-sse-abort.spec.ts`、`session-purged-recovery.spec.ts`、`task3-identity-round-guards.spec.ts`、`tool-outcome-envelope.spec.ts`。

从 pure 包剔除的并行 hunk/文件（归属非 D21）：

- `frontend/tests/aie2e-stream.spec.ts`：剔除并行新增的 `S-03（P0）：恢复重放不得立即清掉同轮 retry 通知` 测试块，仅保留 D21 原始 SSE fixture 字段补全；
- `frontend/tests/ai-panel-session-expiry.spec.ts`：剔除并行 `beforeAll` 预热 import 与末尾 `vi.waitFor` 调整，仅保留 D21 `store.handleFrame` 字段补全；
- 不属于 D21 修改或未跟踪并行文件整文件排除：
  - `frontend/tests/ai-panel-tool-text-args-20261030.spec.ts`（并行 waitFor 调整）
  - `frontend/tests/ai-tenant-duplicate-tab-identity.spec.ts`（并行身份用例）
  - `frontend/tests/task3-identity-composer-reset.spec.ts`（并行 flushPromises 调整）
  - 未跟踪并行文件：`e2e-support-ai-identity.spec.ts`、`identity-track-b.spec.ts`、`jobs-identity-headers.spec.ts`
  - 其他并行前端源码：`frontend/src/api/http.ts`、`frontend/src/stores/ai.ts`、`frontend/src/types/api.ts`、`frontend/src/utils/ai-identity.ts`

集成注意：工作区中未跟踪的 `identity-track-b.spec.ts` 曾包含直接 store fixture 的 D21 字段适配，但整个文件属于并行身份任务而非 D21 协议测试，因此未纳入本 pure 包；若其先/后于 D21 合入，需在对应任务中显式携带 `tabId:null`/`conversationId`/`version`。

## 测试 helper 默认值披露（不伪称全部 fixture 无默认）

- `frontend/tests/d21-wire-fixture.ts`、`d21-wire-store-fixture.ts`、`d21-wire-parts-fixture.ts` 与 `aie2e-helpers.ts#frame` 均为**非生产解析器、仅直接 store/parts 单测辅助，不构成旧协议兼容**。
- 这些 helper 允许直接调用 `store.handleFrame` / `applyFrameToParts` 的既有单测省略部分基础字段，并注入 `{tabId:null, conversationId:..., version:1}` 测试值；因此**不能声称全部测试 fixture 无默认值/全部显式携带字段**。
- pure 包的 `d21-only` 副本已在这些 helper 顶部补充上述标注；`aie2e-helpers.ts` 亦同步标注。
- 真实 SSE/API 解析 wire fixture（`d21-multi-tab-boundary.spec.ts`、`b6-batch2b-api.spec.ts`、`sse-parser-boundary.spec.ts`、`b1-suspend-disconnect.spec.ts`、`aie2e-stream.spec.ts`、`b3-sse-stage-timeout.spec.ts`、`rg-sse-abort.spec.ts` 的原始 JSON/SSE 载荷，以及 canonical Snapshot/Delta helper）显式携带 `tabId:null`、`conversationId`、`version`；生产解析器 `types/sse.ts` 不补默认值、失败关闭。
- 由于直接 store/parts 单测调用点数量大且本次要求“不修改当前工作区”，未将其全部改成调用侧显式字段；如后续要求“全部 fixture 无默认”，需要独立批量改造并回归，不应把本包描述为已完成该口径。

## 验证与 NOT_RUN

- 静态核对：
  - `pure-d21-frontend.stat`：51 files changed（1 个生产 `sse.ts` + 47 个修改测试/helper + 3 个新增 helper）。
  - `grep frontend_tool_result pure-d21-frontend.diff` 无命中，确认 Track B 归类/校验 hunk 已从 D21 pure 包剔除。
  - `grep S-03 pure-d21-frontend.diff` 无命中，确认 `aie2e-stream` 并行 retry 通知测试块已剔除。
  - `ai-panel-session-expiry` pure diff 仅剩 D21 `handleFrame` 字段一行。
  - `pure-d21-frontend.diff` 中 helper 文件含“非生产解析器、仅直接 store/parts 单测辅助，不构成旧协议兼容”说明。
- 外部 pure 包独立编译/typecheck/测试：**NOT_RUN**（外部目录只复制 D21 相关前端文件，不含完整应用依赖与 `node_modules`；现有工作区验证日志为 `<d21-frontend-log-dir>/` 下的 `typecheck-final2.log`、`related-all-final.log`、`canonical-related2.log`、`raw-sse-fixed.log`、`red-d21.spec.log`，不能冒充 pure 包独立复跑）。
- 后端编译/测试、真实浏览器 HAR/D21 完整验收：**NOT_RUN**（不在本打包任务范围）。
- 未执行任何 git 写操作（无 add/commit/push/checkout/reset），当前工作区未修改；仅外部目录发生复制与 Read+Edit。
