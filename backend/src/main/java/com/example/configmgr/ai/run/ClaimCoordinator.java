package com.example.configmgr.ai.run;

import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.FactAccessException;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.AiStateUnavailableException;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * 会话级单飞 claim（B3b）：每个 {@code conversationId} 只有一把 claim，runId/kind 只作诊断。
 *
 * <p>键为 {@link ConversationFactStore#baseKey(String)} 派生的
 * {@code :claim} / {@code :claim:fence}；计数器由 {@link #claimEpochKey(String)} 统一派生为
 * {@code ai:lease:epoch:{c:<cid>}:claim}，与 run 的 per-run 计数器相互独立、同槽。
 * 抢租只走 {@link LeaseService#acquireFenced}，且只有 {@code created=true} 才返回 token：
 * 同 owner 重试与异 owner 占用均返回 empty。TTL=60s，执行期续租=20s；续租/释放同时校验
 * owner+fence，UNAVAILABLE 失败关闭，LOST 后停止写入。
 */
public final class ClaimCoordinator {

    private static final Logger log = LoggerFactory.getLogger(ClaimCoordinator.class);

    private static final Duration CLAIM_TTL = Duration.ofSeconds(60);

    private static final Duration RENEW_INTERVAL = Duration.ofSeconds(20);

    private final LeaseService leases;

    private final ConversationFactStore facts;

    private final LongSupplier clock;

    public ClaimCoordinator(LeaseService leases, ConversationFactStore facts, LongSupplier clock) {
        this.leases = Objects.requireNonNull(leases, "leases");
        this.facts = Objects.requireNonNull(facts, "facts");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * claim 的 Redis 键（与 {@code :claim:fence} 及 epoch 计数器同槽）。
     */
    public static String claimKey(String conversationId) {
        return ConversationFactStore.baseKey(conversationId) + ":claim";
    }

    /**
     * claim 的 fence 键（与 claim 键同槽）。
     */
    public static String claimFenceKey(String conversationId) {
        return ConversationFactStore.baseKey(conversationId) + ":claim:fence";
    }

    /**
     * claim 的取号计数器键：{@code ai:lease:epoch:{c:<cid>}:claim}。
     *
     * <p>由 claim 键经 {@link LeaseService#epochKeyFor(String)} 统一派生，保证与 claim/fence 同槽，
     * 且与任何 run 的 {@code :<runId>} 计数器相互独立。
     */
    public static String claimEpochKey(String conversationId) {
        return LeaseService.epochKeyFor(claimKey(conversationId));
    }

    /**
     * 尝试取得会话 claim。只有本次真正创建租约（{@code created=true}）才返回 token；
     * 同会话第二次调用（含同 owner 重试）返回 {@link Optional#empty()}。
     *
     * @throws AiStateUnavailableException Redis/状态不可确认，调用方必须失败关闭
     */
    public Optional<ClaimToken> tryClaim(ClaimRequest request) {
        requireValid(request);
        TenantUser identity = requireOwner(request.conversationId());
        LeaseService.AcquireResult acquired = this.leases.acquireFenced(claimKey(request.conversationId()),
                claimFenceKey(request.conversationId()), CLAIM_TTL, request.ownerToken());
        if (acquired.outcome() == LeaseService.AcquireOutcome.UNAVAILABLE) {
            throw new AiStateUnavailableException("conversation claim unavailable conversationId="
                    + request.conversationId());
        }
        if (!acquired.created() || acquired.lease() == null) {
            return Optional.empty();
        }
        LeaseService.Lease lease = acquired.lease();
        try {
            this.leases.markDriving(lease, () -> true, identity, CLAIM_TTL, RENEW_INTERVAL);
        } catch (RuntimeException ex) {
            this.leases.release(lease);
            throw ex;
        }
        return Optional.of(new ClaimToken(request.ownerToken(), lease.epoch(), expiresAt()));
    }

    /**
     * 续租：仅 owner+fence 同时匹配且会话仍归当前身份才续期；LOST 返回空 token，
     * 状态不可确认返回 UNAVAILABLE，不伪报成功。
     */
    public ClaimRenewal renew(String conversationId, ClaimToken token) {
        requireToken(token);
        ConversationFactStore.OwnerAccess access;
        try {
            access = this.facts.ownerAccess(conversationId);
        } catch (RuntimeException ex) {
            log.warn("claim owner check unavailable for renew conversationId={}", conversationId, ex);
            return new ClaimRenewal(ClaimRenewal.Status.UNAVAILABLE, null);
        }
        if (access != ConversationFactStore.OwnerAccess.OWNED) {
            return new ClaimRenewal(ClaimRenewal.Status.LOST, null);
        }
        LeaseService.Lease lease = new LeaseService.Lease(claimKey(conversationId), token.fence(),
                token.ownerToken());
        LeaseService.RenewOutcome outcome = this.leases.renewState(lease, CLAIM_TTL);
        return switch (outcome) {
            case RENEWED -> new ClaimRenewal(ClaimRenewal.Status.RENEWED,
                    new ClaimToken(token.ownerToken(), token.fence(), expiresAt()));
            case LOST -> new ClaimRenewal(ClaimRenewal.Status.LOST, null);
            case UNAVAILABLE -> new ClaimRenewal(ClaimRenewal.Status.UNAVAILABLE, null);
        };
    }

    /**
     * 释放：compare-and-delete（owner+fence 都匹配才删除）；无论 owner 校验或删除是否失败，
     * 都停止该 token 对应租约的续租任务，避免失败后继续上报存活。
     */
    public boolean release(String conversationId, ClaimToken token) {
        requireToken(token);
        LeaseService.Lease lease = new LeaseService.Lease(claimKey(conversationId), token.fence(),
                token.ownerToken());
        try {
            ConversationFactStore.OwnerAccess access;
            try {
                access = this.facts.ownerAccess(conversationId);
            } catch (RuntimeException ex) {
                log.warn("claim owner check unavailable for release conversationId={}", conversationId, ex);
                return false;
            }
            return access == ConversationFactStore.OwnerAccess.OWNED && this.leases.release(lease);
        } finally {
            this.leases.stopDriving(lease);
        }
    }

    /**
     * B1 owner 校验：只读 guard 与 meta，不读取历史正文。
     *
     * <p>正常不存在、跨身份、过期与清理中按结果值失败且不刷 WARN；schema/基础设施不可确认
     * 统一按 {@link AiStateUnavailableException} 失败关闭，并记录 WARN+Throwable。
     */
    private TenantUser requireOwner(String conversationId) {
        ConversationFactStore.OwnerAccess access;
        try {
            access = this.facts.ownerAccess(conversationId);
        } catch (RuntimeException ex) {
            log.warn("claim owner check unavailable conversationId={}", conversationId, ex);
            throw new AiStateUnavailableException("claim owner check unavailable conversationId="
                    + conversationId, ex);
        }
        return switch (access) {
            case OWNED -> RequestContextUtils.require();
            case NOT_FOUND -> throw FactAccessException.notFound();
            case EXPIRED -> throw FactAccessException.expired();
            case PURGING -> throw FactAccessException.purging();
        };
    }

    private static void requireToken(ClaimToken token) {
        if (token == null) {
            throw new IllegalArgumentException("claim token must not be null");
        }
    }

    private static void requireValid(ClaimRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("claim request must not be null");
        }
        if (StringUtils.isAnyBlank(request.conversationId(), request.runId(), request.kind(),
                request.ownerToken())) {
            throw new IllegalArgumentException("claim request requires conversationId/runId/kind/ownerToken");
        }
    }

    private Instant expiresAt() {
        return Instant.ofEpochMilli(this.clock.getAsLong()).plus(CLAIM_TTL);
    }

}
