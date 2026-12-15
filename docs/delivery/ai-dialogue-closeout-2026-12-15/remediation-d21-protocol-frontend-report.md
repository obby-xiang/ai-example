# D21 协议前端施工报告

- 身份自证：`{"agentId":"agent-369","modelAlias":"DeepSeek/deepseek-flash","usageAgentId":"agent-369","usageModel":"DeepSeek/deepseek-flash","usageTime":1797323922432}`
- 施工仓库：`<repo>`
- 方案：`remediation-d21-protocol-plan.md`（独立 K3 `DESIGN_APPROVED`）
- 范围：仅前端 `types/sse.ts`、D21 直接wire解析测试/fixture与受影响既有 wire fixture；未改后端、未实现跨页签同步/广播/迁移/共享游标/多 run，未执行 git 写操作。

## 功能逻辑变化清单

| 变化项 | 变更前 | 变更后 | 修改理由 | 保持不变的正常路径 | 直接测试证据 |
| --- | --- | --- | --- | --- | --- |
| canonical Snapshot/Delta 契约 | 仅有 `conversationId`、`version` 等字段，无 `tabId`；解析不检查 `tabId` | 类型新增 `tabId: null`；`toConversationSnapshot`/`toConversationDelta` 要求 `hasOwn(value,'tabId') && value.tabId === null`，结果显式保留 `tabId: null`；缺失或字符串/数字/对象等任何非 null 值返回 null | D21 §14 协议预留可空 tabId，且不做旧协议兼容、不得默认补 null | 合法 `tabId:null` 的 Snapshot/Delta 保持既有 conversationId/version/eventSeq/messages/pendingCards 与校验规则 | `d21-multi-tab-boundary.spec.ts` D21-TAB-003 真实 payload；`b6-batch2b-api.spec.ts` Snapshot/Delta 校验与真实 `conversationSnapshot` API 入口 |
| `/chat` `SseFrameBase` 契约 | 帧类型无统一 `tabId`、`conversationId`、`version`；`toSseFrame` 仅检查 type 白名单 | `SseFrameBase` 要求 `tabId: null`、非空字符串 `conversationId`、数值 `version`；`toSseFrame` 失败关闭拒绝缺字段、非 null tabId、非法 conversationId、字符串/非整数/非有限 version | 覆盖全部 /chat 实时帧与心跳的统一协议信封，原始 JSON 解析入口强制字段存在 | 携带完整合法字段的 start/delta/done/error/heartbeat 等帧仍按原白名单与 store 逻辑处理 | `parseSseFrame` D21 用例覆盖 start/delta/error/done/heartbeat/tool_result/confirm_request；原始 JSON 缺失/字符串/数字/对象 tabId 拒绝 |
| `/chat` version 规则 | 无 version 校验 | 正常帧 `version` 必须为正整数；唯一零版本例外是 `type='error' && unconfirmed===true && version===0`；`done+unconfirmed+version=0`、`error+unconfirmed=false/缺失+version=0`、普通帧/心跳 version=0 均拒绝 | 零版本只能表达版本与终局均未知，不能把 done 当成功或伪造正常版本 | 正数 version 的正常帧、带正版本的 error 与历史 canonical version 规则保持原行为 | `d21-multi-tab-boundary.spec.ts` 版本矩阵与 done/error 专项断言 |
| 既有 wire fixture | 既有快照/Delta 与 /chat 帧 fixture 缺新字段 | 直接 SSE/API 解析测试与受影响的 canonical/raw SSE/fixture 显式携带 `tabId:null`、`conversationId`、正整数 `version`（必要时具体值）；非 wire 解析的 store/parts 单测通过测试夹具显式注入基础字段以保持类型与行为 | 保证严格解析下现有回归仍以真实协议字段运行，不在解析器补默认值 | 原测试业务断言、请求路径、事件时序、工具/确认/终端语义保持不变 | typecheck 通过；70 个相关测试文件 898/898 通过 |

## RED / GREEN 与日志

日志目录：`<d21-frontend-log-dir>/`

- **RED**
  - `red-d21.spec.log`：先补 D21 严格协议测试后，`tests/d21-multi-tab-boundary.spec.ts` 运行 **30 tests：17 failed / 13 passed**（旧解析器放行缺失/非 null tabId 与非法 version），确认测试先红。
  - 更新过程中对既有 raw SSE 测试运行 `raw-sse-related.log`，发现旧 fixture 缺字段导致 8 项失败（aie2e-stream、b1-suspend-disconnect、b3-sse-stage-timeout、rg-sse-abort 及慢用例），随后逐项更新 fixture。
- **GREEN**
  - `typecheck-final2.log`：`npm run typecheck`（`vue-tsc --noEmit`）**EXIT 0**。
  - `related-all-final.log`：受影响/相关测试集合 **70 files / 898 tests 全部通过**；其中直接解析入口：
    - `d21-multi-tab-boundary.spec.ts` 30/30
    - `b6-batch2b-api.spec.ts` 13/13
    - `sse-parser-boundary.spec.ts` 25/25
    - `ai-reasoning-frame.spec.ts` 36/36
  - `canonical-related2.log`：canonical Snapshot/Delta 相关 **26 files / 190 tests 全部通过**。
  - `raw-sse-fixed.log`：更新原始 SSE fixture 后 aie2e-stream/b1-suspend-disconnect/b3-sse-stage-timeout/rg-sse-abort **4 files / 23 tests 全部通过**。
  - `green-d21-first.log`：D21 测试在实现后 30/30 通过（首次 GREEN 记录）。

## 修改文件

- 生产代码：
  - `frontend/src/types/sse.ts`
- 直接 wire 解析测试与 fixture：
  - `frontend/tests/d21-multi-tab-boundary.spec.ts`
  - `frontend/tests/b6-batch2b-api.spec.ts`
  - `frontend/tests/sse-parser-boundary.spec.ts`
  - `frontend/tests/ai-reasoning-frame.spec.ts`
  - `frontend/tests/ai-identity-fixture.ts`
  - 新增测试夹具：`frontend/tests/d21-wire-fixture.ts`、`frontend/tests/d21-wire-store-fixture.ts`、`frontend/tests/d21-wire-parts-fixture.ts`
- 受影响测试 fixture 更新（显式字段/类型适配）：
  `ai-approved-fixes.spec.ts`、`ai-form-unsubmitted-draft.spec.ts`、`ai-frontend-tool-serial.spec.ts`、`ai-p03-frontend-tool-cancel-window.spec.ts`、`ai-panel-batch7a.spec.ts`、`ai-panel-parts-render.spec.ts`、`ai-panel-scroll-follow.spec.ts`、`ai-panel-session-expiry.spec.ts`、`ai-replay-decided-tool-guard.spec.ts`、`ai-round-guard-bound.spec.ts`、`ai-round-start-evidence-and-tool-submit.spec.ts`、`ai-round-terminal-residue.spec.ts`、`ai-session-status-envelope.spec.ts`、`ai-start-job-sync.spec.ts`、`ai-tenant-identity-headers.spec.ts`、`ai-upload-handoff.spec.ts`、`aie2e-helpers.ts`、`aie2e-stream.spec.ts`、`b1-suspend-disconnect.spec.ts`、`b3-sse-stage-timeout.spec.ts`、`b6-batch2b-store.spec.ts`、`b6-frontend-error-routing.spec.ts`、`b6-frontend-heartbeat-fix.spec.ts`、`b6-frontend-review-fix.spec.ts`、`b6-frontend-timing-fix.spec.ts`、`export-filter-ai-panel.spec.ts`、`frontend-tool-result-terminal.spec.ts`、`gf-draft.spec.ts`、`gf-form-queue.spec.ts`、`identity-track-b.spec.ts`、`job-structured-id.spec.ts`、`limits-matrix.spec.ts`、`park-request-tool-start-order.spec.ts`、`parts-double-write.spec.ts`、`parts-reducer.spec.ts`、`publish-conflict-resultview.spec.ts`、`r166-gate-link.spec.ts`、`r166b-fixes.spec.ts`、`rg-round-panel.spec.ts`、`rg-sse-abort.spec.ts`、`session-purged-recovery.spec.ts`、`task3-identity-round-guards.spec.ts`、`tool-outcome-envelope.spec.ts`

## 边界与 NOT_RUN

- 未修改后端，未修改其他前端生产模块（`frontend/src` 仅 `types/sse.ts`）。
- 未实现跨页签同步、广播、共享游标、会话迁移或多 run 并行；未改 Web Locks 隔离。
- **NOT_RUN**：后端编译/测试；前端全量测试套件；真实浏览器 HAR 协议抓取与 D21 完整验收（后续验收项）；未提交 git（按要求不提交）。
