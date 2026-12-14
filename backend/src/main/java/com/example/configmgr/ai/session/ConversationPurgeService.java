package com.example.configmgr.ai.session;

import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationPurgeGuard;
import com.example.configmgr.ai.fact.PurgeResult;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.RecoveryCoordinator;
import com.example.configmgr.ai.run.RecoveryExecutionResult;
import com.example.configmgr.ai.run.RedisConversationEventStore;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.tenant.RunIdentityScope;
import com.example.configmgr.ai.tenant.TenantUser;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * B4b 会话销毁编排：活跃 run 收口 → PURGING → stream → run lease → compaction lease →
 * RunStore.deleteRun → claim 三键 → B1 事实删除 → PURGED → due 回收。
 *
 * <p>run 枚举严格有界（100/批）；guard 失败保留 due；PURGED 后遗留 due 由下一轮幂等回收；
 * 所有 Redis/状态异常失败关闭并可重试，不删除业务产物。
 */
@Slf4j
public class ConversationPurgeService {

    private static final Duration GUARD_GRACE = Duration.ofHours(48);

    private static final int RUN_BATCH_LIMIT = 100;

    private final StringRedisTemplate redis;

    private final ConversationFactStore facts;

    private final ConversationPurgeGuard guard;

    private final RunStore runs;

    private final RecoveryCoordinator recovery;

    private final SessionDueIndex due;

    private final RedisSessionClock clock;

    public ConversationPurgeService(StringRedisTemplate redis, ConversationFactStore facts,
                                    ConversationPurgeGuard guard, RunStore runs, RecoveryCoordinator recovery,
                                    SessionDueIndex due, RedisSessionClock clock) {
        this.redis = redis;
        this.facts = facts;
        this.guard = guard;
        this.runs = runs;
        this.recovery = recovery;
        this.due = due;
        this.clock = clock;
    }

    /**
     * 执行一次会话销毁。{@code force=true} 用于显式 DELETE；否则仅在 {@code expiresAt <= now} 时执行。
     */
    public PurgeOutcome purge(String conversationId, TenantUser owner, long expectedEpoch, Instant expiresAt,
                              boolean force) {
        if (StringUtils.isBlank(conversationId) || owner == null || expectedEpoch <= 0L || expiresAt == null) {
            return PurgeOutcome.stale();
        }
        if (!force && this.clock.now().isBefore(expiresAt)) {
            return PurgeOutcome.notDue();
        }
        PurgeOutcome active;
        try (RunIdentityScope.Scope ignored = RunIdentityScope.open(owner.tenantId(), owner.userId())) {
            active = closeActiveRuns(conversationId);
        }
        if (active != null) {
            return active;
        }
        Duration ttl = Duration.ofMillis(Math.max(1L,
                expiresAt.plus(GUARD_GRACE).toEpochMilli() - this.clock.nowMillis()));
        ConversationPurgeGuard.AcquireResult acquired = this.guard.acquire(conversationId, expectedEpoch,
                owner.tenantId(), ttl);
        if (acquired.isAlreadyPurged()) {
            return removeFactsAndDue(conversationId, owner, expectedEpoch);
        }
        if (!acquired.isProceed()) {
            return acquired.isBusy() ? PurgeOutcome.inProgress() : PurgeOutcome.stale();
        }
        return executePhases(conversationId, owner, expectedEpoch);
    }

    private PurgeOutcome executePhases(String conversationId, TenantUser owner, long expectedEpoch) {
        String phase = "STREAM_LEASE";
        try {
            try (RunIdentityScope.Scope ignored =
                         RunIdentityScope.open(owner.tenantId(), owner.userId())) {
                if (!deleteRuntimeKeys(conversationId)) {
                    return PurgeOutcome.retry("RUN_LIMIT", List.of(conversationId));
                }
                phase = "RUN";
                if (!deleteRuns(conversationId, owner)) {
                    return PurgeOutcome.retry("RUN_LIMIT", List.of(conversationId));
                }
            }
            phase = "CLAIM";
            if (!deleteClaimKeys(conversationId)) {
                return PurgeOutcome.retry(phase, List.of(conversationId));
            }
            phase = "FACTS";
            PurgeResult factsResult;
            try (RunIdentityScope.Scope ignored =
                         RunIdentityScope.open(owner.tenantId(), TenantUser.SYSTEM_USER_ID)) {
                factsResult = this.facts.delete(conversationId, expectedEpoch);
            }
            if (!factsResult.completed()) {
                return PurgeOutcome.retry(StringUtils.defaultString(factsResult.phase(), phase),
                        List.of(conversationId));
            }
            phase = "PURGED";
            if (!this.guard.finish(conversationId, expectedEpoch, owner.tenantId())) {
                return PurgeOutcome.retry(phase, List.of(ConversationFactStore.guardKey(conversationId)));
            }
            phase = "DUE";
            if (!removeDue(conversationId)) {
                return PurgeOutcome.retry(phase, List.of(SessionDueIndex.DUE_KEY));
            }
            return PurgeOutcome.completed(factsResult.deletedKeys());
        } catch (RuntimeException ex) {
            log.warn("conversation purge failed conversationId={} epoch={} phase={}",
                    conversationId, expectedEpoch, phase, ex);
            return PurgeOutcome.retry(phase, List.of(conversationId));
        }
    }

    private PurgeOutcome closeActiveRuns(String conversationId) {
        Set<String> runIds;
        try {
            runIds = this.runs.activeRunIdsStrict(conversationId, RUN_BATCH_LIMIT);
        } catch (RuntimeException ex) {
            log.warn("conversation purge active run enumeration failed conversationId={}", conversationId, ex);
            return PurgeOutcome.retry("ACTIVE_RUN_LIMIT", List.of(conversationId));
        }
        for (String runId : CollectionUtils.emptyIfNull(runIds)) {
            RunSnapshot run = this.runs.get(runId);
            if (run == null || RunSnapshot.isTerminal(run.getStatus())) {
                continue;
            }
            RecoveryExecutionResult result = this.recovery.expire(conversationId, runId);
            if (result == null || !Strings.CS.equals("EXPIRED", result.outcome())) {
                log.warn("conversation purge active run not expired conversationId={} runId={} outcome={}",
                        conversationId, runId, result == null ? null : result.outcome());
                return PurgeOutcome.retry("ACTIVE_RUN", List.of(runId));
            }
        }
        return null;
    }

    private boolean deleteRuntimeKeys(String conversationId) {
        Set<String> runIds = this.runs.sessionRunIds(conversationId, RUN_BATCH_LIMIT);
        Set<String> keys = new java.util.LinkedHashSet<>();
        for (String runId : CollectionUtils.emptyIfNull(runIds)) {
            keys.add(this.runs.runLeaseKey(runId));
            keys.add(RedisConversationEventStore.ackKey(conversationId, runId));
            keys.add(RedisConversationEventStore.terminalAttemptKey(conversationId, runId));
            keys.add(RedisConversationEventStore.terminalReceiptKey(conversationId, runId));
        }
        keys.addAll(RedisConversationEventStore.perRunKernelKeys(this.redis, conversationId));
        keys.add(RedisConversationEventStore.eventsKey(conversationId));
        keys.add(RedisConversationEventStore.snapshotKey(conversationId));
        keys.add(RedisConversationEventStore.eventTrimKey(conversationId));
        keys.add(ConversationFactStore.compactionLeaseKey(conversationId));
        keys.add(ConversationFactStore.compactionLeaseFenceKey(conversationId));
        String epochKey = LeaseService.epochKeyFor(ConversationFactStore.compactionLeaseKey(conversationId));
        if (epochKey != null) {
            keys.add(epochKey);
        }
        boolean cleaned = true;
        for (String key : keys) {
            if (!deleteVerified(key)) {
                cleaned = false;
            }
        }
        return cleaned;
    }

    private boolean deleteVerified(String key) {
        Boolean removed = this.redis.delete(key);
        if (removed == null) {
            throw new IllegalStateException("redis delete returned no result key=" + key);
        }
        Boolean remains = this.redis.hasKey(key);
        if (remains == null) {
            throw new IllegalStateException("redis exists returned no result key=" + key);
        }
        if (BooleanUtils.isTrue(remains)) {
            log.warn("conversation purge residual key remains key={}", key);
            return false;
        }
        return true;
    }

    private boolean deleteOne(String key) {
        Boolean removed = this.redis.delete(key);
        if (removed == null) {
            throw new IllegalStateException("redis delete returned no result key=" + key);
        }
        return true;
    }

    private boolean deleteRuns(String conversationId, TenantUser owner) {
        Set<String> runIds = this.runs.sessionRunIds(conversationId, RUN_BATCH_LIMIT);
        for (String runId : CollectionUtils.emptyIfNull(runIds)) {
            this.runs.deleteRun(runId, owner.tenantId(), owner.userId());
        }
        return true;
    }

    private boolean deleteClaimKeys(String conversationId) {
        List<String> keys = List.of(ClaimCoordinator.claimKey(conversationId),
                ClaimCoordinator.claimFenceKey(conversationId),
                ClaimCoordinator.claimEpochKey(conversationId));
        Long removed = this.redis.delete(keys);
        if (removed == null) {
            throw new IllegalStateException("claim delete returned no result conversationId=" + conversationId);
        }
        return true;
    }

    private boolean removeDue(String conversationId) {
        this.due.remove(conversationId);
        return this.redis.opsForZSet().score(SessionDueIndex.DUE_KEY, conversationId) == null;
    }

    /**
     * PURGED guard 已存在时的幂等收口：<b>不再 finish guard</b>，但必须先在同一
     * fence/tenant/SYSTEM 作用域重删并核验 facts；失败保留 due 并返回 RETRY，
     * 只有确认无残留才删除 due 并完成。
     */
    private PurgeOutcome removeFactsAndDue(String conversationId, TenantUser owner, long expectedEpoch) {
        PurgeResult factsResult;
        try (RunIdentityScope.Scope ignored =
                     RunIdentityScope.open(owner.tenantId(), TenantUser.SYSTEM_USER_ID)) {
            factsResult = this.facts.delete(conversationId, expectedEpoch);
        } catch (RuntimeException ex) {
            log.warn("conversation purge facts re-delete failed conversationId={} epoch={}",
                    conversationId, expectedEpoch, ex);
            return PurgeOutcome.retry("FACTS", List.of(conversationId));
        }
        if (!factsResult.completed()) {
            return PurgeOutcome.retry(StringUtils.defaultString(factsResult.phase(), "FACTS"),
                    List.of(conversationId));
        }
        return removeDueAndComplete(conversationId, factsResult.deletedKeys());
    }

    private PurgeOutcome removeDueAndComplete(String conversationId, int deletedKeys) {
        if (!removeDue(conversationId)) {
            return PurgeOutcome.retry("DUE", List.of(SessionDueIndex.DUE_KEY));
        }
        return PurgeOutcome.completed(deletedKeys);
    }

    /**
     * 单次销毁结果。
     */
    public record PurgeOutcome(Status status, String phase, int deletedKeys, List<String> errors) {

        public enum Status {
            COMPLETED,
            RETRY,
            IN_PROGRESS,
            NOT_DUE,
            STALE_FENCE,
            ABSENT
        }

        public PurgeOutcome {
            errors = errors == null ? List.of() : List.copyOf(errors);
        }

        public static PurgeOutcome completed(int deletedKeys) {
            return new PurgeOutcome(Status.COMPLETED, "DONE", deletedKeys, List.of());
        }

        public static PurgeOutcome retry(String phase, List<String> errors) {
            return new PurgeOutcome(Status.RETRY, phase, 0, errors);
        }

        public static PurgeOutcome inProgress() {
            return new PurgeOutcome(Status.IN_PROGRESS, "GUARD", 0, List.of());
        }

        public static PurgeOutcome notDue() {
            return new PurgeOutcome(Status.NOT_DUE, "DUE", 0, List.of());
        }

        public static PurgeOutcome stale() {
            return new PurgeOutcome(Status.STALE_FENCE, "GUARD", 0, List.of());
        }

        public static PurgeOutcome absent() {
            return new PurgeOutcome(Status.ABSENT, "GUARD", 0, List.of());
        }
    }
}
