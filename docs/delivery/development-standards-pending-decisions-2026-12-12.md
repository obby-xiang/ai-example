# 开发规范待裁决事项（2026-12-12）

**基线**：`HEAD = 83224983`。本文件只登记待裁决事项；**“暂时挂起”表示未批准施工**，各“可选最小方案”互斥，未裁决前不实施、不排期、不视为缺陷清单。不新增本文件 6 项以外的问题，不提出公共工具方法返工，也不暗示需要立即修改。

---

## 1. 正常等待/停机 catch —— **暂时挂起**

- **当前发现**：`ResilientChatService.java:1803-1807` 的切片超时空 catch 是正常等待循环控制；中断 catch 重新设置中断位并按 `CANCELLED` 抛出。`ContextSummaryClient.java:260-266` 在停机等待被中断时取消未竟摘要并重新设置中断位。两处均未记录 WARN。
- **影响范围**：2 个文件；只涉及取消/停机/切片等待路径，不改变返回值、终态或业务状态。
- **可选最小方案**：
  - A. 明确登记为正常等待/停机控制流，不改代码。
  - B. 保留现有空 catch / 重中断 / 抛出语义，仅增加一次性或采样 WARN。
  - C. 若要求消除异常控制流，改为非异常等待（改动较大，非最小）。
- **恢复裁决条件**：明确中断/切片超时是否属于 §4.1 的正常控制流例外；若要求 WARN，确定一次性/采样键、级别和噪声边界。

---

## 2. 日志摘要 grapheme —— **暂时挂起**

- **当前发现**：`AiProviderRegistry.java:604-606` 的 `abbreviate` 对日志值按 32 个 UTF-16 code unit 截断；`ResilientChatService.java:5610-5611` 的 `loggableBody` 按 `LOG_BODY_MAX_CHARS` 截断。两处均为日志摘要，可能在代理对/字素簇中间切断；不影响业务帧、协议或用户可见文案。
- **影响范围**：2 个文件；仅日志可读性与检索，不改变脱敏、单行化、截断预算或返回值。
- **可选最小方案**：
  - A. 登记为可接受（日志摘要按 code unit 截断，不影响产品面）。
  - B. 仅这两处改为先取现有 `GraphemeText.precedingBoundary`，再用 `StringUtils.left`，保持原 32 / `LOG_BODY_MAX_CHARS` 预算；不扩大到其他日志或字符串工具。
- **恢复裁决条件**：明确日志摘要是否必须 grapheme 安全；若修正，批准仅限这两处及预算不变；若不修正，登记为具名可接受边界。

---

## 3. 模型调用总并发 10 —— **暂时挂起**

- **当前发现**：`AiExecutorConfig.java:95-101` 的 `aiRunExecutor` 为 core=max=`suspend.pool-size`（20）、queue=0；`ContextSummaryClient.java:105-127` 为独立 4 线程、队列 8。`AiProperties.java:663` 默认 20，`application.yml:215` 为 20。单实例静态最坏为 **20 条对话流 + 4 条摘要 = 24**；对话流单独已超过 10，未发现共享 10 许可。运行时峰值和多实例外部配置未实测。
- **影响范围**：`AiExecutorConfig`、`ContextSummaryClient`、`AiProperties`、`application.yml` 及全部直接/间接模型调用面；影响上游并发压力、429/5xx 和 503 饱和语义，多实例部署时各自计算。
- **可选最小方案**：
  - A. 共享 10 许可包裹所有 `chatModel().stream/call`；流式在 `doFinally` 释放，摘要在其工作线程内获取；需裁决等待还是有界快速失败。
  - B. 仅收敛配置：`suspend.pool-size` 20→6，摘要保持 4，总数 10；对话吞吐、503 窗口和 `aiToolTimeoutExecutor` 容量随之变化。
  - C. 共享 10 许可并为摘要预留固定许可（如 8+2）；策略更复杂。
- **恢复裁决条件**：明确 §6.3 的 10 是单实例还是部署全局；确定饱和策略（等待/快速失败）及是否接受对话并发从 20 降到 6。

---

## 4. `feedback.ts` 异常日志 —— **暂时挂起**

- **当前发现**：`frontend/src/utils/feedback.ts:71,81,120` 三处 sessionStorage 读/解析/写失败的 catch 使用 `console.warn`，只记录 `error.name` 或 `typeof error`，丢弃堆栈与上下文；失败后返回已读缓存或不执行写操作，未向用户报错。
- **影响范围**：1 个文件、3 处；仅本地反馈缓存的可诊断性与日志级别/去重，不影响业务状态、返回值或用户可见文案；不打印缓存内容。
- **可选最小方案**：
  - A. 登记为具名例外：本地缓存失败刻意只记 name，避免把缓存内容带进日志。
  - B. 保留 WARN，补充经过安全投影的异常（name/stack/code，不含缓存内容），不改变级别与去重。
  - C. 改用现有 `logCaughtError`，接受 warn→error 及 5 秒同键去重变化。
- **恢复裁决条件**：明确本地缓存失败是否需要堆栈/上下文；若需要，选择 B 或 C 并接受相应级别/去重变化；若不需要，登记 A 的具名例外。

---

## 5. stale 等正常控制流 —— **暂时挂起**

- **当前发现**：23 处 stale/旧代次早退，分布在 10 个前端文件；判据为 seq/generation/token/epoch 不匹配，属“请求已被更新请求取代”，新鲜路径均有记录，未把失败包装成成功。同文件另有已分类 ApiError 业务码分支（如 409/410/413、`JOB_ALREADY_FINAL`、`PROVIDER_IN_USE`）不记 WARN。已分类的取消/关闭/业务哨兵 10 处不在本项。
- **影响范围**：23 处 / 10 文件：`stores/ai.ts`（7110、11433、13760、13767、14108）、`views/ExportWizardView.vue`（1194、1275、1360、1994）、`views/ImportWizardView.vue`（757、1363、2346、2380）、`views/AiSettingsView.vue`（346、673）、`components/SpreadGrid.vue`（328）、`components/AiPanel/FormRenderer.vue`（721、845）、`components/export/ExportFilterLaunchDialog.vue`（277）、`views/DefinitionsView.vue`（390）、`views/DataBrowserView.vue`（337）、`stores/task.ts`（328、593）；另含同文件 ApiError 业务码分支。无功能缺陷，仅日志口径与刷新/切页噪声。
- **可选最小方案**：
  - A. 明确登记 stale/旧代次与已分类业务码分支为正常控制流例外，不增加 WARN。
  - B. 早退前增加固定 key 或采样 WARN，不改返回值/状态；需先确定 key、采样和噪声预算。
  - C. 仅对不能证明为 stale/预期业务分支的新增点补日志；当前未发现此类点。
- **恢复裁决条件**：明确 §4.1 是否要求 stale/业务码分支也记 WARN；若要求，批准采样/key；若豁免，写入具名例外并说明理由。

---

## 6. 两个自写 CI 分析脚本 —— **暂时挂起**

- **当前发现**：`scripts/ci/check-i18n-residue.mjs` 用 Node 扫描前端残留中文并按基线做棘轮，CI 与 `scripts/ci/gate.mjs` 以 `--strict` 接入；`scripts/ci/forbid-redis-cluster-unsafe.mjs` 用 Node 扫描后端 Redis Cluster / 5.0 禁用面，CI 同时运行自证与扫描。两者均为自写源码扫描，与 §2.4“禁止自写脚本分析源代码”存在冲突；当前未迁移到 ESLint/Checkstyle/PMD。
- **影响范围**：仅 CI/验收门禁，不影响产品运行时；若直接撤出，i18n 残留与 Redis 兼容面覆盖会出现空窗；若保留，需要 §2.4 具名例外。
- **可选最小方案**：
  - A. 登记具名例外，保留两脚本作为临时门禁，注明范围、owner 和复审/到期条件。
  - B. 迁移到批准工具（ESLint/Checkstyle/PMD）；需先补等价规则并验证与现有基线/豁免的 parity，未完成前不撤脚本。
  - C. 撤出验收门禁；需同时确认替代门禁，否则存在覆盖风险。
- **恢复裁决条件**：明确 §2.4 是否允许这两个具名例外；若允许，批准范围/owner/期限；若迁移，批准规则归属、覆盖范围与 parity 标准；若撤出，确认替代门禁。

---

## 已完成，不列入挂起

- **`== null` → `isNil`**：10 行 / 3 文件已按批准清单完成，`AiSettingsView` 的 `isNil` import 已补；目标文件无 `== null` 残留。
- **私有布尔谓词命名**：后端 9 个私有谓词（9 处声明 + 12 个调用点）已完成；前端无同时满足“私有、非导出、无测试引用、非命令型”的候选，未产生待裁决项。

以上两项不再列入本文件的待裁决范围。
