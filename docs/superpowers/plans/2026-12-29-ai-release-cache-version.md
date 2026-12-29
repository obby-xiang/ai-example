# AI 发布缓存版本隔离 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 发包时通过一个写死在代码中的发布版本号，让模型清单与知识库 Redis 缓存自动切换到新命名空间并从权威数据源重建。

**Architecture:** 新增唯一发布缓存版本常量，拼入 `AiModelCatalog` 与 `KbCache` 的全部缓存 Key。模型配置进程内快照和运行实例仍由重启自然清空，不增加代码；AI 对话及运行数据不改。旧 Key 沿用现有 TTL 自然过期，不读取 Redis 全局版本、不清库、不扫描删除。

**Tech Stack:** Java 21、Spring Data Redis、JUnit、AssertJ、Maven。

**Spec:** 用户已批准“只处理模型配置缓存和知识库缓存；发布版本写入缓存 Key，旧缓存 TTL 自然淘汰；AI 对话方案不讨论、不修改”。

## Global Constraints

- 仅修改模型清单缓存和知识库缓存的 Key 及其直接测试、必要注释；不改业务逻辑、缓存值格式、TTL、刷新、重建、降级或 API。
- 同一个发布版本常量写死在代码中，初始值为 `v1`；后续需要发版刷新时只递增该常量。
- 保留 KB manifest 与刷新锁的 Redis Cluster hash tag 同槽约束，保留全部单键/同槽 Lua 语义。
- 禁止修改 AI 对话、会话、历史、任务、运行状态等数据，禁止 `FLUSHDB/FLUSHALL/KEYS/SCAN` 和主动批量删除。
- 测试先失败后通过；只允许运行本次相关测试类及提交门禁，不启动服务、不做真实模型或浏览器测试。

## Review Focus

- 模型清单 Key 必须在读写两处一致地包含版本，避免写新读旧；由 `AiModelCatalogTest` 固定完整 Key。
- KB 正文、索引、manifest、generation、refresh lock 必须全部切换命名空间；由 `KbCacheTest` 固定完整 Key。
- KB lock 的 hash tag 必须等于版本化后的 manifest Key；由 `KbCacheTest` 明确断言。
- 版本常量只能有一个事实源，两个缓存域不得各自维护可能漏改的副本；由生产引用和测试共同固定。
- 发版只产生冷缓存重建，不改变命中结果；运行现有 `AiModelCatalogTest`、`KbCacheTest`、`CachedKbSourceTest`、`RedisKbCacheStoreScriptTest` 回归。

---

### Task 1: 发布缓存版本隔离

**Files:**
- Create: `backend/src/main/java/com/example/configmgr/ai/config/AiReleaseCacheVersion.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/config/AiModelCatalog.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/config/AiProperties.java`（仅同步缓存 Key 注释）
- Modify: `backend/src/main/java/com/example/configmgr/ai/kb/KbCache.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/config/AiModelCatalogTest.java`
- Test: `backend/src/test/java/com/example/configmgr/ai/kb/KbCacheTest.java`

**Interfaces:**
- Produces: `AiReleaseCacheVersion.CURRENT`，类型 `String`，当前值 `v1`。
- Produces: `AiModelCatalog.CACHE_KEY_PREFIX = "ai:cfg:models:v1:"`。
- Produces: KB Key 分别为 `kb:cache:v1:doc:<id>`、`kb:cache:v1:docs`、`kb:cache:v1:manifest`、`kb:cache:v1:manifest:generation`、`kb:cache:v1:{kb:cache:v1:manifest}:refresh:lock`。

- [ ] **Step 1: 写失败测试**

在 `AiModelCatalogTest` 固定版本化前缀和读写 Key；在 `KbCacheTest` 固定上述五个 Key，并断言 lock hash tag 与 `MANIFEST_KEY` 完全一致。

- [ ] **Step 2: 运行测试确认失败**

Run: `mvn -f backend/pom.xml -Dtest=AiModelCatalogTest,KbCacheTest test`
Expected: FAIL，实际仍为未版本化的旧 Key。

- [ ] **Step 3: 实施最小修改**

新增只含 `CURRENT = "v1"` 的最终常量类，并在 Javadoc 写明“需要发版刷新模型清单和知识库缓存时递增版本；不要加入对话数据”。在两个生产类中复用该常量生成 Key，同步更新 Key 注释，不改其他逻辑。

- [ ] **Step 4: 运行直接测试确认通过**

Run: `mvn -f backend/pom.xml -Dtest=AiModelCatalogTest,KbCacheTest test`
Expected: PASS，0 failures，0 errors。

- [ ] **Step 5: 运行相关知识库回归**

Run: `mvn -f backend/pom.xml -Dtest=AiModelCatalogTest,KbCacheTest,CachedKbSourceTest,RedisKbCacheStoreScriptTest test`
Expected: 全部 PASS；若出现失败，逐项判断本批回归还是 BASE 既有问题，不得冒称通过。

- [ ] **Step 6: 编译、审查并提交**

按项目规范执行 IDEA Reformat（`optimizeImports=false`）、生产编译、逐 hunk standards 记录、`check-d6-sync --standards` 和 pre-commit；独立 DeepSeek 与新的 K3.1 Pro 审查全部通过后，由 DeepSeek 使用中文提交信息提交并推送 `origin HEAD:main`。
