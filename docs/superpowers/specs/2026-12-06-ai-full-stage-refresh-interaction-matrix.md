# AI 全阶段刷新交互矩阵（2026-12-06）

> 状态：**设计矩阵 / 只读分析**（本版按 K3 审查修正事实、计数与裁决）。除文末“当前交付与边界”列出的主线提交外，本文不把候选/未取证项写成已修复或已通过。
> 审查口径：本文出现的“K3 裁决 / 确定修改 / 已定”均为 K3 审查建议，不是用户裁定；最终以用户确认与现行规格为准。规格不明或文档冲突时停止并询问用户，不得自行选择解释继续施工。
> 代码事实快照：主仓当前工作树（HEAD `b7e0e670` 叠加工作树中已存在的并行改动）；以下交付提交是**主线交付登记**，可能晚于该快照，二者不是同一时点，矩阵事实/行号不因交付基线自动更新。
> 当前主线交付基线（只记录，不并入矩阵结论）：选择卡 `86e4295c`、规范 `a661d358`、第二批 `bb242c76`（仅提交主题登记，不代表第 2 批轨道全部条目完成或验收）、表头只读 `f50f439a`。并行 worktree 与真实回归边界见文末第 6 节。
> 标注口径：**【事实】** = 当前代码可直接读到；**【推断】** = 由代码路径推导、尚未用真实浏览器/接口复现；**【需现场证据】** = 必须抓同一 session/run 的 DOM、网络、store 与后端日志才能定性。

## 0. 验收前提（K3 审查建议，非用户裁定）

> 以下五条是 K3 审查给出的验收建议，作为待用户确认的前提；K3 只给建议，不改写用户裁决。

1. 减少心智负担不能流于形式：**必须全阶段覆盖刷新**，不能只修已复现的单点。
2. 能安全静默重试/恢复的，一律静默；自动恢复期间不先弹错误/提示。
3. 需要用户输入的，**复用业务卡**（确认卡/表单卡/筛选卡），不新增“恢复面板”类新交互。
4. 只有**恢复耗尽**或**确定失败**，才给**一条可行动提示**；同义提示不得叠加。
5. **主操作成功不能被附加探针反判失败**：导航/保存/作业启动一旦真实成立，页面探针、详情加载、进度同步失败只能影响附加信息，不能把成功改判成失败。

## 1. 判定口径与证据面

### 1.1 刷新类型

- **刷新一次**：同一 session 的一次整页重载；`loadHistory → /runs/current → 可能 probe/reattach`。
- **刷新两次**：在第一次恢复尚未收口（或刚收口）时再次重载；用于验证恢复预算、提示重建、多卡串行与镜像二次写盘。
- **关键帧前/后**：阶段内有明确协议帧时，分别在“帧到达前”和“帧已应用后”刷新；无帧的稳态阶段（如待决卡停留）以“请求发出前/后”或“决策提交前/后”作为时点。

### 1.2 统一验收面（每格都必须回答）

- **DOM**：消息数/气泡数、卡片数与身份、思考卡数、横幅/通知条/错误卡/Toast 数、按钮可用性。
- **草稿**：表单 `form-draft`（sessionStorage，按 toolCallId）、筛选 `part.exportFilterDraft`、页面选择集、输入框草稿。
- **历史**：`/history` 末条 ASSISTANT 的 `outcome/errorCode/stopped/truncated/unconfirmed/transcriptDegraded/entryId/segments`。
- **副作用**：是否重复执行前端工具、是否重复提交确认、是否重复创建作业/任务、是否重复导航。
- **输入状态**：`canSend`、`businessWriteBlocked`、`suspended`、`placeholderUnavailable/placeholderSuspended`。
- **禁止项**：恢复前提示、错误卡与通知条同义叠加、重复气泡、重复工具卡、把成功说成失败、把未知说成成功。

### 1.3 网络与日志证据名（同一 session/run）

- 网络：`POST /api/ai/chat`；`GET /api/ai/history/{sessionId}`；`GET /api/ai/runs/current?sessionId=`；`GET /api/ai/events/{runId}`（`?lastSeq=` / `?probe=1`）；`POST /api/ai/confirm`；`POST /api/ai/frontend-tool-result`；`POST /api/ai/cancel`；`POST /api/ai/session`；`DELETE /api/ai/session/{sessionId}`。
- 后端日志：`turn_accepted` / `turn_start`（含 `resumeReason`）/ `approval_park` / `turn_parked` / `resume ... resumed=true` / `reattach ... status lastSeq replayedFrames` / `sse_detach` / `turn_end` / `turn judged terminal` / `transcript park entry` / `terminal transcript rejected` / `terminal transcript recovery stage failed` / `generation change`。
- 前端 store 快照：`messages` 段结构、`activeRunId/activeStreamRunId/activeStreamParked`、`runSeq`、`loading/suspended/restoringRecovery`、`manualRecovery`、`autoRecoveryUsed`、`currentError/historyError`、`lastRoundOutcome`、`followupReady`、末条消息的 `interrupted/unconfirmed/transcriptDegraded/stopped/code/recoveryGap`。

## 2. 阶段矩阵

> 说明：这不是全笛卡尔积；每行是一个**可达子态**。同一阶段内的“其他操作”（停止/拒绝/取消/重试）在最后一列说明其可达性与是否进入本行。

### S0 首帧前

可达子态：S0a 请求已发出、未收到 `start`；S0b 已 `start`、快照未建（preparing/202）；S0c SSE 已建立但零帧（首帧超时）；S0d 首帧前用户停止。

| 子态与时点 | 刷新一次 | 刷新两次 | 网络/日志证据 | 标注 |
| --- | --- | --- | --- | --- |
| S0a 请求在途/无 run（关键帧 `start` 前） | **事实（K3 修正）**：首屏 `loadHistory` 每次都会调用 `restoreManualRecovery`（`stores/ai.ts:6326`、`:6340`）；空助手被 `sealLeftoverInFlight` 标成 `interrupted`（`:7724`）且当前无连接、无终态时，`settleInterruptedRecovery` 会**立即发布恢复条**（`:8435`）。因此**第一次刷新就会出恢复条**；“继续”被恢复条隐藏，而不是第二次刷新才出现该分支。空消息容器始终渲染（`AiPanel.vue:325`）。**预期**：用户消息保留；恢复条作为真实未知的唯一出口只出现一条，不同时出现“继续”；不得再叠加错误卡。 | 第二次刷新仍按 `interrupted` 标记重建恢复条；是否重复/更新取决于同 scope/reason 去重，需现场证据。 | 无 `/chat` 成功响应或仅有 `POST /chat` 未回包；`runs/current` `found=false`；无 `turn_accepted`。 | **【事实】**（K3 修正）；二次刷新去重 **【需现场证据】**。 |
| S0b preparing（`start` 后、快照未建） | **事实（K3 修正）**：`GET /events/{runId}?probe=1` 返回 202/preparing → `notePreparingState`（`stores/ai.ts:5508-5519`）静默置 `loading`；自动恢复 `preparing` 2 次 ×400ms（`:900-905`），耗尽才 `notePreparingExhausted` 发布一条 `load` 条（`:5543-5555`）。`/runs/current` 的空态与就绪态均返回 200，不是 202 来源。**预期**：仅工作呼吸/禁用输入，无文案；耗尽后一条。preparing 已有 `start`，文案不得写“暂未开始处理”。 | 刷新后重新开始一轮有界恢复；恢复预算不跨刷新持久化（M4：K3 建议，待用户确认），验收约束为本链耗尽前无提示、同屏一条，不把刷新后的再次提示一概判错。 | `GET /events/{runId}?probe=1` 202 `preparing=true`；`/runs/current` 200；无 `turn_parked`。 | **【事实】**（K3 修正）；耗全文案 **【确定修改】**；预算不持久化 **【M4：K3 建议，待用户确认】**。 |
| S0c 零帧首帧超时 | **事实**：`onClose` `timeoutStage='first-frame'` 且 `sawAnyFrame=false` → 自动恢复 `first-frame`（`stores/ai.ts:9398-9404`），耗尽 `publishInterruptedRecovery('first-frame')`（`:9318-9334`）。**预期**：恢复期间仅恢复三点；耗尽一条“对话未能继续 / 连接超时：尚未收到本轮处理进度，请重试核对。”。零帧不能证明后端“没有开始处理”，文案不得越过证据。**禁止**：提前提示、错误卡。 | 第二次刷新若消息已 `interrupted`，`restoreManualRecovery` 可能重新发布提示（即使正在重接）；需与 M3 一起验证。 | `/events/{runId}` 建立后无帧；日志 `sse_detach` 无 `turn_*` 帧。 | **【事实】+【需现场证据】**（M3）；文案 **【确定修改】**。 |
| S0d 首帧前停止 | **事实（K3 修正）**：`stop()` 本地同步 `cancelled`，保留 transport 等 `start` 补 cancel，并写 `clientRequestStopped`（`stores/ai.ts:12858-12960`）。文档原先引用的 `cancelStoppedClientRequest + sealLeftoverInFlight` 分支要求 `commitHistory === undefined`（`:7126`）；真实首屏 `loadHistory` 会传入 `commitHistory`（`:6326`、`:6891`），因此**不会走该分支**，而是在后续停止检查处提交历史并返回（`:7199`）。不能据此声称刷新一定补发取消。**预期**：保持停止态、不复活、不提示恢复失败；输入可用。 | 两次刷新仍保持停止；首次按 `clientRequestId` 取消失败后，刷新是否再次补发取消需单独现场核查，静态路径不支持确定性描述。 | `POST /cancel`（或 `clientRequestId` 取消）；日志 `turn judged terminal` / `turn_end cancelled`。 | **【事实】**（K3 修正）；二次补取消 **【需现场证据】**。 |

### S1 思考 / 正文 / 工具中

可达子态：S1a reasoning 流式；S1b 正文流式；S1c 后端工具执行中（含 `suspended` 后 BACKEND 工具）；S1d 自动前端工具请求已发、回灌未回。

| 子态与时点 | 刷新一次 | 刷新两次 | 网络/日志证据 | 标注 |
| --- | --- | --- | --- | --- |
| S1a reasoning 中（关键帧 `delta` 前后） | **事实**：镜像锚点 + 历史合并；`restoreInFlightRound`/`resumeSnapshotStream` 重开末尾段（`utils/parts.ts:188-200`；C-185 #12）；卡路径另有持久物化锚点钳制（`stores/ai.ts:8958-8967`，工作树改动）。**预期**：一张思考卡，前缀+续写，`seg/seq/startedAt` 不变；输入禁用（`restoringRecovery`/`loading`）。**禁止**：第二张思考卡、重复气泡、恢复提示。 | 两次刷新：第一次已写入镜像的思考前缀与续写；第二次不应新增段。若第二次发生在第一次续收未收口时，按 M4/M3 验证。 | `/events/{runId}?lastSeq=`；日志 `reattach ... status=RUNNING lastSeq=... replayedFrames=...`；`transcript` 行。 | **【事实】**；二次刷新多段风险 **【需现场证据】**。 |
| S1b 正文中（`delta` 前后） | **事实**：`openStreamPart` 只续写末尾同 kind 流式段（`parts.ts:55-79`）。**预期**：一张正文气泡，文本连续；输入禁用。**禁止**：重复正文气泡/错误卡。 | 同 S1a；第二次刷新不得把已收正文拆成两段。 | 同上；`/history` 末条 ASSISTANT 文本前缀。 | **【事实】**。 |
| S1c 后端工具执行中（`tool_start` 后、`tool_result` 前） | **事实**：工具段由 `tool_start` 建、`tool_result` 收口；刷新后快照 `RUNNING` → `restoreInFlightRound` 从 `appliedSeq` 续收（`stores/ai.ts:7555-7610`）。**预期**：同一 `toolCallId` 一张卡，状态从 pending→running→终态；输入禁用。**禁止**：第二张同 id 卡、把运行中显示成失败。 | 第二次刷新仍同一段；不重复执行后端工具。 | `/events` 重放 `tool_start/tool_result`；日志 `tool_call_start/end`。 | **【事实】**。 |
| S1d 自动前端工具（navigate/select/confirm_step）请求已发 | **事实（K3 修正）**：刷新快照 `pendingEntries` 带 `req=true` 的 FRONTEND 条目 → `drivePendingFrontendTools` 用 `frontend-tool journal` 判重后重驱动（`stores/ai.ts:7413-7479`）。journal 为 `completed` 时**复用已记录结局回灌，不会再次调用执行器**（`:15367`、`:15412`、`:15447`）。**预期**：只执行一次；成功静默；失败才卡片+可能通知（见清单 P2）。**禁止**：恢复提示、重复导航/重复保存。 | **已完成 journal 的正常二次刷新不应再写成“可能重复导航/保存”**；真正的不确定窗口是 `claimed`、执行完成但 journal 尚未落盘、fence 不可用。 | `frontend_tool_request` 重放；`POST /frontend-tool-result`；日志 `resume re-sent missing tool_start`。 | **【事实】**（K3 修正）；不确定窗口 **【需现场证据】**。 |

#### S1 补登可达子态（K3 补登，未闭环）

- **其他自动前端工具**：打开编辑器、下载文件、表格读工具等与 S1d 同属“请求已发/结果未回”的自动前端工具；刷新判重仍以 `frontend-tool journal` 为准。**下载“已发起但未确认落盘”必须保持未知**，不得写成保存成功；是否需要用户重试按真实未知出口处理。
- **压缩中/截断完成**：`compacting/truncated` 有独立 UI/协议状态（`AiPanel.vue:150`、`:913`），刷新恢复必须保留真实状态，不得把压缩中说成失败、把截断完成说成完整。
- **`SESSION_BUSY` 回到在途轮**：`SESSION_BUSY` 会给出通知条与“回到进行中的回答”入口（`stores/ai.ts:9677`、`AiPanel.vue:149`），不是专属顶部 Alert；刷新后按真实在途轮恢复，不重复启动。

### S2 确认 / 表单待决

可达子态：S2a CONFIRM 待决（create_task/start_export/start_publish）；S2b 生成式表单填写中；S2c 表单已提交、结局未到；S2d 同批多卡/队列表单。

| 子态与时点 | 刷新一次 | 刷新两次 | 网络/日志证据 | 标注 |
| --- | --- | --- | --- | --- |
| S2a CONFIRM 待决（`confirm_request` 前后） | **事实**：`runs/current` `pendingEntries` → `rebuildPendingCard` 按 `toolCallId` 重建（`:7347-7355`、`:8673-8761`），`resumeSnapshotStream` 以 `awaitingInput` 建 park 连接；`suspended` 锁输入（`AiPanel.vue:2277`、placeholder `:2414`）。**预期**：同一张卡、同一身份；不重复；不自动批准。**禁止**：恢复提示、错误卡、重复卡。 | 第二次刷新仍重建第一张；`restoredPendingQueue` 仅内存，第二次会重新按快照第一张重建；多卡串行需验证（M14）。 | `/runs/current` `entryStatus=PENDING, req=true`；`/events?lastSeq` 重放 `suspended/confirm_request`；日志 `approval_park/turn_parked`。 | **【事实】**；多卡二次刷新 **【需现场证据】**。 |
| S2b 表单填写中（`frontend_tool_request` 后） | **事实**：表单草稿在 sessionStorage（`utils/form-draft.ts`，250ms 合并，提交/取消/终态清）；`presentGenerativeForm` 用 `loadFormDraft` 回填（`stores/ai.ts:10912-10932`）。**预期**：同一张表单、字段值恢复；输入禁用；提交/取消可用。**禁止**：错误卡/恢复条/重新发起第二张表单。 | 第二次刷新仍读同一草稿；若第一次已提交，草稿已清，第二次应按 S2c。 | `/runs/current` 该 FRONTEND 条目 `PENDING/req`；`frontend_tool_request` 重放；`form-draft` 键存在。 | **【事实】**。 |
| S2c 表单已提交、结局未到（`submittedValues` 已落段） | **事实**：提交成功写 `submittedValues` 并清草稿（`:12174-12190`）；`rebuildPendingCard` 有 submitted 证据时保持只读（`:8694-8706`）；`isFormAwaitingOutcome` 渲染“已提交、结果待确认”。**预期**：只读卡、不复活提交按钮、不重复 POST；输入仍锁（suspended）。**禁止**：把“已提交”说成失败/取消；重复提交。 | 第二次刷新仍只读；若结局帧已到则转终态。 | `/runs/current` 可能仍 `PENDING`；`/history` 可能尚无终态；`POST /frontend-tool-result` 已 200/409。 | **【事实】**；快照 entryStatus 与本地 submitted 的竞态 **【需现场证据】**。 |
| S2d 同批多卡/队列表单 | **事实**：只重建第一张，其余进 `restoredPendingQueue`；表单 `queuedForms` 只内存（`:10917-10919`），草稿按 toolCallId 存。**预期**：逐张呈现、决完补下一张。**禁止**：一次画多张、跳过第一张。 | 两次刷新各自从快照第一张开始；已决但未补的队列是否丢失 **【需现场证据】**。 | `pendingEntries` 的 `batchIndex`；`advanceRestoredDecision/revealNextRestoredPendingCard` 日志面（前端无日志）。 | **【推断】+【需现场证据】**。 |

#### S2 补登可达子态（K3 补登，未闭环）

- **S2e 上传交接（不纳入本批）**：`ui_request_upload` 与生成式表单、表格预览同属可重建待人卡；后续另行覆盖“等待选文件”“上传已发未回”“上传完成但回灌未回”“页面区域已丢失/交接失效（missing/stale）”。刷新按交接卡恢复，用户可继续或放弃；**上传已发未回不能写成保存成功**，需保持未知/失效出口。重建入口见 `stores/ai.ts:4707`、`:8829`（`UI_HANDOFF_TOOLS` / `needsSheetPreview`）。
- **S2f 表格写预览**：预览计划有镜像 `previewPlans` 与 `mirrorPreviewPlanFor` 恢复链（`stores/ai.ts:2501`）：**有计划证据时按镜像恢复**；只有无法恢复时才落“预览已失效”并提供放弃入口，不得把旧 plan 当可应用。应用/取消在途时刷新按真实未知处理，不重复写单元格。二次刷新细节仍 **【需现场证据】**，不能写成“刷新必丢”。
- AI inline 筛选草稿已由 `part.exportFilterDraft` 走镜像；人工筛选弹窗草稿见 M7，不在本表内重复。

### S3 配置保存与未保存

可达子态：S3a 默认/候选预选（未初始化）；S3b 用户改选、防抖未落库；S3c `selectDefs` 保存中；S3d 保存成功/失败。

| 子态与时点 | 刷新一次 | 刷新两次 | 网络/日志证据 | 标注 |
| --- | --- | --- | --- | --- |
| S3a 默认/候选预选（未初始化） | **事实**：恢复只读 `task.items`；空条目时按 `create_task` 候选，否则全选（`ExportWizardView.vue:697-760`，工作树改动）；默认不写库。**预期**：候选精确预选或全选；`selectionInitialized=false`。**禁止**：把默认当已保存、写库。 | 第二次刷新仍按同一权威顺序；候选来源若来自 AI 会话镜像/历史，需确认晚到后收敛（watch `ai.messages`）。 | `GET /tasks/{id}` items；无 `selectDefs` 请求。 | **【事实】**；晚到候选收敛 **【推断】**。 |
| S3b 用户改选、防抖未落库（`scheduleSelectionSave` 500ms 前） | **事实**：`selectedDefs` 只在组件 ref 与内存 workspace；无镜像/草稿持久化（`ExportWizardView.vue:230`、`stores/workspace.ts`）。刷新后按 `task.items` 恢复，**未保存编辑丢失且无提示**。**K3 建议（M5，待用户确认）**：恢复到原选择控件；显式空集必须保留；复用 #1 已持久化选择与清单 P8 的 pending 选择镜像（字段/写入/清理见 M5），未保存编辑不得覆盖服务端已确认选择。当前未闭环。**禁止**：静默丢失后还显示“已选 N”。 | 两次刷新同样丢失；无网络证据（没有请求）。 | 无 `selectDefs`；`GET /tasks/{id}` 旧 items。 | **【事实】+【确定修改】**（M5）；防抖窗口 **【需现场证据】**。 |
| S3c `selectDefs` 保存中 | **事实**：串行链 + 写前代次复检；刷新会中断请求；服务端可能已写入。**预期（M5/P8）**：刷新后先按任务详情对账；已写入则用新值；请求未确认/未写入时由 pending 选择镜像恢复本地编辑，不能静默回旧值；只有已保存快照优先于页面瞬时编辑，不提示失败/成功（成功与否由对账定）。**禁止**：把未知说成保存成功；用附加探针反判保存失败。 | 第二次刷新仍按上述口径：已确认写入则以服务端为准，未确认则恢复本地 pending 草稿；无恢复提示。 | `POST /tasks/{id}/select-defs`；`GET /tasks/{id}`；日志（业务侧）。 | **【事实】**；请求中断结局 **【需现场证据】**。 |
| S3d 保存失败 | **事实**：`persistSelectionSnapshot` `ElMessage.error(displayReason)`，本地编辑保留（`:520-530`）；刷新当前会回到旧值（未持久化）。**预期（M5/P8）**：真实失败提示一条；刷新应经 pending 选择镜像恢复**未保存草稿**；只有已保存快照或在途请求对账才以服务端为准，**不能用旧快照覆盖失败后的本地草稿**。**禁止**：静默吞错、把失败后的草稿当成未发生。 | 两次刷新应恢复失败时的本地草稿（显式空集保留）；当前未闭环，现状仍回到旧值。 | `POST /select-defs` 非 2xx；`GET /tasks/{id}`。 | **【事实：当前会丢】+【确定修改 M5/P8】**。 |

### S4 筛选编辑 / 提交

可达子态：S4a AI inline 筛选卡编辑未提交；S4b 人工筛选弹窗编辑未提交；S4c 提交在途；S4d 启动成功（作业已建）；S4e 启动失败/取消。

| 子态与时点 | 刷新一次 | 刷新两次 | 网络/日志证据 | 标注 |
| --- | --- | --- | --- | --- |
| S4a AI inline 草稿（`part.exportFilterDraft`） | **事实**：编辑写 part；镜像序列化整段；刷新对账需合并该字段（`stores/ai.ts:3967-3981`）；工作树另有“待决卡草稿不被覆盖快路径跳过”的守卫（`:4390-4402`）。**预期**：刷新后字段值恢复；pending args 不被改写；输入随卡锁定。**禁止**：用未提交编辑改写服务端 args；恢复提示。 | 第二次刷新仍恢复；若已提交则按 S4d。 | `ai-mirror` 中 part 含 `exportFilterDraft`；`/history` segments 不含草稿（历史无此字段）。 | **【事实】**（工作树改动，合入状态见第 6 节）；生产镜像形状 **【需现场证据】**。 |
| S4b 人工筛选弹窗草稿（非 inline） | **事实**：`ExportFilterLaunchDialog` 非 inline 只在本地 `draft`，`ExportWizardView.vue:121-127` 不监听 `update:modelValue`，无任何持久化。刷新即丢失。**K3 建议（M7，待用户确认）**：人工弹窗草稿写页签级存储，按身份、任务与 schema revision/fingerprint 隔离；明确取消或成功启动后清除；AI inline 已随 `part.exportFilterDraft` 入镜像，不重做。当前未闭环。**禁止**：静默丢失。 | 两次刷新同样丢失。 | 无（当前没有草稿写入）。 | **【事实】+【确定修改】**（M7）。 |
| S4c 提交在途（`confirm`/`launch` POST） | **事实**：AI 路径 `decide(true, input)` → `confirm` 乐观 approved；手动路径 `exportFilterApi.launch`。刷新会丢失本地 `launchOwner/gateSubmissions`。**K3 建议（M6，已合并 M14，待用户确认）**：POST 已发出但回包丢失不得立刻回到可重复提交；先做有界权威对账，仍未知只给一个“结果待确认”出口；刷新按段上的 `decision/decidedAt/submittedValues` 与权威 `entryStatus/arguments` 重建只读卡；多卡区分已决只读卡与第一张真正未决卡。**禁止**：重复创建作业；把成功说成失败；把未知说成成功。 | 第二次刷新仍取决于服务端快照/历史；按 M6 的只读/未决区分验收，不以本地 `gateSubmissions` 为唯一依据。 | `POST /confirm` 或 `POST /export/launch`；`runs/current` entryStatus/arguments；`/history` outcome。 | **【事实】+【确定修改】**（M6）；实际回包丢失与多卡中间刷新 **【需现场证据】**。 |
| S4d 启动成功（作业已建） | **事实**：手动 `onFilterLaunched` 关窗、切 EXPORT、接作业；AI `export_started` 导航成功静默（`SILENT_SUCCESS_UI_EVENTS`，`stores/ai.ts:1620-1633`），失败仅一条“作业已启动，但页面未能打开”（`:15011-15028`）。**预期**：页面/作业卡可见结果；成功不弹回执；失败提示不否定作业。 | 第二次刷新作业仍在；AI 轮已完成；无恢复提示。 | `POST /confirm` 成功、`start_export` `tool_result`；`GET /jobs`/作业 SSE；日志 `tool_call_end ok=true`。 | **【事实】**；AI 路径页面步骤跟随 **【确定修改 M8，现场证据用于验收】**。 |
| S4e 启动失败/取消 | **事实**：卡片内 `launchError`（`exportFilter.launchFailed/schemaLoadFailed`）；确认门失败回退待决 + “确认提交失败”（`:10598-10621`）；取消走真实取消。**预期**：一条真实失败/取消；卡保持可操作（可重试/取消）。**禁止**：伪装成功、恢复条。 | 第二次刷新仍按服务端 PENDING/终态重建。 | `POST /confirm` 非 2xx；`runs/current` 状态；`/history`。 | **【事实】**。 |

### S5 作业启动 / 运行

可达子态：S5a 作业已建、运行中；S5b 作业完成；S5c 作业失败/取消；S5d AI 启动成功后的页面步骤。

| 子态与时点 | 刷新一次 | 刷新两次 | 网络/日志证据 | 标注 |
| --- | --- | --- | --- | --- |
| S5a 运行中 | **事实**：作业进度由页面 `resumeJobs/watchJob` 接管；AI 轮通常已 `done`（`start_export` 成功后收尾）。刷新：AI 历史终态、无恢复提示；页面重拉任务/作业。**预期**：作业卡/进度存在；输入可用；无 AI 提示。**禁止**：把作业完成/运行说成 AI 失败。 | 两次刷新仍以页面作业通道为准。 | `GET /jobs`、作业 SSE；日志 `job_started/job_progress`。 | **【事实】**。 |
| S5b 完成 | **事实（K3 修正）**：页面 `ElMessage.success('导出完成')`（`ExportWizardView.vue:1564`）与作业卡状态同时可见；`serverRowsZero` 仅下载说明“没有符合条件的数据（0 行）”（`:1534`）。导出页只对 `PENDING/RUNNING` 进入 `beginWatchJob`（`:1023`、`:1070`），**终态作业刷新不会经 `resumeJobs` 再触发 `onFinal`**。**预期**：0 行是成功；成功提示应静默或只留页面可见状态。**禁止**：把 0 行记失败；重复成功 Toast。 | 正常二次刷新不重复成功 Toast；若要保留 Toast 疑点，只作为“在途作业经 SSE/轮询收口时 `onFinal` 恰好一次”的专项证据，不再泛化为“终态后刷新重复”。 | 作业 `COMPLETED`；`TaskFile.rowCount=0`；日志 `JOB_DONE`。 | **【事实】**（K3 修正）；`onFinal` 恰好一次 **【需现场证据】**。 |
| S5c 失败/取消 | **事实**：页面 `ElMessage.error('导出失败，请查看作业明细')` / `info('导出作业已取消')`（`:1570-1572`）与作业卡问题列表同时存在。**预期**：一条真实失败 + 可查看明细；取消是中性终态。**禁止**：AI 恢复条、把取消说成失败。 | 正常二次刷新不重复提示；终态作业不进入 `beginWatchJob`（同 S5b），不再把“终态后刷新重复 Toast”作为泛化开放问题。 | 作业 `FAILED/CANCELLED`、issues；日志 `JOB_DONE`。 | **【事实】**（K3 修正）；在途收口恰好一次 **【需现场证据】**。 |
| S5d AI 启动成功后的页面步骤 | **事实**：AI 路径成功导航只 `router.push` 同路由（no-op）；`export.syncJob` 只刷新结果/绑定（`ExportWizardView.vue:2523-2553`），不切步；`navigateExportStartedOnce` 不读任务步骤。**预期（M8）**：主操作成功不能被“页面步骤探针”反判；页面应跟随服务端 `currentStep=EXPORT` 或保持可用。**禁止**：把已启动的作业显示成仍在选择配置。 | 第二次刷新按任务详情恢复步骤（`restoreExportTaskState`），可自愈。 | `GET /tasks/{id}` `currentStep`；`start_export` 成功；日志 `tool_call_end ok=true`。 | **【事实】**；M8 **【确定修改】；现场证据仅用于验收】**。 |

#### S3–S5 补登：导入向导与在线编辑（K3 补登，未闭环；在线工作簿不纳入本批）

- **导入向导全流程**：矩阵原先基本只覆盖导出。导入侧至少还有：未保存的选择、上传在途、预检查/导入/发布三类作业、发布冲突、导入模式与步骤恢复（`ImportWizardView.vue:371`、`:962`、`:1878`、`:2126`）。这些阶段刷新时的卡/步骤/作业跟踪必须按与导出相同的“真实状态、唯一出口”口径验收；当前未逐项闭环。
- **在线表格未保存编辑（不纳入本批）**：导入 `dirtyDefs` 与导出 `gridDirty` 都是内存态，刷新即丢失（`ImportWizardView.vue:421`、`ExportWizardView.vue:1762`、`:2900`）。这是全阶段刷新必须回答的输入草稿问题，但本批不实现；**工作簿 base64 草稿候选已撤销，问题未闭环**，不得写成已解决。
- **导入作业列表失败被当成空列表**：`resumeJobs` 捕获 `listJobs` 失败后返回 `EMPTY_JOBS`（`ImportWizardView.vue:962`），会把“不知道作业状态”显示成“没有作业”，还可能允许重复启动。应按导出页 fail-closed 口径：读取失败保持未知、单个可重试入口、权威状态恢复前阻止重复建作业；当前未闭环。

### S6 终态：done / stop / reject / cancel / fail

可达子态：S6a 正常 done；S6b 用户停止（done cancelled/error cancelled）；S6c 拒绝确认；S6d 取消表单；S6e 失败（error 帧/错误卡）；S6f unconfirmed；S6g transcript-degraded；S6h archive-window。

| 子态与时点 | 刷新一次 | 刷新两次 | 网络/日志证据 | 标注 |
| --- | --- | --- | --- | --- |
| S6a 正常 done | **事实**：历史权威重建，`followupReady` 由镜像完成证据恢复（`:6345-6404`）；成功导航静默。**预期**：一条完整回答，无错误卡/恢复条；建议条只在正常完成出现。**禁止**：重复气泡、成功回执。 | 第二次刷新仍一条；建议条不重复生成。 | `/history` `outcome=DONE`；日志 `turn_end`。 | **【事实】**。 |
| S6b 停止 | **事实**：`done{cancelled}` 或 `AI_RUN_CANCELLED` → `message.stopped`、`lastRoundOutcome='cancelled'`（`:14664-14672`、`:14735-14750`）；刷新后历史 `stopped` 保留；迟到 error 不改结局（`:14706-14715`）。**预期**：显示“已停止”，不复活、不提示失败。**禁止**：把停止说成错误/恢复失败。 | 两次刷新仍停止；迟到帧不复活。 | `/cancel`、`done cancelled`；历史 `stopped`。 | **【事实】**。 |
| S6c 拒绝确认 | **事实**：段 `rejected`、决策元数据落段；无执行；刷新历史读回。**预期**：只读“已拒绝”，无作业。**禁止**：重复弹卡、恢复提示。 | 两次刷新仍拒绝。 | `POST /confirm approved=false`；`confirm_decision rejected`；历史 toolCallStates。 | **【事实】**。 |
| S6d 取消表单 | **事实**：草稿清除、段 cancelled、回灌 cancelled；刷新只读。**预期**：无草稿恢复、无死卡。**禁止**：草稿复活、重复提交。 | 两次刷新仍取消。 | `POST /frontend-tool-result cancelled`；历史。 | **【事实】**。 |
| S6e 失败 | **事实（K3 修正）**：错误码 → `buildErrorCard` 内联卡（`utils/error-card.ts:274-292`）；专属 Alert 码由 `buildErrorCard` 返回 `null`（`:63`、`:273`），**不是“无错误码”才通知条**。其余才可能落通知条（`stores/ai.ts:14782-14788`）。**预期**：一条真实错误卡/Alert，不叠加同义通知。**禁止**：恢复条与错误卡同义叠加、技术话术。 | 两次刷新错误卡按历史 `errorCode` 重建。 | `/history` `errorCode/outcome`；日志 `turn_end`。 | **【事实】**（K3 修正）。 |
| S6f unconfirmed | **事实**：先自动对账 2 次（history），pending 才 `keepUnconfirmedRecovery(true)` 发布“本轮结果未能确认/重新核对”（`:8232-8243`）；刷新 `restoreManualRecovery` 重新触发（`:8501-8504`）。**预期**：对账期间静默；耗尽一条带“重新核对”的提示；成功后清除。**禁止**：对账中提前提示、成功后残留。 | 第二次刷新可能提前/重复提示；需与时序一起验证。 | `/history` `outcome=UNCONFIRMED` / `unconfirmed=true`；日志 `terminal transcript`。 | **【事实】**；时序 **【需现场证据】**。 |
| S6g transcript-degraded | **事实（K3 修正）**：`recoverTranscriptDegradedTerminal` 一进入就调用 `publishTranscriptDegradedRecovery`（`stores/ai.ts:8412`），**不是自动对账耗尽后才发布**。因此“自动恢复中 `manualRecovery` 应为 null”被该路径直接违反。**方向（M2/S6g 确定修改）**：先静默有界对账，只有耗尽才发布一条“已保留当前内容，部分历史记录未能自动恢复”；成功后清除。**禁止**：伪装完整、叠错误卡。 | 两次刷新按消息标记重建；重复/提前提示受 M3 约束，需现场证据。 | `/history` `transcriptDegraded/historyComplete`；日志 `terminal transcript recovery stage failed`。 | **【事实】**（K3 修正）；时序 **【确定修改方向 + 需现场证据】**。 |
| S6h archive-window | **事实（K3 修正）**：只认 reattach 响应头；收到明确归档裁剪信号后**立即发布**“部分内容缺失”永久条，无按钮（`stores/ai.ts:7928-7941`、`AiPanel.vue:1727-1729`），不是“两次恢复耗尽”路径。这属于确定不可完整恢复的永久/中性事实，可以保留。**预期（M15）**：一条中性缺口说明；不伪造补全；不新增“仍可继续提问”按钮，输入继续解锁。**禁止**：无限重试、把缺口说成网络失败。 | 两次刷新仍保留（历史/消息标记）。 | `/events` 响应头截断信号；日志 `archive`。 | **【事实】**（K3 修正）；M15 **【K3 建议（待用户确认）：保留，不新增动作】**。 |

### S7 自动恢复中 / 成功 / 耗尽

| 子态与时点 | 刷新一次 | 刷新两次 | 网络/日志证据 | 标注 |
| --- | --- | --- | --- | --- |
| S7a 自动恢复中（`restoringRecovery`） | **事实**：`runPhase='recovering'`，面板显示恢复三点（`AiPanel.vue:888-903`），无文案；`businessWriteBlocked` 锁写。**但 `manualRecovery` 并非恒为 null**：`recoverTranscriptDegradedTerminal` 一进入就发布 `transcriptDegraded` 恢复条（`stores/ai.ts:8412`），`archive-window` 收到响应头也立即发布（`:7928`）。**预期**：可恢复失败（`load/first-frame/interrupted/unconfirmed`）在途静默，耗尽后按 M11 锁写并给重试/核对动作；`transcript-degraded` 应先有界对账、耗尽才发布（M2/S6g 确定修改），`archive-window` 作为确定缺口可立即发布；`transcript/archive` 按 M15 是中性缺口说明，无额外动作，**输入解锁**（M11 例外）。 | 第二次刷新：恢复预算与 `manualRecovery` 不持久，恢复链重新开始；`interrupted` 标记可能让 `restoreManualRecovery` 提前发布（M3）。 | `runs/current`/`history` 重试请求；自动恢复无独立网络名。 | **【事实】**（K3 修正）；M3/M2 时序 **【需现场证据】**。 |
| S7b 恢复成功 | **事实**：`settleInterruptedRecovery` 接回/终态才清 `manualRecovery`（`:8435-8451`）；`applySnapshotFacts` 清 `currentError`（`:7222-7228`）。**预期**：提示消失、输入恢复、同一轮继续；不追加成功提示。**禁止**：成功后残留旧条、重复“继续”。 | 第二次刷新仍干净（终态/历史权威）。 | 接回 `/events` 200；`/history` DONE；日志 `resumed=true`。 | **【事实】**。 |
| S7c 恢复耗尽 | **事实（K3 修正）**：`load`/`first-frame`/`interrupted`/`unconfirmed` 走 2 次 ×400ms 的 `onExhausted` 发布一条；`transcript-degraded` 当前是进入即发布（应改为有界后发布，M2/S6g），`archive-window` 收到响应头即发布，二者**不在这 2 次预算内**。`businessWriteBlocked=true`（transcript/archive 例外，`:5404-5407`）。**预期**：可恢复失败——一条可行动条（重试/重新核对），按原因锁写，同义提示不叠加；`transcript/archive`——中性缺口说明，无新增动作，**输入解锁**（M11/M15 例外）。**禁止**：多条、Toast+条、错误卡+条。 | 第二次刷新按消息标记重建一条；每刷新重新开始一轮有界恢复（M4：不持久化预算），验收为本链耗尽前无提示、同屏一条，不把刷新后的再次提示一概判错。 | `/history`/`runs/current` 失败响应；日志错误码。 | **【事实】**（K3 修正）；二次刷新节奏 **【M4：K3 建议（待用户确认）+ 现场证据】**。 |
| S7d 刷新打断恢复 | **事实**：刷新时 `manualRecovery`/`autoRecoveryUsed` 为内存态，不随镜像恢复；`restoreManualRecovery` 从消息标记重建部分提示。**K3 建议（M4，待用户确认）**：恢复预算**不跨刷新持久化**；用户主动刷新开启一轮新的有界静默恢复，刷新后再次提示本身不判错。验收约束为“本链耗尽前无提示、同屏只有一条”，且提交事实/输入草稿必须跨刷新保留——这与恢复预算不是同一种持久化决策。**禁止**：同一链恢复未耗尽先提示；同屏多条同义提示。 | 两次刷新用于验证“同链提前提示/重复提示”和“成功接回后旧条清除”，不是验证“刷新后绝不再提示”。 | 同 S7a/S7c。 | **【推断】+【M4：K3 建议（待用户确认）】**；同链时序 **【需现场证据】**。 |

## 3. 跨阶段缺口与裁决

> 编号仅用于本矩阵；每项给出“事实→问题→建议/待证据”。K3 已给出建议的项不再保留开放选项（最终待用户确认）；仍标【需现场证据】的只表示验收取证未完成，不表示方向未定。

### M1 首帧前无 run 的空白助手与“继续”
- 事实：`sealLeftoverInFlight` 把未收尾空助手封 `interrupted`（`:7724-7744`）；面板 `canShowContinue` 对失败/中断末条出“继续”（`AiPanel.vue:5019`）。
- 问题：可能留下无正文/无卡的空气泡 + “继续”，用户不知道发生了什么；没有“消息未发出/可重发”的明确事实。
- 裁决（K3，确定修改）：**不渲染零内容空助手**；不得伪称“未送达”。恢复原输入到现有输入框，或利用同一 `clientRequestId` 做幂等重试；**不要用会新增一条“继续”用户消息的普通继续入口处理零产出轮**。无法安全恢复时只给一条诚实、可行动提示。已有部分内容或工具副作用时仍可“继续”；只隐藏视觉空壳，不删除失败历史。

### M2 preparing 耗尽文案与可见性
- 事实（K3 修正）：preparing 来自 `GET /events/{runId}?probe=1` 的 202，**此时已有 `start`**；preparing 期间无文案；耗尽 `PREPARING_TIMEOUT` 走 `loadErrorUnknown`（`AiPanel.vue:1712-1719`）。
- 问题：文案“读取本会话状态时发生错误”与“模型正在准备”事实不符；且 preparing 已有 `start`，不能写“暂未开始处理”；零帧也不能证明后端没有开始处理。
- K3 建议（待用户确认）：**只改写耗尽文案**为“尚未收到/恢复本轮处理进度，请重试核对”一类不越过证据的表述；preparing 阶段复用现有“工作中”呼吸，**不新增 preparing 专属提示**；输入禁用与呼吸态已表达“正在工作”，不另造提示。

### M3 恢复提示早于自动接回/残留
- 事实：`loadHistory` 先 `await restoreSnapshotGuarded`，再 `restoreManualRecovery`；挂起卡路径的 `resumeSnapshotStream` 是 `void`（`:7354`），`settleInterruptedRecovery` 只看 `activeStreamRunId/activeStreamParked`（`:8435-8451`），不看 `pendingAttachRunId/restoringRecovery`。
- 问题：消息已 `interrupted` 时，第二次刷新可能在自动接回尚未完成前就发布恢复条；接回成功后没有统一的“清 interrupted 条”路径（只有 `settleInterruptedRecovery` 的调用点）。
- K3 建议（待用户确认）：发布 `interrupted` 前，把 `pendingAttachRunId`、正在接回的在途状态（含 `restoringRecovery` 中真正仍在接回的路径）纳入等待条件；**不能简单用 `restoringRecovery` 一刀切**，否则耗尽回调也会被压住。接回或权威终态收口后统一 `settle` 一次，清掉旧提示。现场证据用于验收，不作为是否修改的前提。

### M4 恢复预算/提示不跨刷新
- 事实：`autoRecoveryUsed`、`manualRecovery`、`restoringRecovery` 均为内存态；刷新重置。
- 问题：同一失败在刷新后会重新尝试 2 次并可能再次提示；用户感知为“刷新后又弹一次”。
- K3 建议（待用户确认）：**恢复预算无需跨刷新持久化**。用户主动刷新可以开启一轮新的有界静默恢复；每次刷新后重新尝试两次本身不违规。验收应约束“每条恢复链耗尽前无提示、同屏只有一条”，而不是把刷新后的再次提示一概判错。**提交事实和输入草稿必须跨刷新保留**，与恢复预算不是同一种“内存态是否持久化”的决策。

### M5 未保存的配置项选择不跨刷新
- 事实：`selectedDefs` 只在组件 ref/内存 workspace；无镜像/草稿（`ExportWizardView.vue:230`、`stores/workspace.ts`）。
- 问题：用户改选后未保存即刷新，编辑静默丢失；违反“全阶段覆盖刷新”。
- 裁决（K3，确定修改）：选择集恢复到原选择控件；显式空集必须保留；已持久化草稿选择优先于页面或工作区瞬时编辑（开发规范 §5.3）。复用 #1 的已持久化选择与清单 P8 的 pending 选择镜像，不新增恢复面板。
- 边界：#1 只保证**保存成功后** durable，不覆盖防抖窗口、请求未确认或保存失败后的本地编辑；服务端已保存快照与在途请求对账优先，但**不得用旧快照覆盖保存失败后的本地草稿**。
- pending 选择镜像（清单 P8 锚点）：只承载防抖窗口/请求未确认的本地编辑；字段 `selectedDefs`（空数组=显式空）、`selectionInitialized=true`、`taskId`；用户改选/清空后立即写，请求未确认期间保持；服务端确认保存成功后清，任务/身份切换丢弃。字段、写入与清理口径以 P8 为准，矩阵不另立存储。

### M6 确认/导出提交在途跨刷新（合并 M14）
- 事实：`gateSubmissions` 只内存；快照 `AiRunCurrentEntry` 只有 `entryStatus/req/preflight/irreversible`，不含 decision/时间；`restoreSuspendedSnapshot` 原先只重建 `PENDING`。当前确认点击已先写 `decision/decidedAt` 到段（`stores/ai.ts:10503`），且段会入镜像；但恢复时可能重新置为 pending、可操作。`rebuildPendingCard` 的提交证据不能只认 `submittedValues/gateSubmissions`，还要认段上的 `decision/decidedAt`（`:8747`）。
- 问题：POST 已受理但快照尚未转终态时刷新，卡片可能重新出现为可点击，或直接消失；重复点击依赖 409 收敛。**该问题不限于刷新**：确认或 launch 请求已发出后，网络失败同样不能立刻回到可重复提交的“失败”态。
- 裁决（K3，确定修改，合并 M14）：POST 已发出但回包丢失时，先做有界权威对账；仍未知只给一个“结果待确认”出口。刷新按段上的 `decision/decidedAt/submittedValues` 与权威 `entryStatus/arguments` 重建“已提交/结果待确认”只读卡；服务端快照不要求新增字段。多卡恢复必须区分“已决只读卡”和“第一张真正未决卡”，不能简单把已决证据过滤掉。若实测有缺口，修现有段恢复链，不另建第二套快照。回包丢失与多卡中间刷新 **【需现场证据】**。

### M7 人工筛选弹窗草稿不跨刷新
- 事实：非 inline 弹窗只持有本地 `draft`；`ExportWizardView` 不监听 `update:modelValue`（`:121-127`）。
- 问题：未提交筛选值刷新即丢失，与 #6 的 AI 卡体验不一致。
- 裁决（K3，确定修改）：人工弹窗草稿写页签级存储，按身份、任务和 schema revision/fingerprint 隔离；明确取消或成功启动后清除。AI inline 已随 `part.exportFilterDraft` 入镜像，不重做；无 AI 卡时按同一页签级草稿恢复，不新增恢复面板。

### M8 AI 启动成功后页面步骤可能不跟随
- 事实：`navigateExportStartedOnce` 只 `router.push` 同路由；`export.syncJob` 不切步（`:2523-2553`）。
- 问题：AI 批准 `start_export` 后，作业已启动，但页面可能仍停在“选择配置”；刷新才按 `currentStep` 自愈。
- 裁决（K3，确定修改）：作业已创建后，`export.syncJob` 等按权威任务/作业详情同步页面步骤和跟踪；字段不匹配时不得静默 `return`，也不得说作业启动失败。页面探针/详情加载失败只影响附加信息，不反判主操作。现场证据用于验收。

### M9 成功 Toast 与页面状态重复
- 事实：`exportDone`/`taskCreated`/`savedToServer`/`jobStarted` 成功 Toast 与卡片/页面状态同时可见（`ExportWizardView.vue:1564`、`:2924`、`:2295`；`jobStarted` 在 `ImportWizardView.vue:1909`，不是 `ExportWizardView.vue:1490`）。导出页只对 `PENDING/RUNNING` 作业进入 `beginWatchJob`，终态作业刷新不会经 `resumeJobs` 再触发 `onFinal`。
- 问题：无行动价值的成功提示；违反规范 §5.1 静默默认。
- 裁决（K3，确定修改）：导出完成、任务创建、保存成功、作业启动且页面已可见时静默 Toast；下载等视口外结果可保留一条。**不再把“终态后普通刷新重复 Toast”列为泛化疑点**；若要保留，只作为在途作业经 SSE/轮询收口时 `onFinal` 恰好一次的专项证据。

### M10 前端工具失败“卡片 + 通知条”双份
- 事实：`availability=degraded/unavailable` 且 `userTextCode` 时，既写段 `result` 又 `setNotice('ai.panel.toolResult.*')`（`:15585-15590`）。
- 问题：同一失败出现两处；通知条还会压过卡片的可操作上下文。
- 裁决（K3，确定修改）：有工具卡时只留卡（含原因/下一步）；**无卡或卡无法承载时保留一条通知**，不得把真实失败静默掉。表单提交中已主动抑制通知的路径保持一致，但不对所有路径一刀切；仅“卡片不可见/视口外”才用通知条。

### M11 恢复期输入/按钮锁的粒度
- 事实：`businessWriteBlocked = restoringRecovery || manualRecovery(除 transcript/archive)`（`:5404-5407`）；卡片按钮、表单、确认均读它。
- 问题：transcript/archive 不锁写（合理），但 `load`/`interrupted` 条期间所有业务卡禁用；是否所有阶段都该锁曾待确认。K3 建议（待用户确认）：维持禁写，不按卡开放。
- K3 建议（待用户确认）：**维持恢复期禁写**。权威快照未稳定前，所有业务写入都可能作用于过期卡，不能只锁发送；transcript/archive 继续例外解锁。不采用“恢复中开放其他业务卡”的候选。

### M12 “继续”与错误卡/恢复条的互斥边界
- 事实：普通消息 `canShowContinue = !recoveryErrorVisible && isFailedLastAssistant(...)`（`AiPanel.vue:5018`）；quota 错误卡自己的“继续”只检查失败末条，没有检查恢复条（`AiPanel.vue:2019`）。
- 问题：恢复条与配额卡动作可能同屏；后者即使被禁用，也仍是重复可见动作。非 quota 错误卡 + “继续”也可能同时出现。
- 裁决（K3，确定修改；静态可确认，不必等复现）：统一优先级为“恢复条/权威核对 > 错误卡主动作 > 消息继续”；三个入口共用同一条件谓词。修复后按恢复条 × 通用错误卡 × 配额卡 × 部分正文的可见性矩阵验收。

### M13 0 行成功提示
- 事实：`ExportJobRunner` 空结果仍写表头并 `COMPLETED`（`ExportJobRunner.java:215-270`）；页面只在下载说明用“没有符合条件的数据（0 行）”（`:1534`）。
- 问题：无失败提示（正确）；需确认下载说明不被误读为失败。
- K3 建议（待用户确认）：**保留**。0 行是 `COMPLETED`，不新增提示、不改文案；只验证没有失败色/失败词。

### M14 多卡批次的二次刷新
- 事实：`restoredPendingQueue` 只内存；第二次刷新重新从快照第一张开始（`:7295-7348`）。
- 问题：多卡批次中间刷新可能重复呈现已决卡或跳过队列顺序。
- K3 建议：**并入 M6**（待用户确认）。按 `batchIndex` + 已决段（decision/decidedAt/submittedValues）区分“已决只读卡”和“第一张真正未决卡”，保证只呈现第一张未决；不再单独保留本项候选。二次刷新中间态 **【需现场证据】**。

### M15 归档缺口/降级提示的可行动性
- 事实：archive/transcript 条无重试按钮（`AiPanel.vue:114`）；来源是永久/中性事实。
- 问题：符合“确定失败才提示”，但用户无动作；当前也使用 error Alert 容器。
- K3 建议（待用户确认）：保留为中性/缺口说明，**不新增“仍可继续提问”按钮**（规范禁止无行动价值提示，输入框解锁已表达可用性）。若定义为中性缺口，改用 neutral/warning 表现而非 error；输入继续解锁。archive 可立即发布；transcript 先有界对账、耗尽再发布（M2/S6g）。

### M16 主操作成功被附加探针反判的残留点
- 事实：`runNavigateTo/restore_task` 已改为“路由成功 + 身份绑定”才判失败（`frontend-tools.ts:1216-1230`）；`armStartJobSync` 页面 handler 失败只警告（`:15042-15108`）；`syncStepToBackend` 失败只警告（`ExportWizardView.vue:1324-1328`）。**残留**：`onFilterLaunched` 对 job 字段不匹配直接 `return`（`:1496-1499`），作业已启动但页面不切步且无提示。
- K3 建议（M8/M16，待用户确认）：`onFilterLaunched` 对“作业真实存在但页面字段不匹配”给出事实说明或重读任务，不把它当失败；字段不匹配时不得静默 `return`。页面探针/详情失败只影响附加信息，不反判主操作；现场证据用于验收。

### M17 导入作业列表失败被当成空列表
- 事实：`resumeJobs` 捕获 `listJobs` 失败后返回 `EMPTY_JOBS`（`ImportWizardView.vue:962`）。
- 问题：把“不知道作业状态”显示成“没有作业”，还可能允许重复启动。
- 裁决（K3，确定修改）：复用导出页 fail-closed 口径——读取失败保持未知、显示单个可重试入口，并在权威状态恢复前阻止重复建作业。当前未闭环。

### 已撤销候选（不纳入本批）
- **工作簿 base64 草稿**：候选已撤销；在线编辑工作簿跨刷新问题**未闭环且不纳入本批**，按 S3–S5 补登的未覆盖缺口登记，不得写成已解决。
- **上传 pending 扩展**：候选已撤销；上传已发未回/未确认落盘问题**未闭环且不纳入本批**，按 S2e 的真实未知出口处理，不得写成保存成功。

## 4. 必测现场证据

以下为**待现场证据清单**；本次文档修订未执行真实回归，未取得同现场证据的项不得写成 PASS。每条需同一 session/run 的 DOM + store + 网络 + 后端日志：

1. S0a/S0d：`start` 前后刷新；首刷是否立即出现恢复条、空助手容器是否渲染；首次 `clientRequestId` 取消失败后第二次刷新是否补取消/复活。
2. S0b：`GET /events/{runId}?probe=1` 的 202 与 `/runs/current` 200；耗尽文案与提示次数。
3. S1d：只测 `claimed`、执行完成但 journal 尚未落盘、fence 不可用等不确定窗口；正常 completed journal 重放不再作为开放争议。
4. S3b/S4b/S4c/M6：未保存选择、人工筛选草稿、确认/表单/export launch 的请求已发但回包丢失，以及多卡中间刷新；抓同 run 的段证据、`entryStatus`、POST/409 和实际副作用次数。
5. S5b/S5c：在途作业经 SSE/轮询收口时 `onFinal` 恰好一次；不再把“终态后普通刷新重复 Toast”作为泛化疑点。
6. S6f/S6g/S7a/M3：自动恢复在途、最后一次尝试耗尽、接回成功三个时点；`transcript-degraded` 当前进入即发布、`archive-window` 收到响应头即发布，需分别核对。
7. M8/M16：AI 与人工启动导出、导入、发布后的页面步骤；作业列表或详情失败时不得否定已建作业。
8. 补登可达阶段：本批仅覆盖表格预览、发布冲突的一二次刷新；上传交接、导入/导出未保存工作簿为**本批外、后续另行覆盖**，不得作为本批必测证据。
9. 导入作业列表读取失败：是否被显示成“没有作业”、是否允许重复启动。
10. 0 行作业：`COMPLETED`、表头文件、成功色与下载说明，不得出现失败色/失败词。

## 5. 禁止清单与验收口径

- 恢复中、对账中、preparing 中不得出现错误卡/恢复条（除已确定失败）。
- 同义提示不得叠加：Toast + 通知条 + 错误卡 + 恢复条任选其一（按“页面是否已可见”）。
- 不得把主操作成功（导航/保存/作业启动）因页面探针、详情加载、进度同步失败改判为失败。
- 不得新增场景特判、无行动价值的“可以继续”类提示或清单外的临时提示；真实失败、取消失败、同步未知、下载失败和 AI 不可用必须保留唯一可见出口。新增提示按《AI 提示交互整改清单》登记触发、承载面、分类与裁决人；该清单不是删除业务卡状态/失败诊断的白名单。
- 固定筛选只服务当前导出固定 schema，不得以“交互减法/通用化”为名回扩为通用筛选、通用表单或第二套状态机。
- 取消、拒绝、停止后不得自动重弹同类选择/筛选卡；只有用户新的明确请求才重新走选择→筛选流程，且用户文案不得含技术心智负担。
- 上传交接与在线工作簿未列入本批，不得用本矩阵登记为已覆盖、已修复或本批施工项。
- 每阶段至少验证“刷新一次”和“刷新两次”；关键帧前后各一次；所有断言必须给 DOM/网络/日志证据，禁止用静态阅读冒充通过。

## 6. 当前交付与边界

- **主线已交付（只记录，不并入矩阵结论）**：选择卡 `86e4295c`、规范 `a661d358`、第二批 `bb242c76`、表头只读 `f50f439a`。本文除这四个已交付批次外，不把候选、并行 worktree 或未取证项写成已修复/PASS。`bb242c76` 仅登记“第二批整改”提交主题，**不代表第 2 批轨道所有条目完成或验收**；具体覆盖以提交内容与逐项证据为准。
- **快照与基线关系**：分析 HEAD `b7e0e670`（叠加工作树并行改动）是代码事实快照；四个交付提交是主线交付登记，可能晚于该快照，不能把矩阵行号/事实与交付基线当成同一快照。
- **并行支线**：表单生命周期刷新、导入恢复、提示/交互收口等按各自 worktree 的交付报告与独立审查为准；在合入主线前不计入上表，也不以本文替代其验收。
- **真实回归边界**：本文是设计与验收口径，不是真实模型回归结论。第 4 节列出的每项都必须用同 session/run 的 DOM、store、网络和后端日志取证；未执行项不得写成 PASS。静态阅读只能支持“事实/推断/待证据”标注。
- **已撤销候选**：工作簿 base64 草稿与上传 pending 扩展均已撤销，对应问题（在线编辑工作簿跨刷新、上传已发未回/未确认落盘）**未闭环且不纳入本批**，见第 3 节补登与“已撤销候选”。
