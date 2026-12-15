package com.example.configmgr.ai.run;

import com.example.configmgr.ai.tenant.TenantUser;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

/**
 * {@link ResumeNotifyTruth} 的 Redis 真值实现：复用既有 {@link RunStore} 与 {@link LeaseService}。
 *
 * <p>回调必须已按身份打开 {@code RunIdentityScope}；任一真值读取失败均按不可派发处理。
 */
@Slf4j
@Component
public class RedisResumeNotifyTruth implements ResumeNotifyTruth {

    private final RunStore store;

    public RedisResumeNotifyTruth(@Lazy RunStore store) {
        this.store = store;
    }

    @Override
    public LeaseState verifyLease(TenantUser identity, String runId, String owner, long epoch) {
        if (identity == null || StringUtils.isBlank(runId) || StringUtils.isBlank(owner) || epoch <= 0L) {
            return LeaseState.LOST;
        }
        try {
            LeaseService leases = this.store.leaseService();
            if (leases == null) {
                return LeaseState.UNAVAILABLE;
            }
            String leaseKey = this.store.runLeaseKey(runId);
            LeaseService.Hold hold = leases.verifyHeld(leaseKey, epoch, owner);
            if (hold == LeaseService.Hold.UNAVAILABLE) {
                return LeaseState.UNAVAILABLE;
            }
            if (hold != LeaseService.Hold.HELD) {
                return LeaseState.LOST;
            }
            return this.store.fenceEpoch(runId) == epoch ? LeaseState.HELD : LeaseState.LOST;
        } catch (RuntimeException ex) {
            log.warn("resume notify lease truth unavailable identity={} runId={} owner={} epoch={}",
                    identity, runId, owner, epoch, ex);
            return LeaseState.UNAVAILABLE;
        }
    }

    @Override
    public boolean isResumeReady(TenantUser identity, String runId) {
        if (identity == null || StringUtils.isBlank(runId)) {
            return false;
        }
        try {
            RunSnapshot snapshot = this.store.get(runId, identity.tenantId(), identity.userId());
            if (snapshot == null) {
                return false;
            }
            return ResumeRecoveryPolicy.isResumeAllowed(snapshot, this.store.pendings(runId));
        } catch (RuntimeException ex) {
            log.warn("resume notify state truth unavailable identity={} runId={}", identity, runId, ex);
            return false;
        }
    }

}
