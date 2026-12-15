package com.example.configmgr.ai.run;

/**
 * 续跑通知的实际派发端口；后续由 ResumeService 侧接线实现。
 *
 * <p>实现必须只做有界异步派发，禁止在监听线程执行模型、工具、长重建或长重试。
 */
@FunctionalInterface
public interface ResumeNotifyTrigger {

    /**
     * @param runId      目标轮次
     * @param woke       必须为 {@code false}（由通知触发的空唤醒语义）
     * @param fromNotify 固定为 {@code true}，标识通知来源
     */
    void triggerResume(String runId, boolean woke, boolean fromNotify);

}
