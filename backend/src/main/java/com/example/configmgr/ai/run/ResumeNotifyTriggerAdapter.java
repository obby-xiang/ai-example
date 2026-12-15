package com.example.configmgr.ai.run;

import com.example.configmgr.ai.gate.ConfirmGate;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * 通知回调到既有续跑触发通路的适配器：监听线程只做有界派发，不执行模型或长重建。
 */
@Slf4j
@Component
public class ResumeNotifyTriggerAdapter implements ResumeNotifyTrigger {

    private final ObjectProvider<ConfirmGate> confirmGateProvider;
    private final Executor dispatchExecutor;

    public ResumeNotifyTriggerAdapter(ObjectProvider<ConfirmGate> confirmGateProvider,
                                      @Qualifier("aiResumeTrigger") Executor dispatchExecutor) {
        this.confirmGateProvider = confirmGateProvider;
        this.dispatchExecutor = dispatchExecutor;
    }

    @Override
    public void triggerResume(String runId, boolean woke, boolean fromNotify) {
        if (StringUtils.isBlank(runId)) {
            return;
        }
        ConfirmGate gate = this.confirmGateProvider.getIfAvailable();
        if (gate == null) {
            log.warn("resume notify trigger skipped: confirm gate unavailable runId={}", runId);
            return;
        }
        try {
            this.dispatchExecutor.execute(() -> {
                try {
                    gate.triggerResume(runId, woke, fromNotify);
                } catch (RuntimeException ex) {
                    log.warn("resume notify trigger failed runId={} woke={} fromNotify={}", runId, woke, fromNotify, ex);
                }
            });
        } catch (RejectedExecutionException ex) {
            log.warn("resume notify trigger rejected by bounded executor runId={} (recovery due remains authoritative)", runId, ex);
        }
    }

}
