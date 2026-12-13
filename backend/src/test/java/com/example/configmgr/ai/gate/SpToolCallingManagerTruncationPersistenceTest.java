package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.ExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SpToolCallingManagerTruncationPersistenceTest {

    @Test
    void settledTruncatedResultCarriesFlagBeforeLedgerWrite() throws Exception {
        AiProperties properties = new AiProperties();
        properties.getResultBudget().getModel().setDefaultMaxChars(8);
        ToolResultLimiter limiter = new ToolResultLimiter(properties);
        RunStore store = mock(RunStore.class);
        PendingToolCall pending = pending();
        when(store.pendingLenient("run-1", "call-1")).thenReturn(pending);
        when(store.instanceId()).thenReturn("inst-1");
        SpToolCallingManager manager = manager(store, limiter, properties);

        PendingToolCall fresh = invokeFresh(manager, pending, "0123456789ABCDEF");

        assertThat(fresh.isResultTruncated()).isTrue();
        assertThat(fresh.getResultText()).isEqualTo("0123456789ABCDEF");
    }

    @Test
    void untruncatedExecutionPersistsFalse() throws Exception {
        AiProperties properties = new AiProperties();
        properties.getResultBudget().getModel().setDefaultMaxChars(40);
        ToolResultLimiter limiter = new ToolResultLimiter(properties);
        RunStore store = mock(RunStore.class);
        PendingToolCall pending = pending();
        when(store.pendingLenient("run-1", "call-1")).thenReturn(pending);
        when(store.instanceId()).thenReturn("inst-1");
        SpToolCallingManager manager = manager(store, limiter, properties);

        PendingToolCall fresh = invokeFresh(manager, pending, "short");

        assertThat(fresh.isResultTruncated()).isFalse();
        assertThat(fresh.getResultText()).isEqualTo("short");
    }

    private static PendingToolCall invokeFresh(SpToolCallingManager manager, PendingToolCall pending,
                                               String text) throws Exception {
        Class<?> scopeType = Class.forName("com.example.configmgr.ai.gate.SpToolCallingManager$JobExecutionScope");
        var scopeCtor = scopeType.getDeclaredConstructors()[0];
        scopeCtor.setAccessible(true);
        Object scope = scopeCtor.newInstance(null, null);
        Class<?> executionType = Class.forName("com.example.configmgr.ai.gate.SpToolCallingManager$ToolExecution");
        var executionCtor = executionType.getDeclaredConstructor(String.class, boolean.class, boolean.class,
                boolean.class);
        executionCtor.setAccessible(true);
        Object execution = executionCtor.newInstance(text, true, false, false);
        return ReflectionTestUtils.invokeMethod(manager, "freshForSettlement", "run-1", null, pending,
                execution, scope, null);
    }

    private static SpToolCallingManager manager(RunStore store, ToolResultLimiter limiter,
                                                AiProperties properties) {
        return new SpToolCallingManager(store, null, null, null, null, null, null, limiter, List.of(),
                null, null, null, null, properties, mock(ExecutorService.class));
    }

    private static PendingToolCall pending() {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-1");
        pending.setName("list_tasks");
        pending.setKind(PendingToolCall.KIND_BACKEND);
        pending.setArguments("{}");
        return pending;
    }
}
