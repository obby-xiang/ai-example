package com.example.configmgr.ai.run;

import org.apache.commons.lang3.ObjectUtils;

/**
 * 终态收尾的 per-run 进程内条带监视器。
 *
 * <p>取消收尾（{@code ResilientChatService.cancelTerminal} 经
 * {@link CancelledRunFinalizer#finalizeMonitor(String)}）与快照终帧补写
 * （{@code SseChatEmitter.tryBackfillTerminalFrame}）在<b>同实例</b>内共用同一把条带锁，
 * 使"读快照判终态 → 写终态/归档终帧"互为临界区，避免快照补帧抢先归档导致取消终帧字段丢失。
 * 跨实例仍以快照持久化的取消事实为准（两者产出同一份 {@code done} 元数据）。
 */
final class RunFinalizeMonitors {

    private static final int STRIPES = 64;

    private static final Object[] MONITORS = new Object[STRIPES];

    static {
        for (int i = 0; i < STRIPES; i++) {
            MONITORS[i] = new Object();
        }
    }

    private RunFinalizeMonitors() {
    }

    static Object forRun(String runId) {
        int hash = ObjectUtils.hashCode(runId);
        return MONITORS[(hash & 0x7fffffff) % STRIPES];
    }
}
