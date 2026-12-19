package com.example.configmgr.task.entity;

/**
 * 导入任务复核状态；未分配复核人时 Task 上为 {@code null}。
 */
public enum ReviewStatus {
    PENDING_REVIEW,
    APPROVED,
    REJECTED
}
