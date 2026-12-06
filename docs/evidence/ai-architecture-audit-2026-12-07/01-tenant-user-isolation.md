# AI 对话租户 + 用户隔离只读审查

> **文档性质：静态审查证据，不是批准修改清单。文中后续方向仅为审查建议；未经用户明确命令不得修改，部分结论需再次确认。**

- 仓库：`ai-example`（路径均以仓库根目录为基准）
- 范围：AI 对话相关**非测试代码**（`ai/**`、`common/sse/**`、AI 终端的身份/键/查询/异步链），以及 AI 工具/前端实际调用的任务、作业、文件入口。
- 排除：知识库（KB）、模型 provider/模型配置、无关业务功能；测试代码不看。
- 性质：**只读审查**。未修改代码/配置/测试，未启动服务，未使用浏览器/CU/子 agent。
- 结论：**AI 运行时键族（session/run/pending/lease/cancel/frames/transcript/memory/context/feedback）本身基本做到了 tenantId + userId 双隔离，且缺身份 fail-closed；但整体隔离仍被任务/作业/文件归属缺口击穿：**
  1. **身份头是客户端自报、没有认证**，且身份目录公开；若生产或其他不受信环境直接沿用该机制，调用方可冒充任一登记身份。当前演示身份切换本身不等于已确认的生产认证漏洞；
  2. **AI 工具和前端直接暴露了全局的任务/作业/文件域**（`tasks`/`jobs`/`task_files` 无 tenant/user 归属），`/api/jobs/**` 甚至不在身份过滤器内。
- 判定：**REJECTED（依据已确认的 F-02—F-05 跨用户读写路径，不是无条件成立的 F-01）**。后续方向见各发现与 §6，均需用户另行裁决。

## 1. 发现总表

| ID | 严重度 | 位置 | 触发路径 | 影响 |
| --- | --- | --- | --- | --- |
| F-01 | **条件性 Critical** | `TenantIdentityFilter.java:119-148`、`TenantDirectoryController.java:23`、`TenantUserDirectory.java:47` | 生产或不受信客户端自设 `X-Tenant-Id`/`X-User-Id`；先读公开 `/api/ai/tenants` 取登记组合 | 在上述部署前提下冒充任意已登记用户，完整读写其 AI 会话/运行/确认/取消/销毁数据 |
| F-02 | **Critical** | `AiTools.java:322/348/362/385` → `TaskService.java:74/93`、`JobService.java:301`、`TaskRepository.java:51` | 聊天让模型调用 `list_tasks` / `get_workspace_state` / `check_job_status` | 跨租户读任务名称、选择项、状态、作业进度/错误 |
| F-03 | **Critical** | `AiTools.java:559/612/630` → `ExportLaunchService.java:30`、`FileController.java:222/295/318`、`TaskController.java:136/187` | 聊天调用 `start_export` / `download_export_files` / `navigate_to`，taskId 由模型/页面给定 | 在他人任务上启动导出、下载他人导出文件、打开他人任务 |
| F-04 | **Critical** | `TenantIdentityFilter.java:99-105`、`JobController.java:103/117/122/129` | 直接请求 `/api/jobs/{jobId}`、`/issues`、`/diff`、`DELETE /api/jobs/{jobId}` | 无需身份头即可读作业/问题/差异，取消任意作业 |
| F-05 | **High** | `TaskController.java:53/69/136/141/165/172/187`、`TaskService.java:84/129/452/513/719`、`FileController.java:55/222/295/318` | 任意合法身份头 + 任意 taskId | 列出/读取/删除/改选/改步骤/下载任意任务；AI 导航与下载依赖该面 |
| F-06 | **Low（并案/纵深防御）** | `LeaseKeys.java:57/68`、`ExportLaunchService.java:30` | 对他人 taskId 调 AI 导出/任务动作 | 资源锁键只有 taskId；当前 taskId 全局唯一尚不碰撞，但缺少归属校验，属纵深防御缺口 |

## 2. F-01（条件性 Critical）：身份头可伪造，目录公开，生产或不受信环境下隔离从入口即失守

### 位置

- `backend/src/main/java/com/example/configmgr/ai/tenant/TenantIdentityFilter.java:119-148`：
  - 只读取 `X-Tenant-Id` / `X-User-Id`，校验 `long`、正数、`TenantUserDirectory.isRegistered`；
  - **没有** `Principal`、JWT、会话 cookie、签名或任何认证绑定。
- `backend/src/main/java/com/example/configmgr/ai/web/TenantDirectoryController.java:23`：
  - `GET /api/ai/tenants` 返回完整预置目录；
  - `TenantIdentityFilter` 将 `/api/ai/tenants` 列入 `EXCLUDED_EXACT`（`TenantIdentityFilter.java:73`），无身份也可读。
- `backend/src/main/java/com/example/configmgr/ai/tenant/TenantUserDirectory.java:47`：目录为 `1:101、1:102、2:201、2:202` 四个演示组合。

### 触发路径

1. 任意客户端 `GET /api/ai/tenants`，拿到全部 `(tenantId,userId)`；
2. 对任意 AI 数据端点发送受害者的 `X-Tenant-Id` / `X-User-Id`；
3. `RequestContextUtils.useContext(tenantId,userId)` 建立“受害者”身份；
4. 之后所有 `TenantKeyScope` / `RunKeyScope` / `LocalRunKey` 都忠实地按这个伪造身份拼键：
   - `GET /api/ai/history/{sessionId}` → `ConversationTranscriptStore.dataKey` = `ai:tx:<forged t>:<forged u>:{sid}`（`ConversationTranscriptStore.java:465`）；
   - `GET /api/ai/context/{sessionId}` → `chat:mem:<t>:<u>:{sid}`（`RedisChatMemoryRepository.java:330`）；
   - `GET /api/ai/events/{runId}` / `/runs/{runId}` / `/pending/{runId}` / `POST /confirm` / `/cancel` / `/resume`：run 键与 pending 键均按伪造身份（`RunStore.java:1161/1168/1204`）；
   - `DELETE /api/ai/session/{sessionId}`：按伪造身份删除 transcript/memory/context/feedback（`AiSessionPurgeService.java`、`SessionPurgeDatabase.java`）；
   - `POST /api/ai/feedback`：按伪造身份读写反馈（`AiController.java:3361+`）。

### 影响

- **若生产或其他不受信环境直接沿用该机制**，这是完整身份冒充，不是“猜 sessionId”级别：目录公开 + 头可伪造使跨租户/跨用户读取、提交、确认、取消、恢复、销毁全部可行。当前演示身份切换不应被当作可信认证机制。
- 里层所有双身份键校验都正确，但都信任同一个不可信输入；没有第二层认证可兜底。

### 最小修复方向

1. 引入真实认证主体（登录会话/JWT/网关注入并签名），**tenantId/userId 由服务端 principal 推导**；
2. `TenantIdentityFilter` 不再接受客户端可写的裸头；如必须保留头，只接受可信网关签名并剥离外部同名头；
3. `/api/ai/tenants` 仅作“登录后可选身份”展示；未认证不得枚举；
4. 若当前是演示版“自由切换身份”，必须在部署/产品层明确声明不是安全隔离，生产不得以该形态上线。

## 3. F-02（Critical）：AI 工具跨用户读取全局任务/作业

### 位置

- `backend/src/main/java/com/example/configmgr/ai/tools/AiTools.java:322` `listTasks()` → `TaskService.findAll()`；
- `AiTools.java:348/362` `getWorkspaceState()` → `taskService.findById(taskId)`；
- `AiTools.java:385` `checkJobStatus()` → `jobService.findById(jobId)`；
- `backend/src/main/java/com/example/configmgr/task/service/TaskService.java:74` `findAll()` → `TaskRepository.findAllOrdered()`（`TaskRepository.java:51`）；
- `TaskService.java:84` `search(...)`、`:93` `findById(...)`；
- `backend/src/main/java/com/example/configmgr/job/service/JobService.java:301` `findById(...)`；
- 实体无归属列：`Task.java:37`、`TaskItem.java:15`、`TaskFile.java:17`、`Job.java:28` 均只有 `id/task_id` 等业务字段，无 `tenant_id/user_id/created_by`；
- `TaskRepository.java:51/60` 的 `findAllOrdered/search` 均无身份条件。

### 触发路径

1. 用户 A 在聊天中要求“列出全部任务/看看任务 N/作业 M 状态”；
2. 模型调用 `list_tasks` / `get_workspace_state(taskId)` / `check_job_status(jobId)`；
3. `AiTools` 直接走全局 `TaskService` / `JobService`，不校验当前 `TenantUser` 与 task/job 的归属；
4. `list_tasks` 返回**全部租户**的任务（当前 50 条上限只是条数，不是隔离）；`get_workspace_state`/`check_job_status` 可按任意顺序 ID 读。

### 影响

- 跨租户/跨用户读任务标题、当前步骤、状态、已选配置项、作业进度、错误数、问题摘要。
- 任务/作业 ID 是自增/顺序可枚举；`list_tasks` 还会主动给出 50 条。
- 这是 AI 对话工具的直接数据面，不是“其他业务无关读取”。

### 最小修复方向

1. 给 `tasks` 增加 `tenant_id/user_id`（或独立 owner/ACL 表），子表通过 task 关联或冗余 owner；`jobs` 通过 `task_id` 关联 owner；
2. `TaskRepository`/`JobRepository` 改为带 owner 条件的查询；`findAll/search/findById` 全部加 `tenantId+userId`；
3. `AiTools` 三个读工具按当前身份调用 owner 查询，未命中一律“不存在”，不回显他人 ID；
4. 旧的全局任务/作业数据需要明确归属迁移策略，不能继续以“无 owner=公共”读取。

## 4. F-03（Critical）：AI 工具跨用户启动导出、下载文件、打开任务

### 位置

- `AiTools.java:559` `startExport(taskId, items...)` → `ExportLaunchService.launch`（`ExportLaunchService.java:30`）→ `JobService.createAndStartExport`；
  - `ExportLaunchService` 只在第 32 行用当前身份写 **draft**，**没有校验 taskId 是否属于该身份**；
- `AiTools.java:612` `downloadExportFiles(taskId, defCodes)` 是前端执行工具，前端随后调用 `tasksApi.download*`；
- `backend/src/main/java/com/example/configmgr/task/controller/FileController.java:55` 的 `/api/tasks/{taskId}/files`，下载口 `:222`、`:295`、`:318` 均**没有身份/归属校验**；
- `AiTools.java:630` `navigateTo(page, taskId)`，前端绑定任务后走 `TaskController.java:136/187` 的 `GET /api/tasks/{id}` / `/{id}/files`，同样无归属校验；
- `TaskController.java:69` `overview` 还同时返回 task + jobs + files。

### 触发路径

- `start_export`：用户 A 让模型对 taskId=受害任务启动导出；`ExportLaunchService` 只校验“提交的 items 与该 task 的 items 数量/编码一致”，不校验 task 的 owner；随后 `JobService.createAndStartExport(taskId)` 直接创建并启动作业。
- `download_export_files`：模型/页面给出受害 taskId + 已知 defCode，前端调用 `/api/tasks/{taskId}/files/{defCode}` 或 `/download`，`FileController` 按 taskId 查文件并返回字节。
- `navigate_to`：前端进入 `/export?taskId=受害任务`，`TaskController` 无 owner 校验，读取任务、文件、作业。

### 影响

- 跨用户**写**：在他人任务上启动导出作业、改变任务/步骤状态；
- 跨用户**下载**：读取他人导出文件内容；
- 跨用户**读**：打开他人任务，配合 F-02 可枚举 taskId。

### 最小修复方向

1. `ExportLaunchService.launch` 在启动前按当前身份查 task owner，不匹配即拒绝（按“不存在”处理）；
2. `FileController` 三个下载口全部先校验 task owner；
3. `navigate_to` 前端绑定前由后端 `TaskController` 校验 owner；或让导航只接受当前工作区已绑定的 task；
4. `download_export_files` 后端/前端执行器在下载前二次校验 task owner；
5. 与 F-02 共用同一套 task/job owner 查询，避免三处各写一套。

## 5. F-04（Critical）：`/api/jobs/**` 不在身份过滤器内，且无归属校验

### 位置

- `TenantIdentityFilter.java:99-105`：只把 `/api/tasks` 与 `/api/ai` 纳入边界；`/api/jobs` 不在其中；
- `JobController.java:103` `GET /api/jobs/{jobId}`、`:117` `DELETE /api/jobs/{jobId}`、`:122` `GET /api/jobs/{jobId}/issues`、`:129` `GET /api/jobs/{jobId}/diff`；
- `JobController.java:53` `POST /api/tasks/{taskId}/jobs` 虽在 `/api/tasks` 边界内，但同样没有 owner 校验；
- 控制器全文无 `RequestContextUtils` / `TenantUser` 使用；`Job` 实体无 tenant/user（`Job.java:28`）。

### 触发路径

- 无需任何头：`GET /api/jobs/1` 读任意作业；`GET /api/jobs/1/issues` 读问题；`GET /api/jobs/1/diff` 读暂存差异；`DELETE /api/jobs/1` 取消任意作业。
- 即使带任意合法身份头，`/api/tasks/{taskId}/jobs` 也可列出/创建任意任务作业。

### 影响

- 未认证跨用户读作业详情、问题、差异数据；未认证取消任意作业（业务中断）。
- AI 对话的进度/作业展示依赖这些端点，属于 AI 可见数据面。

### 最小修复方向

1. 将 `/api/jobs` 纳入 `TenantIdentityFilter`（或迁移到 `/api/tasks/{taskId}/jobs` 并统一过滤）；
2. 每个 job 端点按 job → task owner 校验；`DELETE` 必须在 owner 校验后才允许取消；
3. `JobController.createJob` 同样校验 task owner，不能只依赖 task 路径。

## 6. F-05（High）：`/api/tasks/**` 与文件接口只有“头校验”，没有任务归属校验

### 位置

- `TaskController.java:53` 列表/`:62` search、`:69` overview、`:136` get、`:141` delete、`:165` select-defs、`:172` step、`:187` files；
- `TaskService.java:84` `search`、`:93` `findById`、`:129` `create`、`:452` `selectDefs`、`:513` `goToStep`、`:719` `delete`；
- `FileController.java:55` base path、`:222` 单文件下载、`:295` 全量下载、`:318` 勾选下载；
- `TaskRepository.java:51/60` 无身份过滤；`Task.java`/`TaskItem.java`/`TaskFile.java` 无 tenant/user。

### 触发路径

- 任意已登记身份（甚至伪造身份，见 F-01）请求 `/api/tasks?page=0` 得到全部任务；
- 用任意 taskId 调 `/api/tasks/{id}`、`/overview`、`/files` 读取；调 `DELETE`、`select-defs`、`step` 修改/删除；
- 用 `/api/tasks/{id}/files/download` 下载他人文件。

### 影响

- 任务列表/详情/选择/步骤/文件全量跨用户可读写；AI 导航、选择卡、下载都建立在该面上。
- 与 F-02/F-03 是同一根因（任务/作业无 owner），这里是直接 REST 入口的证明。

### 最小修复方向

- 同 F-02：task 聚合增加 owner，所有 repository/service/controller 查询与写操作强制 `tenantId+userId`；
- 文件读取先由 task owner 判定，再读 `task_files`；
- 任务子表（items/files）要么冗余 owner，要么只通过 task owner 检查后访问。

## 7. F-06（Low，并案/纵深防御）：资源锁键只有 taskId，没有 tenant/user

### 位置

- `LeaseKeys.java:57` `task(long taskId)` → `ai:lock:task:<taskId>`；
- `LeaseKeys.java:68` `job(long taskId, String jobType)` → `ai:lock:job:<taskId>:<JOBTYPE>`；
- `ExportLaunchService` / AI 工具通过 taskId 使用这些锁。

### 影响

- 当前 taskId 是全局自增主键，跨租户暂不会“同 id 碰撞”；但锁键本身不携带归属，任何调用方可用他人 taskId 抢/持锁；
- 一旦未来 taskId 改为租户内唯一或允许迁移复用，锁会跨身份互斥；
- 它不能单独造成数据读回，但会放大 F-02/F-03 的越权写。

### 最小修复方向

- 在 owner 校验通过后再取锁；锁键追加 `tenantId:userId`（或使用 owner-scoped 派生键），保持同槽/可读性；
- 不要用“全局 taskId 唯一”作为长期隔离依据。

## 8. 已验证且未发现跨用户问题的边界

以下均为实际阅读调用链后确认，不是按命名推断：

| 边界 | 证据 | 结论 |
| --- | --- | --- |
| 身份上下文 fail-closed | `RequestContextUtils.require()` 无值抛；`TenantKeyScope.currentSegment()` 无身份抛；`RunKeyScope.tag()` / `LocalRunKey.of()` 无身份抛 | 无默认身份、无无身份裸键 |
| 会话记录 | `AiSessionService.keyFor` = `ai:session:<t>:<u>:<sid>`（`AiSessionService.java:128/134`） | 双身份 |
| transcript | `ConversationTranscriptStore.dataKey` = `ai:tx:<t>:<u>:{sid}`（`:465`） | 双身份 |
| 模型记忆 | `RedisChatMemoryRepository.key` = `chat:mem:<t>:<u>:{sid}`（`:330`） | 双身份 |
| context/ledger/events | `RedisContextStateStore` 三键走 `TenantKeyScope.scoped`（`:360-368`） | 双身份 |
| run 快照/状态/pending/ledger/req/decided/fence/seq/xevents | `RunStore.runScopedKey` / `RunKeyScope.tag`（`:1161/1168`），键内 `{t:u:run:<id>}` | 双身份 + run |
| run 读回归属 | `RunStore.readSnapshot` 复核记录 `tenantId/userId`，不匹配按 absent（`:2865`） | 第二层校验 |
| 进程内写出器/互斥/信标 | `LocalRunKey` 键 = `{t:u:run:<id>}`（`LocalRunKey.java:44`） | 双身份 |
| pending/confirm/frontend result | `RunStore.pendingKey` 走 runScoped（`:1204`）；`ConfirmGate` 读取当前身份 pending | 双身份 |
| 取消旗标 | `CancellationRegistry.cancelKey` 走 runScoped（`:128`） | 双身份 |
| 续跑租约/epoch/fence | `RunStore.runLeaseKey`/`runLeaseEpochKey` 走 runScoped（`:1262/1284`） | 双身份 |
| 会话锁 | `SessionGate.gateKey` 走 `TenantKeyScope`（`:119`） | 双身份 |
| clientRequestId | `ClientRequestRegistry.sessionKey` 走 `TenantKeyScope`（`:309`） | 双身份 |
| frame stream/seq/trim/ack | `RedisFrameStore.streamKey/seqKey/trimKey/ackKey` 走 `RunStore.runScopedKey`（`:723/727/734/1116`） | 双身份 |
| SSE 唤醒频道 | `RedisFrameWakeBus.channel` = `ai:wake:<t>:<u>:<runId>`（`:305`） | 双身份 |
| SSE run 打开/重挂 | `AiController.events/probe` 先 `ownedRun`（`:1264/1431`）；`hasOwnArchive` 取消（`:1741`） | 第二层归属 |
| run 列表/详情/待决/续跑 | `AiController.runs/run/pending/resume` 使用 `ownedRun` / `isOwnedOrAbsent`（`:2076/2305/3334/1980`） | 第二层归属 |
| `confirm`/`frontend-tool-result` | 未显式 `ownedRun`，但 pending 读取使用当前身份 runScoped 键（`RunStore:1204`）；B 用 A runId 只会读到 B 的 pending（空） | 当前实现无跨用户，属“仅键面保护”而非第二层显式检查 |
| 会话历史/上下文 | `history` 走 `ConversationTranscriptStore.readPage` 当前身份；`context` 走 `chatMemory.get` 当前身份（`AiController:2435/2941`） | 双身份 |
| 会话销毁 | `AiSessionPurgeService`/`SessionPurgePendingStore`/`SessionPurgeGuard` 全部按 `tenantId+userId` 键与记录身份（`SessionPurgePendingStore:493/500`、`SessionPurgeGuard:140`） | 双身份 |
| 反馈 DB | `ai_feedback` 有 `tenant_id/user_id/created_by`，读写按三元组（`AiFeedback.java:50/57`，`AiController:3414/3460`） | 双身份 |
| 异步续跑/定时器 | `RunIdentityScope.open(snapshot.tenantId,userId)` 全链（`ResumeService`/`ConfirmGate`/`LeaseService`/`SseChatEmitter` 等） | 按记录身份恢复 |
| 启动/手工扫描 | `StartupResumeRunner.lastScanForIdentity` 按条目记录身份切片（`:450`）；`processPipelineCandidate` 按 caller 过滤（`:759`） | 不返回他人 runId |
| runId 来源 | `/chat` 服务端 `UUID.randomUUID()`（`AiController:373`）；`clientRequestId` 不能指定 runId（`ClientRequestRegistry` 头注） | 客户端不可直接选 runId |
| 全局恢复索引 | `ai:recovery:due` 仅系统无身份扫描使用；HTTP 扫描用 identity due 键；成员自带 `t/u/run` | 不向请求面泄露他人 runId |

## 9. 风险排序与修复建议

1. **F-01 的条件性建议**：若生产或不受信环境仍沿用该身份机制，则优先处理；可信身份来源及生产边界须另行确认。当前演示身份切换本身不等于已确认的生产认证漏洞。
2. **F-02/F-03/F-05 的共同根因**：task/job 聚合没有 owner。后续是否增加归属、采用何种归属模型及读写拒绝语义，必须由用户裁决；不能只在一个入口加判断。
3. **F-04 边界**：`/api/jobs/**` 的身份边界和 job→task owner 校验需与归属模型一并审查，避免形成旁路。
4. **F-06（Low，并案）**：不单独作为当前 Medium 漏洞或先行修改锁键；只在归属模型明确后评估纵深防御，不能用全局 taskId 唯一性替代 owner 校验。
5. 后续若用户批准修改，验证应覆盖：A 身份列出/读取/启动/下载/取消 B 的 task/job；A 使用 B 的 sessionId/runId；以及 `/api/jobs` 无头访问。具体预期结果需随归属语义确认。

## 10. 只读与证据边界

- 本报告只基于源码静态阅读与键形/调用链核对；未运行任何测试、未启动服务、未构造真实越权请求。
- 未审计 KB、模型 provider/模型配置、无关业务功能；任务/作业/文件仅审计“AI 工具或前端实际可达”的读取/写入入口。
- 所有“已验证边界”均给出文件与行号；未给出行号的结论不作断言。
