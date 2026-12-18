package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.ResumeNotifyBus;
import com.example.configmgr.ai.run.ResumeService;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.AiStateUnavailableException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConfirmGateRecoveryNotificationTest {

    private static final String RUN_ID = "run-gate-recovery";
    private static final String SESSION_ID = "s-gate-recovery";
    private static final String TOOL_CALL_ID = "call-gate-recovery";
    private static final TenantUser IDENTITY = new TenantUser(1L, 101L);

    private final AiProperties properties = new AiProperties();
    private final RunRegistry registry = mock(RunRegistry.class);
    private final SseChatEmitter emitter = mock(SseChatEmitter.class);
    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);
    private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);
    private final ResumeService resumeService = mock(ResumeService.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<ResumeService> provider = mock(ObjectProvider.class);
    private final TrackingStore store = new TrackingStore();
    private final RecordingRetryScheduler retry = new RecordingRetryScheduler();
    private final List<Runnable> dispatched = new ArrayList<>();
    private final RecordingNotifyBus notifyBus = new RecordingNotifyBus();
    private RequestContextUtils.SafeCloseable identity;

    private ConfirmGate gate;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(IDENTITY.tenantId(), IDENTITY.userId());
        when(this.provider.getIfAvailable()).thenReturn(this.resumeService);
        when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
        org.mockito.Mockito.doAnswer(invocation -> {
            this.store.events.add("receipt");
            return null;
        }).when(this.emitter).confirmDecision(any(PendingToolCall.class), anyString(), any(), anyLong());
        when(this.cancellations.cancelState(RUN_ID)).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.resumeService.resume(eq(RUN_ID), anyBoolean(), any())).thenReturn(new ResumeService.ResumeResult(
                ResumeService.Outcome.ACCEPTED, Map.of("runId", RUN_ID, "resumed", true)));
        seedSuspended();
        this.gate = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations, this.beacon,
                List.of(), this.provider, this.dispatched::add, null, this.retry);
        this.gate.setResumeNotifyBusForTest(this.notifyBus);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void globalDueFailureRejectsDecisionBeforePendingWriteOrFrame() {
        this.store.failGlobalDue = true;

        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "同意"))
                .isInstanceOf(AiStateUnavailableException.class)
                .extracting("code").isEqualTo(com.example.configmgr.common.ErrorCodes.AI_REDIS_UNAVAILABLE);

        assertThat(this.store.pending(RUN_ID, TOOL_CALL_ID).getStatus()).isEqualTo(PendingToolCall.PENDING);
        verify(this.emitter, never()).confirmDecision(any(PendingToolCall.class), anyString(), any(), anyLong());
        assertThat(this.notifyBus.published).isEmpty();
        assertThat(this.store.compensated).isEmpty();
    }

    @Test
    void globalDueRunsBeforeDecisionThenCompensationAndPublishAfterReceipt() {
        ConfirmGate.Submission submission = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "同意");

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        assertThat(this.store.events).containsExactly("due", "decision", "receipt", "compensate");
        assertThat(this.store.compensated).containsExactly(RUN_ID);
        assertThat(this.notifyBus.published).containsExactly(IDENTITY.tenantId() + ":" + IDENTITY.userId() + ":"
                + RUN_ID);
    }

    @Test
    void publishFailureDoesNotChangeAcceptedPost() {
        this.notifyBus.fail = true;

        ConfirmGate.Submission submission = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "同意");

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        assertThat(this.store.pending(RUN_ID, TOOL_CALL_ID).getStatus()).isEqualTo(PendingToolCall.APPROVED);
        assertThat(this.store.compensated).containsExactly(RUN_ID);
    }

    @Test
    void frontendResultDecisionAlsoRegistersDueCompensatesAndPublishesAfterReceipt() {
        seedSuspended(PendingToolCall.KIND_FRONTEND, "generative_form");
        org.mockito.Mockito.doAnswer(invocation -> {
            this.store.events.add("receipt");
            return null;
        }).when(this.emitter).frontendToolResult(any(PendingToolCall.class), anyString());

        ConfirmGate.Submission submission = this.gate.submitFrontendResult(RUN_ID, TOOL_CALL_ID,
                "{\"answer\":\"ok\"}", "test", false, "OK", null);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        assertThat(this.store.pending(RUN_ID, TOOL_CALL_ID).getStatus())
                .isEqualTo(PendingToolCall.FRONTEND_RESULT);
        assertThat(this.store.events).containsExactly("due", "decision", "receipt", "compensate");
        assertThat(this.store.compensated).containsExactly(RUN_ID);
        assertThat(this.notifyBus.published).containsExactly(IDENTITY.tenantId() + ":" + IDENTITY.userId() + ":"
                + RUN_ID);
    }

    @Test
    void heldElsewhereRetriesAtOneTwoFourEightSixteenThirtyTwoSecondsThenStops() {
        AtomicInteger acquisitionCalls = new AtomicInteger();
        LeaseService alwaysHeld = new LeaseService(mock(StringRedisTemplate.class),
                this.properties, new com.example.configmgr.ai.run.FakeRenewScheduler(), "inst-a") {
            @Override
            public AcquireResult acquireFenced(String key, String fenceKey, Duration ttl, String owner) {
                acquisitionCalls.incrementAndGet();
                return new AcquireResult(AcquireOutcome.HELD_ELSEWHERE, null);
            }
        };
        ConfirmGate heldGate = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations,
                this.beacon, List.of(), this.provider, this.dispatched::add, alwaysHeld, this.retry);
        heldGate.setResumeNotifyBusForTest(this.notifyBus);

        heldGate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "同意");

        assertThat(this.retry.delays).containsExactly(Duration.ofSeconds(1));
        this.retry.runNext();
        assertThat(this.retry.delays).containsExactly(Duration.ofSeconds(1), Duration.ofSeconds(2));
        this.retry.runNext();
        assertThat(this.retry.delays).containsExactly(Duration.ofSeconds(1), Duration.ofSeconds(2),
                Duration.ofSeconds(4));
        this.retry.runNext();
        this.retry.runNext();
        this.retry.runNext();
        assertThat(this.retry.delays).containsExactly(Duration.ofSeconds(1), Duration.ofSeconds(2),
                Duration.ofSeconds(4), Duration.ofSeconds(8), Duration.ofSeconds(16), Duration.ofSeconds(32));
        this.retry.runNext();
        assertThat(this.retry.delays).as("第六拍 HELD 后原子交接给 DISPATCH（同一周期统一指数退避）")
            .containsExactly(Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(4),
                    Duration.ofSeconds(8), Duration.ofSeconds(16), Duration.ofSeconds(32), Duration.ofSeconds(2));
        assertThat(acquisitionCalls.get()).isEqualTo(7);
        assertThat(this.dispatched).isEmpty();

        this.retry.runNext();
        assertThat(this.retry.delays).containsExactly(Duration.ofSeconds(1), Duration.ofSeconds(2),
                Duration.ofSeconds(4), Duration.ofSeconds(8), Duration.ofSeconds(16), Duration.ofSeconds(32),
                Duration.ofSeconds(2), Duration.ofSeconds(4));
        assertThat(acquisitionCalls.get()).isEqualTo(8);
        assertThat(this.dispatched).isEmpty();
    }

    private void seedSuspended() {
        seedSuspended(PendingToolCall.KIND_CONFIRM, "create_task");
    }

    private void seedSuspended(String kind, String name) {
        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
        snapshot.setTenantId(IDENTITY.tenantId());
        snapshot.setUserId(IDENTITY.userId());
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        this.store.save(snapshot);
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(TOOL_CALL_ID);
        pending.setName(name);
        pending.setType("function");
        pending.setArguments("{}");
        pending.setKind(kind);
        pending.setStatus(PendingToolCall.PENDING);
        this.store.seedPending(RUN_ID, pending);
    }

    private static final class TrackingStore extends InMemoryRunStore {

        private TrackingStore() {
            super(true);
        }

        private final List<String> events = new ArrayList<>();
        private final List<String> compensated = new ArrayList<>();
        private boolean failGlobalDue;

        @Override
        public void markDecidedSuspendedRecoveryDue(String conversationId, String runId) {
            this.events.add("due");
            if (this.failGlobalDue) {
                throw new AiStateUnavailableException("global due unavailable");
            }
        }

        @Override
        public void compensateIdentityRecoveryDue(String runId) {
            this.events.add("compensate");
            this.compensated.add(runId);
        }

        @Override
        public DecisionClaim tryApplyDecision(String runId, PendingToolCall pending) {
            this.events.add("decision");
            return super.tryApplyDecision(runId, pending);
        }

    }

    private static final class RecordingRetryScheduler extends com.example.configmgr.ai.recovery.TestRecoveryWorkQueue
            implements com.example.configmgr.ai.recovery.TestRecoveryWorkQueue.Scheduler {

        private RecordingRetryScheduler() {
            setScheduler(this);
        }

        private final List<Duration> delays = new ArrayList<>();
        private final List<Runnable> tasks = new ArrayList<>();

        @Override
        public AutoCloseable schedule(Runnable task, Duration delay) {
            this.delays.add(delay);
            this.tasks.add(task);
            return () -> {
            };
        }

        void runNext() {
            if (this.tasks.isEmpty()) {
                return;
            }
            Runnable task = this.tasks.remove(0);
            task.run();
        }

    }

    private static final class RecordingNotifyBus implements ResumeNotifyBus {

        private final List<String> published = new ArrayList<>();
        private boolean fail;

        @Override
        public void publish(TenantUser identity, String runId) {
            if (this.fail) {
                throw new IllegalStateException("publish failed");
            }
            this.published.add(identity.tenantId() + ":" + identity.userId() + ":" + runId);
        }

        @Override
        public Subscription subscribe(TenantUser identity, String runId, Consumer<String> onNotify) {
            return () -> {
            };
        }

    }

}
