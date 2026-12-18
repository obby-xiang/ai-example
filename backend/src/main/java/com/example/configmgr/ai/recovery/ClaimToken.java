package com.example.configmgr.ai.recovery;

import com.example.configmgr.ai.tenant.TenantUser;

/**
 * 一次共享 work claim 的所有权令牌（owner + claimEpoch + claimUntil）。
 */
public record ClaimToken(TenantUser identity, String runId, String owner, long epoch, long claimUntilMs) {
}
