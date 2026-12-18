package com.example.configmgr.ai.recovery;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

/**
 * AI 恢复 work 域的单调关闭总预算（停止接收/等待 handler 与关闭执行器共享同一 deadline）。
 */
public final class RecoveryShutdownClock {

    private final long budgetNanos;

    private final AtomicLong deadlineNanos = new AtomicLong(0L);

    public RecoveryShutdownClock(Duration budget) {
        if (budget == null || budget.isZero() || budget.isNegative()) {
            throw new IllegalArgumentException("recovery shutdown budget must be positive");
        }
        this.budgetNanos = budget.toNanos();
    }

    public long startDeadline() {
        return this.deadlineNanos.updateAndGet(current -> current == 0L ? System.nanoTime() + this.budgetNanos : current);
    }

    public long remainingNanos() {
        long deadline = this.deadlineNanos.get();
        if (deadline == 0L) {
            return this.budgetNanos;
        }
        return Math.max(0L, deadline - System.nanoTime());
    }

    public Duration remainingDuration() {
        return Duration.ofNanos(Math.max(1L, remainingNanos()));
    }

}
