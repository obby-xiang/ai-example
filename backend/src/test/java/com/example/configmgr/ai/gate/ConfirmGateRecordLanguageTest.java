package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.FakeLeaseRedis;
import com.example.configmgr.ai.run.FakeRenewScheduler;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.ResumeService;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunContextScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 批次 B2 ConfirmGate 记录语言验收：
 * - evaluateTrigger 在读取快照后以快照身份+语言包裹状态评估、预检、未决结束文案与 dispatch；
 * - runDispatchWorker 直接使用参数快照身份+语言，不依赖任务装饰器提交语言；
 * - convergeExpiredParkedFrontend 从 pending 评估、到期决策开始即使用记录语言；
 * - 缺快照保留原终局；双实例单驱动、终态不复活；退出恢复调用线程上下文。
 */
class ConfirmGateRecordLanguageTest {

    private static final String RUN_ID = "run-b2-confirm-language";

    private static final String SESSION_ID = "s-b2-confirm-language";

    private static final String CALL_ID = "call-b2-confirm-language";

    private static final long TENANT_ID = 1L;

    private static final long USER_ID = 101L;

    private static final TenantUser RECORD_IDENTITY = new TenantUser(TENANT_ID, USER_ID);

    @SuppressWarnings("unchecked")
    @Test
    void evaluateTriggerAndDispatchWorkerUseRecordLanguageForPreflightResumeAndExecutor() {
        InMemoryRunStore store = new InMemoryRunStore(true);
        seedSuspended(store, RUN_ID, RequestContext.EN);
        ResumeService resumeService = mock(ResumeService.class);
        ToolPreflightService preflight = mock(ToolPreflightService.class);
        AtomicReference<String> submitLanguage = new AtomicReference<>();
        List<String> resumeLanguages = Collections.synchronizedList(new ArrayList<>());
        List<String> preflightLanguages = Collections.synchronizedList(new ArrayList<>());
        List<TenantUser> resumeIdentities = Collections.synchronizedList(new ArrayList<>());
        List<TenantUser> preflightIdentities = Collections.synchronizedList(new ArrayList<>());
        when(preflight.inspect(anyString(), anyString(), any(AiContext.class))).thenAnswer(invocation -> {
            preflightLanguages.add(RequestContextUtils.currentLocale());
            preflightIdentities.add(RequestContextUtils.currentOrNull());
            return null;
        });
        when(resumeService.resume(eq(RUN_ID))).thenAnswer(invocation -> {
            resumeLanguages.add(RequestContextUtils.currentLocale());
            resumeIdentities.add(RequestContextUtils.currentOrNull());
            preflight.inspect("create_task", "{}", AiContext.empty());
            return new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED,
                    Map.of("runId", RUN_ID, "resumed", true));
        });
        ConfirmGate gate = gate(store, resumeService, mock(RunRegistry.class),
                runnable -> {
                    submitLanguage.set(RequestContextUtils.currentLocale());
                    try (RunContextScope.Scope ignored =
                                 RunContextScope.open((TenantUser) null, RequestContext.ZH)) {
                        runnable.run();
                    }
                }, null, null);

        ConfirmGate.ResumeTrigger trigger;
        try (RequestContextUtils.SafeCloseable caller =
                     RequestContextUtils.useContext(RECORD_IDENTITY, RequestContext.ZH)) {
            RequestContext before = rawHolder().get();
            trigger = gate.triggerResumeForParked(RUN_ID);
            assertThat(RequestContextUtils.currentLocale()).as("派发结束恢复调用线程语言 ZH")
                    .isEqualTo(RequestContext.ZH);
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(RECORD_IDENTITY);
            assertThat(rawHolder().get()).as("派发结束恢复调用线程原始上下文").isEqualTo(before);
        }
        assertThat(rawHolder().get()).isNull();
        assertThat(trigger.triggered()).isTrue();
        assertThat(submitLanguage.get()).as("evaluateTrigger 作用域内提交语言为记录 EN")
                .isEqualTo(RequestContext.EN);
        assertThat(resumeLanguages).as("runDispatchWorker 不依赖装饰器/池线程语言，直接使用记录 EN")
                .containsExactly(RequestContext.EN);
        assertThat(preflightLanguages).as("dispatch 内预检使用记录 EN").containsExactly(RequestContext.EN);
        assertThat(resumeIdentities).containsExactly(RECORD_IDENTITY);
        assertThat(preflightIdentities).containsExactly(RECORD_IDENTITY);
    }

    @SuppressWarnings("unchecked")
    @Test
    void exhaustedDispatchDeliversUnresolvedEndingInRecordLanguage() {
        InMemoryRunStore store = new InMemoryRunStore(true);
        seedSuspended(store, RUN_ID, RequestContext.EN);
        AiProperties properties = new AiProperties();
        properties.getPark().setEnabled(true);
        properties.getPark().setMaxDispatchRetries(1);
        ResumeService resumeService = mock(ResumeService.class);
        when(resumeService.resume(anyString())).thenReturn(new ResumeService.ResumeResult(
                ResumeService.Outcome.CANCEL_STATE_UNKNOWN,
                Map.of("runId", RUN_ID, "resumed", false, "reason", "CANCEL_STATE_UNKNOWN")));
        RunRegistry registry = mock(RunRegistry.class);
        SseChatEmitter emitter = mock(SseChatEmitter.class);
        AtomicReference<String> endingMessage = new AtomicReference<>();
        when(registry.find(RUN_ID)).thenReturn(emitter);
        when(emitter.subscriberCount()).thenReturn(1);
        when(emitter.isTerminalFrameArchived()).thenReturn(false);
        when(emitter.unresolvedEnding(anyString(), anyString(), anyMap())).thenAnswer(invocation -> {
            endingMessage.set(invocation.getArgument(1));
            return 1;
        });
        com.example.configmgr.ai.recovery.TestRecoveryWorkQueue queue =
                new com.example.configmgr.ai.recovery.TestRecoveryWorkQueue((task, delay) -> {
                    task.run();
                    return () -> {
                    };
                });
        ConfirmGate gate = new ConfirmGate(store, registry, properties, mock(CancellationRegistry.class),
                new ToolActivityBeacon(), List.of(), providerOf(resumeService), Runnable::run, null, queue);

        ConfirmGate.ResumeTrigger trigger;
        try (RequestContextUtils.SafeCloseable caller =
                     RequestContextUtils.useContext(RECORD_IDENTITY, RequestContext.ZH)) {
            RequestContext before = rawHolder().get();
            trigger = gate.triggerResumeForParked(RUN_ID);
            assertThat(RequestContextUtils.currentLocale()).as("耗尽收流后恢复调用线程语言 ZH")
                    .isEqualTo(RequestContext.ZH);
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(RECORD_IDENTITY);
            assertThat(rawHolder().get()).isEqualTo(before);
        }
        assertThat(rawHolder().get()).isNull();
        assertThat(trigger.triggered()).isTrue();
        assertThat(endingMessage.get()).as("未决结束文案使用记录语言 EN")
                .contains("Your decision was recorded")
                .doesNotContain("决定已记录");
        verify(emitter).unresolvedEnding(anyString(), anyString(), anyMap());
    }

    @Test
    void convergeExpiredParkedFrontendUsesRecordLanguageFromPendingEvaluationAndRestoresRequestContext() {
        RecordingExpiryStore store = new RecordingExpiryStore();
        seedSuspended(store, RUN_ID, RequestContext.EN);
        seedExpiredFrontend(store);
        store.clearObservations();
        ResumeService resumeService = mock(ResumeService.class);
        List<String> submitLanguages = Collections.synchronizedList(new ArrayList<>());
        List<String> resumeLanguages = Collections.synchronizedList(new ArrayList<>());
        List<TenantUser> resumeIdentities = Collections.synchronizedList(new ArrayList<>());
        when(resumeService.isResuming(anyString())).thenReturn(false);
        when(resumeService.resume(anyString())).thenAnswer(invocation -> {
            resumeLanguages.add(RequestContextUtils.currentLocale());
            resumeIdentities.add(RequestContextUtils.currentOrNull());
            return new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED,
                    Map.of("runId", RUN_ID, "resumed", true));
        });
        RunRegistry registry = mock(RunRegistry.class);
        when(registry.of(RUN_ID)).thenReturn(mock(SseChatEmitter.class));
        AiProperties properties = new AiProperties();
        properties.getPark().setEnabled(true);
        ConfirmGate gate = gate(store, resumeService, registry,
                runnable -> {
                    submitLanguages.add(RequestContextUtils.currentLocale());
                    runnable.run();
                }, null, properties);

        int converged;
        try (RequestContextUtils.SafeCloseable requestScope =
                     RequestContextUtils.useContext(RECORD_IDENTITY, RequestContext.ZH)) {
            RequestContext before = rawHolder().get();
            converged = gate.convergeExpiredParkedFrontend(RUN_ID);
            assertThat(RequestContextUtils.currentLocale()).as("HTTP external inline 结束保持请求 ZH")
                    .isEqualTo(RequestContext.ZH);
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(RECORD_IDENTITY);
            assertThat(rawHolder().get()).isEqualTo(before);
        }
        assertThat(rawHolder().get()).isNull();
        assertThat(converged).isEqualTo(1);
        assertThat(store.pending(RUN_ID, CALL_ID).getStatus()).isEqualTo(PendingToolCall.TIMEOUT);
        assertThat(store.pendingEvaluationObservations()).as("pending 评估从开始即记录语言 EN")
                .isNotEmpty().allSatisfy(observation -> {
                    assertThat(observation.language()).isEqualTo(RequestContext.EN);
                    assertThat(observation.identity()).isEqualTo(RECORD_IDENTITY);
                });
        assertThat(store.expiryDecisionObservations()).as("到期决策使用记录语言 EN")
                .isNotEmpty().allSatisfy(observation -> {
                    assertThat(observation.language()).isEqualTo(RequestContext.EN);
                    assertThat(observation.identity()).isEqualTo(RECORD_IDENTITY);
                });
        assertThat(submitLanguages).isNotEmpty().containsOnly(RequestContext.EN);
        assertThat(resumeLanguages).containsExactly(RequestContext.EN);
        assertThat(resumeIdentities).containsExactly(RECORD_IDENTITY);
    }

    @Test
    void twoInstancesDriveOnceAndTerminalSnapshotIsNotRevived() {
        FakeLeaseRedis fake = new FakeLeaseRedis();
        AiProperties properties = new AiProperties();
        LeaseService leasesA = new LeaseService(fake.redis, properties, new FakeRenewScheduler(), "inst-a");
        LeaseService leasesB = new LeaseService(fake.redis, properties, new FakeRenewScheduler(), "inst-b");
        InMemoryRunStore store = new InMemoryRunStore(true);
        store.useLeaseFacility(leasesA);
        seedSuspended(store, RUN_ID, RequestContext.EN);
        ResumeService resumeService = mock(ResumeService.class);
        AtomicInteger resumeCalls = new AtomicInteger();
        List<String> resumeLanguages = Collections.synchronizedList(new ArrayList<>());
        List<TenantUser> resumeIdentities = Collections.synchronizedList(new ArrayList<>());
        when(resumeService.resume(eq(RUN_ID), eq(false), any(LeaseService.Lease.class))).thenAnswer(invocation -> {
            resumeCalls.incrementAndGet();
            resumeLanguages.add(RequestContextUtils.currentLocale());
            resumeIdentities.add(RequestContextUtils.currentOrNull());
            return new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED,
                    Map.of("runId", RUN_ID, "resumed", true));
        });
        RunRegistry registry = mock(RunRegistry.class);
        ConfirmGate gateA = gate(store, resumeService, registry, Runnable::run, leasesA, properties);
        ConfirmGate gateB = gate(store, resumeService, registry, Runnable::run, leasesB, properties);

        ConfirmGate.ResumeTrigger first;
        ConfirmGate.ResumeTrigger second;
        try (RequestContextUtils.SafeCloseable caller =
                     RequestContextUtils.useContext(RECORD_IDENTITY, RequestContext.ZH)) {
            first = gateA.triggerResumeForParked(RUN_ID);
            second = gateB.triggerResumeForParked(RUN_ID);
            assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(RECORD_IDENTITY);
        }
        assertThat(first.triggered()).isTrue();
        assertThat(second.triggered()).as("第二实例未抢到租约，不重复驱动").isFalse();
        assertThat(second.outcome()).isEqualTo("LEASE_HELD_ELSEWHERE");
        assertThat(resumeCalls.get()).as("双实例只有一次驱动").isEqualTo(1);
        assertThat(resumeLanguages).containsExactly(RequestContext.EN);
        assertThat(resumeIdentities).containsExactly(RECORD_IDENTITY);

        try (RequestContextUtils.SafeCloseable recordScope =
                     RequestContextUtils.useContext(RECORD_IDENTITY, RequestContext.EN)) {
            RunSnapshot snapshot = store.get(RUN_ID);
            snapshot.setStatus(RunSnapshot.DONE);
            store.save(snapshot);
        }
        ConfirmGate.ResumeTrigger terminal;
        try (RequestContextUtils.SafeCloseable caller =
                     RequestContextUtils.useContext(RECORD_IDENTITY, RequestContext.ZH)) {
            terminal = gateB.triggerResumeForParked(RUN_ID);
            assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);
        }
        assertThat(terminal.triggered()).isFalse();
        assertThat(terminal.outcome()).isEqualTo("SNAPSHOT_NOT_SUSPENDED");
        assertThat(resumeCalls.get()).as("终态不复活").isEqualTo(1);
        assertThat(store.get(RUN_ID, TENANT_ID, USER_ID).getStatus()).isEqualTo(RunSnapshot.DONE);
    }

    @Test
    void missingSnapshotPreservesOriginalOutcomeWithoutDispatch() {
        InMemoryRunStore store = new InMemoryRunStore(true);
        ResumeService resumeService = mock(ResumeService.class);
        ConfirmGate gate = gate(store, resumeService, mock(RunRegistry.class), Runnable::run, null, null);

        ConfirmGate.ResumeTrigger trigger;
        try (RequestContextUtils.SafeCloseable caller =
                     RequestContextUtils.useContext(RECORD_IDENTITY, RequestContext.ZH)) {
            RequestContext before = rawHolder().get();
            trigger = gate.triggerResumeForParked(RUN_ID);
            assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(RECORD_IDENTITY);
            assertThat(rawHolder().get()).isEqualTo(before);
        }
        assertThat(trigger.triggered()).isFalse();
        assertThat(trigger.outcome()).isEqualTo("SNAPSHOT_NOT_SUSPENDED");
        assertThat(trigger.detail()).isEqualTo("快照不存在");
        verify(resumeService, never()).resume(anyString());
        verify(resumeService, never()).resume(anyString(), anyBoolean());
        verify(resumeService, never()).resume(anyString(), anyBoolean(), any(LeaseService.Lease.class));
    }

    private static void seedSuspended(InMemoryRunStore store, String runId, String language) {
        try (RequestContextUtils.SafeCloseable ignored =
                     RequestContextUtils.useContext(RECORD_IDENTITY, language)) {
            RunSnapshot snapshot = store.seedRun(runId, SESSION_ID);
            snapshot.setTenantId(TENANT_ID);
            snapshot.setUserId(USER_ID);
            snapshot.setLanguage(language);
            snapshot.setStatus(RunSnapshot.SUSPENDED);
            snapshot.setContext(AiContext.empty().toMap());
            store.save(snapshot);
        }
    }

    private static void seedExpiredFrontend(InMemoryRunStore store) {
        try (RequestContextUtils.SafeCloseable ignored =
                     RequestContextUtils.useContext(RECORD_IDENTITY, RequestContext.EN)) {
            PendingToolCall pending = new PendingToolCall();
            pending.setToolCallId(CALL_ID);
            pending.setName("navigate_to");
            pending.setType("function");
            pending.setArguments("{}");
            pending.setKind(PendingToolCall.KIND_FRONTEND);
            pending.setStatus(PendingToolCall.PENDING);
            long now = System.currentTimeMillis();
            pending.setAtMs(now - 1_000L);
            pending.setExpiresAt(now - 100L);
            pending.setReq(Boolean.TRUE);
            store.putPending(RUN_ID, pending);
        }
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<ResumeService> providerOf(ResumeService service) {
        ObjectProvider<ResumeService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(service);
        return provider;
    }

    private static ConfirmGate gate(InMemoryRunStore store, ResumeService resumeService, RunRegistry registry,
                                    java.util.concurrent.Executor executor, LeaseService leases,
                                    AiProperties properties) {
        AiProperties effective = properties == null ? new AiProperties() : properties;
        CancellationRegistry cancellations = mock(CancellationRegistry.class);
        when(cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        return new ConfirmGate(store, registry, effective, cancellations, new ToolActivityBeacon(), List.of(),
                providerOf(resumeService), executor, leases, null);
    }

    @SuppressWarnings("unchecked")
    private static ThreadLocal<RequestContext> rawHolder() {
        return (ThreadLocal<RequestContext>) org.springframework.test.util.ReflectionTestUtils.getField(
                RequestContextUtils.class, "HOLDER");
    }

    private record Observation(String language, TenantUser identity) {
    }

    private static final class RecordingExpiryStore extends InMemoryRunStore {

        private final List<Observation> pendingEvaluations = Collections.synchronizedList(new ArrayList<>());

        private final List<Observation> expiryDecisions = Collections.synchronizedList(new ArrayList<>());

        private RecordingExpiryStore() {
            super(true);
        }

        @Override
        public List<PendingToolCall> pendingsLenient(String runId) {
            this.pendingEvaluations.add(observe());
            return super.pendingsLenient(runId);
        }

        @Override
        public PendingToolCall pendingLenient(String runId, String toolCallId) {
            this.pendingEvaluations.add(observe());
            return super.pendingLenient(runId, toolCallId);
        }

        @Override
        public RunStore.DecisionClaim tryApplyDecision(String runId, PendingToolCall pending) {
            this.expiryDecisions.add(observe());
            return super.tryApplyDecision(runId, pending);
        }

        private void clearObservations() {
            this.pendingEvaluations.clear();
            this.expiryDecisions.clear();
        }

        private List<Observation> pendingEvaluationObservations() {
            return List.copyOf(this.pendingEvaluations);
        }

        private List<Observation> expiryDecisionObservations() {
            return List.copyOf(this.expiryDecisions);
        }

        private static Observation observe() {
            return new Observation(RequestContextUtils.currentLocale(), RequestContextUtils.currentOrNull());
        }
    }
}
