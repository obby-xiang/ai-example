package com.example.configmgr.ai.recovery;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.ResumeService;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.StartupResumeRunner;
import com.example.configmgr.ai.run.TestRunRegistryFactory;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextTaskDecorator;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 国际化 V4 系统恢复默认 ZH 的共享队列边界验收：
 * - 后台 {@link RedisRecoveryWorkQueue} 的 {@code runClaimedChain} 统一建立 ZH 作用域，覆盖
 *   STARTUP_FOLLOW_UP 与 PARK_EXPIRY（决策到期、补偿重试两分支），触发执行器/准备/驱动继承 ZH；
 * - HTTP external extras 经 {@code isChainHandledInline → runHandler} 内联执行 PARK_EXPIRY 时保持 EN，
 *   执行结束恢复进入前完整上下文；
 * - 手工 inline 遇 LEASE_HELD_ELSEWHERE 的后续 STARTUP_FOLLOW_UP 后台执行默认 ZH 且不重复副作用。
 */
class RecoveryWorkQueueLanguageDefaultTest {

    private static final String RUN_ID = "run-v4-recovery-language";

    private static final String SESSION_ID = "s-v4-recovery-language";

    private static final long TENANT_ID = 1L;

    private static final long USER_ID = 101L;

    private static final TenantUser RECORD_IDENTITY = new TenantUser(TENANT_ID, USER_ID);

    private static final String PARK_CALL_ID = "call-v4-park";

    private final AiProperties properties = new AiProperties();

    @AfterEach
    void resetContexts() {
        LocaleContextHolder.resetLocaleContext();
        rawHolder().remove();
    }

    @Test
    void backgroundStartupFollowUpHandlerRunsInZhOnPreloadedEnglishPoolThread() throws Exception {
        RecoveryWorkStore backgroundStore = mock(RecoveryWorkStore.class);
        stubBackgroundStore(backgroundStore);
        RedisRecoveryWorkQueue queue = backgroundQueue(backgroundStore);
        ResumeService resumeService = mock(ResumeService.class);
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<String> language = new AtomicReference<>();
        AtomicReference<TenantUser> identity = new AtomicReference<>();
        when(resumeService.resume(eq(RUN_ID), anyBoolean())).thenAnswer(invocation -> {
            calls.incrementAndGet();
            language.set(RequestContextUtils.currentLocale());
            identity.set(RequestContextUtils.currentOrNull());
            return new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED, Map.of("runId", RUN_ID));
        });
        RunStore runnerStore = mock(RunStore.class);
        when(runnerStore.instanceId()).thenReturn("inst-bg");
        when(runnerStore.leaseService()).thenReturn(null);
        StartupResumeRunner runner = new StartupResumeRunner(resumeService, runnerStore, new AiProperties(),
                alwaysAvailable());
        runner.setRecoveryWorkQueue(queue);

        RecoveryChain chain = RecoveryChain.startupFollowUp(System.currentTimeMillis(), 1, false);
        ClaimToken token = new ClaimToken(RECORD_IDENTITY, RUN_ID, "owner-bg", 1L,
                System.currentTimeMillis() + 30_000L);
        runOnPreloadedEnglishThread(() -> ReflectionTestUtils.invokeMethod(queue, "runClaimedChain", token, chain));

        assertThat(calls.get()).isEqualTo(1);
        assertThat(language.get()).as("后台 STARTUP_FOLLOW_UP 固定 ZH，不继承池线程 EN").isEqualTo(RequestContext.ZH);
        assertThat(identity.get()).isEqualTo(RECORD_IDENTITY);
    }

    @Test
    void backgroundParkExpiryDecisionBranchRunsInZhWithTriggerExecutorPreparationAndDrive() throws Exception {
        ParkBackgroundHarness harness = new ParkBackgroundHarness(false);
        harness.invokeBackgroundOnPreloadedEnglishThread();
        harness.assertBackgroundZh();
    }

    @Test
    void backgroundParkExpiryCompensationRetryBranchRunsInZhWithTriggerExecutorPreparationAndDrive()
            throws Exception {
        ParkBackgroundHarness harness = new ParkBackgroundHarness(true);
        harness.invokeBackgroundOnPreloadedEnglishThread();
        harness.assertBackgroundZh();
    }

    @Test
    void httpExternalInlineParkExpiryDecisionBranchKeepsEnglishAndRestoresContext() throws Exception {
        ParkInlineHarness harness = new ParkInlineHarness(false);
        harness.invokeInlineOnHttpEnglishThread();
    }

    @Test
    void httpExternalInlineParkExpiryCompensationBranchKeepsEnglishAndRestoresContext() throws Exception {
        ParkInlineHarness harness = new ParkInlineHarness(true);
        harness.invokeInlineOnHttpEnglishThread();
    }

    @Test
    void manualLeaseHeldFollowUpRunsInBackgroundZhWithoutDuplicatingSideEffects() throws Exception {
        RecoveryWorkStore backgroundStore = mock(RecoveryWorkStore.class);
        stubBackgroundStore(backgroundStore);
        RedisRecoveryWorkQueue queue = spy(backgroundQueue(backgroundStore));
        AtomicReference<RecoveryChain> offeredFollowUp = new AtomicReference<>();
        doAnswer(invocation -> {
            offeredFollowUp.set(invocation.getArgument(2));
            return RecoveryOfferResult.offered();
        }).when(queue).offer(any(), anyString(), any());
        doAnswer(invocation -> RecoveryOfferResult.offered())
                .when(queue).offerIfAbsent(any(), anyString(), any());
        ResumeService resumeService = mock(ResumeService.class);
        when(resumeService.listRunsForRecoveryAfter(anyInt(), anyLong(), any()))
                .thenReturn(List.of(candidate(RUN_ID, System.currentTimeMillis())));
        AtomicInteger calls = new AtomicInteger();
        List<String> languages = Collections.synchronizedList(new ArrayList<>());
        List<TenantUser> identities = Collections.synchronizedList(new ArrayList<>());
        when(resumeService.resume(eq(RUN_ID), anyBoolean())).thenAnswer(invocation -> {
            int call = calls.incrementAndGet();
            languages.add(RequestContextUtils.currentLocale());
            identities.add(RequestContextUtils.currentOrNull());
            return call == 1
                    ? new ResumeService.ResumeResult(ResumeService.Outcome.LEASE_HELD_ELSEWHERE,
                    new LinkedHashMap<>(Map.of("runId", RUN_ID, "resumed", false,
                            "reason", "LEASE_HELD_ELSEWHERE")))
                    : new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED,
                    new LinkedHashMap<>(Map.of("runId", RUN_ID, "resumed", true)));
        });
        RunStore runnerStore = mock(RunStore.class);
        when(runnerStore.instanceId()).thenReturn("inst-manual");
        when(runnerStore.leaseService()).thenReturn(null);
        StartupResumeRunner runner = new StartupResumeRunner(resumeService, runnerStore, new AiProperties(),
                alwaysAvailable());
        runner.setRecoveryWorkQueue(queue);

        Map<String, Object> report;
        try (RequestContextUtils.SafeCloseable requestScope =
                     RequestContextUtils.useContext(RECORD_IDENTITY, RequestContext.EN)) {
            report = runner.scan(true);
            assertThat(RequestContextUtils.currentLocale()).as("手工 HTTP 请求结束仍保持 EN")
                    .isEqualTo(RequestContext.EN);
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(RECORD_IDENTITY);
        }
        assertThat((List<?>) report.get("resumed")).singleElement().satisfies(item -> {
            Map<?, ?> entry = (Map<?, ?>) item;
            assertThat(entry.get("outcome")).isEqualTo("LEASE_HELD_ELSEWHERE");
            assertThat(String.valueOf(entry.get("outcome"))).isNotEqualTo("QUEUED");
        });
        assertThat(calls.get()).as("手工 inline 只执行一次真实 resume").isEqualTo(1);
        assertThat(languages.getFirst()).isEqualTo(RequestContext.EN);
        assertThat(offeredFollowUp.get()).isNotNull();
        assertThat(offeredFollowUp.get().type()).isEqualTo(RecoveryChainType.STARTUP_FOLLOW_UP);

        ClaimToken token = new ClaimToken(RECORD_IDENTITY, RUN_ID, "owner-follow-up", 2L,
                System.currentTimeMillis() + 30_000L);
        runOnPreloadedEnglishThread(() -> ReflectionTestUtils.invokeMethod(queue, "runClaimedChain", token,
                offeredFollowUp.get()));

        assertThat(calls.get()).as("手工首轮 + 后台 follow-up 各一次，无重复副作用").isEqualTo(2);
        assertThat(languages).containsExactly(RequestContext.EN, RequestContext.ZH);
        assertThat(identities).containsExactly(RECORD_IDENTITY, RECORD_IDENTITY);
        verify(queue).offer(eq(RECORD_IDENTITY), eq(RUN_ID), any());
    }

    private void stubBackgroundStore(RecoveryWorkStore store) {
        when(store.removeChain(any(), anyString(), anyString(), anyLong(), anyString(), anyLong(), anyLong()))
                .thenReturn(new RecoveryWorkStore.TransitionStoreResult(
                        RecoveryWorkStore.TransitionStatus.APPLIED, false, 0L, 0L, 0, "OK"));
        when(store.retryChain(any(), anyString(), anyString(), anyLong(), any()))
                .thenReturn(new RecoveryWorkStore.TransitionStoreResult(
                        RecoveryWorkStore.TransitionStatus.APPLIED, false, 0L, 0L, 1, "OK"));
        when(store.releaseClaim(any(), anyString(), anyString(), anyLong()))
                .thenReturn(new RecoveryWorkStore.ReleaseStoreResult(true, 0L, false));
        when(store.isClaimVerified(any(), anyString(), anyString(), anyLong(), anyString(), anyLong(), anyLong()))
                .thenReturn(true);
        when(store.isWorkIndexAdded(any(), anyString())).thenReturn(false);
        when(store.isWorkIndexRemoved(any(), anyString())).thenReturn(false);
        when(store.isReadyUpdated(any(), anyString(), anyLong())).thenReturn(false);
        when(store.readGeneration(any(), anyString(), anyString())).thenReturn(null);
        when(store.readWork(any(), anyString())).thenReturn(RecoveryWorkStore.WorkReadResult.absent());
        when(store.readyScore(any(), anyString())).thenReturn(null);
    }

    private static RedisRecoveryWorkQueue backgroundQueue(RecoveryWorkStore store) {
        return new RedisRecoveryWorkQueue(mock(StringRedisTemplate.class), new AiProperties(), mock(RunStore.class),
                Runnable::run, (TaskScheduler) null, new RecoveryShutdownClock(Duration.ofSeconds(5)), store);
    }

    private static Map<String, Object> candidate(String runId, long updatedAtMs) {
        Map<String, Object> run = new LinkedHashMap<>();
        run.put("runId", runId);
        run.put("tenantId", TENANT_ID);
        run.put("userId", USER_ID);
        run.put("sessionId", SESSION_ID);
        run.put("status", RunSnapshot.SUSPENDED);
        run.put("cancelled", false);
        run.put("unresolvedExternal", List.of());
        run.put("zombieRunning", false);
        run.put("updatedAtMs", updatedAtMs);
        run.put("activeAtMs", updatedAtMs);
        return run;
    }

    private static <T> T runOnPreloadedEnglishThread(CheckedSupplier<T> action) throws Exception {
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        Thread thread = new Thread(() -> {
            rawHolder().remove();
            LocaleContextHolder.resetLocaleContext();
            try (RequestContextUtils.SafeCloseable preloaded =
                         RequestContextUtils.useContext((TenantUser) null, RequestContext.EN)) {
                result.set(action.get());
                assertThat(RequestContextUtils.currentLocale()).as("池线程外层 EN 上下文未被污染")
                        .isEqualTo(RequestContext.EN);
            }
            catch (Throwable ex) {
                failure.set(ex);
            }
            finally {
                done.countDown();
            }
        }, "recovery-pool-preloaded-english");
        thread.start();
        assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
        thread.join(2_000L);
        assertThat(failure.get()).isNull();
        return result.get();
    }

    @SuppressWarnings("unchecked")
    private static ThreadLocal<RequestContext> rawHolder() {
        return (ThreadLocal<RequestContext>) ReflectionTestUtils.getField(RequestContextUtils.class, "HOLDER");
    }

    private static AiAvailability alwaysAvailable() {
        AiConfigService configService = mock(AiConfigService.class);
        when(configService.availability())
                .thenReturn(new AiConfigService.Availability(true, "AI_AVAILABLE", "ok"));
        return new AiAvailability(configService);
    }

    private static void seedGateRun(InMemoryRunStore store, boolean compensationBranch) {
        try (RequestContextUtils.SafeCloseable ignored =
                     RequestContextUtils.useContext(RECORD_IDENTITY, RequestContext.ZH)) {
            RunSnapshot snapshot = store.seedRun(RUN_ID, SESSION_ID);
            snapshot.setTenantId(TENANT_ID);
            snapshot.setUserId(USER_ID);
            snapshot.setStatus(RunSnapshot.SUSPENDED);
            snapshot.setContext(AiContext.empty().toMap());
            store.save(snapshot);
            PendingToolCall pending = new PendingToolCall();
            pending.setToolCallId(PARK_CALL_ID);
            pending.setName("navigate_to");
            pending.setType("function");
            pending.setArguments("{}");
            pending.setKind(PendingToolCall.KIND_FRONTEND);
            pending.setStatus(compensationBranch ? PendingToolCall.TIMEOUT : PendingToolCall.PENDING);
            long now = System.currentTimeMillis();
            pending.setAtMs(now - 1_000L);
            pending.setExpiresAt(now - 100L);
            pending.setReq(Boolean.TRUE);
            store.putPending(RUN_ID, pending);
        }
    }

    private static ObjectProvider<ResumeService> providerOf(ResumeService service) {
        ObjectProvider<ResumeService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(service);
        return provider;
    }

    private static final class CapturingRecoveryWorkQueue extends TestRecoveryWorkQueue {

        private final Map<RecoveryChainType, RecoveryWorkHandler> captured = new ConcurrentHashMap<>();

        private CapturingRecoveryWorkQueue() {
            super((Scheduler) null);
        }

        @Override
        public synchronized void registerHandler(RecoveryChainType type, RecoveryWorkHandler handler) {
            this.captured.put(type, handler);
            super.registerHandler(type, handler);
        }
    }

    private static final class ParkBackgroundHarness {

        private final AtomicReference<String> triggerSubmissionLanguage = new AtomicReference<>();

        private final AtomicReference<String> resumeLanguage = new AtomicReference<>();

        private final AtomicReference<TenantUser> resumeIdentity = new AtomicReference<>();

        private final AtomicInteger resumeCalls = new AtomicInteger();

        private final RedisRecoveryWorkQueue backgroundQueue;

        private final ClaimToken token;

        private final RecoveryChain parkChain;

        private ParkBackgroundHarness(boolean compensationBranch) {
            RecoveryWorkStore backgroundStore = mock(RecoveryWorkStore.class);
            stubBackgroundStoreStatic(backgroundStore);
            this.backgroundQueue = backgroundQueue(backgroundStore);
            InMemoryRunStore gateStore = new InMemoryRunStore(true);
            seedGateRun(gateStore, compensationBranch);
            AiProperties gateProperties = new AiProperties();
            gateProperties.getPark().setEnabled(true);
            ResumeService resumeService = mock(ResumeService.class);
            when(resumeService.isResuming(anyString())).thenReturn(false);
            when(resumeService.resume(anyString())).thenAnswer(invocation -> {
                this.resumeCalls.incrementAndGet();
                this.resumeLanguage.set(RequestContextUtils.currentLocale());
                this.resumeIdentity.set(RequestContextUtils.currentOrNull());
                return new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED,
                        Map.of("runId", RUN_ID, "resumed", true));
            });
            CancellationRegistry cancellations = mock(CancellationRegistry.class);
            when(cancellations.cancelState(anyString()))
                    .thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
            CapturingRecoveryWorkQueue gateQueue = new CapturingRecoveryWorkQueue();
            ConfirmGate gate = new ConfirmGate(gateStore, TestRunRegistryFactory.create(gateStore, null),
                    gateProperties, cancellations, new ToolActivityBeacon(), List.of(), providerOf(resumeService),
                    runnable -> {
                        this.triggerSubmissionLanguage.set(RequestContextUtils.currentLocale());
                        new RequestContextTaskDecorator().decorate(runnable).run();
                    }, null, gateQueue);
            RecoveryWorkHandler parkHandler = gateQueue.captured.get(RecoveryChainType.PARK_EXPIRY);
            assertThat(parkHandler).isNotNull();
            this.backgroundQueue.registerHandler(RecoveryChainType.PARK_EXPIRY, parkHandler);
            this.parkChain = RecoveryChain.parkExpiry(PARK_CALL_ID, "navigate_to", 120,
                    System.currentTimeMillis() - 100L, 0, 0);
            this.token = new ClaimToken(RECORD_IDENTITY, RUN_ID, "owner-bg", 3L,
                    System.currentTimeMillis() + 30_000L);
        }

        private void invokeBackgroundOnPreloadedEnglishThread() throws Exception {
            runOnPreloadedEnglishThread(() -> ReflectionTestUtils.invokeMethod(this.backgroundQueue,
                    "runClaimedChain", this.token, this.parkChain));
        }

        private void assertBackgroundZh() {
            assertThat(this.resumeCalls.get()).as("后台 PARK_EXPIRY 分支触发一次续跑").isEqualTo(1);
            assertThat(this.triggerSubmissionLanguage.get()).as("后台触发执行器提交语言继承 ZH")
                    .isEqualTo(RequestContext.ZH);
            assertThat(this.resumeLanguage.get()).as("后台 PARK_EXPIRY 准备/驱动语言为 ZH")
                    .isEqualTo(RequestContext.ZH);
            assertThat(this.resumeIdentity.get()).isEqualTo(RECORD_IDENTITY);
        }
    }

    private static void stubBackgroundStoreStatic(RecoveryWorkStore store) {
        when(store.removeChain(any(), anyString(), anyString(), anyLong(), anyString(), anyLong(), anyLong()))
                .thenReturn(new RecoveryWorkStore.TransitionStoreResult(
                        RecoveryWorkStore.TransitionStatus.APPLIED, false, 0L, 0L, 0, "OK"));
        when(store.retryChain(any(), anyString(), anyString(), anyLong(), any()))
                .thenReturn(new RecoveryWorkStore.TransitionStoreResult(
                        RecoveryWorkStore.TransitionStatus.APPLIED, false, 0L, 0L, 1, "OK"));
        when(store.releaseClaim(any(), anyString(), anyString(), anyLong()))
                .thenReturn(new RecoveryWorkStore.ReleaseStoreResult(true, 0L, false));
        when(store.isClaimVerified(any(), anyString(), anyString(), anyLong(), anyString(), anyLong(), anyLong()))
                .thenReturn(true);
        when(store.isWorkIndexAdded(any(), anyString())).thenReturn(false);
        when(store.isWorkIndexRemoved(any(), anyString())).thenReturn(false);
        when(store.isReadyUpdated(any(), anyString(), anyLong())).thenReturn(false);
        when(store.readGeneration(any(), anyString(), anyString())).thenReturn(null);
        when(store.readWork(any(), anyString())).thenReturn(RecoveryWorkStore.WorkReadResult.absent());
        when(store.readyScore(any(), anyString())).thenReturn(null);
    }

    private static final class ParkInlineHarness {

        private final AtomicReference<String> triggerSubmissionLanguage = new AtomicReference<>();

        private final AtomicReference<String> resumeLanguage = new AtomicReference<>();

        private final AtomicReference<TenantUser> resumeIdentity = new AtomicReference<>();

        private final AtomicInteger resumeCalls = new AtomicInteger();

        private final ConfirmGate gate;

        private final RecoveryChain parkChain;

        private final RedisRecoveryWorkQueue queue;

        private ParkInlineHarness(boolean compensationBranch) {
            this.parkChain = RecoveryChain.parkExpiry(PARK_CALL_ID, "navigate_to", 120,
                    System.currentTimeMillis() - 100L, 0, 0);
            RecoveryWorkStore backgroundStore = mock(RecoveryWorkStore.class);
            stubBackgroundStoreStatic(backgroundStore);
            this.queue = spy(backgroundQueue(backgroundStore));
            AtomicReference<RecoveryChain> lastOfferedConfirm = new AtomicReference<>();
            doAnswer(invocation -> {
                lastOfferedConfirm.set(invocation.getArgument(2));
                return RecoveryOfferResult.offered();
            }).when(this.queue).offer(any(), eq(RUN_ID), any());
            AtomicInteger claimCalls = new AtomicInteger();
            doAnswer(invocation -> {
                long epoch = claimCalls.incrementAndGet();
                ClaimToken token = new ClaimToken(RECORD_IDENTITY, RUN_ID, "owner-http", epoch,
                        System.currentTimeMillis() + 30_000L);
                List<RecoveryChain> chains = new ArrayList<>();
                RecoveryChain confirm = lastOfferedConfirm.get();
                if (confirm != null) {
                    chains.add(confirm);
                }
                if (epoch == 1) {
                    chains.add(this.parkChain);
                }
                return new RunClaimResult(RunClaimResult.Status.CLAIMED, token, List.copyOf(chains), 0L);
            }).when(this.queue).claimRun(any(), eq(RUN_ID), anyString());

            InMemoryRunStore gateStore = new InMemoryRunStore(true);
            seedGateRun(gateStore, compensationBranch);
            AiProperties gateProperties = new AiProperties();
            gateProperties.getPark().setEnabled(true);
            ResumeService resumeService = mock(ResumeService.class);
            when(resumeService.isResuming(anyString())).thenReturn(false);
            when(resumeService.resume(anyString())).thenAnswer(invocation -> {
                this.resumeCalls.incrementAndGet();
                this.resumeLanguage.set(RequestContextUtils.currentLocale());
                this.resumeIdentity.set(RequestContextUtils.currentOrNull());
                return new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED,
                        Map.of("runId", RUN_ID, "resumed", true));
            });
            CancellationRegistry cancellations = mock(CancellationRegistry.class);
            when(cancellations.cancelState(anyString()))
                    .thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
            this.gate = new ConfirmGate(gateStore, TestRunRegistryFactory.create(gateStore, null), gateProperties,
                    cancellations, new ToolActivityBeacon(), List.of(), providerOf(resumeService),
                    runnable -> {
                        this.triggerSubmissionLanguage.set(RequestContextUtils.currentLocale());
                        new RequestContextTaskDecorator().decorate(runnable).run();
                    }, null, this.queue);
        }

        private void invokeInlineOnHttpEnglishThread() {
            try (RequestContextUtils.SafeCloseable requestScope =
                         RequestContextUtils.useContext(RECORD_IDENTITY, RequestContext.EN)) {
                RequestContext before = rawHolder().get();
                this.gate.triggerResumeForParked(RUN_ID);
                assertThat(RequestContextUtils.currentLocale()).as("HTTP external inline 后仍保持请求 EN")
                        .isEqualTo(RequestContext.EN);
                assertThat(RequestContextUtils.currentOrNull()).isEqualTo(RECORD_IDENTITY);
                assertThat(rawHolder().get()).as("HTTP external inline 后恢复进入前完整上下文").isEqualTo(before);
            }
            assertThat(rawHolder().get()).isNull();
            assertThat(this.resumeCalls.get()).as("HTTP inline PARK_EXPIRY 触发已执行").isGreaterThanOrEqualTo(1);
            assertThat(this.triggerSubmissionLanguage.get()).as("HTTP inline 触发执行器继承请求 EN")
                    .isEqualTo(RequestContext.EN);
            assertThat(this.resumeLanguage.get()).as("HTTP inline PARK_EXPIRY 准备/驱动保持 EN")
                    .isEqualTo(RequestContext.EN);
            assertThat(this.resumeIdentity.get()).isEqualTo(RECORD_IDENTITY);
        }
    }

    @FunctionalInterface
    private interface CheckedSupplier<T> {

        T get() throws Exception;
    }
}
