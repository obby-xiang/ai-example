# SSE Delivery Reliability Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Close the independently confirmed wake-subscription, drive-lifecycle and replay-tail frame-loss gaps in current `main`, without changing the already approved resume/recovery design or duplicating the existing `isResuming` check.

**Architecture:** Keep the existing archive, `lastSeq` replay, 30-second reconcile, lease/fence and resume-notify mechanisms as authoritative fallbacks. Add bounded in-process recovery only: wake publication retry, forced re-subscription, generation-safe drive exit and a per-subscriber bounded replay-live buffer. Work is sequential because `RedisFrameWakeBus` / `FrameWakeListener` interfaces must stabilize before `SseChatEmitter` consumes them.

**Tech Stack:** Java 21, Spring Boot, Redis Pub/Sub, SSE, JUnit, Playwright, real Redis for integration verification.

**Spec:** Current-main read-only evidence reports `agent-d0q0hfhd` (wake/drive) and `agent-i2on5jct` (replay), current resume plan `docs/delivery/ai-dialogue-resume-notification-recovery-plan-2026-12-15.md`, and `origin/main-new:docs/delivery/htax-multi-instance-sse-stuck-remediation-plan-2026-12-12.md` for problem definitions only, not code transplantation.

## Global Constraints

- BASE is `f63912fe6894739b9b966130c2d14e73fc81a108`; only `main`, no other branch and no wholesale htax code copy.
- Do not change `ResumeNotify*`, decided/claim/fence/ledger/idem, lease TTL, 26h content TTL, pending schema, `isStillDriving` or `ResumeService.isResuming`; fix2 is already present.
- No new persistent key, TTL, thread pool, topology branch, SSE frame type or business protocol. Reuse existing bounded executors and 30-second archive reconcile.
- Notifications remain hints only. Archive and pending facts remain authoritative; no forced success terminal or duplicate delivery.
- Preserve `driveGeneration`, terminal grace, wake promotion, replay pagination, degraded replay and existing queue ordering semantics.
- Tasks 1 → 2 → 3 are sequential. Independent DeepSeek and K3.1 Pro reviews must pass before commit. Existing unrelated dirty tests and generated files are excluded from staging.

## Review Focus

- A failed first subscription must recover without a new attach; a subscription that was never subscribed, or is SUSPENDED, must not be force-resubscribed.
- A stale drive exit must not clear a newer drive’s state; `driveGeneration` and terminal grace must continue to work.
- Replay-active live frames must not be appended behind older replay pages; after tail confirmation they must flush in ascending `seq` with `wakeFloor` deduplication.
- Buffer overflow must evict explicitly, and close/abort must clear buffered frames and counters.
- Publication retry must preserve the newest sequence and must not create another executor, persistent retry key or unbounded loop.

---

### Task 1: Bounded wake publication and subscription recovery

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/RedisFrameWakeBus.java`
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/FrameWakeListener.java`
- Test: corresponding `RedisFrameWakeBusTest` and `FrameWakeListenerTest`

**Interfaces:**
- `RedisFrameWakeBus.publishNow(...)` returns `boolean`; per-wave attempts are at most 3 with 50ms then 150ms waits.
- `FrameWakeListener.resubscribe(String runId, WakeTarget target)` returns `boolean`; `isRegistered(...)` is true only for a live, confirmed, non-resubscribing subscription with a non-null handle.

- [ ] **Step 1: Write failing recovery and concurrency tests**
  - Publish fails twice then succeeds: calls use 50ms/150ms bounded waits and the newest upper bound wins; three failures stop without another attempt.
  - A lost handle makes `isRegistered=false`; concurrent `resubscribe`/`ensure`, `unregister`/`reattach`, stale callbacks, and a wake published between close and install leave exactly one valid replacement and no lost target or upper bound.
  - Install failure leaves `subscription=null` and `resubscribing=false`, retains targets, and permits the next bounded retry.
- [ ] **Step 2: Verify RED** with the two named test classes; current `publishNow` only warns and there is no `resubscribe` API or resubscribe/ensure state migration.
- [ ] **Step 3: Implement bounded publication retry**
  - Add per-channel `attempts`, `retryAtMs` and `attemptedSeq` to `PublishState`; keep retry state in memory only.
  - On failure, requeue only if the failed seq is still the newest; use `state.wait` for 50/150ms and stop after three attempts with a contextual WARN. Preserve newer pending sequences and existing coalescing/terminal behavior.
- [ ] **Step 4: Implement an atomic forced-subscription lifecycle**
  - Transition `SUBSCRIBED/SUBSCRIBING → RESUBSCRIBING` before closing the old handle. During that state, `ensure`/`resubscribe` returns false without installing a second handle and `isRegistered` is false; the old handle closes outside the lock before exactly one install.
  - On success, transition to `SUBSCRIBED` with the new handle; on failure, clear the handle and resubscribe flag while retaining targets for retry. If targets became empty, cancel/close the replacement instead of leaking it.
  - A callback first coalesces its upper bound into the existing per-key `pendingWakeUpper`; only then does bucket identity+generation decide whether direct delivery is allowed. A stale callback therefore cannot deliver, but its upper bound remains available for an immediate onWake/archive-reconcile after installation. This is notification state only, not a new fact source.
  - Forced-rebuild failure uses the same bounded 5/10/20/40/60s caller retry cadence as first subscription, with no new executor.
- [ ] **Step 5: Verify GREEN** with the same tests and existing wake/listener tests, including deterministic resubscribe/ensure, unregister/reattach, stale callback, close-to-install wake and failed-install retry cases.

### Task 2: Drive exit, wake liveness and replay-live buffering in SseChatEmitter

**Files:**
- Modify: `backend/src/main/java/com/example/configmgr/ai/run/SseChatEmitter.java`
- Modify only the two `ResilientChatService.chat` / `driveResumed` call sites required for `beginDrive/endDrive`
- Test: `SseChatEmitterWakeRecoveryTest`, `SseChatEmitterDriveLifecycleTest`, `SseChatEmitterReplayLiveBufferTest`

**Interfaces:**
- `public long beginDrive()` returns the current `driveGeneration`; `public void endDrive(long generation)` resets only that same generation and restores `syncAttachKeepalive()`.
- `beginDrive` keeps its current terminal-floor and generation side effects. Both call sites invoke `endDrive(token)` in `finally`.
- `Subscription.replayLivePending` is a separate bounded deque of `(seq,payload)`; unique live frames count once toward the existing `liveQueued` capacity.

- [ ] **Step 1: Write failing drive and first-subscription tests**
  - A failed first subscription retries at 5/10/20/40/60s without a new attach and caps at 60s.
  - No prior wake or SUSPENDED means no force; a prior wake plus unread frames plus 10s silence plus 60s since the last force triggers exactly one Task 1 `resubscribe`, while a real wake restores the 30s reconcile.
  - A stale `endDrive(oldGeneration)` does not clear a newer drive; the matching exit restores attach keepalive without changing terminal grace.
- [ ] **Step 2: Verify RED** with the named test classes, then implement generation-safe `beginDrive/endDrive` and wake-liveness fields/gates. Call Task 1 `resubscribe`, never direct-container or topology probing.
- [ ] **Step 3: Write failing replay-tail and capacity tests**
  - Use a deterministic lock-free-read/then-lock merge race: a live frame arriving before `tailConfirmed` is buffered, and after merge it is delivered exactly once in ascending seq alongside archived frames.
  - The same `seq` arriving through `fanOutToSubscribers`, `processWakePage` and `deliverReconciledPage` is deduplicated before capacity accounting; a buffer exactly at capacity accepts only unique frames, while the next unique frame evicts explicitly.
  - Include a terminal frame in the buffer, degraded completion, close/abort cleanup and a second unique-frame arrival during flush.
- [ ] **Step 4: Implement atomic replay-live buffering and flushing**
  - In the three `replayActive` branches, call `bufferReplayLiveLocked`: first reject `seq<=wakeFloor` and any seq already buffered, then check capacity. A duplicate never increments `liveQueued`; a unique frame increments once.
  - `tailConfirmed` merge, ordered flush and `replayActive=false` happen in one `emitLock` critical section. No direct delivery is enabled before flush completes. Every degraded replay exit that can continue live delivery performs the same flush; only close/eviction abort clears the buffer.
  - Flush by ascending seq, deduplicate again with `wakeFloor`, and move frames into `queue` without incrementing the already-counted live total. Preserve heartbeats, terminal grace and degraded replay behavior.
- [ ] **Step 5: Verify GREEN** with drive, wake and replay tests plus existing `SseChatEmitter`/reattach/replay contract tests, including the deterministic tail race, three-path duplicate seq, exact-capacity, terminal-buffer, degraded completion and close/abort cases.

### Task 3: Independent review, mandatory topology gate and final regression

**Files:** the approved plan, implementation/test reports, current normative delivery notes and mandatory standards review record.

- [ ] **Step 1: Independent DeepSeek review** of actual diffs and each report’s functional-change list, then independent K3.1 Pro review.
- [ ] **Step 2: Mandatory pre-commit real-topology verification by DeepSeek**
  - Use a real Redis Cluster and at least two service instances for controlled replacement/rolling while replay, live output and terminal delivery are in flight.
  - Assert no missing, duplicate or out-of-order frames, at most one valid replacement subscription, no second model/tool execution, no terminal resurrection and bounded recovery. Record instance identities, replacement times and lease/drive generations, and inspect both instances’ ERROR/WARN entries with trace/screenshots.
  - Also run first-subscribe failure recovery, publish failure recovery, drive exit after terminal/suspend/error and the deterministic replay-tail race, plus browser refresh during replay and terminal completion.
  - This Cluster/multi-instance rolling gate is mandatory before commit. If the environment is unavailable, stop and report it as unverified; standalone Redis 6391 cannot substitute and no commit is allowed on that basis.
- [ ] **Step 3: Commit and push by DeepSeek only after the gate passes**
  - Stage only approved files and the standards ledger; review every hunk, run v4 fingerprint/check/pre-commit, use a Chinese commit message and push `origin main`.
  - Record full-suite results honestly, including existing backend hang/front-end failures and every other unexecuted boundary.
- [ ] **Step 4: Independent DeepSeek post-push regression**
  - Recheck the exact pushed HEAD with focused contracts and the real Cluster rolling gate; report results and any remaining unverified boundaries without modifying code.
