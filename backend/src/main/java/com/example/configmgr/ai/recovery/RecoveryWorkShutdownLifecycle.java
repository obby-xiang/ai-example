package com.example.configmgr.ai.recovery;

import com.example.configmgr.common.ExecutorShutdownLifecycle;

import java.util.List;
import java.util.concurrent.ExecutorService;

/**
 * 恢复 work 域生命周期 owner：消费方先停止接收并等待 handler，随后按同一单调 5 秒预算关闭执行器。
 */
public final class RecoveryWorkShutdownLifecycle implements AutoCloseable {

    private final List<ExecutorService> executors;

    private final RecoveryShutdownClock clock;

    public RecoveryWorkShutdownLifecycle(List<ExecutorService> executors, RecoveryShutdownClock clock) {
        this.executors = List.copyOf(executors);
        this.clock = clock;
    }

    @Override
    public void close() {
        this.clock.startDeadline();
        new ExecutorShutdownLifecycle(this.executors, this.clock.remainingDuration()).close();
    }

}
