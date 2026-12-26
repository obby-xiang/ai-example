package com.example.configmgr.ai.recovery;

import com.example.configmgr.ai.tenant.TenantUser;

import java.util.Map;

/**
 * Redis 共享恢复 work 队列门面（ready 索引 + per-run 聚合链）。
 */
public interface RecoveryWorkQueue {

    RecoveryOfferResult offer(TenantUser identity, String runId, RecoveryChain chain);

    RecoveryOfferResult offerIfAbsent(TenantUser identity, String runId, RecoveryChain chain);

    /**
     * 外部续跑触发的 CONFIRM_RETRY 专用 offer：目标链已存在且存在有效 claim 时原子返回
     * {@code IN_PROGRESS}，不覆盖共享链；仅接受 {@link RecoveryChainType#CONFIRM_RETRY}。
     */
    RecoveryOfferResult offerExternalConfirmCycle(TenantUser identity, String runId, RecoveryChain chain);

    boolean isChainCancelled(TenantUser identity, String runId, String chainKey, long businessGeneration);

    boolean isCurrentChainCancelled(TenantUser identity, String runId, String chainKey);

    void cancelAllForRun(TenantUser identity, String runId);

    void registerHandler(RecoveryChainType type, RecoveryWorkHandler handler);

    boolean isChainHandledInline(ClaimToken token, RecoveryChain chain);

    TransitionOutcome complete(ClaimToken token, String chainKey, long businessGeneration, long payloadRevision);

    TransitionOutcome handoff(ClaimToken token, String chainKey, long businessGeneration, long payloadRevision);

    TransitionOutcome retry(ClaimToken token, RecoveryChain updatedChain);

    boolean isClaimVerified(ClaimToken token, String chainKey, long businessGeneration, long payloadRevision);

    boolean hasChain(TenantUser identity, String runId, String chainKey);

    boolean isClaimReleased(ClaimToken token);

    RunClaimResult claimRun(TenantUser identity, String runId, String owner);

    void start();

    void stop();

    void reconcileOnce();

    void scanOnce();

    boolean isScanOwner();

    Map<String, Object> lastScanReport();

}
