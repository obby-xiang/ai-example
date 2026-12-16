# Remove AI Feedback Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Completely remove thumbs-up/thumbs-down feedback from the product, including UI, APIs, Redis lifecycle, persistence migrations, tests and current specifications, while preserving shared editing/copying, session and log-redaction behavior.

**Architecture:** Delete the feedback vertical slice rather than hiding its buttons. Keep shared infrastructure and move `ExcerptGuard` unchanged into the AI run domain, whose logging path remains its sole production consumer. Because the project is pre-release and explicitly rejects legacy compatibility, remove feedback from the baseline schema and delete the V8 drop migration; rebuild only the fixed local regression database from a verified backup for final validation.

**Tech Stack:** Vue 3, TypeScript, Pinia, Java 21, Spring Boot, Flyway, Redis, Vitest, Playwright, Maven.

**Spec:** User instruction “赞/踩的功能去掉，相关代码都要删掉，开始施工”; read-only inventories in session agents `agent-f2w2jbgs` and `agent-df6jlgua`.

## Global Constraints

- Only `main`; no compatibility branches, migration adapters, dual reads/writes or runtime feedback cleanup protocol.
- Use Read + Edit for content changes; no codemods, scripted source rewriting or frontend IDEA formatting.
- Preserve `ExcerptGuard.isSensitive` behavior exactly; do not delete shared button styles, grapheme helpers, condition `LIKE`, copy feedback, session purge or identity mechanisms.
- Do not mass-rewrite historical research/evidence/decision archives or demo files. Update only current normative documentation and current test/performance assets.
- Before editing, save the existing diff of `frontend/tests/ai-panel-parts-render.spec.ts` to `<external-temp>/_feedback-removal/pre-existing-ai-panel-parts-render.diff`. Preserve every unrelated hunk; at commit, stage only this plan’s hunks in that file and leave unrelated changes unstaged.
- Task 1 and Task 2 may run in parallel. Task 3 starts only after Task 2; Task 4 starts only after Tasks 1–3; review, staging, commit and regression in Task 5 are sequential.
- No commit until independent DeepSeek review and independent K3.1 Pro review both approve the actual diff.

## Review Focus

- GET and POST feedback endpoints and the history field must be absent, not merely hidden; Task 1 adds failing removal contracts first.
- Session purge/renewal must keep every non-feedback key and correct pipeline cardinality; Tasks 1 and 5 verify this in unit tests and real Redis.
- Editing/copying/continue controls and log redaction must remain unchanged; Tasks 1, 2 and 5 run focused checks.
- Fresh H2/PostgreSQL baselines must never contain `ai_feedback`; Task 1 updates the migration contract test before deleting V8.
- Removing the API method must not break unrelated test mocks or identity-header assertions; Task 3 checks all former sites and retains those assertions on a live protected endpoint.

---

### Task 1: Backend feedback slice and schema removal

**Files:**
- Delete: `backend/src/main/java/com/example/configmgr/ai/feedback/RedisFeedbackStore.java`
- Move unchanged behavior: `backend/src/main/java/com/example/configmgr/ai/feedback/ExcerptGuard.java` → `backend/src/main/java/com/example/configmgr/ai/run/ExcerptGuard.java`
- Modify: `AiController.java`, `ResilientChatService.java`, `SessionActivityRenewal.java`, `SessionKeyRegistry.java`, `AiSessionPurgeService.java`, `AiSessionPurgeController.java`
- Modify both dialects: `db/migration/V1__schema.sql`, `db/postgresql/V1__schema.sql`
- Delete both dialects: `V8__drop_ai_feedback.sql`
- Tests: replace feedback behavior tests with removal contract tests; update history, purge, renewal and tenant-isolation tests

**Interfaces:**
- Consumes: existing session identity, activity renewal and purge APIs.
- Produces: no GET/POST `/api/ai/feedback` mapping and no `feedbacks` member in history; `ai.run.ExcerptGuard.isSensitive(String)` retains its existing signature and result.

- [ ] **Step 1: Write failing removal contracts**
  - Replace `AiControllerFeedbackTest` with `AiControllerFeedbackRemovalTest`: preserve the existing GET 404 contract, add POST 404, and assert a successful history response has no `feedbacks` member.
  - Replace `AiFeedbackDropMigrationTest` with `AiFeedbackSchemaRemovalTest`: fresh H2/PostgreSQL baselines reach V7 and never create `ai_feedback`.
- [ ] **Step 2: Verify RED** using the two named test classes; expected failures are the live POST mapping/history member and existing V8 migration, while GET 404 already passes.
- [ ] **Step 3: Delete the vertical slice**
  - Remove controller endpoint, feedback-only helpers/injections/history projection, Redis store, renewal key, key-registry entry and purge existence/deletion branch.
  - Move `ExcerptGuard` without changing its method or redaction logic; update its consumer import and current comments.
  - Remove the V1 table definition and both V8 files. Add no replacement migration or runtime cleanup.
- [ ] **Step 4: Update tests and verify GREEN**
  - Delete `RedisFeedbackStoreTest`; remove feedback assertions from shared history/purge/renewal/isolation tests while preserving their other cases.
  - Run the two removal contracts plus `AiControllerHistoryTranscriptTest`, `AiSessionPurgeServiceTest`, `SessionActivityRenewalTest`, `TenantCancelIsolationTest`, `MigrationSetGuardTest` after updating the V1–V7 baseline and current V1 fingerprint assertions.
- [ ] **Step 5: Compile and audit**
  - Run `mvn -o -q -s maven-settings.xml -DskipTests package`.
  - Confirm no active `RedisFeedbackStore`, `ai:fb:` or feedback mapping remains; only explicit removal contracts and historical text may mention the removed feature.

### Task 2: Frontend production feedback slice removal

**Files:**
- Delete: `frontend/src/utils/feedback.ts`
- Modify: `AiPanel.vue`, `stores/ai.ts`, `api/ai.ts`, `types/ai.ts`, `locales/zh-CN.json`, `locales/en-US.json`
- Test: `frontend/tests/ai-panel-parts-render.spec.ts` and focused panel recovery tests

**Interfaces:**
- Consumes: existing message rendering, history and shared action-button styles.
- Produces: no feedback buttons, request action, history field or local feedback cache; copy/edit/continue behavior is unchanged.

- [ ] **Step 1: Write failing UI contract**
  - Add a focused assertion that assistant actions contain no `feedback-up-*` / `feedback-down-*`, and the real API export has no `feedbackSubmit` member.
- [ ] **Step 2: Verify RED** using the focused test name; current buttons/API export must cause the failure.
- [ ] **Step 3: Delete the production slice**
  - Remove buttons/SVG, state, watchers, operation sequencing, rating actions, cache helpers, store submission/history merge, request DTO/method, history/message fields, four locale keys and feedback-only style constants.
  - Preserve shared styles, `takeGraphemePrefix`, copy/edit/continue and all non-feedback history fields.
- [ ] **Step 4: Verify GREEN** using the same focused test, then run focused panel/recovery tests, typecheck and build.

### Task 3: Frontend tests and E2E cleanup

**Files:**
- Modify: feedback-specific cases in `ai-panel-parts-render.spec.ts`, `ai-approved-fixes.spec.ts`, `ai-form-unsubmitted-draft.spec.ts`, `recovery-terminal-panel.spec.ts`, `ai-tenant-identity-headers.spec.ts` and history fixtures
- Modify: every other test file containing a `feedbackSubmit` mock, without changing unrelated assertions
- Modify: `frontend/e2e/13-nfezui.spec.ts` and `frontend/e2e/support/helpers-nfezui.ts`

**Interfaces:**
- Consumes: Task 2 production API and history shape.
- Produces: no behavior test or mock that depends on the deleted method; session deletion and identity-header tests retain their original protection assertions.

- [ ] **Step 1: Remove dedicated feedback behavior tests and mocks**
  - Delete rating/cancel/rollback/cache/restore/excerpt cases and the F01/F02/F03/F02b/F10 E2E scenarios.
  - Remove the 85 incidental mock declarations/reset/default values and `feedbacks: {}` fixture members only where they are no longer required.
- [ ] **Step 2: Preserve shared scenarios**
  - In N04 and recovery/action-style tests, retain session purge and shared button assertions using copy/edit anchors instead of feedback anchors.
  - In `ai-tenant-identity-headers.spec.ts`, replace the feedback request with `GET /api/ai/history/{sessionId}` and retain the exact tenant/user header assertions.
  - Remove feedback Redis helpers; do not alter unrelated helpers or tests.
- [ ] **Step 3: Verify**
  - Run `npm test`, typecheck, lint and build. Record actual pre-existing failures; do not claim a green suite unless the output proves it.
  - Audit all former mock sites for stale identifiers and accidental deletion of neighboring mock methods.

### Task 4: Current documentation and performance assets

**Files:**
- Modify: `AGENTS.md`, `docs/delivery/development-standards.md`, `docs/delivery/06-新项目复用与落地指南.md`, `docs/02-需求设计文档-v2.2-冻结版.md`, `docs/03-技术方案文档-v2.1.md`, `docs/AI对话日志链路追踪手册.md`, `docs/research/设计-真机E2E用例全集-2026-10-23.md`
- Modify: `scripts/perf/ai-api/core-coverage.mjs`, `scripts/perf/ai-api/README.md`, `scripts/perf/redis/.env.example`, `scripts/perf/redis/README.md`, `scripts/perf/redis/perf_redis/api.py`, `scripts/perf/redis/perf_redis/cleanup.py`, `scripts/perf/redis/perf_redis/generate.py`, `scripts/perf/redis/perf_redis/verify.py`, `scripts/perf/redis/perf_redis/scenarios.py`, `scripts/perf/redis/perf_redis/envcfg.py`, `scripts/perf/redis/perf_redis/manifest.py`, `scripts/perf/redis/perf_redis/report.py`
- Modify: `scripts/verification/ai-terminal-recovery-browser.mjs`, `scripts/verification/ai-tool-card-recovery-browser.mjs`, `docs/verification/AI对话恢复与导出内容验收-2026-11-08.md`, `docs/verification/AI对话独立复测清单-2026-11-05.md`

**Interfaces:**
- Consumes: Tasks 1–3 final behavior.
- Produces: current specification and performance scenarios with no active feedback contract; historical archives remain historical.

- [ ] **Step 1: Remove active feedback references**
  - Remove Redis `ai:fb` lifecycle, POST/GET feedback endpoints, history fields, feedback package and V8 claims from current documents.
  - State that conversation feedback is not offered; do not replace it with a new storage or configuration mechanism.
  - Remove feedback load/cancel/list steps and stale GET calls from performance assets while preserving other coverage and bounded cleanup.
- [ ] **Step 2: Cross-check**
  - Compare documentation with the actual diff and verify no current document instructs reuse of the removed slice.

### Task 5: Independent review, commit and regression

**Files:** all preceding files plus the mandatory standards review record/archive.

- [ ] **Step 1: Independent DeepSeek review** of the actual diff and each implementation report’s functional-change list.
- [ ] **Step 2: Independent K3.1 Pro review** after DeepSeek approval; no test execution by reviewers.
- [ ] **Step 3: Commit and push by DeepSeek**
  - Stage approved files and the standards ledger. For `frontend/tests/ai-panel-parts-render.spec.ts`, compare against `<external-temp>/_feedback-removal/pre-existing-ai-panel-parts-render.diff` and use hunk-level staging so only this plan’s changes enter the commit; unrelated hunks remain unstaged.
  - Review every staged hunk, run the v4 fingerprint/check/pre-commit gates, use a Chinese commit message and push `origin main`.
- [ ] **Step 4: Final regression by DeepSeek**
  - Run removal contracts, affected backend tests, frontend suite/typecheck/lint/build and the focused N04 Playwright scenario.
  - Back up the fixed local htax database before rebuilding it to V7; restore real provider/tool/reasoning configuration for a browser smoke check without reading or printing secrets.
  - Assert `http://127.0.0.1:8081/api/ai/health` returns `available:true`, `code:AI_AVAILABLE`, `model:deepseek-flash` and `redis.available:true`; assert the frontend `http://127.0.0.1:5202/` and `/api/ai/tools` proxy both return HTTP 200.
  - Verify no feedback controls, GET/POST return 404, history has no `feedbacks`, fresh schema has no `ai_feedback`, and editing/copying/session purge still work.
  - With real Redis, capture non-feedback session keys and TTL before/after activity and destruction, prove renewal/deletion still works and no operation creates `ai:fb:` keys.
  - Capture actual log-redaction output showing the sensitive source text is absent, and inspect all startup/runtime ERROR/WARN entries with their cause and evidence location recorded.
  - Record every unrelated existing failure and all unexecuted boundaries truthfully.
