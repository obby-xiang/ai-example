package com.example.configmgr.ai.recovery;

import com.fasterxml.jackson.annotation.JsonIgnore;

/**
 * 共享 recovery work offer 的结果；拒绝不得当作已受理。
 */
public record RecoveryOfferResult(Status status, String detail) {

    public enum Status {
        OFFERED,
        ALREADY_PRESENT,
        IN_PROGRESS,
        REJECTED_CAPACITY_FULL,
        REJECTED_CHAINS,
        REJECTED_PAYLOAD,
        REJECTED_INVALID,
        REJECTED_STOPPED,
        ERROR
    }

    public static RecoveryOfferResult offered() {
        return new RecoveryOfferResult(Status.OFFERED, "");
    }

    public static RecoveryOfferResult alreadyPresent() {
        return new RecoveryOfferResult(Status.ALREADY_PRESENT, "");
    }

    public static RecoveryOfferResult rejected(Status status, String detail) {
        return new RecoveryOfferResult(status, detail);
    }

    @JsonIgnore
    public boolean isAccepted() {
        return this.status == Status.OFFERED || this.status == Status.ALREADY_PRESENT;
    }

}
