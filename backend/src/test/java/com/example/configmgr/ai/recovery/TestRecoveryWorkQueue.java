package com.example.configmgr.ai.recovery;

import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;

import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 单元测试用内存恢复 work 队列：保留 offer/claim/CAS 语义，并通过注入的延迟调度器驱动重试。
 */
public class TestRecoveryWorkQueue implements RecoveryWorkQueue {

    @FunctionalInterface
    public interface Scheduler {

        AutoCloseable schedule(Runnable task, Duration delay);

    }

    private Scheduler scheduler;
    private final Map<String, Map<String, RecoveryChain>> work = new LinkedHashMap<>();
    private final Map<String, Long> revisions = new LinkedHashMap<>();
    private final Map<String, ClaimState> claims = new LinkedHashMap<>();
    private final Map<RecoveryChainType, RecoveryWorkHandler> handlers = new EnumMap<>(RecoveryChainType.class);
    private final AtomicLong epochSeq = new AtomicLong();
    private final AtomicLong ownerSeq = new AtomicLong();

    protected TestRecoveryWorkQueue() {
    }

    public TestRecoveryWorkQueue(Scheduler scheduler) {
        this.scheduler = scheduler;
    }

    protected void setScheduler(Scheduler scheduler) {
        this.scheduler = scheduler;
    }

    @Override
    public synchronized RecoveryOfferResult offer(TenantUser identity, String runId, RecoveryChain chain) {
        return doOffer(identity, runId, chain, false, false);
    }

    @Override
    public synchronized RecoveryOfferResult offerIfAbsent(TenantUser identity, String runId, RecoveryChain chain) {
        return doOffer(identity, runId, chain, true, false);
    }

    @Override
    public synchronized RecoveryOfferResult offerExternalConfirmCycle(TenantUser identity, String runId,
                                                                    RecoveryChain chain) {
        if (chain == null || chain.type() != RecoveryChainType.CONFIRM_RETRY) {
            return RecoveryOfferResult.rejected(RecoveryOfferResult.Status.REJECTED_INVALID,
                    "only CONFIRM_RETRY");
        }
        return doOffer(identity, runId, chain, false, true);
    }

    private RecoveryOfferResult doOffer(TenantUser identity, String runId, RecoveryChain chain, boolean onlyIfAbsent,
                                        boolean guardActiveClaim) {
        if (identity == null || runId == null || chain == null || !chain.isValid()) {
            return RecoveryOfferResult.rejected(RecoveryOfferResult.Status.REJECTED_INVALID, "invalid");
        }
        String member = RunKeyScope.indexMember(identity, runId);
        Map<String, RecoveryChain> chains = work.computeIfAbsent(member, key -> new LinkedHashMap<>());
        RecoveryChain existing = chains.get(chain.chainKey());
        long now = System.currentTimeMillis();
        if (guardActiveClaim && existing != null) {
            ClaimState active = claims.get(member);
            if (active != null && active.untilMs > now) {
                return RecoveryOfferResult.rejected(RecoveryOfferResult.Status.IN_PROGRESS, "IN_PROGRESS");
            }
        }
        if (onlyIfAbsent && existing != null) {
            return RecoveryOfferResult.alreadyPresent();
        }
        String revisionKey = revisionKey(member, chain.chainKey());
        long nextRevision = this.revisions.getOrDefault(revisionKey, 0L) + 1L;
        RecoveryChain stored = chain.withPayloadRevision(nextRevision);
        chains.put(chain.chainKey(), stored);
        this.revisions.put(revisionKey, nextRevision);
        boolean initialConfirm = stored.type() == RecoveryChainType.CONFIRM_RETRY && stored.attempt() == 0
                && "NONE".equals(stored.confirm().owner());
        ClaimState active = claims.get(member);
        boolean claimActive = active != null && active.untilMs > now;
        if (!(initialConfirm && !claimActive)) {
            scheduleChain(identity, runId, member, stored);
        }
        return RecoveryOfferResult.offered();
    }

    private static String revisionKey(String member, String chainKey) {
        return member + "|" + chainKey;
    }

    private void scheduleChain(TenantUser identity, String runId, String member, RecoveryChain chain) {
        if (this.scheduler == null) {
            return;
        }
        long diff = chain.dueAtMs() - System.currentTimeMillis();
        long roundedMs = Math.round(diff / 1000.0) * 1000L;
        Duration delay = Duration.ofMillis(Math.max(0L, roundedMs));
        try {
            this.scheduler.schedule(() -> runScheduled(identity, runId, member, chain), delay);
        } catch (RuntimeException ex) {
            throw ex;
        }
    }

    private void runScheduled(TenantUser identity, String runId, String member, RecoveryChain expected) {
        boolean exists;
        synchronized (this) {
            RecoveryChain current = chain(member, expected.chainKey());
            exists = current != null && current.equals(expected);
        }
        if (!exists) {
            return;
        }
        ClaimToken token;
        RecoveryChain chain;
        synchronized (this) {
            chain = chain(member, expected.chainKey());
            if (chain == null) {
                return;
            }
            long epoch = epochSeq.incrementAndGet();
            long until = System.currentTimeMillis() + 30_000L;
            claims.put(member, new ClaimState(identity, runId, "test-worker-" + epoch, epoch, until));
            token = new ClaimToken(identity, runId, "test-worker-" + epoch, epoch, until);
        }
        RecoveryWorkHandler handler;
        synchronized (this) {
            handler = this.handlers.get(chain.type());
        }
        if (handler == null) {
            return;
        }
        RecoveryWorkContext context = new RecoveryWorkContext(this, token, chain);
        boolean failed = false;
        try {
            handler.handle(context);
        } catch (Exception ex) {
            failed = true;
        }
        if (!failed && context.isSettled() && !context.isAsyncPending()) {
            isClaimReleased(token);
        }
    }

    private RecoveryChain chain(String member, String chainKey) {
        Map<String, RecoveryChain> chains = this.work.get(member);
        return chains == null ? null : chains.get(chainKey);
    }

    @Override
    public synchronized boolean isChainCancelled(TenantUser identity, String runId, String chainKey,
                                              long businessGeneration) {
        String member = RunKeyScope.indexMember(identity, runId);
        Map<String, RecoveryChain> chains = this.work.get(member);
        if (chains == null) {
            return false;
        }
        RecoveryChain existing = chains.get(chainKey);
        if (existing == null || existing.businessGeneration() != businessGeneration) {
            return false;
        }
        chains.remove(chainKey);
        this.revisions.remove(revisionKey(member, chainKey));
        if (chains.isEmpty()) {
            this.work.remove(member);
        }
        return true;
    }

    @Override
    public synchronized boolean isCurrentChainCancelled(TenantUser identity, String runId, String chainKey) {
        String member = RunKeyScope.indexMember(identity, runId);
        Map<String, RecoveryChain> chains = this.work.get(member);
        if (chains == null || chains.remove(chainKey) == null) {
            return false;
        }
        this.revisions.remove(revisionKey(member, chainKey));
        if (chains.isEmpty()) {
            this.work.remove(member);
        }
        return true;
    }

    @Override
    public synchronized void cancelAllForRun(TenantUser identity, String runId) {
        String member = RunKeyScope.indexMember(identity, runId);
        Map<String, RecoveryChain> chains = this.work.remove(member);
        if (chains != null) {
            for (String chainKey : chains.keySet()) {
                this.revisions.remove(revisionKey(member, chainKey));
            }
        }
        this.claims.remove(member);
    }

    @Override
    public synchronized void registerHandler(RecoveryChainType type, RecoveryWorkHandler handler) {
        this.handlers.put(type, handler);
    }

    @Override
    public synchronized boolean isChainHandledInline(ClaimToken token, RecoveryChain chain) {
        RecoveryWorkHandler handler = this.handlers.get(chain.type());
        if (handler == null) {
            return false;
        }
        RecoveryWorkContext context = new RecoveryWorkContext(this, token, chain);
        try {
            handler.handle(context);
        } catch (Exception ex) {
            return false;
        }
        return context.isSettled() && !context.isAsyncPending();
    }

    @Override
    public synchronized TransitionOutcome complete(ClaimToken token, String chainKey, long businessGeneration,
                                                    long payloadRevision) {
        return removeChain(token, chainKey, businessGeneration, payloadRevision, "complete");
    }

    @Override
    public synchronized TransitionOutcome handoff(ClaimToken token, String chainKey, long businessGeneration,
                                                  long payloadRevision) {
        return removeChain(token, chainKey, businessGeneration, payloadRevision, "handoff");
    }

    @Override
    public synchronized boolean isClaimVerified(ClaimToken token, String chainKey, long businessGeneration,
                                             long payloadRevision) {
        if (!claimMatches(token)) {
            return false;
        }
        RecoveryChain existing = chain(member(token), chainKey);
        return existing != null && existing.businessGeneration() == businessGeneration
                && existing.payloadRevision() == payloadRevision;
    }

    private TransitionOutcome removeChain(ClaimToken token, String chainKey, long businessGeneration,
                                          long payloadRevision, String action) {
        if (!claimMatches(token)) {
            return TransitionOutcome.rejected("STALE_CLAIM");
        }
        String member = member(token);
        Map<String, RecoveryChain> chains = this.work.get(member);
        if (chains == null) {
            return TransitionOutcome.rejected("MISSING_CHAIN");
        }
        RecoveryChain existing = chains.get(chainKey);
        if (existing == null) {
            return TransitionOutcome.rejected("MISSING_CHAIN");
        }
        if (existing.businessGeneration() != businessGeneration) {
            return TransitionOutcome.rejected("STALE_GENERATION");
        }
        if (existing.payloadRevision() != payloadRevision) {
            return TransitionOutcome.rejected("STALE_REVISION");
        }
        chains.remove(chainKey);
        this.revisions.remove(revisionKey(member, chainKey));
        if (chains.isEmpty()) {
            this.work.remove(member);
            return TransitionOutcome.applied(true);
        }
        return TransitionOutcome.applied(false);
    }

    @Override
    public synchronized boolean hasChain(TenantUser identity, String runId, String chainKey) {
        if (identity == null || runId == null || chainKey == null) {
            return false;
        }
        return chain(RunKeyScope.indexMember(identity, runId), chainKey) != null;
    }

    @Override
    public synchronized TransitionOutcome retry(ClaimToken token, RecoveryChain updatedChain) {
        if (!claimMatches(token) || updatedChain == null || !updatedChain.isValid()) {
            return TransitionOutcome.rejected("STALE_CLAIM");
        }
        String member = member(token);
        Map<String, RecoveryChain> chains = this.work.get(member);
        if (chains == null || !chains.containsKey(updatedChain.chainKey())) {
            return TransitionOutcome.rejected("MISSING_CHAIN");
        }
        RecoveryChain existing = chains.get(updatedChain.chainKey());
        if (existing.businessGeneration() != updatedChain.businessGeneration()) {
            return TransitionOutcome.rejected("STALE_GENERATION");
        }
        if (existing.payloadRevision() != updatedChain.payloadRevision()) {
            return TransitionOutcome.rejected("STALE_REVISION");
        }
        chains.put(updatedChain.chainKey(), updatedChain);
        scheduleChain(token.identity(), token.runId(), member, updatedChain);
        return TransitionOutcome.applied(false);
    }

    @Override
    public synchronized boolean isClaimReleased(ClaimToken token) {
        if (token == null) {
            return false;
        }
        ClaimState state = this.claims.get(member(token));
        if (state == null || !state.owner.equals(token.owner()) || state.epoch != token.epoch()) {
            return false;
        }
        this.claims.remove(member(token));
        return true;
    }

    @Override
    public synchronized RunClaimResult claimRun(TenantUser identity, String runId, String owner) {
        String member = RunKeyScope.indexMember(identity, runId);
        Map<String, RecoveryChain> chains = this.work.get(member);
        if (chains == null || chains.isEmpty()) {
            return new RunClaimResult(RunClaimResult.Status.NO_WORK, null, List.of(), 0L);
        }
        long now = System.currentTimeMillis();
        long minDue = Long.MAX_VALUE;
        List<RecoveryChain> due = new ArrayList<>();
        for (RecoveryChain chain : chains.values()) {
            minDue = Math.min(minDue, chain.dueAtMs());
            if (chain.dueAtMs() <= now) {
                due.add(chain);
            }
        }
        if (due.isEmpty()) {
            return new RunClaimResult(RunClaimResult.Status.NOT_DUE, null, List.of(), minDue);
        }
        ClaimState active = this.claims.get(member);
        if (active != null && active.untilMs > now && !active.owner.equals(owner)) {
            return new RunClaimResult(RunClaimResult.Status.CLAIMED_ACTIVE, null, List.of(), active.untilMs);
        }
        long epoch = epochSeq.incrementAndGet();
        long until = now + 30_000L;
        this.claims.put(member, new ClaimState(identity, runId, owner, epoch, until));
        return new RunClaimResult(RunClaimResult.Status.CLAIMED,
                new ClaimToken(identity, runId, owner, epoch, until), List.copyOf(due), 0L);
    }

    private boolean claimMatches(ClaimToken token) {
        if (token == null) {
            return false;
        }
        ClaimState state = this.claims.get(member(token));
        return state != null && state.owner.equals(token.owner()) && state.epoch == token.epoch();
    }

    private static String member(ClaimToken token) {
        return RunKeyScope.indexMember(token.identity(), token.runId());
    }

    public synchronized int pendingChains() {
        return this.work.values().stream().mapToInt(Map::size).sum();
    }

    public synchronized RecoveryChain chain(TenantUser identity, String runId, String chainKey) {
        return chain(RunKeyScope.indexMember(identity, runId), chainKey);
    }

    public String newOwner() {
        return "test-owner-" + this.ownerSeq.incrementAndGet();
    }

    @Override
    public void start() {
    }

    @Override
    public void stop() {
    }

    @Override
    public void reconcileOnce() {
    }

    @Override
    public void scanOnce() {
    }

    @Override
    public boolean isScanOwner() {
        return false;
    }

    @Override
    public Map<String, Object> lastScanReport() {
        return Map.of();
    }

    private static final class ClaimState {

        private final TenantUser identity;
        private final String runId;
        private final String owner;
        private final long epoch;
        private final long untilMs;

        private ClaimState(TenantUser identity, String runId, String owner, long epoch, long untilMs) {
            this.identity = identity;
            this.runId = runId;
            this.owner = owner;
            this.epoch = epoch;
            this.untilMs = untilMs;
        }

    }

}
