# 大型工具结果与 Artifact 引用：业界一手调研

- 调研日期：2026-12-12
- 范围：Vercel AI SDK、MCP、Letta、OpenAI Responses / Anthropic Context Editing、Google ADK Artifact
- 方法：只读官方文档与指定 commit 的源码；未运行任何示例、未做故障注入。文中“事实”均可按给出的 URL/路径行号复核，“推断”为基于事实的结合判断，“NOT_RUN”为未验证项。

## 0. 版本与坐标

| 项目 | 版本 / commit | 官方入口 |
| --- | --- | --- |
| Vercel AI SDK | `vercel/ai` @ `82a9358f9107c90cea07cc80e1a26089de741ad6`（`refs/heads/main`） | <https://ai-sdk.dev/docs/reference/ai-sdk-ui/prune-messages> |
| MCP | 规范 `2025-11-25` | <https://modelcontextprotocol.io/specification/2025-11-25/server/resources>、<https://modelcontextprotocol.io/specification/2025-11-25/server/tools> |
| Letta | `letta-ai/letta-code` @ `1106798f7eeb3a6672d96341921c0bad6cfb10ef`（`letta-ai/letta` main 仅剩说明，代码已迁移） | <https://docs.letta.com/concepts/memfs/>、<https://docs.letta.com/v1-sdk/memory/archival-memory/> |
| OpenAI Responses | API 参考（页面无 commit，按抓取时内容引用） | <https://platform.openai.com/docs/api-reference/responses/create> |
| Anthropic Context Editing | 文档页（beta `context-management-2025-06-27`） | <https://platform.claude.com/docs/en/build-with-claude/context-editing> |
| Google ADK | `google-adk` `2.16.1` @ `google/adk-python` `c806aed79db20dc9e4cd8ace60ab43e5dbdc2fde` | <https://google.github.io/adk-docs/artifacts/> |

说明：Vercel 的 `mapToolResults` 在该 commit 有源码但**没有**独立文档页（`sitemap.xml` 无此条目，`/docs/reference/ai-sdk-ui/map-tool-results` 返回 404）；因此其行为只引用源码 JSDoc，不以记忆补全。

---

## 1. Vercel AI SDK：`mapToolResults` 与 `pruneMessages`

### 事实

**`mapToolResults`**（`packages/ai/src/messages/map-tool-results.ts`）

- 设计意图直接写在 JSDoc：在不删除 tool exchange 的前提下变换 `tool-result` 输出，用于“截断超大输出或替换为外部存储引用”（`:36-43`）。返回 `undefined` 表示不改；未改动的消息保持原引用（`:41-42`、`:99-101`、`:110-116`）。
- 回调上下文包含 `toolName`、`toolCallId`、`output`、`role`（`tool` 或 provider 执行的 `assistant`）、`messageIndex`、`partIndex`、`exchangesFromEnd`（`:8-26`）。
- `exchangesFromEnd` 按“包含 tool-result 的 exchange”从后往前计数：最近一次为 0（`:21-25`、`:56-66`、`:81`）。这使“最近 N 轮保留原文、更早替换为引用”成为一等能力。
- 只处理 `role` 为 `tool`/`assistant` 且 content 为数组的消息（`:68-79`），因此不会误改 user/system 消息。

**`pruneMessages`**（`packages/ai/src/generate-text/prune-messages.ts`）

- 参数：`reasoning`（`all` / `before-last-message` / `none`）、`toolCalls`（`all` / `before-last-message` / `before-last-${N}-messages` / `none` / 按工具名过滤的数组）、`emptyMessages`（`remove`/`keep`）（`:17-35`）。
- 删的是 `tool-call`、`tool-result`、`tool-approval-request/response` 这些 part（`:166-199`），并维护 `keptToolCallIds`/`keptApprovalIds` 以避免“保留结果却删掉调用”的悬空（`:81-154`）。
- 对被裁剪内容后的连续 reasoning part 做整组删除，避免留下无后续内容的推理块（`:201-256`）。
- 最后可选删除空消息（`:265-267`）。

**`ToolResultOutput` 与 `FileData`**

- `ToolResultOutput` 支持 `text`、`json`、`error-text`、`error-json`、`execution-denied`、`content`（`packages/provider-utils/src/types/content-part.ts:247-360`）。
- `content` 内的 file part 使用 `data: FileData`，而 `FileData` 是判别联合：`{type:'data'|'url'|'reference'|'text'}`（`packages/provider-utils/src/types/file-data.ts:36-48`）；`reference` 是 provider 上传后的引用（`{ [provider]: id }`，见同文件 `:24-27` 注释）。
- 结论（事实）：AI SDK 在模型消息层就区分“内联字节 / URL / provider 引用 / 内联文本”，并允许工具结果携带引用而不是字节。

### 推断

- `mapToolResults` 的“按 exchange 距离”设计，使“窗口内保留、窗口外引用化”不需要自定义消息遍历；但 SDK 不提供引用存储、TTL、鉴权或重新取回工具，这些必须应用侧实现。
- `pruneMessages` 是**删除而非摘要**：被裁掉的工具结果在后续轮次不可恢复（除非应用另有存储）。这与“只存引用”是互补关系：先引用化，再裁剪。

### NOT_RUN

- 未运行该 commit 的示例验证 `mapToolResults` 与 provider 的适配（不同 provider 对 `content`/`file` 的支持差异未测）。

---

## 2. MCP：Resources、`resource_link` 与 embedded resource

### 事实

- Resources 以 **URI** 唯一标识，用于向模型提供文件、数据库 schema 等上下文（`/server/resources`：`Each resource is uniquely identified by a URI`）。
- `resources/read` 返回 `contents` 数组，每项含 `uri`、`mimeType`，正文为 `text` 或二进制（`blob`）（同页 “Reading Resources” 示例）。
- 支持 `resources/subscribe` 与 `notifications/resources/updated`，客户端可订阅资源变化（同页 “Subscriptions”）。
- Resource 带 `annotations`：`audience`（`user`/`assistant`）、`priority`、`lastModified`（同页 “Data Types / Annotations” 与示例）。
- 工具结果的内容类型中，除 text/image/audio 外还有：
  - `resource_link`：返回资源 URI，客户端可订阅或抓取；“tool 返回的 resource link 不保证出现在 `resources/list` 中”（`/server/tools` “Resource Links”）。
  - embedded `resource`：把资源内容嵌入工具结果；使用 embedded resource 的 server **SHOULD** 实现 resources capability（同页 “Embedded Resources”）。
- 两者都沿用 Resource 的 annotations（audience/priority/lastModified）。

### 推断

- MCP 把“引用”和“内嵌”做成同一协议里的两种形态：`resource_link` 适合大结果外置，embedded `resource` 适合必须随结果一起到达的小内容。选择依据应是“客户端能否/是否应去取”和“内容是否必须与本次调用原子到达”，而不是单纯大小。
- `lastModified` 可作为“引用是否过期/是否需要重取”的粗判据，但协议未定义 TTL 或版本号语义（事实：该页未出现 TTL/cache 字样）。

### NOT_RUN

- 未运行 MCP server/client 验证 `resource_link` 在真实宿主中的抓取与授权行为。

---

## 3. Letta：MemFS 与 archival memory

### 事实

**MemFS（当前实现，`letta-code`）**

- 常量：根目录 `.letta`、`agents`、`memory`、`system`，以及 tree 渲染上限（`src/agent/memory-filesystem.ts:25-31`）；渲染入口 `renderMemoryFilesystemTree`（`:255`），根路径展示为 `/memory/`（`:309`）。
- 官方文档：MemFS 是 agent 的长期记忆，本体是 agent 自己的 git 仓库；运行时投影为真实 checkout，agent 用普通文件工具读写；本地编辑在 commit/push 后才成为“到处可见的记忆”。
- 文档明确两种上下文行为：
  - 记忆根目录下的文件**每轮都加载进 system prompt**（身份、偏好、关键规则）；
  - 带自身 `MEMORY.md` 索引的子目录**默认不进上下文**，根 `MEMORY.md` 只列目录名，作为“路标”，需要时再由 agent 读取（“Memory structure” 一节）。
- 文档明确：MemFS 默认**不包含**语义/向量索引，查找靠普通文件搜索与读取。

**archival memory（legacy，Cloud）**

- 定位为“可按语义检索的数据库”，fragments 不能 pin 到上下文窗口，必须通过工具按需查询。
- 工具：`archival_memory_insert`、`archival_memory_search`；REST：`GET/POST/DELETE /v1/agents/{agent_id}/archival-memory`。
- 特征：agent 侧不可轻易修改/删除、存储无实际上限、语义检索、可打标签。

### 推断

- Letta 的“引用”不是 id，而是**路径 + 索引文件**：根目录内容天然常驻，深层内容以目录/文件名作为可发现信号，按需读取。这等价于“用结构化目录做检索索引，避免把全文塞进上下文”。
- MemFS 的 git 语义提供了版本与差异（事实：文档描述 commit/push），但**没有**为单条记忆提供 TTL 或下载权限模型；权限由部署面（Cloud/本地）决定。

### NOT_RUN

- 未运行 Letta agent 验证 MemFS 同步、git 冲突与深层目录按需加载的实际 token 行为。

---

## 4. OpenAI Responses 与 Anthropic Context Editing

### 4.1 OpenAI Responses（事实）

- `input_file` 对象字段：`file_data`（内容）/ `file_id`（已上传文件 ID）/ `file_url`（URL）三者按 API 语义择一（官方仅标为三个 optional 字段，可见文本未写 “exactly one”），另有 `detail`（`auto`/`low`/`high`）、`filename`、`prompt_cache_breakpoint`（`ttl` 可为 `30m`/`12h`）（API 参考 `ResponseInputFile object`）。
- 工具输出是独立 input item：`type: "function_call_output"`，含 `call_id`（对应模型产生的 tool call）与 `output`（同页 `ResponseFunctionToolCallOutputItem`）。
- 响应可带 `previous_response_id` 与 `store`（同页示例），即平台可保存对话状态；`output_text` 的 annotations 可含 `file_citation`，携带 `file_id`、`filename`（同页示例）。
- `truncation` 参数存在（`auto`/`disabled`），属于请求级截断策略（同页响应示例字段）。

### 4.2 Anthropic Context Editing（事实）

- 两条服务端策略：`clear_tool_uses_20250919`（清工具结果）与 `clear_thinking_20251015`（清思考块），在 prompt 到达模型前生效。
- 工具结果清理由“最早的结果开始按时间顺序清除”，每个被清结果替换为**占位文本**告知模型已移除；可配置：
  - `keep: {type: "tool_uses", value: N}` 保留最近 N 次；
  - `clear_at_least: {type: "input_tokens", value: M}` 至少清多少 token；
  - `exclude_tools: [...]` 排除某些工具；
  - `clear_tool_inputs: true` 连同工具调用参数一起清。
- 异步工具（`status: "running"`）**永不被清**，其全部结果也不清，且不计入 `keep`/`trigger`。
- 文档明确：清理会**使 prompt 缓存前缀失效**，应清足够 token 让缓存失效“值得”，否则每次都要付缓存写入成本。
- 客户端 SDK 另有 compaction（生成摘要替换完整历史），文档称服务端策略通常更优。

### 推断

- 两家都把“大工具结果”当上下文问题处理，但方向不同：OpenAI 用 `file_id` 把字节放进平台文件面、上下文只留引用；Anthropic 直接清内容并留占位，**不保证可恢复**。若业务需要“刷新后还能再取”，Anthropic 式清理必须配合外部 artifact 存储，否则只能接受信息丢失。
- `prompt_cache_breakpoint.ttl` 是**缓存**生命周期，不是文件/产物的生命周期；两者不能混用。

### NOT_RUN

- 未调用 Responses API 或 Anthropic beta 端点验证 `file_id` 权限、清理占位文本的实际措辞与缓存失效范围。

---

## 5. 成熟 Agent Artifact 实现：Google ADK ArtifactService

### 事实

- 官方定义：Artifact 是“在某个 scope（session 或 user）内由唯一 filename 标识的二进制数据”，同名重复保存会创建新版本；统一用 `google.genai.types.Part` 表示，核心在 `inline_data`（文档 “What are Artifacts?”）。
- 命名空间：裸文件名绑定 `app_name + user_id + session_id`；`user:` 前缀绑定 `app_name + user_id`，可跨该用户的所有 session 访问；session 列表会返回 `user:` 前缀的条目（文档 “Namespacing (Session vs. User)”）。
- 版本：`save_artifact` 返回自增版本号；`load_artifact(version=None)` 取最新，指定 `version=N` 取特定版本；`list_versions` 列全部版本（文档 “Versioning / Retrieval / Listing Versions”）。
- 生命周期：官方只定义 **scope（session / user）**，**未规定 TTL**；文档明确 Artifact 不直接存在 agent/session state 中，存取由专门的 Artifact Service 管理；session 作用域只描述可见/寻址范围，**不承诺** session 删除会删除 artifact。实际生命周期由 `BaseArtifactService` 的具体实现与部署方决定（源码接口只有 save/load/list/delete/list_versions，无过期语义）。
- 源码：`ArtifactVersion` 含 `version`（单调递增）与创建时间（`src/google/adk/artifacts/base_artifact_service.py:31-65`）；接口含 `save_artifact`（`:89-123`）、`load_artifact`（`:124-150`）、`list_artifact_keys`（`:151-176`）、`delete_artifact`（`:177`）、`list_versions`（`:196`）。
- 实现：`InMemoryArtifactService`、`GcsArtifactService`（Python）、Kotlin 的 `FileArtifactService`（文档 “Available Implementations”）。
- `LoadArtifactsTool` 是关键上下文机制（`src/google/adk/tools/load_artifacts_tool.py`）：
  - 每次 LLM 请求前，把 artifact **名称清单**以指令文本注入（`:536-563`），并要求模型在回答与 artifact 相关的问题前调用 `load_artifacts`；
  - 工具执行后返回状态：`artifact contents temporarily inserted and removed. to access these artifacts, call load_artifacts tool again.`（`:502-505`）；
  - 支持 `process_artifact` / `process_artifact_names` 回调，可过滤、转换（如 DOCX/CSV 抽取文本、二进制替换为安全占位），异常时跳过该 artifact 并记录（`:388-440`）。

### 推断

- ADK 把“引用”落实为**名称清单 + 按需加载 + 临时插入**：上下文只常驻名字，内容在被调用时才进入本次请求，之后移除。这直接避免了“历史里长期携带大字节”。
- 版本号 + 单调递增版本，使“重放时取到的是当时那一版”成为可能；但 ADK 文档未承诺“按会话时点自动重放旧版本”，需调用方显式传 `version`。

### NOT_RUN

- 未运行 ADK 验证 GCS 生命周期、`load_artifacts` 的实际 token 占用与多 artifact 并发加载行为。

---

## 6. 横向对照

| 维度 | Vercel AI SDK | MCP | Letta | OpenAI Responses | Anthropic | Google ADK |
| --- | --- | --- | --- | --- | --- | --- |
| 引用形态 | `FileData.reference` / `url` / `data`；`mapToolResults` 可换成任意 `ToolResultOutput` | `resource_link`（URI）或 embedded `resource` | 文件路径 + `MEMORY.md` 索引 | `file_id` / `file_url` / `file_data` | 无引用，只有占位文本 | artifact `filename` + `version` |
| 上下文常驻什么 | 由应用决定；SDK 提供按 exchange 距离变换 | URI + 元数据（name/description/mime/annotations） | 根文件常驻；子目录只留索引名 | 文件引用与 `function_call_output` | 清除后的占位文本 | 名称清单（`load_artifacts` 注入） |
| 内容何时进入上下文 | 调用方显式 map/prune 后 | 客户端 `resources/read` 或 embedded | 默认根文件每轮；深层按需读 | 每次请求携带 `input_file` | 未清时原样；清理后不可恢复 | 模型调用 `load_artifacts` 时临时插入 |
| 版本/去重 | 无内建版本；可自带 hash | `lastModified`（无版本号） | git commit 历史 | `file_id` 由平台管理 | 无 | 自增版本 + `list_versions` |
| TTL | 无 | 无（协议未定义） | 无（部署面决定） | 缓存 TTL `30m/12h`（非文件 TTL） | 无（清理非删除） | 未规定 TTL；仅 session/user scope，生命周期由 ArtifactService 实现/部署决定（session 删除不承诺删除 artifact） |
| 权限 | 应用责任 | server 侧授权 `resources/read` | 部署面 | 平台文件权限 | 不涉及 | 由 ArtifactService 实现/部署决定 |
| 恢复/重放 | 保留 exchange 使后续请求可携带结果；是否重跑由执行层决定（SDK 不保证） | 重新 read 同一 URI | 重新读文件 | 重新引用 `file_id` | 内容已丢失，只能重新取源 | 重新 `load_artifacts`（可指定版本） |

---

## 7. 五个问题的回答

### Q1 何时外置

**事实支撑**：Vercel 提供 `exchangesFromEnd`，明确面向“最近保留、更早替换”；Anthropic 按 token 阈值清最早结果；ADK 默认只常驻名称、内容按需加载；MCP 区分 link 与 embedded。

**建议（推断）**：按四个条件任一满足即外置：
1. 单条结果超过上下文预算的固定比例（例如 >8–16KB 或 >2k tokens）；
2. 结果类型是文件/表格/二进制（本就不该以文本进上下文）；
3. 结果只在“当时”需要，后续轮次只需知道“做过什么”；
4. 结果已落在业务产物（作业/文件）上，可稳定再取。

反例：小且后续推理要反复引用的结构化结果（如 3 行筛选命中统计）应内联，外置反而增加一次取回。

### Q2 上下文保留哪些引用/摘要/hash

**事实支撑**：ADK 名称清单 + 版本；OpenAI `file_id`；MCP URI + annotations；Vercel `FileData.reference`。

**建议（推断）** 每条外置结果在 transcript 中保留一个稳定信封：
- `artifact_id`（业务侧主键）与 `tool_call_id`（配对模型调用）；
- `name` / `mime` / `size`；
- `sha256`（内容哈希，用于去重与“引用是否同一份”判断）；
- `version`（若业务产物有版本）；
- 一行 `summary`（模型可读，用于不取回也能继续推理）；
- 可选 `preview`（截断到安全长度）。

不要把 base64、完整表格或完整 diff 放进历史；也不要把签名 URL 当长期引用（会过期且携带权限）。

### Q3 工具结果与业务产物如何区分

**事实支撑**：ADK 的 Artifact 独立于 session state；OpenAI `file_id` 是平台文件对象；MCP resource 是独立 URI 资源；Letta 的 archival 与对话分离。

**建议（推断）**：
- **工具结果是观察**：属于某次 run 的 transcript，可被清理、可丢失，不承担长期事实。
- **业务产物是资产**：属于作业/文件域，有独立生命周期、权限、审计与下载入口；其权威在业务表，不在 transcript。
- 工具结果只能**引用**产物（id + hash），不能成为产物的唯一登记处；删除 transcript 不得删除产物，反之亦然。

### Q4 TTL 与下载权限如何协同

**事实支撑**：OpenAI 的 `30m/12h` 是 prompt cache TTL；ADK 只定义 session/user scope、未规定 TTL（生命周期由实现/部署决定）；MCP 由 server 授权 `resources/read`；Anthropic 清理不等于删除。

**建议（推断）**：
- 设两条互不耦合的 TTL：**引用 TTL**（随会话/transcript，如 24h 滑动）与**产物 TTL**（随作业/文件，按业务）。引用过期只让“再取”失败，不删除产物。
- 下载/取回必须走业务鉴权（现有登录 + 租户/用户边界），引用本身不携带凭据；取回端点按 `artifact_id` 现算权限。
- 引用失效返回明确状态（如 410/404 + “需重新生成”），不得静默返回空内容让模型误判“没有数据”。

### Q5 恢复与重放如何避免副作用

**事实支撑**：Vercel 的 `mapToolResults` 只承诺“不删除 tool exchange、可替换 output”，**不承诺**重放不重跑工具；ADK `load_artifacts` 只“临时插入”内容；Anthropic 清理使内容不可恢复。

**建议（推断）**：
- 是否重跑工具由执行层决定：若执行层以历史重放而非重新调用工具，则保留的 exchange 不会触发重跑；SDK 本身不提供该保证，不能把“保留 exchange”当作幂等机制。
- 重放只**重挂引用**（按 `tool_call_id` → `artifact_id` 解析），不重新执行工具/作业/下载。
- 写入型副作用（创建作业、上传、扣费）以幂等键（run id + tool_call_id + 参数 hash）去重；恢复路径命中已有产物时直接复用，不重发。
- 恢复时若引用已过期，呈现“结果不可再取”，而不是重新执行一次可能的非幂等操作。
- 若引用解析失败但产物仍在，可按 `artifact_id` 重新登记引用，不触发新作业。

---

## 8. 对当前场景的建议（导出配置 / 表格文件 / 临时对话）

前提（用户描述）：导出配置、表格/文件、工具结果可能很大；临时对话只存引用，业务作业/文件独立生命周期；目标是降 token、刷新恢复、避免重复执行/下载。

1. **结果信封分层**：`summary`（必填，≤200 字）+ `artifactRef`（id/hash/size/mime/name/version）+ 可选 `preview`。模型默认只读 summary 与 preview；需要明细时调用取回工具。
2. **按 exchange 距离策略**：最近一次工具结果保留原文（或较大 preview），更早一律引用化；这与 Vercel `exchangesFromEnd` 的设计一致，可在应用层实现而不依赖 SDK 特有 API。
3. **产物与引用分表**：作业/文件表存产物与 TTL；对话侧只存引用与摘要（Redis，随会话 TTL）。引用过期只影响“再取”，不影响作业完成与文件下载。
4. **取回端点**：`GET artifact/{id}?hash=...`，鉴权按当前用户/租户；hash 不匹配视为引用失效；返回 410 而不是空。
5. **刷新恢复**：从 transcript 重放引用，按 `tool_call_id` 关联；已有产物直接复用，不重新触发导出/下载；导出作业的“创建”与“下载”分别幂等，恢复路径不得再次 POST 创建。
6. **下载去重**：同一 `artifactId+hash` 的下载 URL 或重定向应幂等；前端缓存以 hash 为键，避免“刷新后重复下载同一产物”。
7. **不要做的事**：不要把签名 URL 写入长期 transcript；不要把大表格转成 base64 存历史；不要在恢复时用“重新执行工具”来补齐丢失的内容。

以上 1–7 为结合事实的工程推断，未在本仓库实现或验证。

---

## 9. 证据边界汇总

- 事实：均来自上表 URL 与列出的源码行；未使用训练记忆补全 API 名称或行为。
- 推断：第 6–8 节的对照结论与建议，均标注为推断。
- NOT_RUN：未运行 Vercel/Letta/ADK 示例，未调用 OpenAI/Anthropic 端点，未做 MCP server/client 联调，未做真实断网/刷新/重复下载故障注入；未验证各实现对超大文件（>10MB）的实际 token 与延迟表现。
- 版本风险：Vercel 行号绑定 `82a9358…`；Letta 行号绑定 `1106798…`；ADK 行号绑定 `c806aed…` 与 `2.16.1`；OpenAI/Anthropic 文档无 commit，后续改版可能使措辞漂移。
