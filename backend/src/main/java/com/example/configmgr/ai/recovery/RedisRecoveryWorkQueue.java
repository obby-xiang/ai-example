package com.example.configmgr.ai.recovery;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.run.DispatchRetryBackoff;
import com.example.configmgr.ai.run.LeaseKeys;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.session.AiConversationVersionException;
import com.example.configmgr.ai.session.RedisClusterScanSupport;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.SessionExpiredException;
import com.example.configmgr.common.SessionPurgedException;
import com.example.configmgr.ai.tenant.RunContextScope;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Redis 共享恢复 work 队列：ready 索引分页扫描、scan lease owner 选举、claim 派发与有界对账。
 */
@Slf4j
@Component("recoveryWorkQueue")
@DependsOn("recoveryWorkShutdownLifecycle")
public class RedisRecoveryWorkQueue implements RecoveryWorkQueue {

    static final String SCAN_LEASE_KEY = LeaseKeys.LOCK_PREFIX + "recovery-work-scan";

    static final long SCAN_INTERVAL_MS = 2_000L;

    static final long ELECTION_INTERVAL_MS = 30_000L;

    static final long ELECTION_JITTER_MS = 5_000L;

    static final Duration SCAN_LEASE_TTL = Duration.ofSeconds(30);

    static final int SCAN_PAGE_SIZE = 32;

    static final int RECONCILE_PAGE_SIZE = 64;

    static final int PAYLOAD_SCAN_PAGE_SIZE = 32;

    static final int PAYLOAD_SCAN_MAX_BATCHES = 32;

    static final int PAYLOAD_SCAN_MAX_KEYS = PAYLOAD_SCAN_PAGE_SIZE * PAYLOAD_SCAN_MAX_BATCHES;

    private final StringRedisTemplate redis;

    private final AiProperties properties;

    private final RunStore runStore;

    private final RecoveryWorkStore store;

    private final Executor workExecutor;

    private final TaskScheduler workScheduler;

    private final RecoveryShutdownClock shutdownClock;

    private final Map<RecoveryChainType, RecoveryWorkHandler> handlers = new ConcurrentHashMap<>();

    private final AtomicBoolean started = new AtomicBoolean();

    private final AtomicBoolean accepting = new AtomicBoolean(true);

    private final AtomicBoolean stopped = new AtomicBoolean();

    private final AtomicLong ownerSeq = new AtomicLong();

    private final AtomicInteger inFlight = new AtomicInteger();

    private final Object inFlightMonitor = new Object();

    private final Object scanCursorLock = new Object();

    private volatile boolean scanOwner;

    private volatile LeaseService.Lease scanLease;

    private volatile ScheduledFuture<?> scanFuture;

    private volatile ScheduledFuture<?> electionFuture;

    private long cursorScore;

    private String cursorMember;

    private long ghostCursorScore;

    private String ghostCursorMember;

    private String indexCursorMember;

    private volatile Map<String, Object> lastScanReport = Map.of("scanned", false);

    @Autowired
    public RedisRecoveryWorkQueue(StringRedisTemplate redis, AiProperties properties,
                                  @org.springframework.context.annotation.Lazy RunStore runStore,
                                  @Qualifier("recoveryWorkExecutor") Executor workExecutor,
                                  @Qualifier("recoveryWorkScheduler") TaskScheduler workScheduler,
                                  RecoveryShutdownClock shutdownClock) {
        this(redis, properties, runStore, workExecutor, workScheduler, shutdownClock, new RecoveryWorkStore(redis));
    }

    RedisRecoveryWorkQueue(StringRedisTemplate redis, AiProperties properties, RunStore runStore,
                           Executor workExecutor, TaskScheduler workScheduler, RecoveryShutdownClock shutdownClock,
                           RecoveryWorkStore store) {
        this.redis = redis;
        this.properties = properties;
        this.runStore = runStore;
        this.store = store;
        this.workExecutor = workExecutor;
        this.workScheduler = workScheduler;
        this.shutdownClock = shutdownClock;
    }

    public RecoveryWorkStore store() {
        return this.store;
    }

    @Override
    public RecoveryOfferResult offer(TenantUser identity, String runId, RecoveryChain chain) {
        return doOffer(identity, runId, chain, false, false);
    }

    @Override
    public RecoveryOfferResult offerIfAbsent(TenantUser identity, String runId, RecoveryChain chain) {
        return doOffer(identity, runId, chain, true, false);
    }

    @Override
    public RecoveryOfferResult offerExternalConfirmCycle(TenantUser identity, String runId, RecoveryChain chain) {
        if (chain == null || chain.type() != RecoveryChainType.CONFIRM_RETRY) {
            log.warn("recovery work external confirm offer rejected: only CONFIRM_RETRY accepted runId={} chainKey={} type={}",
                    runId, chain == null ? null : chain.chainKey(), chain == null ? null : chain.type());
            return RecoveryOfferResult.rejected(RecoveryOfferResult.Status.REJECTED_INVALID,
                    "only CONFIRM_RETRY");
        }
        return doOffer(identity, runId, chain, false, true);
    }

    /**
     * 后台恢复队列再入点的会话主版本判定：仅 CURRENT 允许；缺失快照/非法会话号/不可知一律 false。
     */
    private boolean isConversationVersionCurrent(TenantUser identity, String runId) {
        if (identity == null || StringUtils.isBlank(runId)) {
            return false;
        }
        RunSnapshot snapshot;
        try {
            snapshot = this.runStore.get(runId, identity.tenantId(), identity.userId());
        } catch (RuntimeException ex) {
            log.warn("recovery work conversation version snapshot read failed runId={} (skip all writes)", runId, ex);
            return false;
        }
        return isConversationVersionCurrent(identity, snapshot);
    }

    private boolean isConversationVersionCurrent(TenantUser identity, RunSnapshot snapshot) {
        if (snapshot == null || !RunStore.isSnapshotContextValid(snapshot)
                || ObjectUtils.notEqual(identity, new TenantUser(snapshot.getTenantId(), snapshot.getUserId()))) {
            return false;
        }
        try {
            this.runStore.requireCurrentConversationVersion(snapshot.getSessionId(), identity.tenantId(),
                    identity.userId());
            return true;
        } catch (AiConversationVersionException | AiStateUnavailableException | SessionPurgedException
                 | SessionExpiredException | CodedIllegalArgumentException ex) {
            log.info("recovery work skipped: conversation version not current runId={} sessionId={} reason={}",
                    snapshot.getRunId(), snapshot.getSessionId(), ex.getClass().getSimpleName());
            return false;
        } catch (RuntimeException ex) {
            log.warn("recovery work conversation version evaluation failed runId={} (skip all writes)",
                    snapshot.getRunId(), ex);
            return false;
        }
    }

    private RecoveryOfferResult doOffer(TenantUser identity, String runId, RecoveryChain chain, boolean onlyIfAbsent,
                                        boolean guardActiveClaim) {
        RecoveryOfferResult validation = validateOffer(identity, runId, chain);
        if (validation != null) {
            return validation;
        }
        if (!isConversationVersionCurrent(identity, runId)) {
            log.info("recovery work offer skipped: conversation version not current runId={} tenantId={} userId={} chainKey={}",
                    runId, identity.tenantId(), identity.userId(), chain.chainKey());
            return RecoveryOfferResult.rejected(RecoveryOfferResult.Status.REJECTED_CHAINS,
                    "conversation version not current");
        }
        long nowMs = nowMs();
        RecoveryWorkStore.ReadyReserveResult reserve = this.store.reserveReady(identity, runId, chain.dueAtMs());
        if (!reserve.isAccepted()) {
            return rejectedReserve(identity, runId, chain, reserve);
        }
        if (!this.store.isWorkIndexAdded(identity, runId)) {
            rollbackReserve(identity, runId, chain.dueAtMs(), reserve.isReservedNewMember());
            log.warn("recovery work offer failed: authoritative work index add failed runId={} chainKey={} type={}",
                    runId, chain.chainKey(), chain.type());
            return RecoveryOfferResult.rejected(RecoveryOfferResult.Status.ERROR, "work index add failed");
        }
        RecoveryWorkStore.OfferStoreResult result = this.store.offerChain(identity.tenantId(), identity.userId(),
                runId, chain, onlyIfAbsent, guardActiveClaim, nowMs);
        if (!isOffered(result)) {
            rollbackReserve(identity, runId, chain.dueAtMs(), reserve.isReservedNewMember());
            return rejectedOffer(identity, runId, chain, result);
        }
        if (!this.store.isWorkIndexAdded(identity, runId)) {
            log.warn("recovery work index post-write add failed (reconcile will repair) runId={} chainKey={} type={}",
                    runId, chain.chainKey(), chain.type());
        }
        long nextScore = nextReadyScore(result.minDueMs(), result.claimUntilMs(), nowMs());
        if (nextScore > 0L) {
            this.store.isReadyUpdated(identity, runId, nextScore);
        }
        if (result.status() == RecoveryWorkStore.OfferStatus.EXISTING) {
            return RecoveryOfferResult.alreadyPresent();
        }
        return RecoveryOfferResult.offered();
    }

    private RecoveryOfferResult validateOffer(TenantUser identity, String runId, RecoveryChain chain) {
        if (this.stopped.get() || !this.accepting.get()) {
            log.warn("recovery work offer rejected: domain shutting down runId={} chainKey={} type={}", runId,
                    chain == null ? null : chain.chainKey(), chain == null ? null : chain.type());
            return RecoveryOfferResult.rejected(RecoveryOfferResult.Status.REJECTED_STOPPED, "shutting down");
        }
        if (identity == null || StringUtils.isBlank(runId) || chain == null || !chain.isValid()) {
            log.warn("recovery work offer rejected: invalid identity/runId/chain runId={} chainKey={} type={}",
                    runId, chain == null ? null : chain.chainKey(), chain == null ? null : chain.type());
            return RecoveryOfferResult.rejected(RecoveryOfferResult.Status.REJECTED_INVALID, "invalid");
        }
        return null;
    }

    private RecoveryOfferResult rejectedReserve(TenantUser identity, String runId, RecoveryChain chain,
                                                RecoveryWorkStore.ReadyReserveResult reserve) {
        if (reserve.status() == RecoveryWorkStore.ReadyReserveStatus.FULL) {
            log.warn("recovery work offer rejected: ready capacity full runId={} tenantId={} userId={} chainKey={} type={} limit={}",
                    runId, identity.tenantId(), identity.userId(), chain.chainKey(), chain.type(),
                    RecoveryWorkStore.MAX_READY_MEMBERS);
            return RecoveryOfferResult.rejected(RecoveryOfferResult.Status.REJECTED_CAPACITY_FULL,
                    "ready capacity " + RecoveryWorkStore.MAX_READY_MEMBERS);
        }
        log.warn("recovery work offer failed: ready reserve error runId={} chainKey={} type={}", runId,
                chain.chainKey(), chain.type());
        return RecoveryOfferResult.rejected(RecoveryOfferResult.Status.ERROR, "ready reserve error");
    }

    private RecoveryOfferResult rejectedOffer(TenantUser identity, String runId, RecoveryChain chain,
                                              RecoveryWorkStore.OfferStoreResult result) {
        RecoveryOfferResult.Status status = switch (result.status()) {
            case IN_PROGRESS -> RecoveryOfferResult.Status.IN_PROGRESS;
            case REJECTED_CHAINS -> RecoveryOfferResult.Status.REJECTED_CHAINS;
            case REJECTED_PAYLOAD -> RecoveryOfferResult.Status.REJECTED_PAYLOAD;
            default -> RecoveryOfferResult.Status.ERROR;
        };
        if (status == RecoveryOfferResult.Status.IN_PROGRESS) {
            log.info("recovery work offer skipped: active claim in progress runId={} tenantId={} userId={} chainKey={} type={} claimOwner={} claimUntilMs={}",
                    runId, identity.tenantId(), identity.userId(), chain.chainKey(), chain.type(),
                    result.claimOwner(), result.claimUntilMs());
            return RecoveryOfferResult.rejected(status, result.status().name());
        }
        log.warn("recovery work offer rejected runId={} tenantId={} userId={} chainKey={} type={} status={}",
                runId, identity.tenantId(), identity.userId(), chain.chainKey(), chain.type(), status);
        return RecoveryOfferResult.rejected(status, result.status().name());
    }

    void rollbackReserve(TenantUser identity, String runId, long reservedScore, boolean reservedNewMember) {
        if (!reservedNewMember) {
            return;
        }
        RecoveryWorkStore.WorkReadResult work = this.store.readWork(identity, runId);
        if (work.isFailed()) {
            log.warn("recovery reserve rollback skipped: work read uncertain (fail closed) runId={}", runId);
            return;
        }
        if (work.hasExistingWork()) {
            return;
        }
        this.store.isWorkIndexRemoved(identity, runId);
        this.store.isReadyCasRemoved(identity, runId, reservedScore);
        restoreIfConcurrentWorkExists(identity, runId);
    }

    private static boolean isOffered(RecoveryWorkStore.OfferStoreResult result) {
        return result.status() == RecoveryWorkStore.OfferStatus.OFFERED
                || result.status() == RecoveryWorkStore.OfferStatus.EXISTING;
    }

    @Override
    public boolean isChainCancelled(TenantUser identity, String runId, String chainKey, long businessGeneration) {
        if (identity == null || StringUtils.isBlank(runId) || StringUtils.isBlank(chainKey)) {
            return false;
        }
        RecoveryWorkStore.CancelStoreResult result = this.store.cancelChain(identity, runId, chainKey,
                businessGeneration);
        if (result.status() == RecoveryWorkStore.CancelStatus.CANCELLED) {
            if (result.lastRemoved()) {
                cleanupAfterLastRemoved(identity, runId);
            } else {
                this.store.isWorkIndexAdded(identity, runId);
                long score = nextReadyScore(result.minDueMs(), result.claimUntilMs(), nowMs());
                if (score > 0L) {
                    this.store.isReadyUpdated(identity, runId, score);
                }
            }
            log.info("recovery work cancelled by business generation runId={} chainKey={} generation={} lastRemoved={}",
                    runId, chainKey, businessGeneration, result.lastRemoved());
            return true;
        }
        if (result.status() == RecoveryWorkStore.CancelStatus.GENERATION_MISMATCH) {
            log.info("recovery cancelByChain ignored: business generation mismatch runId={} chainKey={} generation={}",
                    runId, chainKey, businessGeneration);
        } else if (result.status() == RecoveryWorkStore.CancelStatus.ERROR) {
            log.warn("recovery cancelByChain failed runId={} chainKey={} generation={}", runId, chainKey,
                    businessGeneration);
        }
        return false;
    }

    @Override
    public boolean isCurrentChainCancelled(TenantUser identity, String runId, String chainKey) {
        String generation = this.store.readGeneration(identity, runId, chainKey);
        if (StringUtils.isBlank(generation)) {
            return false;
        }
        try {
            return isChainCancelled(identity, runId, chainKey, Long.parseLong(generation));
        } catch (NumberFormatException ex) {
            log.warn("recovery cancelByChainCurrent invalid generation runId={} chainKey={} generation={}", runId,
                    chainKey, generation, ex);
            return false;
        }
    }

    @Override
    public void cancelAllForRun(TenantUser identity, String runId) {
        if (identity == null || StringUtils.isBlank(runId)) {
            return;
        }
        java.util.Map<String, String> generations = this.store.listChainGenerations(identity, runId);
        for (java.util.Map.Entry<String, String> entry : generations.entrySet()) {
            try {
                isChainCancelled(identity, runId, entry.getKey(), Long.parseLong(entry.getValue()));
            } catch (NumberFormatException ex) {
                log.warn("recovery cancelAllForRun invalid generation runId={} chainKey={} generation={}", runId,
                        entry.getKey(), entry.getValue(), ex);
            }
        }
        if (generations.isEmpty() && this.store.readWork(identity, runId).hasExistingWork()) {
            log.warn("recovery cancelAllForRun could not resolve chain generations; work left for reconcile runId={}",
                    runId);
        }
    }

    @Override
    public void registerHandler(RecoveryChainType type, RecoveryWorkHandler handler) {
        if (type == null || handler == null) {
            throw new IllegalArgumentException("recovery work handler type and callback are required");
        }
        this.handlers.put(type, handler);
    }

    @Override
    public boolean isChainHandledInline(ClaimToken token, RecoveryChain chain) {
        if (token == null || chain == null) {
            return false;
        }
        RecoveryWorkHandler handler = this.handlers.get(chain.type());
        if (handler == null) {
            log.warn("recovery inline handler missing runId={} chainKey={} type={}", token.runId(), chain.chainKey(),
                    chain.type());
            return false;
        }
        HandlerOutcome outcome = runHandler(token, chain, handler);
        return outcome.ok() && !outcome.asyncPending();
    }

    @Override
    public TransitionOutcome complete(ClaimToken token, String chainKey, long businessGeneration,
                                      long payloadRevision) {
        return removeChain(token, chainKey, businessGeneration, payloadRevision, "complete");
    }

    @Override
    public TransitionOutcome handoff(ClaimToken token, String chainKey, long businessGeneration,
                                     long payloadRevision) {
        return removeChain(token, chainKey, businessGeneration, payloadRevision, "handoff");
    }

    private TransitionOutcome removeChain(ClaimToken token, String chainKey, long businessGeneration,
                                          long payloadRevision, String action) {
        if (token == null) {
            return TransitionOutcome.rejected("NO_TOKEN");
        }
        if (!isConversationVersionCurrent(token.identity(), token.runId())) {
            return TransitionOutcome.rejected("VERSION_NOT_CURRENT");
        }
        RecoveryWorkStore.TransitionStoreResult result = this.store.removeChain(token.identity(), token.runId(),
                token.owner(), token.epoch(), chainKey, businessGeneration, payloadRevision);
        if (!result.isApplied()) {
            log.warn("recovery work {} rejected runId={} chainKey={} epoch={} reason={}", action, token.runId(),
                    chainKey, token.epoch(), result.reason());
            return TransitionOutcome.rejected(result.reason());
        }
        updateReadyAfterTransition(token, result);
        return TransitionOutcome.applied(result.lastRemoved());
    }

    @Override
    public boolean isClaimVerified(ClaimToken token, String chainKey, long businessGeneration, long payloadRevision) {
        if (token == null || StringUtils.isBlank(chainKey)) {
            return false;
        }
        return this.store.isClaimVerified(token.identity(), token.runId(), token.owner(), token.epoch(), chainKey,
                businessGeneration, payloadRevision);
    }

    @Override
    public boolean hasChain(TenantUser identity, String runId, String chainKey) {
        if (identity == null || StringUtils.isBlank(runId) || StringUtils.isBlank(chainKey)) {
            return false;
        }
        return StringUtils.isNotBlank(this.store.readGeneration(identity, runId, chainKey));
    }

    @Override
    public TransitionOutcome retry(ClaimToken token, RecoveryChain updatedChain) {
        if (token == null || updatedChain == null || !updatedChain.isValid()) {
            return TransitionOutcome.rejected("INVALID");
        }
        if (!isConversationVersionCurrent(token.identity(), token.runId())) {
            return TransitionOutcome.rejected("VERSION_NOT_CURRENT");
        }
        RecoveryWorkStore.TransitionStoreResult result = this.store.retryChain(token.identity(), token.runId(),
                token.owner(), token.epoch(), updatedChain);
        if (!result.isApplied()) {
            log.warn("recovery work retry rejected runId={} chainKey={} epoch={} reason={}", token.runId(),
                    updatedChain.chainKey(), token.epoch(), result.reason());
            return TransitionOutcome.rejected(result.reason());
        }
        updateReadyAfterTransition(token, result);
        return TransitionOutcome.applied(false);
    }

    private void updateReadyAfterTransition(ClaimToken token, RecoveryWorkStore.TransitionStoreResult result) {
        if (result.lastRemoved()) {
            cleanupAfterLastRemoved(token.identity(), token.runId());
            return;
        }
        this.store.isWorkIndexAdded(token.identity(), token.runId());
        long score = nextReadyScore(result.minDueMs(), result.claimUntilMs(), nowMs());
        if (score > 0L) {
            this.store.isReadyUpdated(token.identity(), token.runId(), score);
        }
    }

    void cleanupAfterLastRemoved(TenantUser identity, String runId) {
        RecoveryWorkStore.WorkReadResult work = this.store.readWork(identity, runId);
        if (work.isFailed()) {
            log.warn("recovery last-chain cleanup skipped: work read uncertain (fail closed) runId={}", runId);
            return;
        }
        if (work.hasExistingWork()) {
            this.store.isWorkIndexAdded(identity, runId);
            return;
        }
        this.store.isWorkIndexRemoved(identity, runId);
        Double current = this.store.readyScore(identity, runId);
        if (current != null) {
            this.store.isReadyCasRemoved(identity, runId, current.longValue());
        }
        restoreIfConcurrentWorkExists(identity, runId);
    }

    private void restoreIfConcurrentWorkExists(TenantUser identity, String runId) {
        RecoveryWorkStore.WorkReadResult recheck = this.store.readWork(identity, runId);
        if (recheck.isFailed()) {
            log.warn("recovery last-chain recheck uncertain (index/ready may need reconcile) runId={}", runId);
            return;
        }
        if (!recheck.hasExistingWork()) {
            return;
        }
        this.store.isWorkIndexAdded(identity, runId);
        long expected = nextReadyScore(recheck.minDueMs(), recheck.claimUntilMs(), nowMs());
        if (expected <= 0L) {
            return;
        }
        RecoveryWorkStore.ReadyReserveResult reserved = this.store.reserveReady(identity, runId, expected);
        if (reserved.isAccepted()) {
            this.store.isReadyUpdated(identity, runId, expected);
        }
    }

    @Override
    public boolean isClaimReleased(ClaimToken token) {
        if (token == null) {
            return false;
        }
        if (!isConversationVersionCurrent(token.identity(), token.runId())) {
            return false;
        }
        RecoveryWorkStore.ReleaseStoreResult result = this.store.releaseClaim(token.identity(), token.runId(),
                token.owner(), token.epoch());
        if (!result.released()) {
            return false;
        }
        if (result.workRemaining()) {
            this.store.isWorkIndexAdded(token.identity(), token.runId());
            if (result.minDueMs() > 0L) {
                this.store.isReadyUpdated(token.identity(), token.runId(), result.minDueMs());
            }
        }
        return true;
    }

    @Override
    public RunClaimResult claimRun(TenantUser identity, String runId, String owner) {
        if (identity == null || StringUtils.isBlank(runId) || StringUtils.isBlank(owner)) {
            return RunClaimResult.error();
        }
        if (!isConversationVersionCurrent(identity, runId)) {
            log.info("recovery work claim skipped: conversation version not current runId={} tenantId={} userId={}",
                    runId, identity.tenantId(), identity.userId());
            return new RunClaimResult(RunClaimResult.Status.NO_WORK, null, List.of(), 0L);
        }
        RecoveryWorkStore.ClaimStoreResult result = this.store.claim(identity, runId, owner, nowMs());
        return switch (result.status()) {
            case CLAIMED -> claimedResult(identity, runId, owner, result);
            case CLAIMED_ACTIVE -> activeClaimResult(identity, runId, result);
            case NOT_DUE -> notDueResult(identity, runId, result);
            case NO_WORK -> new RunClaimResult(RunClaimResult.Status.NO_WORK, null, List.of(), 0L);
            case ERROR -> RunClaimResult.error();
        };
    }

    private RunClaimResult claimedResult(TenantUser identity, String runId, String owner,
                                         RecoveryWorkStore.ClaimStoreResult result) {
        ClaimToken token = new ClaimToken(identity, runId, owner, result.epoch(), result.claimUntilMs());
        if (!result.invalidChains().isEmpty()) {
            InvalidDiscardOutcome discarded = discardInvalidChains(identity, runId, owner, result);
            if (result.chains().isEmpty()) {
                if (discarded.allApplied() && discarded.lastRemoved()) {
                    cleanupAfterLastRemoved(identity, runId);
                    return new RunClaimResult(RunClaimResult.Status.NO_WORK, null, List.of(), 0L);
                }
                this.isClaimReleased(token);
                return new RunClaimResult(RunClaimResult.Status.CLAIMED, token, List.of(), 0L);
            }
        }
        this.store.isWorkIndexAdded(identity, runId);
        this.store.isReadyUpdated(identity, runId, result.claimUntilMs());
        return new RunClaimResult(RunClaimResult.Status.CLAIMED, token, result.chains(), 0L);
    }

    private InvalidDiscardOutcome discardInvalidChains(TenantUser identity, String runId, String owner,
                                                       RecoveryWorkStore.ClaimStoreResult result) {
        boolean allApplied = true;
        boolean lastRemoved = false;
        for (RecoveryWorkStore.InvalidClaim invalid : result.invalidChains()) {
            RecoveryWorkStore.TransitionStoreResult discarded = this.store.discardInvalidChain(identity, runId, owner,
                    result.epoch(), invalid.chainKey(), invalid.revision());
            if (discarded.isApplied()) {
                lastRemoved = discarded.lastRemoved();
                log.error("recovery claim discarded undecodable chain runId={} chainKey={} owner={} epoch={} revision={} lastRemoved={}",
                        runId, invalid.chainKey(), owner, result.epoch(), invalid.revision(),
                        discarded.lastRemoved());
            } else {
                allApplied = false;
                log.error("recovery claim failed to discard undecodable chain runId={} chainKey={} owner={} epoch={} revision={} reason={}",
                        runId, invalid.chainKey(), owner, result.epoch(), invalid.revision(), discarded.reason());
            }
        }
        return new InvalidDiscardOutcome(allApplied, lastRemoved);
    }

    private record InvalidDiscardOutcome(boolean allApplied, boolean lastRemoved) {
    }

    private RunClaimResult activeClaimResult(TenantUser identity, String runId,
                                             RecoveryWorkStore.ClaimStoreResult result) {
        adjustReadyIfDifferent(identity, runId, result.nextDueMs());
        return new RunClaimResult(RunClaimResult.Status.CLAIMED_ACTIVE, null, List.of(), result.nextDueMs());
    }

    private RunClaimResult notDueResult(TenantUser identity, String runId,
                                        RecoveryWorkStore.ClaimStoreResult result) {
        adjustReadyIfDifferent(identity, runId, result.nextDueMs());
        return new RunClaimResult(RunClaimResult.Status.NOT_DUE, null, List.of(), result.nextDueMs());
    }

    private void adjustReadyIfDifferent(TenantUser identity, String runId, long targetScore) {
        if (targetScore <= 0L) {
            return;
        }
        Double current = this.store.readyScore(identity, runId);
        if (current != null && current.longValue() != targetScore) {
            this.store.isReadyCasUpdated(identity, runId, current.longValue(), targetScore);
        }
    }

    @Override
    public void start() {
        if (this.stopped.get() || !this.started.compareAndSet(false, true)) {
            return;
        }
        if (this.workScheduler == null) {
            if (this.runStore.leaseService() == null) {
                this.scanOwner = true;
            }
            return;
        }
        this.scanFuture = this.workScheduler.scheduleWithFixedDelay(this::scanTick,
                Duration.ofMillis(SCAN_INTERVAL_MS));
        tryElect();
        scheduleElection(nextElectionDelayMs());
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (this.stopped.get()) {
            return;
        }
        start();
        reconcileOnce();
    }

    private void scheduleElection(long delayMs) {
        if (this.stopped.get() || this.workScheduler == null) {
            return;
        }
        try {
            this.electionFuture = this.workScheduler.schedule(this::electionTick,
                    Instant.now().plusMillis(Math.max(0L, delayMs)));
        } catch (RuntimeException ex) {
            log.warn("recovery scan election schedule failed delayMs={}", delayMs, ex);
        }
    }

    private static long nextElectionDelayMs() {
        return ELECTION_INTERVAL_MS + ThreadLocalRandom.current().nextLong(ELECTION_JITTER_MS + 1L);
    }

    void electionTick() {
        try {
            if (!this.stopped.get() && !this.scanOwner) {
                tryElect();
            }
        } catch (Throwable ex) {
            log.warn("recovery scan election tick failed (next bounded election still scheduled)", ex);
        } finally {
            if (!this.stopped.get()) {
                scheduleElection(nextElectionDelayMs());
            }
        }
    }

    private void tryElect() {
        if (this.scanOwner || this.stopped.get()) {
            return;
        }
        LeaseService leases = this.runStore.leaseService();
        if (leases == null) {
            this.scanOwner = true;
            return;
        }
        String owner = this.runStore.instanceId() + ":recovery-work:" + this.ownerSeq.incrementAndGet();
        try {
            LeaseService.AcquireResult result = leases.acquire(SCAN_LEASE_KEY, SCAN_LEASE_TTL, owner);
            if (result == null) {
                log.warn("recovery scan lease inconclusive (acquire returned null)");
                return;
            }
            if (result.isAcquired() && result.lease() != null) {
                this.scanLease = result.lease();
                this.scanOwner = true;
                leases.markDriving(result.lease(), () -> this.scanOwner && !this.stopped.get(), null, SCAN_LEASE_TTL);
                log.info("recovery scan owner acquired owner={} epoch={}", owner, result.lease().epoch());
            } else if (result.outcome() == LeaseService.AcquireOutcome.HELD_ELSEWHERE) {
                if (log.isDebugEnabled()) {
                    log.debug("recovery scan owner held elsewhere (bounded election will retry)");
                }
            } else {
                log.warn("recovery scan lease unavailable outcome={}", result.outcome());
            }
        } catch (RuntimeException ex) {
            log.warn("recovery scan election failed", ex);
        }
    }

    private boolean isOwnershipVerified() {
        LeaseService leases = this.runStore.leaseService();
        LeaseService.Lease lease = this.scanLease;
        if (leases == null || lease == null) {
            return true;
        }
        LeaseService.Hold hold = leases.verifyHeld(lease.key(), lease.epoch(), lease.owner());
        if (hold == LeaseService.Hold.HELD) {
            return true;
        }
        if (hold == LeaseService.Hold.LOST) {
            loseOwnership("lost");
        }
        return false;
    }

    private void loseOwnership(String reason) {
        LeaseService leases = this.runStore.leaseService();
        LeaseService.Lease lease = this.scanLease;
        this.scanOwner = false;
        this.scanLease = null;
        if (leases != null && lease != null) {
            try {
                leases.stopDriving(lease.key(), lease.owner());
                leases.isReleased(lease);
            } catch (RuntimeException ex) {
                log.warn("recovery scan lease cleanup failed reason={} epoch={}", reason, lease.epoch(), ex);
            }
        }
        log.info("recovery scan ownership released reason={}", reason);
    }

    void scanTick() {
        if (this.stopped.get() || !this.scanOwner) {
            return;
        }
        try {
            if (!isOwnershipVerified()) {
                return;
            }
            scanOnce();
        } catch (Throwable ex) {
            log.warn("recovery work scan tick failed (next 2s tick retries)", ex);
        }
    }

    @Override
    public void scanOnce() {
        if (this.stopped.get() || !this.accepting.get()) {
            return;
        }
        long now = nowMs();
        RecoveryWorkStore.ReadyPage page;
        synchronized (this.scanCursorLock) {
            page = this.store.pageReady(this.cursorScore, this.cursorMember, SCAN_PAGE_SIZE);
        }
        if (page.entries().isEmpty()) {
            advanceCursor(page);
            this.lastScanReport = scanReport(0, 0, 0, 0, 0, page.total());
            return;
        }
        ScanCounters counters = new ScanCounters();
        for (RecoveryWorkStore.ReadyEntry entry : page.entries()) {
            if (entry.score() > now) {
                continue;
            }
            if (!isEntryProcessed(entry, counters)) {
                break;
            }
        }
        advanceCursor(page);
        this.lastScanReport = scanReport(page.entries().size(), counters.claimed, counters.submitted,
                counters.rejected, counters.adjusted, page.total());
    }

    private void advanceCursor(RecoveryWorkStore.ReadyPage page) {
        synchronized (this.scanCursorLock) {
            if (page.entries().size() >= SCAN_PAGE_SIZE) {
                RecoveryWorkStore.ReadyEntry last = page.entries().getLast();
                this.cursorScore = last.score();
                this.cursorMember = last.member();
            } else {
                this.cursorScore = 0L;
                this.cursorMember = null;
            }
        }
    }

    private boolean isEntryProcessed(RecoveryWorkStore.ReadyEntry entry, ScanCounters counters) {
        counters.attempted++;
        String owner = this.runStore.instanceId() + ":recovery-work-claim:" + this.ownerSeq.incrementAndGet();
        RunClaimResult claim = claimRun(entry.identity(), entry.runId(), owner);
        if (claim.isClaimed()) {
            return isClaimHandled(claim, counters);
        }
        if (claim.status() == RunClaimResult.Status.NOT_DUE
                || claim.status() == RunClaimResult.Status.CLAIMED_ACTIVE
                || claim.status() == RunClaimResult.Status.NO_WORK) {
            counters.adjusted++;
        }
        return true;
    }

    private boolean isClaimHandled(RunClaimResult claim, ScanCounters counters) {
        counters.claimed++;
        this.inFlight.incrementAndGet();
        try {
            this.workExecutor.execute(() -> executeClaimed(claim));
            counters.submitted++;
            return true;
        } catch (RejectedExecutionException ex) {
            this.inFlight.decrementAndGet();
            counters.rejected++;
            isClaimReleased(claim.token());
            log.warn("recovery work handler rejected by bounded executor (capacity saturated); work preserved for next scan runId={} chains={} capacity={}",
                    claim.token().runId(), chainTypes(claim.chains()), executorCapacity(), ex);
            return false;
        }
    }

    private static List<String> chainTypes(List<RecoveryChain> chains) {
        List<String> types = new ArrayList<>();
        for (RecoveryChain chain : chains) {
            types.add(chain.type().name() + ":" + chain.chainKey());
        }
        return types;
    }

    private String executorCapacity() {
        ThreadPoolExecutor pool = null;
        if (this.workExecutor instanceof ThreadPoolTaskExecutor taskExecutor) {
            pool = taskExecutor.getThreadPoolExecutor();
        } else if (this.workExecutor instanceof RecoveryBoundedExecutor bounded) {
            pool = bounded.pool();
        }
        if (pool != null) {
            return "active=" + pool.getActiveCount() + " poolSize=" + pool.getPoolSize()
                    + " queue=" + pool.getQueue().size() + " remaining=" + pool.getQueue().remainingCapacity();
        }
        return "executor=" + (this.workExecutor == null ? "null" : this.workExecutor.getClass().getSimpleName());
    }

    private void executeClaimed(RunClaimResult claim) {
        boolean asyncPending = false;
        boolean preserveClaim = false;
        try {
            if (!isConversationVersionCurrent(claim.token().identity(), claim.token().runId())) {
                log.warn("recovery claimed work discarded locally: conversation version not current runId={} chains={} (no complete/handoff/retry/release)",
                        claim.token().runId(), chainTypes(claim.chains()));
                preserveClaim = true;
            } else {
                if (claim.chains().isEmpty()) {
                    log.warn("recovery claim returned no decodable chains; claim released runId={}",
                            claim.token().runId());
                }
                for (RecoveryChain chain : claim.chains()) {
                    HandlerOutcome outcome = runClaimedChain(claim.token(), chain);
                    if (outcome.discarded()) {
                        log.warn("recovery claimed chain discarded locally runId={} chainKey={} type={} (no complete/handoff/retry/release)",
                                claim.token().runId(), chain.chainKey(), chain.type());
                        preserveClaim = true;
                        break;
                    }
                    if (!outcome.ok()) {
                        if (outcome.interrupted()) {
                            preserveClaim = true;
                            break;
                        }
                        FailureDecision decision = handleHandlerFailure(claim.token(), chain, outcome.failure());
                        preserveClaim = decision.preserveClaim();
                        break;
                    }
                    asyncPending = asyncPending || outcome.asyncPending();
                }
                if (!preserveClaim && !asyncPending) {
                    isClaimReleased(claim.token());
                }
            }
        } finally {
            this.inFlight.decrementAndGet();
            synchronized (this.inFlightMonitor) {
                this.inFlightMonitor.notifyAll();
            }
        }
    }

    private HandlerOutcome runClaimedChain(ClaimToken token, RecoveryChain chain) {
        RecoveryWorkHandler handler = this.handlers.get(chain.type());
        if (handler == null) {
            log.warn("recovery work has no registered handler runId={} chainKey={} type={}", token.runId(),
                    chain.chainKey(), chain.type());
            return HandlerOutcome.failed(new IllegalStateException("no handler registered for " + chain.type()));
        }
        return runHandler(token, chain, handler);
    }

    private HandlerOutcome runHandler(ClaimToken token, RecoveryChain chain, RecoveryWorkHandler handler) {
        TenantUser identity = token.identity();
        RunSnapshot snapshot;
        try {
            snapshot = identity == null ? null
                    : this.runStore.get(token.runId(), identity.tenantId(), identity.userId());
        } catch (RuntimeException ex) {
            log.warn("recovery work handler snapshot read failed (local bounded discard, no writes) runId={} chainKey={} type={}",
                    token.runId(), chain.chainKey(), chain.type(), ex);
            return HandlerOutcome.discardLocal();
        }
        if (snapshot == null || !RunStore.isSnapshotContextValid(snapshot)
                || ObjectUtils.notEqual(identity, new TenantUser(snapshot.getTenantId(), snapshot.getUserId()))) {
            log.warn("recovery work handler refused: snapshot context missing or invalid (local bounded discard, no writes) runId={} chainKey={} type={}",
                    token.runId(), chain.chainKey(), chain.type());
            return HandlerOutcome.discardLocal();
        }
        if (!isConversationVersionCurrent(identity, snapshot)) {
            log.warn("recovery work handler discarded locally: conversation version not current runId={} chainKey={} type={} (no complete/handoff/retry/release)",
                    token.runId(), chain.chainKey(), chain.type());
            return HandlerOutcome.discardLocal();
        }
        RecoveryWorkContext context = new RecoveryWorkContext(this, token, chain);
        try (RunContextScope.Scope ignored = RunContextScope.open(
                new TenantUser(snapshot.getTenantId(), snapshot.getUserId()), snapshot.getLanguage())) {
            return invokeHandler(token, chain, handler, context);
        }
    }

    private HandlerOutcome invokeHandler(ClaimToken token, RecoveryChain chain, RecoveryWorkHandler handler,
                                         RecoveryWorkContext context) {
        try {
            handler.handle(context);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("recovery work handler interrupted; claim/work preserved for takeover runId={} chainKey={} type={}",
                    token.runId(), chain.chainKey(), chain.type(), ex);
            return HandlerOutcome.interruptedOutcome();
        } catch (Exception ex) {
            log.warn("recovery work handler threw runId={} chainKey={} type={}", token.runId(), chain.chainKey(),
                    chain.type(), ex);
            return HandlerOutcome.failed(ex);
        }
        if (!context.isSettled()) {
            log.warn("recovery work handler returned without settling chain runId={} chainKey={} type={}",
                    token.runId(), chain.chainKey(), chain.type());
            return HandlerOutcome.failed(new IllegalStateException("handler returned without settling chain"));
        }
        return HandlerOutcome.success(context.isAsyncPending());
    }

    private FailureDecision handleHandlerFailure(ClaimToken token, RecoveryChain chain, Exception failure) {
        HandlerFailure plan = planFailure(chain, nowMs());
        if (plan.exhausted()) {
            TransitionOutcome out = complete(token, chain.chainKey(), chain.businessGeneration(),
                    chain.payloadRevision());
            log.error("recovery work handler failed after bounded retries; chain completed runId={} chainKey={} type={} attempt={} failure={} completeApplied={} reason={}",
                    token.runId(), chain.chainKey(), chain.type(), chain.attempt(),
                    failure.getClass().getSimpleName(), out.applied(), out.reason(), failure);
            return FailureDecision.preserve("ERROR".equals(out.reason()));
        }
        TransitionOutcome out = retry(token, plan.updatedChain());
        if (!out.applied()) {
            log.warn("recovery work failure retry rejected runId={} chainKey={} type={} attempt={} reason={} failure={}",
                    token.runId(), chain.chainKey(), chain.type(), chain.attempt(), out.reason(),
                    failure.getClass().getSimpleName(), failure);
            return FailureDecision.preserve("ERROR".equals(out.reason()));
        }
        log.warn("recovery work handler failed; bounded retry queued runId={} chainKey={} type={} nextAttempt={} dueAt={} failure={}",
                token.runId(), chain.chainKey(), chain.type(), plan.updatedChain().attempt(),
                plan.updatedChain().dueAtMs(), failure.getClass().getSimpleName(), failure);
        return FailureDecision.done();
    }

    private HandlerFailure planFailure(RecoveryChain chain, long now) {
        return switch (chain.type()) {
            case CONFIRM_RETRY -> planConfirmFailure(chain, now);
            case PARK_EXPIRY -> planParkFailure(chain, now);
            case STARTUP_FOLLOW_UP -> planStartupFailure(chain, now);
            case NOTIFY_VERIFY -> planNotifyFailure(chain, now);
        };
    }

    private HandlerFailure planConfirmFailure(RecoveryChain chain, long now) {
        RecoveryChain.ConfirmRetryState state = chain.confirm();
        int max = Math.max(1, this.properties.getPark().getMaxDispatchRetries());
        int nextAttempt = state.dispatchAttempts() + 1;
        if (nextAttempt > max) {
            return HandlerFailure.ofExhausted();
        }
        long dueAt = now + dispatchDelay(nextAttempt).toMillis();
        RecoveryChain.ConfirmRetryState updated = new RecoveryChain.ConfirmRetryState(state.cycleId(),
                state.generation(), "DISPATCH", nextAttempt, state.leaseAttempts(), "EXCEPTION",
                state.lastStatus(), false, state.ending());
        return HandlerFailure.ofRetry(chain.withConfirmState(dueAt, chain.attempt() + 1, updated));
    }

    private HandlerFailure planParkFailure(RecoveryChain chain, long now) {
        RecoveryChain.ParkExpiryState state = chain.park();
        int max = Math.max(1, this.properties.getPark().getMaxDispatchRetries());
        int nextAttempt = state.retryAttempt() + 1;
        if (nextAttempt > max) {
            return HandlerFailure.ofExhausted();
        }
        long dueAt = now + dispatchDelay(nextAttempt).toMillis();
        RecoveryChain.ParkExpiryState updated = new RecoveryChain.ParkExpiryState(state.toolCallId(),
                state.toolName(), state.timeoutSeconds(), nextAttempt);
        return HandlerFailure.ofRetry(chain.withParkState(dueAt, chain.attempt() + 1, updated));
    }

    private HandlerFailure planStartupFailure(RecoveryChain chain, long now) {
        if (chain.attempt() >= 6) {
            return HandlerFailure.ofExhausted();
        }
        int nextAttempt = chain.attempt() == 0 ? 1 : chain.attempt() + 1;
        long delayMs = chain.attempt() == 0 ? 1_000L : 1_000L << chain.attempt();
        return HandlerFailure.ofRetry(chain.withDueAt(now + delayMs, nextAttempt));
    }

    private HandlerFailure planNotifyFailure(RecoveryChain chain, long now) {
        if (chain.attempt() >= 6) {
            return HandlerFailure.ofExhausted();
        }
        int nextAttempt = chain.attempt() + 1;
        long delayMs = notifyFailureDelayMs(nextAttempt);
        RecoveryChain.NotifyVerifyState state = chain.notifyState();
        RecoveryChain.NotifyVerifyState updated = new RecoveryChain.NotifyVerifyState(state.tenantId(),
                state.userId(), state.runId(), state.owner(), state.epoch(), 0, state.triggerResume());
        return HandlerFailure.ofRetry(chain.withNotifyState(now + delayMs, nextAttempt, updated));
    }

    private static long notifyFailureDelayMs(int attempt) {
        if (attempt <= 1) {
            return 30_000L;
        }
        if (attempt == 2) {
            return 60_000L;
        }
        if (attempt == 3) {
            return 120_000L;
        }
        return 300_000L;
    }

    private Duration dispatchDelay(int attempt) {
        Duration base = this.properties.getPark().getDispatchRetryDelay();
        if (base == null || base.isZero() || base.isNegative()) {
            base = Duration.ofSeconds(2);
        }
        Duration cap = this.properties.getPark().getDispatchRetryMaxDelay();
        if (cap == null || cap.isZero() || cap.isNegative()) {
            cap = Duration.ofSeconds(30);
        }
        return DispatchRetryBackoff.delay(attempt, base, cap);
    }

    private record HandlerOutcome(boolean ok, boolean asyncPending, boolean interrupted, Exception failure,
                                  boolean discarded) {

        private static HandlerOutcome success(boolean asyncPending) {
            return new HandlerOutcome(true, asyncPending, false, null, false);
        }

        private static HandlerOutcome failed(Exception failure) {
            return new HandlerOutcome(false, false, false, failure, false);
        }

        private static HandlerOutcome interruptedOutcome() {
            return new HandlerOutcome(false, false, true, null, false);
        }

        private static HandlerOutcome discardLocal() {
            return new HandlerOutcome(false, false, false, null, true);
        }

    }

    private record HandlerFailure(RecoveryChain updatedChain, boolean exhausted) {

        private static HandlerFailure ofRetry(RecoveryChain updatedChain) {
            return new HandlerFailure(updatedChain, false);
        }

        private static HandlerFailure ofExhausted() {
            return new HandlerFailure(null, true);
        }

    }

    private record FailureDecision(boolean preserveClaim) {

        private static FailureDecision done() {
            return new FailureDecision(false);
        }

        private static FailureDecision preserve(boolean preserve) {
            return new FailureDecision(preserve);
        }

    }

    @Override
    public void reconcileOnce() {
        if (this.stopped.get() || !this.scanOwner) {
            return;
        }
        if (!isOwnershipVerified()) {
            return;
        }
        try {
            int ghosts = reconcileGhosts();
            int repaired = reconcileWorkIndex();
            int rebuilt = reconcilePayloadWork();
            if (ghosts > 0 || repaired > 0 || rebuilt > 0) {
                log.info("recovery work reconcile done ghostsRemoved={} indexRepaired={} payloadRebuilt={}",
                        ghosts, repaired, rebuilt);
            }
        } catch (RuntimeException ex) {
            log.warn("recovery work reconcile failed (bounded; retried by next reconcile)", ex);
        }
    }

    private int reconcilePayloadWork() {
        List<String> keys;
        try {
            ScanOptions options = ScanOptions.scanOptions()
                    .match(RecoveryWorkStore.WORK_KEY_PREFIX + "*:payload")
                    .count(PAYLOAD_SCAN_PAGE_SIZE)
                    .build();
            keys = RedisClusterScanSupport.scan(this.redis, options,
                    RedisClusterScanSupport.ScanBudget.of(PAYLOAD_SCAN_MAX_KEYS, PAYLOAD_SCAN_MAX_KEYS,
                            Duration.ofSeconds(2)));
        } catch (RuntimeException ex) {
            log.warn("recovery payload scan skipped (bounded budget exceeded or Redis unavailable)", ex);
            return 0;
        }
        int repaired = 0;
        for (String key : keys) {
            if (isPayloadKeyReconciled(key)) {
                repaired++;
            }
        }
        return repaired;
    }

    private boolean isPayloadKeyReconciled(String key) {
        RunKeyScope.RunRef ref = RecoveryWorkStore.parsePayloadKey(key);
        if (ref == null) {
            return false;
        }
        TenantUser identity = ref.identity();
        if (!isConversationVersionCurrent(identity, ref.runId())) {
            return false;
        }
        RecoveryWorkStore.WorkReadResult work = this.store.readWork(identity, ref.runId());
        if (work.isFailed()) {
            log.warn("recovery payload reconcile skipped uncertain work read runId={}", ref.runId());
            return false;
        }
        if (!work.hasExistingWork()) {
            return false;
        }
        boolean changed = false;
        if (!this.store.hasWorkIndex(identity, ref.runId())) {
            changed = this.store.isWorkIndexAdded(identity, ref.runId());
        }
        RecoveryWorkStore.ReadyEntry entry = new RecoveryWorkStore.ReadyEntry(identity, ref.runId(),
                RunKeyScope.indexMember(identity, ref.runId()), 0L);
        return isReadyScoreEnsured(entry, work) || changed;
    }

    private int reconcileGhosts() {
        RecoveryWorkStore.ReadyPage page;
        synchronized (this.scanCursorLock) {
            page = this.store.pageReady(this.ghostCursorScore, this.ghostCursorMember, RECONCILE_PAGE_SIZE);
        }
        int removed = 0;
        for (RecoveryWorkStore.ReadyEntry entry : page.entries()) {
            if (!isConversationVersionCurrent(entry.identity(), entry.runId())) {
                continue;
            }
            RecoveryWorkStore.WorkReadResult work = this.store.readWork(entry.identity(), entry.runId());
            if (work.isFailed()) {
                log.warn("recovery ghost cleanup skipped uncertain work read runId={} member={}", entry.runId(),
                        entry.member());
                continue;
            }
            if (!work.hasExistingWork() && this.store.isReadyCasRemoved(entry.identity(), entry.runId(),
                    entry.score())) {
                removed++;
            }
        }
        synchronized (this.scanCursorLock) {
            if (page.entries().size() >= RECONCILE_PAGE_SIZE) {
                RecoveryWorkStore.ReadyEntry last = page.entries().getLast();
                this.ghostCursorScore = last.score();
                this.ghostCursorMember = last.member();
            } else {
                this.ghostCursorScore = 0L;
                this.ghostCursorMember = null;
            }
        }
        return removed;
    }

    private int reconcileWorkIndex() {
        String cursor;
        synchronized (this.scanCursorLock) {
            cursor = this.indexCursorMember;
        }
        RecoveryWorkStore.ReadyPage page = this.store.pageWorkIndex(cursor, RECONCILE_PAGE_SIZE);
        if (page.entries().isEmpty() && cursor != null) {
            resetIndexCursor();
            page = this.store.pageWorkIndex(null, RECONCILE_PAGE_SIZE);
        }
        if (page.entries().isEmpty()) {
            resetIndexCursor();
            return 0;
        }
        advanceIndexCursor(page);
        int repaired = 0;
        for (RecoveryWorkStore.ReadyEntry entry : page.entries()) {
            if (isIndexEntryReconciled(entry)) {
                repaired++;
            }
        }
        return repaired;
    }

    private void advanceIndexCursor(RecoveryWorkStore.ReadyPage page) {
        synchronized (this.scanCursorLock) {
            this.indexCursorMember = page.entries().size() >= RECONCILE_PAGE_SIZE
                    ? page.entries().getLast().member() : null;
        }
    }

    private void resetIndexCursor() {
        synchronized (this.scanCursorLock) {
            this.indexCursorMember = null;
        }
    }

    private boolean isIndexEntryReconciled(RecoveryWorkStore.ReadyEntry entry) {
        if (!isConversationVersionCurrent(entry.identity(), entry.runId())) {
            return false;
        }
        RecoveryWorkStore.WorkReadResult work = this.store.readWork(entry.identity(), entry.runId());
        if (work.isFailed()) {
            log.warn("recovery index reconcile skipped uncertain work read runId={}", entry.runId());
            return false;
        }
        if (!work.hasExistingWork()) {
            return isStaleIndexEntryRemoved(entry);
        }
        return isReadyScoreEnsured(entry, work);
    }

    private boolean isStaleIndexEntryRemoved(RecoveryWorkStore.ReadyEntry entry) {
        this.store.isWorkIndexRemoved(entry.identity(), entry.runId());
        RecoveryWorkStore.WorkReadResult recheck = this.store.readWork(entry.identity(), entry.runId());
        if (recheck.isFailed()) {
            log.warn("recovery stale index recheck uncertain runId={} (will reconcile later)", entry.runId());
            return false;
        }
        if (!recheck.hasExistingWork()) {
            return true;
        }
        this.store.isWorkIndexAdded(entry.identity(), entry.runId());
        isReadyScoreEnsured(entry, recheck);
        return true;
    }

    private boolean isReadyScoreEnsured(RecoveryWorkStore.ReadyEntry entry, RecoveryWorkStore.WorkReadResult work) {
        long expected = nextReadyScore(work.minDueMs(), work.claimUntilMs(), nowMs());
        if (expected <= 0L) {
            return false;
        }
        Double current = this.store.readyScore(entry.identity(), entry.runId());
        if (current == null) {
            RecoveryWorkStore.ReadyReserveResult reserved =
                    this.store.reserveReady(entry.identity(), entry.runId(), expected);
            if (!reserved.isAccepted()) {
                log.warn("recovery work orphan could not be re-offered runId={} status={}", entry.runId(),
                        reserved.status());
                return false;
            }
            this.store.isReadyUpdated(entry.identity(), entry.runId(), expected);
            return true;
        }
        if (current.longValue() == expected) {
            return false;
        }
        return this.store.isReadyCasUpdated(entry.identity(), entry.runId(), current.longValue(), expected);
    }

    @Override
    public boolean isScanOwner() {
        return this.scanOwner;
    }

    @Override
    public Map<String, Object> lastScanReport() {
        return this.lastScanReport;
    }

    private Map<String, Object> scanReport(int page, int claimed, int submitted, int rejected, int adjusted,
                                           long totalReady) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("scanned", true);
        report.put("page", page);
        report.put("claimed", claimed);
        report.put("submitted", submitted);
        report.put("rejected", rejected);
        report.put("adjusted", adjusted);
        report.put("readyTotal", totalReady);
        report.put("scanOwner", this.scanOwner);
        return report;
    }

    @Override
    @PreDestroy
    public void stop() {
        if (!this.stopped.compareAndSet(false, true)) {
            return;
        }
        this.accepting.set(false);
        this.shutdownClock.startDeadline();
        cancelFuture(this.scanFuture, "scan");
        cancelFuture(this.electionFuture, "election");
        this.scanFuture = null;
        this.electionFuture = null;
        LeaseService leases = this.runStore.leaseService();
        LeaseService.Lease lease = this.scanLease;
        this.scanOwner = false;
        this.scanLease = null;
        if (leases != null && lease != null) {
            try {
                leases.stopDriving(lease.key(), lease.owner());
                leases.isReleased(lease);
            } catch (RuntimeException ex) {
                log.warn("recovery scan lease release failed during shutdown epoch={}", lease.epoch(), ex);
            }
        }
        awaitInFlight();
        log.info("recovery work queue stopped (work left for claim-expiry takeover, handlers remaining={})",
                this.inFlight.get());
    }

    private void cancelFuture(ScheduledFuture<?> future, String role) {
        if (future == null) {
            return;
        }
        try {
            future.cancel(false);
        } catch (RuntimeException ex) {
            log.warn("recovery {} task cancel failed during shutdown", role, ex);
        }
    }

    private void awaitInFlight() {
        long remainingNanos = this.shutdownClock.remainingNanos();
        long deadline = System.nanoTime() + remainingNanos;
        synchronized (this.inFlightMonitor) {
            while (this.inFlight.get() > 0) {
                long left = deadline - System.nanoTime();
                if (left <= 0L) {
                    break;
                }
                try {
                    TimeUnit.NANOSECONDS.timedWait(this.inFlightMonitor, left);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    log.warn("recovery work shutdown wait interrupted remainingHandlers={}", this.inFlight.get(), ex);
                    break;
                }
            }
        }
        if (this.inFlight.get() > 0) {
            log.warn("recovery work shutdown budget exhausted with handlers still running; claims expire for takeover remainingHandlers={} budgetMs={}",
                    this.inFlight.get(), RecoveryWorkConfig.RECOVERY_SHUTDOWN_BUDGET.toMillis());
        }
    }

    private static long nextReadyScore(long minDueMs, long claimUntilMs, long nowMs) {
        long activeClaimUntil = claimUntilMs > nowMs ? claimUntilMs : 0L;
        return Math.max(minDueMs, activeClaimUntil);
    }

    private static long nowMs() {
        return System.currentTimeMillis();
    }

    private static final class ScanCounters {

        private int attempted;

        private int claimed;

        private int submitted;

        private int rejected;

        private int adjusted;

    }

}
