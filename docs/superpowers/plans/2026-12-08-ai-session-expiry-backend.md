# AI Session Expiry Backend Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 提供不续期的会话状态查询，并阻止已有会话过期后被 `/chat` 静默重建和继续发送。

**Architecture:** 状态接口只读现有 session 口子和 purge guard；已有会话发送使用明确 expectExisting 契约，服务端在创建口子的真实调用链上失败关闭。新会话首次发送仍走现有 ensure 创建路径。

**Tech Stack:** Java 21、Spring Boot、Spring Data Redis、JUnit 5、Mockito。

**Spec:** `docs/superpowers/specs/2026-12-08-ai-composer-card-expiry-design.md`

## Global Constraints

- 状态检查不得调用 ensure/register/refreshUserActivity/touchActiveRun，不得续 TTL。
- 状态仅 `ALIVE | EXPIRED | PURGED`；Redis/服务异常必须 503/UNKNOWN，不得返回 EXPIRED。
- 已有会话 `/chat` 过期返回 `SESSION_EXPIRED`，不得重建旧 sessionId，不得产生消息/run 副作用。
- 首次新会话发送保持正常创建；不考虑旧协议兼容。
- 每个新增或修改测试一次一个方法，先 RED 后 GREEN；Read + Edit 精确修改。

## Review Focus

- ALIVE 查询不续 TTL；Task 1 单点验证无写命令。
- Redis 故障不冒充过期；Task 1 单点验证 503。
- 检查与 ensure 之间过期不得静默复活；Task 2 在真实 ensure 链路验证。
- 新会话首次发送仍能创建；Task 2 回归单点。
- 多租户同 sessionId 不串状态；Task 1 身份隔离单点。

### Task 1: 只读会话状态

**Files:** 现有 `AiSessionService`、`AiController`/会话控制器、`ErrorCode` 及对应测试。

**Interfaces:** `GET /api/ai/session/{sessionId}/status` → `{state: "ALIVE" | "EXPIRED" | "PURGED"}`。

- [ ] 写 ALIVE、EXPIRED、PURGED、Redis 异常、身份隔离单点并分别观察 RED。
- [ ] 实现只读状态投影，不新增存储、不续 TTL；异常按现有 AiStateUnavailableException 映射。
- [ ] 分别运行单点观察 GREEN。

### Task 2: 已有会话发送过期拦截

**Files:** 现有 ChatRequest、`ResilientChatService`、`AiSessionService`、`AiController`、`ErrorCode` 及对应测试。

**Interfaces:** ChatRequest 增加 `expectExistingSession: Boolean`；已有会话过期返回 410 `SESSION_EXPIRED`。

- [ ] 写已有会话缺失时 410 且无消息/run 副作用、ensure 竞态不复活、首次新会话正常创建单点并观察 RED。
- [ ] 在真实口子创建链路上实现 expectExisting 失败关闭；不新增第二套状态机或永久墓碑。
- [ ] 分别运行单点观察 GREEN，并执行实际 test-compile。

### Task 3: 交付证据

- [ ] 刷新功能逻辑变化清单、RED/GREEN、NOT_RUN 与归档 diff/stat。
- [ ] 独立 DeepSeek 逐 hunk 审查后由 K3.1 Pro 终审；真实 Redis/Cluster/多实例未运行则明确 NOT_RUN。
