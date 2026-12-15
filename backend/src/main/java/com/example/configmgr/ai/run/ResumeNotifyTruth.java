package com.example.configmgr.ai.run;

import com.example.configmgr.ai.tenant.TenantUser;

/**
 * 续跑通知回调前的 Redis 真值复核端口；由后续接线注入真实租约/快照/pending 实现。
 */
public interface ResumeNotifyTruth {

    enum LeaseState {

        HELD, LOST, UNAVAILABLE

    }

    /**
     * 复核当前 owner/epoch 仍持有租约，且 fence 未推进到更高代次。
     */
    LeaseState verifyLease(TenantUser identity, String runId, String owner, long epoch);

    /**
     * 复核快照仍为 SUSPENDED 且不存在 PENDING 的非 BACKEND 外部项（统一允许续跑判据）。
     */
    boolean isResumeReady(TenantUser identity, String runId);

}
