package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tool.FrontendToolGuard;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;

import java.util.List;

/**
 * 测试侧统一构造入口：生产已删除只服务测试的便利构造器，这里显式补默认值。
 */
public final class SpToolCallingManagerTestFactory {

    private SpToolCallingManagerTestFactory() {
    }

    public static SpToolCallingManager create(RunStore store, RunRegistry registry, ConfirmGate gate,
                                              ToolRegistry toolRegistry, MessageJsonCodec codec,
                                              ToolActivityBeacon beacon, CancellationRegistry cancellations,
                                              ToolResultLimiter limiter, List<FrontendToolGuard> frontendGuards) {
        return create(store, registry, gate, toolRegistry, codec, beacon, cancellations, limiter, frontendGuards, null);
    }

    public static SpToolCallingManager create(RunStore store, RunRegistry registry, ConfirmGate gate,
                                              ToolRegistry toolRegistry, MessageJsonCodec codec,
                                              ToolActivityBeacon beacon, CancellationRegistry cancellations,
                                              ToolResultLimiter limiter, List<FrontendToolGuard> frontendGuards,
                                              ToolPreflightService preflight) {
        return create(store, registry, gate, toolRegistry, codec, beacon, cancellations, limiter, frontendGuards,
                preflight, null, null, null);
    }

    public static SpToolCallingManager create(RunStore store, RunRegistry registry, ConfirmGate gate,
                                              ToolRegistry toolRegistry, MessageJsonCodec codec,
                                              ToolActivityBeacon beacon, CancellationRegistry cancellations,
                                              ToolResultLimiter limiter, List<FrontendToolGuard> frontendGuards,
                                              ToolPreflightService preflight, ToolResourceLocks resourceLocks,
                                              ToolTargetResolver targetResolver, ToolUnknownReconciler unknownReconciler) {
        stubRegisteredCallbacks(toolRegistry);
        return new SpToolCallingManager(store, registry, gate, toolRegistry, codec, beacon, cancellations, limiter,
                frontendGuards, preflight, resourceLocks, targetResolver, unknownReconciler, new AiProperties(), null);
    }

    public static SpToolCallingManager create(RunStore store, RunRegistry registry, ConfirmGate gate,
                                              ToolRegistry toolRegistry, MessageJsonCodec codec,
                                              ToolActivityBeacon beacon, CancellationRegistry cancellations,
                                              ToolResultLimiter limiter, List<FrontendToolGuard> frontendGuards,
                                              ToolPreflightService preflight, ToolResourceLocks resourceLocks,
                                              ToolTargetResolver targetResolver, ToolUnknownReconciler unknownReconciler,
                                              AiProperties properties) {
        stubRegisteredCallbacks(toolRegistry);
        return new SpToolCallingManager(store, registry, gate, toolRegistry, codec, beacon, cancellations, limiter,
                frontendGuards, preflight, resourceLocks, targetResolver, unknownReconciler, properties, null);
    }

    public static SpToolCallingManager create(RunStore store, RunRegistry registry, ConfirmGate gate,
                                              ToolRegistry toolRegistry, MessageJsonCodec codec,
                                              ToolActivityBeacon beacon, CancellationRegistry cancellations,
                                              ToolResultLimiter limiter, List<FrontendToolGuard> frontendGuards,
                                              ToolPreflightService preflight, ToolResourceLocks resourceLocks,
                                              ToolTargetResolver targetResolver, ToolUnknownReconciler unknownReconciler,
                                              AiProperties properties, java.util.concurrent.ExecutorService executor) {
        stubRegisteredCallbacks(toolRegistry);
        return new SpToolCallingManager(store, registry, gate, toolRegistry, codec, beacon, cancellations, limiter,
                frontendGuards, preflight, resourceLocks, targetResolver, unknownReconciler, properties, executor);
    }

    public static void stubRegisteredCallbacks(ToolRegistry toolRegistry) {
        if (!org.mockito.Mockito.mockingDetails(toolRegistry).isMock()) {
            return;
        }
        org.mockito.Mockito.lenient()
                .when(toolRegistry.getCallback(org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(invocation -> org.mockito.Mockito.mock(org.springframework.ai.tool.ToolCallback.class));
    }
}
