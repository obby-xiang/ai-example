# AI 对话收尾与后续接续方案（2026-12-15）

## 1. 目的与当前裁决

本文件是后续新会话接续 AI 对话工作的唯一入口。目标不是继续扩大架构改造，而是保留已经审查闭环的成果，明确未交付工作树改动的归属，并按小批次完成剩余修复与真实验收。

当前裁决：

1. 本次只收尾已有 D21、G4、degraded 批次；审查闭环、纯包验证和提交门禁未通过的内容不得提交。
2. 不在本次启动 SCAN 新施工、KB 新返修、G5、帧级 O(delta) 投影或其他新改造。
3. 后续仍需修改，但不再以“完成原方案”为名无边界扩大。每批只处理一个明确问题，经过 K3 方案裁决与独立审查、DeepSeek 施工、独立 DeepSeek 审查、独立 K3 审查、DeepSeek 提交推送和回归。
4. 当前系统不能据定向单元测试宣称稳定可用。真实模型下曾出现响应慢、内容顺序异常和丢卡；真实业务链、Redis Cluster、多实例与滚动验收完成前不得作为正式上线完成结论。
5. 已提交的版本兼容方案仅保留文档，未获后续明确施工指令不得实施。

## 2. 新会话首先执行

仓库：`<REPO_ROOT>`，只允许 `main`。

先阅读：

1. `AGENTS.md`，尤其是子智能体协同流程、生产代码修改约束、测试与提交门禁。
2. 本文件。
3. `docs/superpowers/plans/2026-12-12-ai-dialogue-target-implementation.md`。
4. `docs/delivery/ai-dialogue-architecture-rulings-2026-12-13.md`。
5. 与当前批次直接相关的施工报告和审查报告，不要重读全部历史会话。

然后只读核对：

```bash
git status --short
git log -8 --oneline --decorate
git diff --stat
```

- 以远端提交、当前真实 diff 和审查报告为准，不凭记忆重复施工。
- 当前工作树包含多个未提交批次，禁止整树 `git add -A`、`git add .` 或按整文件混入其他批次。
- 每个提交使用已经批准的 pure diff/hunk；提交前核对暂存区、规范记录与指纹。
- 不得用 reset、clean、stash 或覆盖操作销毁未提交工作；不得强推或绕过 pre-commit。

## 3. 收尾基线与可交付批次

收尾开始前最近已推送基线：

- `446df0a388b1c96ea311278ddd7a9eaf47890336`：统一 AI 消息与工具调用身份，Track A 推送后核心 321 项通过。

本次收尾新增提交和最终回归结果在第 12 节登记。三个批次的处置如下。

### 3.1 D21 前后端协议

已完成独立 DS 与联合 K3 审查，联合结论为 APPROVED。范围仅为：

- canonical Delta/Snapshot 输出 `tabId:null`；
- `/chat` 全帧统一 `conversationId/version/tabId`；
- version 只来自 AppendResult、已读 Snapshot 或轻量 events.head；
- archive 缺失、恢复失败和未知终态失败关闭；
- `emitTerminal`、`terminalRetryOutcome`、`unresolvedEnding` 统一 canonical 归一化；
- 前端严格校验 version/tabId，不恢复跨页签广播或会话接管。

提交只能使用 pure D21 前后端包。`SseChatEmitter` 中的 Track B 身份逻辑、`ConversationViewSnapshot` 的 degraded、SCAN 和其他 hunk 不得混入。

**pure 包已重建、完成外部 post-image 验证并获独立 DS/K3 全项批准**：旧 `remediation-d21-backend-final.diff` 含 degraded 构造/传播及 Track B 身份恢复等并行基线，不能作为提交包；联合 APPROVED 只证明 D21 行为与前后端契约。新 `pure-d21-backend.diff` 已剔除这些并行 hunk，后端主编译、D21 与直接 emitter 36/36，前端直接 104/104 和 typecheck 通过；独立 DS/K3 已复核包纯度、测试归属和证据并均为 APPROVED。后续提交仍须按真实 HEAD 重新应用 pure 包并执行完整提交门禁，最终在第 12 节登记实际提交和回归结果。

主要证据：

- `docs/delivery/ai-dialogue-closeout-2026-12-15/remediation-d21-protocol-backend-report.md`
- `docs/delivery/ai-dialogue-closeout-2026-12-15/remediation-d21-protocol-frontend-report.md`
- `docs/delivery/ai-dialogue-closeout-2026-12-15/remediation-d21-backend-ds-final-review.md`
- `docs/delivery/ai-dialogue-closeout-2026-12-15/remediation-d21-combined-k3-review.md`

### 3.2 G4 投影完整性与压缩保护

施工已完成，直接 42/42、相关 298/298；只有独立 DS 和独立 K3 均批准、最终包复核及提交门禁通过后才可提交。范围仅限：

- `ModelCallPreparer.java`
- `CompactionPlanner.java`
- `ProjectionBuilder.java`
- 报告列出的直接测试与报告

主要证据：

- `docs/delivery/ai-dialogue-closeout-2026-12-15/remediation-g4-report.md`
- `<WORK_ROOT>/_ai-remediation-logs/g4/red-g4.log`
- `<WORK_ROOT>/_ai-remediation-logs/g4/green-maven-final.log`
- `<WORK_ROOT>/_ai-remediation-logs/g4/green-g4-final2.log`

G5 不属于本次收尾，不得因 G4 完成自动启动。

### 3.3 degraded 与 64 键续期

最后收口范围为：`load/loadTail` 的 meta entries null 失败关闭，以及 Snapshot GET 的“单物化读取”和 R34 活动续期两阶段预算断言。最终包为 36 文件、1687+/200-；独立 DS/K3 均已 APPROVED。pure main 418 源编译通过、排除明确非本批基线后的 715 测试源编译通过，新 pure 直接/事实/快照测试 103/103，含真实 Redis 6391。两个 append/消息身份测试和一个 createdAtMs hunk已按 K3 意见剔除；旧 196/105/187 仅作历史混合证据，不作为最终包结果。

批准方案与报告：

- `docs/delivery/ai-dialogue-closeout-2026-12-15/remediation-degraded-fix-plan.md`
- `docs/delivery/ai-dialogue-closeout-2026-12-15/remediation-degraded-fix-k3-review.md`
- `docs/delivery/ai-dialogue-closeout-2026-12-15/remediation-degraded-renewal-report.md`

提交时必须覆盖全部机械构造迁移和新增测试，同时逐 hunk 排除 D21、SCAN、Track B、KB、G4 等其他批次。独立 DS/K3 未批准则保留工作树并在第 12 节记录阻断，不得强行提交。

## 4. 后续第一批：SCAN 游标与 purge 安全性

SCAN 当前主体施工和独立 DS 审查已经完成，但 DS 为 CHANGES_REQUIRED；游标返修方案已获独立 K3 `DESIGN_APPROVED`，尚未施工。后续直接从批准方案开始，不重新设计：

- `docs/delivery/ai-dialogue-closeout-2026-12-15/remediation-scan-fix-plan.md`
- `docs/delivery/ai-dialogue-closeout-2026-12-15/remediation-scan-fix-report.md`
- `docs/delivery/ai-dialogue-closeout-2026-12-15/remediation-scan-cursor-fix-plan.md`
- `docs/delivery/ai-dialogue-closeout-2026-12-15/remediation-scan-cursor-fix-k3-review.md`

施工要点：

1. 新增 `run-index-version`，与 run-count 同槽创建、校验和续期；所有 member/score 写路径同拍递增，不作为第二业务事实源。
2. 读页只登记 pendingToken，不推进已提交游标；整页处理成功后通过 CAS 提交。
3. CAS 同时核对 purpose、pendingToken、count/ZCARD、headVersion、indexVersion；失败不得推进或删除新游标。
4. `previousTerminalRun` 页内 receipt 失败不提交；`closeActiveRuns` 首读、expire、回读失败统一标准 RETRY，只有全页成功才推进。
5. 修复报告计数与 CREATE_SCRIPT 注释；不得扩到 pending/feedback 全量 entries 或旧 session anchor。

验收：新增页内失败、非游标 member 改分、并发 token/count/head/indexVersion 变化的真实 Redis 6391 用例，并重跑原 417 项。完成独立 DS 和 K3 审查后才提交。真实 Cluster/多实例/滚动仍需后续专项验收。

## 5. 后续第二批：Track B 消息身份

Track B 功能 SPEC 曾获 K3 批准，但公共 API 质量整改后及 SCAN 最终源码上的真实 Redis 证据必须重新取得，旧 95/95 和中间失败结果均不能直接放行。

报告与审查：

- `docs/delivery/ai-dialogue-closeout-2026-12-15/remediation-identity-track-b-report.md`
- `docs/delivery/ai-dialogue-closeout-2026-12-15/remediation-identity-b-redis-fix-report.md`
- `docs/delivery/ai-dialogue-closeout-2026-12-15/remediation-identity-b-k3-review.md`

步骤：

1. 在 SCAN 最终提交后的源码上重跑 Track B 48 项及 standalone Redis 6391 的 95 项，逐项核对 failure/error。
2. 重建完整 pure diff/stat，覆盖新增测试和 `LiveB1MessageIdentityTest`，剔除 SCAN、D21、degraded hunk。
3. 独立 DeepSeek 复审公共 API 整改与最终包，再由独立 K3 复核 SPEC/QUALITY。
4. 通过后单独提交推送并回归；不得在 SCAN 之前提交，也不得把 D21 的 SseChatEmitter hunk 混入。

## 6. 后续第三批：KB 仅修审查阻断

KB 最新独立 DS 为 CHANGES_REQUIRED，本次未继续返修。报告：

- `docs/delivery/ai-dialogue-closeout-2026-12-15/remediation-tenant-backend-report.md`
- `docs/delivery/ai-dialogue-closeout-2026-12-15/remediation-tenant-backend-ds-round2-review.md`

后续只处理审查项：

1. direct-source 冷启动首请求不能长期 NOT_READY；用生产入口补真实首请求测试，不依靠测试先手动 refresh。
2. `KbService.deleteRecursively` 的 `Files.walk(...).sorted(...)` 整树物化改为有界流式遍历，覆盖 build 清理与旧快照关闭。
3. InMemory 与 Redis 的过期清理、共享键 PTTL 语义对齐，或按批准规格收窄测试替身和报告，禁止虚假等价声明。
4. 修正测试名、字符串公共 API 和 stop 超时日志文案。
5. 重跑 KB 全包及 config/tenant；`SessionScopeKeyIdentityTest` 旧键断言必须在 SCAN 当前实现上重新归类，不得写成既有失败直接跳过。

真实 Redis、共享文件系统多进程、滚动与崩溃回收仍需单独验收，不能由内存/Fake 测试外推。

## 7. 后续依赖项与暂不施工项

### G5

必须等 G4 已提交且工作树稳定后开始。先读取 `remediation-context-final-plan.md` 的 G5 精确范围，不自行加入新的压缩架构。

### 帧级 O(delta) 投影

必须等 SCAN 释放 `RedisConversationEventStore` 后实施。不得与 SCAN 并行修改共享文件；先基于最新代码重新确认读取预算和直接测试，不再另起一套事件协议。

### ArtifactRef

guard-only 仍有显式 expectedEpoch 的 404/410/409 差异，以及 `currentEpochGuarded` 先 guard 后 owner 可能泄露 PURGING/PURGED 状态的问题。guard 当前只有 tenant、没有 user，无法同时严格保证“原 owner 得 410”和“同租户其他用户得 404”。不得擅自改 guard 结构或放宽鉴权，必须先由用户裁决授权/状态可见性契约。

### 两项规格冲突

以下冲突未裁决前不得修改相关实现：

1. 原 `02` “启动/扫描不自动执行”与 `AGENTS.md` “启动立即孤儿对账”。
2. 原方案统一 `conversationId` 与现行 `AGENTS.md` 的旧 `ai:session` 口子。

### 版本方案

`MINOR/PATCH` 无特殊处理，`MAJOR` 拒绝旧对话的方案文档已提交，但尚未获实施指令。不得在本接续任务中擅自施工。

## 8. 最终真实业务验收

代码批次完成后，使用 AGENTS 规定的历史脚本启动真实模型后端 8081 和前端 5202，观察启动与运行日志。至少覆盖：

- 知识库查询；列出配置定义。
- 创建导出配置任务；导出 0021 税则配置；导出税则；导出税则、税码、税区；导出 0021、0031、0041 的税则、税码、税区。
- HITL 批准、拒绝、取消、停止对话；合法筛选 0 行。
- 内容输出、思考、HITL、表单、工具执行等阶段刷新；多次快速反复刷新。
- 每轮核对完整文本、卡片、工具调用与结果：不得乱序、丢内容、丢卡、重复内容或重复卡。
- 不仅检查 HTTP/用例成功，还必须比对实际响应与页面结果，并逐条分析异常和 WARN。

执行 H10、完整 11a+11b、MDO；保留请求、SSE、页面断言和日志证据。不能用 stub、单元测试或健康检查替代真实模型业务验收。

## 9. 最终工程验收

按当前 AGENTS 允许的标准命令执行，不再限制逐方法：

1. 后端默认 locale 全量、en-US 全量，逐项核对 failure/error/skip。
2. 前端全量 Vitest、typecheck、lint、build。
3. standalone Redis 6391 相关套件。
4. 真实 Redis Cluster 三实例、随机路由和受控滚动；standalone 不得记作 Cluster。
5. 最新 Redis 脚本和场景的性能矩阵，覆盖当前实现，不沿用过期性能结果。
6. merge 门禁：

```bash
cd <REPO_ROOT>
node scripts/ci/gate.mjs --tier merge \
  --mvn "<IDEA_MAVEN>"
```

多个 Maven 不得共享 `backend/target` 并发构建。任何 NOT_RUN 必须保留真实边界，不得写成 PASS。

## 10. 后续施工纪律

- 不再大改，不新增兼容层、双读双写、第二事实源或另一套协议。
- 每批先明确用户可见问题和最小变更范围；规格冲突必须停下交用户裁决。
- DeepSeek 只取证和按批准方案施工，不出方案；所有方案由 K3 裁决并由另一名独立 K3 批准。
- 子智能体后台运行并做真实模型身份自证；不得复用身份或上下文不符的实例。
- 生产代码只用内置 Read+Edit；禁止脚本/正则批量修改、replace_all、IDEA apply_patch 和 CU。
- 每个报告必须有独立“功能逻辑变化清单”和真实 RED/GREEN/NOT_RUN。
- 每批提交只含本批 pure hunks 与规范记录，中文提交信息，完整 pre-commit，推送后由 DeepSeek 回归。

## 11. 当前未提交工作树的安全边界

工作树还有 SCAN、Track B、KB、ArtifactRef 及其他历史改动和测试材料；G5 尚未施工。除本次第 3 节批准提交的内容外，其余均不得因“收尾”而整树提交。后续接手者必须按文件和 hunk 归属逐项核对，不得假设未提交代码全部正确，也不得直接删除。

仓外日志和独立 target 仅作证据，不应提交。`.superpowers/sdd` 是工作证据区；本文件及随收尾提交进入 `docs/delivery` 的报告才是新会话可依赖的持久材料。

## 12. 本次收尾实际提交登记

本节在收尾完成时填写最终提交 hash、推送结果和回归证据；未通过批次明确保留为工作树阻断，不写成完成。

- D21：已提交并推送 `ecc1894b7039d66d3710820bd67d1f122c3d3d17`（实现 D21 对话协议信封与前端严格解析纯包）。独立 DS/K3 均 APPROVED；完整 pre-commit、实际工作树主/测试编译通过。推送后从该提交建立干净归档：后端 D21+直接 emitter 36/36，前端直接 104/104，typecheck/lint/build 全通过，日志位于 `<WORK_ROOT>/_d21-postpush-logs/`。后端干净归档的 22 个非 D21 基线不兼容测试文件只在外部副本排除，未修改仓库；真实 Redis/Cluster、真实模型、HAR、后端全量和前端全量 Vitest/E2E 仍 NOT_RUN。
- G4：已提交并推送 `a60dc736a1bd55db1091b37fefa595c6d4d3510a`（修复 AI 对话投影完整性与压缩保护）。独立 DS/K3 均 APPROVED；完整 pre-commit、主源码与测试编译通过；推送后直接 42/42、相关 298/298，日志位于 `<WORK_ROOT>/_ai-remediation-logs/g4-post/`。pure direct 42/42；pure 相关回归有非本批基线编译阻断和 12 个基线失败，详见 `docs/delivery/ai-dialogue-closeout-2026-12-15/remediation-g4-pure-post-image-report.md`，未写成 pure 298 全绿。推送时 GitHub 提示两个必填状态检查处于 expected，未将其视为 CI 通过；全量运行、真实模型、Cluster、滚动和 E2E 仍 NOT_RUN。
- degraded：已提交并推送 `a7449b335906417b54179a53a57b0079b61d2ddd`（实现 AI 对话 degraded 降级读取与 64 键活动续期）。独立 DS/K3 均 APPROVED，完整 pre-commit 通过；推送后干净归档直接/事实/快照 103/103，含真实 Redis 6391，日志位于 `<WORK_ROOT>/_degraded-postpush-logs/`。但该次推送后的无排除全量 testCompile 暴露出 D21 新增测试夹具仍使用 7 参 ConversationViewSnapshot，与 degraded 8 参签名不兼容；此项不得以 103/103 或外部 testExcludes 冒充闭合。已补齐并提交推送独立“零排除测试编译集成”批次 `9f974d94d7443c67b2fc9220bbf683ca2a3b72c2`：21 个测试文件，包含 D21 构造参数适配及全量编译所需的最小测试 API 适配，无生产代码或产品断言变化。独立 DS/K3 均 APPROVED，完整 pre-commit 通过；推送后干净归档实现零 testExcludes 的 766 测试源编译、D21 36/36 和 degraded 103/103，日志位于 `<WORK_ROOT>/_ai-remediation-logs/d21-degraded-integration-postpush/`。真实 Cluster、真实模型、全量运行和 E2E 仍 NOT_RUN。
- 文档与 AGENTS 接续入口：随本文件及剩余证据材料同批提交；最终 hash 以 `git log -1` 与 `origin/main` 的实际核对结果为准，不在文档内伪造预写 hash。
- 最终停点：代码集成为 `9f974d94d7443c67b2fc9220bbf683ca2a3b72c2`，文档提交后立即停止；不启动 SCAN、KB 返修、G5、版本方案、性能或其他后续批次。
