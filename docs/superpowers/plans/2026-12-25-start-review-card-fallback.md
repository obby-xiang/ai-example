# 内部工具卡与表单自由文本修正 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 消除“其他操作”通用卡和导出/导入表单卡上的自由文本 message，同时保留专用卡、业务事实、模型输入、异常呈现和既有业务复制内容。

**Architecture:** AiPanel 的可见块投影过滤 `start_review` 与未登记通用工具，但显式保留既有专用 form；复制使用独立资格谓词，不复用新显示过滤。两个专用表单删除 finalFactMessage 展示接口，后端与工具结果数据不变。

**Tech Stack:** Vue 3、TypeScript、vue-i18n、Pinia、Vitest、Vue Test Utils。

**Spec:** `docs/superpowers/specs/2026-12-25-start-review-card-fallback-design.md`

## Global Constraints

- 只改前端展示层、复制资格适配、文案、测试和本设计/计划；不改后端及业务状态。
- 测试先行，先取得旧生产代码上的预期 RED，再写最小生产修改取得 GREEN。
- 过滤仅限可见块；不得删除 ToolPart、改写结果、吞掉轮次错误卡或改变业务复制内容。
- 不新增依赖，不使用 CU，不读取 model.env；测试由 DeepSeek 执行。

## Review Focus

- start_review 非成功状态：全部不得生成普通工具卡，由 Task 1 状态矩阵锁定。
- 未登记通用 CONFIRM/HITL：不得显示“其他操作”或空白标题；ToolPart 与消息 errorCard 保留。
- 专用 `start_precheck / ImportPrepareCard` 没有通用标题：仍须显示，不得豁免所有 CONFIRM。
- 复制资格与显示资格解耦：start_export/start_precheck 的 finalFact 复制在有/无后续 AI 正文时均与原规则一致。
- 模型输入与历史：result/responseData 不变，final-fact 不得在历史恢复后重现。

---

### Task 1: 内部工具与通用卡收口

**Files:**
- Modify: `frontend/src/components/AiPanel/AiPanel.vue`
- Modify: `frontend/src/utils/tool-summaries.ts`
- Modify: `frontend/src/locales/zh-CN.json`
- Modify: `frontend/src/locales/en-US.json`
- Test: `frontend/tests/ai-panel-parts-render.spec.ts`
- Test: `frontend/tests/tool-i18n-coverage.spec.ts`
- Test: `frontend/tests/export-filter-ai-panel.spec.ts`（start_precheck 宿主与复制对照）

**Interfaces:**
- Consumes: `ToolPart.name/status/kind2`、`cardTypeOf(part)`、`toolLabel(name)`、`toolSummary(part)`。
- Produces: `start_review` 和未登记通用工具不进入可见工具块；专用 form 保留；复制资格独立。

- [ ] **Step 1: 写失败测试**

将 start_review 状态矩阵改为所有状态均无普通工具卡，实时 running 也不得出现；保留已登记工具和 ASSIGN_REVIEWER 对照。增加未登记通用 CONFIRM 失败输入：不出现“其他操作”或空白卡，原 ToolPart 与消息 errorCard 保留。增加带有效导入准备 schema 的 start_precheck 对照：ImportPrepareCard 仍显示、结构化字段保留。将无关布局测试的合成未登记工具换成已登记工具。在 tool-i18n-coverage 断言未登记摘要为空，中英文不再有 unknown/fallback 文案。

- [ ] **Step 2: 验证 RED**

Run: `npm test -- tests/ai-panel-parts-render.spec.ts tests/tool-i18n-coverage.spec.ts tests/export-filter-ai-panel.spec.ts`（工作目录 `frontend`）。
Expected: 因 running/异常 start_review 仍显示、未知工具仍返回“其他操作”而失败；不得是语法或夹具错误。

- [ ] **Step 3: 最小生产修改**

`shouldShowToolPart` 首先排除 `start_review`；对未登记名称仅在 `cardTypeOf(part) !== 'form'` 时过滤，绝不豁免所有 CONFIRM。`toolLabel`/`toolSummary` 对未登记名称返回空字符串；删除中英文 `tool.unknown` 与 `tool.fallback`。

从原 `shouldShowToolPart` 提取保持本轮前语义的独立复制资格谓词，`messageCopyText` 改用该谓词，不复用新显示过滤。只在可见块投影过滤，不改 ToolPart、store、错误卡或其他卡类型。

- [ ] **Step 4: 验证 GREEN**

重跑 Step 2；随后运行相关 AiPanel/工具文案测试。Expected: 无失败/错误，start_precheck 与异常对照符合设计。

### Task 2: 专用表单移除自由文本 message

**Files:**
- Modify: `frontend/src/components/AiPanel/AiPanel.vue`
- Modify: `frontend/src/components/export/ExportFilterLaunchDialog.vue`
- Modify: `frontend/src/components/AiPanel/ImportPrepareCard.vue`
- Modify: `frontend/src/utils/parts.ts`（仅删除失去卡面消费者的 `shouldShowStartLaunchFinalFact`）
- Test: `frontend/tests/ai-panel-parts-render.spec.ts`
- Test: `frontend/tests/export-filter-ai-panel.spec.ts`
- Test: `frontend/tests/export-filter-launch-dialog.spec.ts`
- Test: `frontend/tests/import-prepare-card.spec.ts`
- Test: `frontend/tests/ai-copy-evidence-boundary.spec.ts`
- Docs: `docs/test-cases/ai-conversation-create-task.md`（登记本批 start_review 内部意图与 start_export/start_precheck 自由文本两类验收用例）

**Interfaces:**
- Consumes: 现有 `part.result`、结构化 finalFact/target、只读表单 props。
- Produces: 两个组件不再接受 `finalFactMessage`；模型结果、历史和业务复制贡献不变。

- [ ] **Step 1: 写失败测试**

将导出/导入成功只读卡的 final-fact 可见断言改为不存在，覆盖工具前后有/无 AI 正文和历史路径；断言结构化字段与 part.result 保留。增加 AiPanel 层 start_precheck 成功只读及历史恢复的精确剪贴板断言：卡面无 finalFact，复制仍按原规则在无后续 AI 正文时追加一次、有后续 AI 正文时跳过；保留 start_export 对照。ai-copy-evidence-boundary 只移除卡面显示条件 import/断言，保留同用例复制断言。同步在 `docs/test-cases/ai-conversation-create-task.md` 登记本批两类验收用例（`start_review` 内部意图与 `start_export`/`start_precheck` 自由文本；实际证据为 Vitest，真实浏览器/真实模型标 `NOT_RUN`），不改旧测试文档。

- [ ] **Step 2: 验证 RED**

Run: `npm test -- tests/ai-panel-parts-render.spec.ts tests/export-filter-ai-panel.spec.ts tests/export-filter-launch-dialog.spec.ts tests/import-prepare-card.spec.ts tests/ai-copy-evidence-boundary.spec.ts`。
Expected: 旧实现仍渲染 final-fact 而失败；复制与数据保留断言不得失败。

- [ ] **Step 3: 最小生产修改**

删除 AiPanel 的两个 final-fact-message 传参及私有读取函数；删除两个组件的文本区、prop、默认值和派生计算；删除 `shouldShowStartLaunchFinalFact`、失效 import、仅服务卡面显示的 memo 依赖与过时注释。保留 `startLaunchResultMessage`、`followingAiSummaryText` 和复制链，不改后端 message。

- [ ] **Step 4: 验证 GREEN 与构建**

重跑 Step 2，并运行前端相关测试、`npm run typecheck`、`npm run build`。Expected: 无失败/错误，类型检查与构建成功；既有失败逐项披露。

- [ ] **Step 5: 审查与交付**

DeepSeek 完成七域自检和功能逻辑变化清单；独立 DeepSeek 审查通过后，由新的 K3.1 Pro 短实例终审。全部通过后追加 standards 记录，在 main 提交并推送，再由 DeepSeek 做批准范围回归。
