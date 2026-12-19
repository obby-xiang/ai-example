package com.example.configmgr.ai.recovery;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.List;

/**
 * 单 run 的一次 claim 结果。
 */
public record RunClaimResult(Status status, ClaimToken token, List<RecoveryChain> chains, long nextDueMs) {

    public enum Status {
        CLAIMED,
        CLAIMED_ACTIVE,
        NOT_DUE,
        NO_WORK,
        ERROR
    }

    public static RunClaimResult error() {
        return new RunClaimResult(Status.ERROR, null, List.of(), 0L);
    }

    @JsonIgnore
    public boolean isClaimed() {
        return this.status == Status.CLAIMED && this.token != null;
    }

}
