# Sensitive Log and Capability Cleanup Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Delete `ExcerptGuard`, remove direct printing of upstream response bodies and full prompts, and eliminate `supportsToolCalling`, `supportsReasoning` and `thinkingEnabled` configuration branches while keeping normal tool and reasoning flows intact. **The two topics are delivered in separate commits.**

**Architecture:** Stop direct printing at the source instead of redacting it later. Summary uses the same `chatModel` without any advisor and `MessageAggregator` over its `Flux<ChatResponse>`, preserving finish metadata and bypassing direct prompt/RestClient body logging. Tool disclosure is unconditional because the user guarantees model support; reasoning is emitted, persisted and replayed only when actual nonblank `reasoningContent` exists and its provider/model origin matches. **Exception object/stack printing is explicitly outside this cleanup and retains its existing behavior.**

**Tech Stack:** Java 21, Spring AI, WebFlux/RestClient, Vue 3, Redis, Vitest, Playwright, real model and Redis-compatible cluster verification.

**Spec:** Read-only leak reports `agent-t3ikz4sv` and `agent-8ooo7393`, reasoning/config reports `agent-297atl1t` and `agent-yvwfo53i`, independent K3.1 Pro review `agent-wj4ms95v`, plus user instructions “ExcerptGuard 直接删”, “supportsToolCalling、supportsReasoning清理”, “异常打印不管”, “模型肯定支持 tool，不需要校验”, and “两项清理分开提交推送”.

## Global Constraints

- BASE is `773c611bd413a17a55a827187d6bb2ff0a053783`; only `main`, pre-release with no legacy data/protocol compatibility.
- Do not add a tool-capability probe, validation, feature toggle, fallback or pure-QA degradation. Tool schemas and tool rules are always disclosed for a valid AI conversation runtime.
- `extraBody` is opaque JSON. Do not interpret `thinking`, provider-specific fields or any new capability flag.
- Reasoning is displayed and replayed only when actual nonblank `reasoningContent` exists and `ReasoningOrigin.replayAllowed` confirms the same provider/model. Blank or absent content is ignored, never required and never synthesized.
- Do not replace `ExcerptGuard` with another regex sanitizer. Direct printing of response bodies and full prompts must stop at the source.
- **Exception object/stack printing is not in scope.** Do not add exception wrappers, change causes/messages, alter `GlobalExceptionHandler`, `AiController`, `AiConfigWriter`, `AiConnectionProbe` or general exception logging semantics.
- Keep tenant isolation, SSRF protection, key encryption, leases/fence/ledger/idem, retry bounds and all unrelated behavior. No new persistent key, thread pool, protocol or topology branch.
- Work order is Task 1 (sensitive logging) → Task 3A (review, commit, push, regression) → Task 2 (capability configuration starts from Task 3A’s pushed HEAD) → Task 3B (review, commit, push, regression). This prevents cross-topic contamination of `ResilientChatService`. The shared plan document is committed only in Task 3A; `AGENTS.md` and each ledger are updated only in their respective commits. Existing unrelated dirty tests and generated files are excluded from staging.

## Review Focus

- No direct print path may emit upstream response bodies or full prompts, including DEBUG. Exception object/stack logging is explicitly allowed to remain unchanged.
- Summary uses no advisor and must preserve all finish metadata, blank/truncated checks, timeout and tool-disable behavior without reading/writing main conversation memory.
- First turn, resume and recovery must disclose tools without `supportsToolCalling`; no silent plain-QA branch may remain.
- Reasoning replay must depend only on actual content and origin; blank content cannot trigger `AI_REASONING_REPLAY_MISSING`.
- Schema migration must remove all three capability columns (`supports_tool_calling`, `supports_reasoning`, `supports_vision`) and update the V1 guard hash.
- Sensitive logging and capability configuration must be committed and pushed separately with independent reviews and regression evidence.

---

### Task 1: Delete ExcerptGuard and direct body/prompt printing

**Files:**
- Modify: `ResilientChatService.java`, `ContextSummaryClient.java`
- Delete: `backend/src/main/java/com/example/configmgr/ai/run/ExcerptGuard.java`
- Tests: `UpstreamErrorRetryPolicyTest`, `ContextSummaryClientTest` and a new direct-print contract

**Interfaces:**
- `describeForLog` returns only `upstream returned HTTP <status>` or the upstream exception class simple name; it never returns the response body. Other exception object/stack behavior remains unchanged.
- Summary uses `AtomicReference<ChatResponse> aggregated = new AtomicReference<>(); new MessageAggregator().aggregate(runtime.chatModel().stream(prompt), aggregated::set).blockLast(); ChatResponse response = aggregated.get();` and existing blank/length/finish-reason validation instead of `ChatModel.call`. No `ChatClient` or memory advisor is used. The block only drives stream completion; the complete aggregated text and finish metadata are read from the callback result.
- `ExcerptGuard` has no remaining production caller and is deleted with its stale documentation.

- [ ] **Step 1: Write failing direct-print contracts**
  - Use upstream bodies containing an API key, a private key, a user prompt and a tool result. Assert none of those strings is directly printed at WARN/ERROR/INFO/DEBUG, while status/code and run metadata remain.
  - Cover streaming, summary 4xx/5xx, summary missing choices and `turn_retry.reason`. Do not assert or alter exception object/stack printing.
  - Verify multi-chunk aggregation preserves finish reasons, empty stream, blank output, truncation, upstream errors, timeout, tool disablement and no read/write of main conversation memory.
- [ ] **Step 2: Remove direct response-body printing**
  - Remove `getResponseBodyAsString` and `loggableBody` from the AI log path. `describeForLog` uses only status/class metadata; other exception object/stack behavior is unchanged.
  - Delete `ExcerptGuard` and its Javadoc links without introducing a replacement sanitizer.
- [ ] **Step 3: Move summary to metadata-preserving streaming aggregation**
  - Use `MessageAggregator` over `runtime.chatModel().stream(prompt)` and `blockLast()`. Do not use `runtime.chatClient()`, `.content()` or any advisor.
  - Preserve closed-summary, blank, length, tool-disabled and timeout checks. Empty streams produce the existing unavailable outcome.
  - Verify summary 4xx/5xx and empty choices produce only coded failures without a direct prompt/body print. Existing exception object/stack printing is unchanged.
- [ ] **Step 4: Verify GREEN** with the new direct-print contract and all affected existing tests; inspect captured logs rather than only testing method return values.

### Task 2: Remove tool/reasoning capability configuration and derive behavior from actual responses

**Files:**
- Modify: `AiProviderModel.java`, `AiConfigService.java`, `AiProviderRegistry.java`, `ReasoningAwareOpenAiChatModel.java`, `ResilientChatService.java`, `ResumeService.java`, `RunSnapshot.java`, `RunStore.java`, config DTOs/controllers and frontend `apiConfig.ts` / `AiSettingsView.vue` / locale copy / `types/api.ts`
- Delete: `ReasoningReplayMissingException.java`
- Modify: `UpstreamErrorClassifier.java`, `ErrorCodes.java`, `messages_zh.properties`, `messages_en.properties`, both dialect V1 schemas and `MigrationSetGuardTest`
- Tests: config/model/reasoning/resume/snapshot/tool-disclosure and frontend settings tests

**Interfaces:**
- Remove `supportsToolCalling`, `supportsReasoning` and `supports_vision` from DB entities, DTOs, API reads/writes and settings UI. Tool disclosure is unconditional on first turn, resume and recovery.
- Remove `thinkingEnabled`, `requiresReasoningReplay`, `supportsReasoning` constructor/configuration and `RunSnapshot.reasoningReplayEnabled`. Replay uses `ReasoningOrigin.replayAllowed` plus nonblank actual metadata only.
- Remove the complete obsolete `AI_REASONING_REPLAY_MISSING` chain: exception, classifier mapping, error code, localized messages and frontend error-code types.
- `requestExtraBody` remains an opaque JSON object; do not read `thinking` or any provider-specific key.

- [ ] **Step 1: Write failing capability-removal contracts**
  - A runtime with no capability columns still discloses tools on first, resumed and recovered turns and never logs a pure-QA degradation, including `ResumeService` system/KB/capability rules and toolCallbacks.
  - A tool round with blank/absent reasoning does not throw `AI_REASONING_REPLAY_MISSING`; a nonblank same-origin reasoning value is replayed, while cross-origin content is not. Missing `extraBody` and arbitrary `thinking` values do not alter this rule.
  - Settings and provider/model APIs have no capability fields, snapshot serialization/recovery has no `reasoningReplayEnabled`, and a fresh schema reaches V7 without all three columns.
- [ ] **Step 2: Delete capability branches**
  - Delete `supportsToolCalling`/`supportsReasoning`/`supports_vision` from persistence, configuration models, API/UI and environment seeding.
  - Always provide tool schemas and rules on every turn. Remove pure-QA degradation and all `supportsToolCalling` checks, including `ResumeService`.
  - Remove `thinkingEnabled`, `requiresReasoningReplay`, constructor/config support flags, frozen replay fields and the complete `AI_REASONING_REPLAY_MISSING` exception/code/message chain. `replayEligible` uses origin only; `replayableReasoning` accepts only nonblank strings.
- [ ] **Step 3: Update migration and tests**
  - Remove all three V1 columns in both dialects, update V1 guard SHA-256 and fresh H2/PostgreSQL static contracts. Do not add a compatibility migration.
  - Delete or rewrite tests that assert capability toggles, false degradation, thinking-enabled gates, frozen replay flags or the removed error code. Retain normal tool, reasoning and resume assertions.
- [ ] **Step 4: Verify GREEN** with affected backend/frontend tests, typecheck, lint and build.

### Task 3A: Sensitive-log independent commit and validation

**Files:** `AGENTS.md`, `docs/AI对话日志链路追踪手册.md`, relevant delivery/design docs, approved plan and mandatory standards ledger.

- [ ] **Step 1: Synchronize only the logging specifications**
  - Remove `ExcerptGuard` references and state that direct printing of response bodies and full prompts is forbidden at the source. Exception object/stack printing remains unchanged.
- [ ] **Step 2: Independent DeepSeek and K3.1 Pro reviews** of the Task 1 diff and functional-change list; no tests by reviewers.
- [ ] **Step 3: Commit and push by DeepSeek**
  - Run actual backend compilation and IDEA Reformat Code for changed Java files, then review every staged hunk and run v4 fingerprint/check/pre-commit.
  - Commit only Task 1 files and the logging-specific documents/ledger with a Chinese message focused on direct-print cleanup.
- [ ] **Step 4: Post-push regression by DeepSeek**
  - Verify the pushed HEAD with focused direct-print contracts and real summary/upstream scenarios. Capture `com.example.configmgr`, `org.springframework.ai` and `org.springframework.web.client` at INFO/DEBUG and assert no API key, prompt or response body is directly printed. Exception object/stack printing is not evaluated or changed.

### Task 3B: Capability-configuration independent commit and validation

**Files:** `AGENTS.md`, `docs/delivery/06-新项目复用与落地指南.md`, relevant delivery/design docs and mandatory standards ledger. The shared plan document belongs only to Task 3A and is not staged again here.

- [ ] **Step 1: Synchronize only the capability specifications**
  - State that tools are always disclosed, capabilities are not user-configurable, reasoning is response-driven and `extraBody` is opaque. Remove stale capability-flag and pure-QA guidance.
- [ ] **Step 2: Independent DeepSeek and K3.1 Pro reviews** of the Task 2 diff and functional-change list; no tests by reviewers.
- [ ] **Step 3: Real validation by DeepSeek**
  - Rebuild the fixed local database to V7 with a verified backup, configure the real model and verify health, native tool calls, reasoning output and replay without any capability flags.
  - Exercise a tool round with blank reasoning, same-origin reasoning replay, refresh and upstream 401/400/500 responses. Capture logs at INFO/DEBUG and assert no capability degradation is printed.
  - Run the real Redis-compatible multi-instance rolling gate if available; otherwise stop and report the topology as unverified instead of claiming it passed.
- [ ] **Step 4: Commit, push and post-push regression by DeepSeek**
  - Run actual backend compilation and IDEA Reformat Code for changed Java files, then review every staged hunk and run v4 fingerprint/check/pre-commit.
  - Commit only Task 2 files and capability-specific documents/ledger with a Chinese message focused on capability cleanup.
  - Recheck the pushed HEAD with focused tests and the same real-model/log/topology scenarios; record all unexecuted boundaries truthfully.
