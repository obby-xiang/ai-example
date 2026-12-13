package com.example.configmgr.ai.fact;

/**
 * 待决卡状态；APPROVED/REJECTED/CANCELLED/EXPIRED 均为终态且互不混同。
 */
public enum PendingStatus {
    PENDING,
    APPROVED,
    REJECTED,
    CANCELLED,
    EXPIRED;

    public boolean isTerminal() {
        return this != PENDING;
    }
}
