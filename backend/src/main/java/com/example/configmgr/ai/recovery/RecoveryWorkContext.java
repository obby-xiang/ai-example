package com.example.configmgr.ai.recovery;

import com.example.configmgr.ai.tenant.TenantUser;

/**
 * 单条已 claim 逻辑链的执行上下文：只能通过 owner+claimEpoch+业务代次 CAS 提交迁移。
 */
public final class RecoveryWorkContext {

    private final RecoveryWorkQueue queue;
    private final ClaimToken token;
    private final RecoveryChain chain;
    private volatile boolean settled;
    private volatile boolean asyncPending;

    RecoveryWorkContext(RecoveryWorkQueue queue, ClaimToken token, RecoveryChain chain) {
        this.queue = queue;
        this.token = token;
        this.chain = chain;
    }

    public TenantUser identity() {
        return this.token.identity();
    }

    public String runId() {
        return this.token.runId();
    }

    public ClaimToken token() {
        return this.token;
    }

    public RecoveryChain chain() {
        return this.chain;
    }

    public TransitionOutcome complete() {
        this.settled = true;
        return this.queue.complete(this.token, this.chain.chainKey(), this.chain.businessGeneration(),
                this.chain.payloadRevision());
    }

    public TransitionOutcome handoff() {
        this.settled = true;
        return this.queue.handoff(this.token, this.chain.chainKey(), this.chain.businessGeneration(),
                this.chain.payloadRevision());
    }

    public boolean isClaimVerified() {
        return this.queue.isClaimVerified(this.token, this.chain.chainKey(), this.chain.businessGeneration(),
                this.chain.payloadRevision());
    }

    public TransitionOutcome retry(RecoveryChain updatedChain) {
        this.settled = true;
        return this.queue.retry(this.token, updatedChain);
    }

    public void markAsyncPending() {
        this.settled = true;
        this.asyncPending = true;
    }

    public boolean isSettled() {
        return this.settled;
    }

    public boolean isAsyncPending() {
        return this.asyncPending;
    }

}
