package com.example.configmgr.ai.recovery;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.ResumeNotifyBus;
import com.example.configmgr.ai.run.ResumeNotifyListener;
import com.example.configmgr.ai.run.ResumeNotifyTrigger;
import com.example.configmgr.ai.run.ResumeNotifyTruth;
import com.example.configmgr.ai.run.ResumeService;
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
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 批次 B2 共享恢复队列边界验收：
 * - 后台 {@link RedisRecoveryWorkQueue} 的 {@code runClaimedChain}/{@code runHandler} 按记录快照语言执行，
 *   STARTUP_FOLLOW_UP、PARK_EXPIRY、CONFIRM_RETRY、NOTIFY_VERIFY 统一记录语言；
 * - HTTP external extras 经 {@code isChainHandledInline → runHandler} 内联执行时仍以记录语言为准，
 *   结束后恢复进入前的请求上下文；
 * - 快照不存在或上下文无效时失败关闭：不调用 handler、不默认 ZH、按既有有界失败重试链收敛；
 * - RecoveryChain 不携带语言字段。
 */
class RecoveryWorkQueueLanguageDefaultTest {

    private static final String RUN_ID = "run-b2-recovery-language";

    private static final String SESSION_ID = "s-b2-recovery-language";

    private static final long TENANT_ID = 1L;

    private static final long USER_ID = 101L;

    private static final TenantUser RECORD_IDENTITY = new TenantUser(TENANT_ID, USER_ID);

    private static final String PARK_CALL_ID = "call-b2-park";

    private static final String NOTIFY_OWNER = "owner-notify";

    private static final long NOTIFY_EPOCH = 1L;

    private final AiProperties properties = new AiProperties();

    @AfterEach
    void resetContexts() {
        LocaleContextHolder.resetLocaleContext();
        rawHolder().remove();
    }

    @Test
    void backgroundRunClaimedChainUsesRecordLanguageForEveryChainTypeAndRestoresPoolContext() throws Exception {
        RunSnapshot record = snapshot(RUN_ID, RequestContext.EN);
        RunStore queueRunStore = runStoreFor(record);
        RecoveryWorkStore backgroundStore = mock(RecoveryWorkStore.class);
        stubBackgroundStore(backgroundStore);
        RedisRecoveryWorkQueue queue = backgroundQueue(backgroundStore, queueRunStore);
        Map<RecoveryChainType, Observation> observed = new ConcurrentHashMap<>();
        for (RecoveryChainType type : RecoveryChainType.values()) {
            queue.registerHandler(type, context -> {
                observed.put(type, observe());
                context.complete();
            });
        }
        long now = System.currentTimeMillis();
        List<RecoveryChain> chains = allChains(now + 1_000L);

        runOnPreloadedThread(RequestContext.ZH, () -> {
            for (RecoveryChain chain : chains) {
                ClaimToken token = new ClaimToken(RECORD_IDENTITY, RUN_ID, "owner-" + chain.type(), 1L,
                        now + 30_000L);
                ReflectionTestUtils.invokeMethod(queue, "runClaimedChain", token, chain);
            }
            return null;
        });

        assertThat(observed).hasSize(RecoveryChainType.values().length);
        observed.forEach((type, observation) -> {
            assertThat(observation.language()).as("后台 %s 使用记录语言 EN", type).isEqualTo(RequestContext.EN);
            assertThat(observation.identity()).as("后台 %s 使用记录身份", type).isEqualTo(RECORD_IDENTITY);
        });
        verify(queueRunStore, times(RecoveryChainType.values().length * 2)).get(RUN_ID, TENANT_ID, USER_ID);
    }

    @Test
    void backgroundStartupFollowUpUsesRecordLanguageOnPreloadedOppositePoolThread() throws Exception {
        RunSnapshot record = snapshot(RUN_ID, RequestContext.EN);
        RecoveryWorkStore backgroundStore = mock(RecoveryWorkStore.class);
        stubBackgroundStore(backgroundStore);
        RedisRecoveryWorkQueue queue = backgroundQueue(backgroundStore, runStoreFor(record));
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
        when(runnerStore.get(eq(RUN_ID), eq(TENANT_ID), eq(USER_ID))).thenReturn(record);
        StartupResumeRunner runner = new StartupResumeRunner(resumeService, runnerStore, new AiProperties(),
                alwaysAvailable());
        runner.setRecoveryWorkQueue(queue);

        RecoveryChain chain = RecoveryChain.startupFollowUp(System.currentTimeMillis() + 1_000L, 1, false);
        ClaimToken token = new ClaimToken(RECORD_IDENTITY, RUN_ID, "owner-bg", 1L,
                System.currentTimeMillis() + 30_000L);
        runOnPreloadedThread(RequestContext.ZH,
                () -> ReflectionTestUtils.invokeMethod(queue, "runClaimedChain", token, chain));

        assertThat(calls.get()).isEqualTo(1);
        assertThat(language.get()).as("后台 STARTUP_FOLLOW_UP 使用记录语言 EN，不继承池线程 ZH")
                .isEqualTo(RequestContext.EN);
        assertThat(identity.get()).isEqualTo(RECORD_IDENTITY);
    }

    @Test
    void backgroundParkExpiryDecisionBranchUsesRecordLanguageWithTriggerExecutorPreparationAndDrive()
            throws Exception {
        ParkBackgroundHarness harness = new ParkBackgroundHarness(false);
        harness.invokeBackgroundOnPreloadedOppositeThread();
        harness.assertBackgroundRecordLanguage();
    }

    @Test
    void backgroundParkExpiryCompensationRetryBranchUsesRecordLanguageWithTriggerExecutorPreparationAndDrive()
            throws Exception {
        ParkBackgroundHarness harness = new ParkBackgroundHarness(true);
        harness.invokeBackgroundOnPreloadedOppositeThread();
        harness.assertBackgroundRecordLanguage();
    }

    @Test
    void backgroundConfirmRetryUsesRecordLanguageForEvaluationAndDispatch() throws Exception {
        long now = System.currentTimeMillis();
        RunSnapshot record = snapshot(RUN_ID, RequestContext.EN);
        RecoveryWorkStore backgroundStore = mock(RecoveryWorkStore.class);
        stubBackgroundStore(backgroundStore);
        RedisRecoveryWorkQueue queue = backgroundQueue(backgroundStore, runStoreFor(record));
        InMemoryRunStore gateStore = new InMemoryRunStore(true);
        seedGateRun(gateStore, RequestContext.EN, false);
        List<String> submitLanguages = Collections.synchronizedList(new ArrayList<>());
        List<String> resumeLanguages = Collections.synchronizedList(new ArrayList<>());
        List<TenantUser> resumeIdentities = Collections.synchronizedList(new ArrayList<>());
        ResumeService resumeService = mock(ResumeService.class);
        when(resumeService.isResuming(anyString())).thenReturn(false);
        when(resumeService.resume(anyString())).thenAnswer(invocation -> {
            resumeLanguages.add(RequestContextUtils.currentLocale());
            resumeIdentities.add(RequestContextUtils.currentOrNull());
            return new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED,
                    Map.of("runId", RUN_ID, "resumed", true));
        });
        ConfirmGate gate = new ConfirmGate(gateStore, TestRunRegistryFactory.create(gateStore, null),
                gateProperties(), cancellations(), new ToolActivityBeacon(), List.of(), providerOf(resumeService),
                runnable -> {
                    submitLanguages.add(RequestContextUtils.currentLocale());
                    runnable.run();
                }, null, queue);
        assertThat(gate).isNotNull();
        RecoveryChain chain = RecoveryChain.confirmRetry(now + 1_000L, 0,
                new RecoveryChain.ConfirmRetryState("cycle-b2", 1L, "DISPATCH", 0, 0, null, null, false, false));
        ClaimToken token = new ClaimToken(RECORD_IDENTITY, RUN_ID, "owner-confirm", 4L, now + 30_000L);

        runOnPreloadedThread(RequestContext.ZH,
                () -> ReflectionTestUtils.invokeMethod(queue, "runClaimedChain", token, chain));

        assertThat(submitLanguages).isNotEmpty().containsOnly(RequestContext.EN);
        assertThat(resumeLanguages).containsExactly(RequestContext.EN);
        assertThat(resumeIdentities).containsExactly(RECORD_IDENTITY);
        verify(backgroundStore).removeChain(eq(RECORD_IDENTITY), eq(RUN_ID), eq("owner-confirm"), eq(4L),
                eq(RecoveryChain.CONFIRM_CHAIN_KEY), eq(1L), eq(0L));
    }

    @Test
    void backgroundNotifyVerifyUsesRecordLanguage() throws Exception {
        long now = System.currentTimeMillis();
        RunSnapshot record = snapshot(RUN_ID, RequestContext.EN);
        RecoveryWorkStore backgroundStore = mock(RecoveryWorkStore.class);
        stubBackgroundStore(backgroundStore);
        RedisRecoveryWorkQueue queue = backgroundQueue(backgroundStore, runStoreFor(record));
        List<Observation> truthLeaseObservations = Collections.synchronizedList(new ArrayList<>());
        List<Observation> truthReadyObservations = Collections.synchronizedList(new ArrayList<>());
        List<Observation> triggerObservations = Collections.synchronizedList(new ArrayList<>());
        ResumeNotifyTruth truth = mock(ResumeNotifyTruth.class);
        when(truth.verifyLease(any(), anyString(), anyString(), anyLong())).thenAnswer(invocation -> {
            truthLeaseObservations.add(observe());
            return ResumeNotifyTruth.LeaseState.HELD;
        });
        when(truth.isResumeReady(any(), anyString())).thenAnswer(invocation -> {
            truthReadyObservations.add(observe());
            return true;
        });
        ResumeNotifyBus bus = mock(ResumeNotifyBus.class);
        when(bus.subscribe(any(), anyString(), any())).thenAnswer(invocation ->
                (ResumeNotifyBus.Subscription) () -> {
                });
        ResumeNotifyTrigger trigger = (runId, woke, fromNotify) -> triggerObservations.add(observe());
        ResumeNotifyListener listener = new ResumeNotifyListener(bus, truth, trigger);
        ResumeService versionService = mock(ResumeService.class);
        when(versionService.conversationVersionStatus(anyString(), anyLong(), anyLong())).thenReturn("CURRENT");
        ReflectionTestUtils.setField(listener, "resumeServiceForTest", versionService);
        listener.setRecoveryWorkQueue(queue);
        RecoveryChain chain = RecoveryChain.notifyVerify(TENANT_ID, USER_ID, RUN_ID, NOTIFY_OWNER, NOTIFY_EPOCH,
                now + 1_000L, 0, 0, true);
        ClaimToken token = new ClaimToken(RECORD_IDENTITY, RUN_ID, "owner-notify-work", 9L, now + 30_000L);

        runOnPreloadedThread(RequestContext.ZH,
                () -> ReflectionTestUtils.invokeMethod(queue, "runClaimedChain", token, chain));

        assertThat(truthLeaseObservations).isNotEmpty().allSatisfy(observation -> {
            assertThat(observation.language()).isEqualTo(RequestContext.EN);
            assertThat(observation.identity()).isEqualTo(RECORD_IDENTITY);
        });
        assertThat(truthReadyObservations).containsExactly(new Observation(RequestContext.EN, RECORD_IDENTITY));
        assertThat(triggerObservations).containsExactly(new Observation(RequestContext.EN, RECORD_IDENTITY));
        verify(backgroundStore).retryChain(eq(RECORD_IDENTITY), eq(RUN_ID), eq("owner-notify-work"), eq(9L), any());
    }

    @Test
    void httpExternalInlineParkExpiryDecisionBranchUsesRecordLanguageAndRestoresRequestContext() throws Exception {
        ParkInlineHarness harness = new ParkInlineHarness(false);
        harness.invokeInlineOnOppositeRequestThread();
    }

    @Test
    void httpExternalInlineParkExpiryCompensationBranchUsesRecordLanguageAndRestoresRequestContext()
            throws Exception {
        ParkInlineHarness harness = new ParkInlineHarness(true);
        harness.invokeInlineOnOppositeRequestThread();
    }

    @Test
    void missingSnapshotFailsClosedWithoutHandlerOrDefaultZh() throws Exception {
        long now = System.currentTimeMillis();
        RecoveryWorkStore backgroundStore = mock(RecoveryWorkStore.class);
        stubBackgroundStore(backgroundStore);
        RunStore missingRunStore = mock(RunStore.class);
        when(missingRunStore.get(anyString(), anyLong(), anyLong())).thenReturn(null);
        RedisRecoveryWorkQueue queue = backgroundQueue(backgroundStore, missingRunStore);
        AtomicInteger handlerCalls = new AtomicInteger();
        queue.registerHandler(RecoveryChainType.STARTUP_FOLLOW_UP, context -> {
            handlerCalls.incrementAndGet();
            context.complete();
        });
        RecoveryChain chain = RecoveryChain.startupFollowUp(now + 1_000L, 0, false);
        ClaimToken token = new ClaimToken(RECORD_IDENTITY, RUN_ID, "owner-missing-fail", 6L,
                now + 30_000L);
        RunClaimResult claim = new RunClaimResult(RunClaimResult.Status.CLAIMED, token, List.of(chain), 0L);
        runOnPreloadedThread(RequestContext.EN, () -> {
            ReflectionTestUtils.invokeMethod(queue, "executeClaimed", claim);
            return null;
        });

        assertThat(handlerCalls.get()).as("无快照恢复工作不得在默认 ZH 下调用 handler").isZero();
        verify(backgroundStore, never()).removeChain(any(), anyString(), anyString(), anyLong(), anyString(),
                anyLong(), anyLong());
        verify(backgroundStore, never()).retryChain(any(), anyString(), anyString(), anyLong(), any());
        verify(backgroundStore, never()).releaseClaim(any(), anyString(), anyString(), anyLong());
        verify(missingRunStore, never()).save(any(RunSnapshot.class));
    }

    @Test
    void invalidSnapshotContextFailsClosedWithoutHandlerOrDefaultZh() throws Exception {
        long now = System.currentTimeMillis();
        RecoveryWorkStore backgroundStore = mock(RecoveryWorkStore.class);
        stubBackgroundStore(backgroundStore);
        RunStore invalidRunStore = mock(RunStore.class);
        RunSnapshot invalid = snapshot(RUN_ID, null);
        when(invalidRunStore.get(eq(RUN_ID), eq(TENANT_ID), eq(USER_ID))).thenReturn(invalid);
        RedisRecoveryWorkQueue queue = backgroundQueue(backgroundStore, invalidRunStore);
        AtomicInteger handlerCalls = new AtomicInteger();
        queue.registerHandler(RecoveryChainType.STARTUP_FOLLOW_UP, context -> {
            handlerCalls.incrementAndGet();
            context.complete();
        });
        RecoveryChain chain = RecoveryChain.startupFollowUp(now + 1_000L, 0, false);
        ClaimToken token = new ClaimToken(RECORD_IDENTITY, RUN_ID, "owner-invalid-context", 7L,
                now + 30_000L);
        RunClaimResult claim = new RunClaimResult(RunClaimResult.Status.CLAIMED, token, List.of(chain), 0L);
        runOnPreloadedThread(RequestContext.EN, () -> {
            ReflectionTestUtils.invokeMethod(queue, "executeClaimed", claim);
            return null;
        });

        assertThat(handlerCalls.get()).as("缺 language 的快照不得默认为 ZH 并调用 handler").isZero();
        verify(backgroundStore, never()).removeChain(any(), anyString(), anyString(), anyLong(), anyString(),
                anyLong(), anyLong());
        verify(backgroundStore, never()).retryChain(any(), anyString(), anyString(), anyLong(), any());
        verify(backgroundStore, never()).releaseClaim(any(), anyString(), anyString(), anyLong());
        verify(invalidRunStore, never()).save(any(RunSnapshot.class));
    }

    @Test
    void recoveryChainsDoNotCarryLanguage() throws Exception {
        long now = System.currentTimeMillis();
        for (RecoveryChain chain : allChains(now)) {
            String json = chain.toJson();
            assertThat(json).as("%s 链 JSON 不写入语言", chain.type())
                    .doesNotContain("\"language\"")
                    .doesNotContain("\"locale\"");
        }
    }

    @Test
    void manualLeaseHeldFollowUpUsesRecordLanguageWithoutDuplicatingSideEffects() throws Exception {
        RunSnapshot record = snapshot(RUN_ID, RequestContext.EN);
        RecoveryWorkStore backgroundStore = mock(RecoveryWorkStore.class);
        stubBackgroundStore(backgroundStore);
        RedisRecoveryWorkQueue queue = spy(backgroundQueue(backgroundStore, runStoreFor(record)));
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
        when(runnerStore.get(eq(RUN_ID), eq(TENANT_ID), eq(USER_ID))).thenReturn(record);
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
        runOnPreloadedThread(RequestContext.ZH, () -> ReflectionTestUtils.invokeMethod(queue, "runClaimedChain",
                token, offeredFollowUp.get()));

        assertThat(calls.get()).as("手工首轮 + 后台 follow-up 各一次，无重复副作用").isEqualTo(2);
        assertThat(languages).containsExactly(RequestContext.EN, RequestContext.EN);
        assertThat(identities).containsExactly(RECORD_IDENTITY, RECORD_IDENTITY);
        verify(queue).offer(eq(RECORD_IDENTITY), eq(RUN_ID), any());
    }

    @Test
    void manualScanOpensSnapshotFullContextWithoutOuterRequestContext() throws Exception {
        RunSnapshot record = snapshot(RUN_ID, RequestContext.EN);
        ResumeService resumeService = mock(ResumeService.class);
        when(resumeService.listRunsForRecoveryAfter(anyInt(), anyLong(), any()))
                .thenReturn(List.of(candidate(RUN_ID, System.currentTimeMillis())));
        List<Observation> observations = Collections.synchronizedList(new ArrayList<>());
        when(resumeService.resume(eq(RUN_ID), anyBoolean())).thenAnswer(invocation -> {
            observations.add(observe());
            return new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED,
                    new LinkedHashMap<>(Map.of("runId", RUN_ID, "resumed", true)));
        });
        RunStore runnerStore = mock(RunStore.class);
        when(runnerStore.instanceId()).thenReturn("inst-scan");
        when(runnerStore.leaseService()).thenReturn(null);
        when(runnerStore.get(eq(RUN_ID), eq(TENANT_ID), eq(USER_ID))).thenReturn(record);
        StartupResumeRunner runner = new StartupResumeRunner(resumeService, runnerStore, new AiProperties(),
                alwaysAvailable());

        runOnPreloadedThread(RequestContext.ZH, () -> {
            runner.scan(true);
            return null;
        });

        assertThat(observations).as("恢复候选先读快照再开完整作用域，不继承扫描线程 ZH")
                .singleElement().isEqualTo(new Observation(RequestContext.EN, RECORD_IDENTITY));
    }

    private static List<RecoveryChain> allChains(long dueAtMs) {
        return List.of(
                RecoveryChain.startupFollowUp(dueAtMs, 0, false),
                RecoveryChain.parkExpiry(PARK_CALL_ID, "navigate_to", 120, dueAtMs, 0, 0),
                RecoveryChain.confirmRetry(dueAtMs, 0, new RecoveryChain.ConfirmRetryState(
                        "cycle-b2", 1L, "DISPATCH", 0, 0, null, null, false, false)),
                RecoveryChain.notifyVerify(TENANT_ID, USER_ID, RUN_ID, NOTIFY_OWNER, NOTIFY_EPOCH, dueAtMs,
                        0, 0, true));
    }

    private static Observation observe() {
        return new Observation(RequestContextUtils.currentLocale(), RequestContextUtils.currentOrNull());
    }

    private static RunSnapshot snapshot(String runId, String language) {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(runId);
        snapshot.setSessionId(SESSION_ID);
        snapshot.setTenantId(TENANT_ID);
        snapshot.setUserId(USER_ID);
        snapshot.setLanguage(language);
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        snapshot.setContext(AiContext.empty().toMap());
        return snapshot;
    }

    private static RunStore runStoreFor(RunSnapshot snapshot) {
        RunStore runStore = mock(RunStore.class);
        when(runStore.instanceId()).thenReturn("inst-b2");
        when(runStore.leaseService()).thenReturn(null);
        if (snapshot == null) {
            when(runStore.get(anyString(), anyLong(), anyLong())).thenReturn(null);
        } else {
            when(runStore.get(eq(snapshot.getRunId()), eq(snapshot.getTenantId()), eq(snapshot.getUserId())))
                    .thenReturn(snapshot);
        }
        return runStore;
    }

    private static void stubBackgroundStore(RecoveryWorkStore store) {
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

    private static RedisRecoveryWorkQueue backgroundQueue(RecoveryWorkStore store, RunStore runStore) {
        return new RedisRecoveryWorkQueue(mock(StringRedisTemplate.class), new AiProperties(), runStore,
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

    private static <T> T runOnPreloadedThread(String preloadedLanguage, CheckedSupplier<T> action) throws Exception {
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        Thread thread = new Thread(() -> {
            rawHolder().remove();
            LocaleContextHolder.resetLocaleContext();
            try (RequestContextUtils.SafeCloseable preloaded =
                         RequestContextUtils.useContext((TenantUser) null, preloadedLanguage)) {
                result.set(action.get());
                assertThat(RequestContextUtils.currentLocale()).as("池线程外层上下文未被污染")
                        .isEqualTo(preloadedLanguage);
                assertThat(RequestContextUtils.currentOrNull()).isNull();
            } catch (Throwable ex) {
                failure.set(ex);
            } finally {
                done.countDown();
            }
        }, "recovery-pool-preloaded-" + preloadedLanguage);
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

    private static void seedGateRun(InMemoryRunStore store, String language, boolean compensationBranch) {
        try (RequestContextUtils.SafeCloseable ignored =
                     RequestContextUtils.useContext(RECORD_IDENTITY, language)) {
            RunSnapshot snapshot = store.seedRun(RUN_ID, SESSION_ID);
            snapshot.setTenantId(TENANT_ID);
            snapshot.setUserId(USER_ID);
            snapshot.setLanguage(language);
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

    private static AiProperties gateProperties() {
        AiProperties gateProperties = new AiProperties();
        gateProperties.getPark().setEnabled(true);
        return gateProperties;
    }

    private static CancellationRegistry cancellations() {
        CancellationRegistry cancellations = mock(CancellationRegistry.class);
        when(cancellations.cancelState(anyString()))
                .thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        return cancellations;
    }

    private record Observation(String language, TenantUser identity) {
    }

    private static final class LanguageRecordingRunStore extends InMemoryRunStore {

        private final List<Observation> pendingObservations = Collections.synchronizedList(new ArrayList<>());

        private final List<Observation> decisionObservations = Collections.synchronizedList(new ArrayList<>());

        private LanguageRecordingRunStore() {
            super(true);
        }

        @Override
        public PendingToolCall pendingLenient(String runId, String toolCallId) {
            this.pendingObservations.add(observe());
            return super.pendingLenient(runId, toolCallId);
        }

        @Override
        public List<PendingToolCall> pendingsLenient(String runId) {
            this.pendingObservations.add(observe());
            return super.pendingsLenient(runId);
        }

        @Override
        public RunStore.DecisionClaim tryApplyDecision(String runId, PendingToolCall pending) {
            this.decisionObservations.add(observe());
            return super.tryApplyDecision(runId, pending);
        }

        private void clearObservations() {
            this.pendingObservations.clear();
            this.decisionObservations.clear();
        }

        private List<Observation> pendingObservations() {
            return List.copyOf(this.pendingObservations);
        }

        private List<Observation> decisionObservations() {
            return List.copyOf(this.decisionObservations);
        }
    }

    private static final class ParkBackgroundHarness {

        private final AtomicReference<String> triggerSubmissionLanguage = new AtomicReference<>();

        private final AtomicReference<String> resumeLanguage = new AtomicReference<>();

        private final AtomicReference<TenantUser> resumeIdentity = new AtomicReference<>();

        private final AtomicInteger resumeCalls = new AtomicInteger();

        private final RedisRecoveryWorkQueue backgroundQueue;

        private final LanguageRecordingRunStore gateStore;

        private final ClaimToken token;

        private final RecoveryChain parkChain;

        private ParkBackgroundHarness(boolean compensationBranch) {
            RunSnapshot record = snapshot(RUN_ID, RequestContext.EN);
            RecoveryWorkStore backgroundStore = mock(RecoveryWorkStore.class);
            stubBackgroundStore(backgroundStore);
            this.backgroundQueue = backgroundQueue(backgroundStore, runStoreFor(record));
            this.gateStore = new LanguageRecordingRunStore();
            seedGateRun(this.gateStore, RequestContext.EN, compensationBranch);
            this.gateStore.clearObservations();
            ResumeService resumeService = mock(ResumeService.class);
            when(resumeService.isResuming(anyString())).thenReturn(false);
            when(resumeService.resume(anyString())).thenAnswer(invocation -> {
                this.resumeCalls.incrementAndGet();
                this.resumeLanguage.set(RequestContextUtils.currentLocale());
                this.resumeIdentity.set(RequestContextUtils.currentOrNull());
                return new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED,
                        Map.of("runId", RUN_ID, "resumed", true));
            });
            CapturingRecoveryWorkQueue gateQueue = new CapturingRecoveryWorkQueue();
            ConfirmGate gate = new ConfirmGate(this.gateStore, TestRunRegistryFactory.create(this.gateStore, null),
                    gateProperties(), cancellations(), new ToolActivityBeacon(), List.of(), providerOf(resumeService),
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

        private void invokeBackgroundOnPreloadedOppositeThread() throws Exception {
            runOnPreloadedThread(RequestContext.ZH, () -> ReflectionTestUtils.invokeMethod(this.backgroundQueue,
                    "runClaimedChain", this.token, this.parkChain));
        }

        private void assertBackgroundRecordLanguage() {
            assertThat(this.resumeCalls.get()).as("后台 PARK_EXPIRY 分支触发一次续跑").isEqualTo(1);
            assertThat(this.triggerSubmissionLanguage.get()).as("后台触发执行器提交语言继承记录 EN")
                    .isEqualTo(RequestContext.EN);
            assertThat(this.resumeLanguage.get()).as("后台 PARK_EXPIRY 准备/驱动语言为记录 EN")
                    .isEqualTo(RequestContext.EN);
            assertThat(this.resumeIdentity.get()).isEqualTo(RECORD_IDENTITY);
            assertThat(this.gateStore.pendingObservations()).as("后台 handler 入口即进入记录语言")
                    .isNotEmpty().allSatisfy(observation -> {
                        assertThat(observation.language()).isEqualTo(RequestContext.EN);
                        assertThat(observation.identity()).isEqualTo(RECORD_IDENTITY);
                    });
        }
    }

    private static final class ParkInlineHarness {

        private final List<String> triggerSubmissionLanguages = Collections.synchronizedList(new ArrayList<>());

        private final List<String> resumeLanguages = Collections.synchronizedList(new ArrayList<>());

        private final List<TenantUser> resumeIdentities = Collections.synchronizedList(new ArrayList<>());

        private final AtomicInteger resumeCalls = new AtomicInteger();

        private final ConfirmGate gate;

        private final RecoveryChain parkChain;

        private final LanguageRecordingRunStore gateStore;

        private final RedisRecoveryWorkQueue queue;

        private ParkInlineHarness(boolean compensationBranch) {
            this.parkChain = RecoveryChain.parkExpiry(PARK_CALL_ID, "navigate_to", 120,
                    System.currentTimeMillis() - 100L, 0, 0);
            RecoveryWorkStore backgroundStore = mock(RecoveryWorkStore.class);
            stubBackgroundStore(backgroundStore);
            RunSnapshot record = snapshot(RUN_ID, RequestContext.EN);
            this.queue = spy(backgroundQueue(backgroundStore, runStoreFor(record)));
            AtomicReference<RecoveryChain> lastOfferedConfirm = new AtomicReference<>();
            doAnswer(invocation -> {
                lastOfferedConfirm.set(invocation.getArgument(2));
                return RecoveryOfferResult.offered();
            }).when(this.queue).offerExternalConfirmCycle(any(), eq(RUN_ID), any());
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

            this.gateStore = new LanguageRecordingRunStore();
            seedGateRun(this.gateStore, RequestContext.EN, compensationBranch);
            this.gateStore.clearObservations();
            ResumeService resumeService = mock(ResumeService.class);
            when(resumeService.isResuming(anyString())).thenReturn(false);
            when(resumeService.resume(anyString())).thenAnswer(invocation -> {
                this.resumeCalls.incrementAndGet();
                this.resumeLanguages.add(RequestContextUtils.currentLocale());
                this.resumeIdentities.add(RequestContextUtils.currentOrNull());
                return new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED,
                        Map.of("runId", RUN_ID, "resumed", true));
            });
            this.gate = new ConfirmGate(this.gateStore, TestRunRegistryFactory.create(this.gateStore, null),
                    gateProperties(), cancellations(), new ToolActivityBeacon(), List.of(), providerOf(resumeService),
                    runnable -> {
                        this.triggerSubmissionLanguages.add(RequestContextUtils.currentLocale());
                        new RequestContextTaskDecorator().decorate(runnable).run();
                    }, null, this.queue);
        }

        private void invokeInlineOnOppositeRequestThread() {
            try (RequestContextUtils.SafeCloseable requestScope =
                         RequestContextUtils.useContext(RECORD_IDENTITY, RequestContext.ZH)) {
                RequestContext before = rawHolder().get();
                this.gate.triggerResumeForParked(RUN_ID);
                assertThat(RequestContextUtils.currentLocale()).as("HTTP external inline 后仍保持请求 ZH")
                        .isEqualTo(RequestContext.ZH);
                assertThat(RequestContextUtils.currentOrNull()).isEqualTo(RECORD_IDENTITY);
                assertThat(rawHolder().get()).as("HTTP external inline 后恢复进入前完整上下文").isEqualTo(before);
            }
            assertThat(rawHolder().get()).isNull();
            verify(this.queue).offerExternalConfirmCycle(any(), eq(RUN_ID), any());
            assertThat(this.gateStore.pending(RUN_ID, PARK_CALL_ID).getStatus())
                    .isEqualTo(PendingToolCall.TIMEOUT);
            assertThat(this.resumeCalls.get()).as("HTTP inline PARK_EXPIRY 触发已执行").isGreaterThanOrEqualTo(1);
            assertThat(this.triggerSubmissionLanguages).as("HTTP inline 触发执行器提交使用记录 EN")
                    .isNotEmpty().containsOnly(RequestContext.EN);
            assertThat(this.resumeLanguages).as("HTTP inline PARK_EXPIRY 准备/驱动使用记录 EN")
                    .isNotEmpty().containsOnly(RequestContext.EN);
            assertThat(this.resumeIdentities).isNotEmpty().containsOnly(RECORD_IDENTITY);
            assertThat(this.gateStore.pendingObservations()).as("HTTP inline handler 入口即进入记录语言 EN")
                    .isNotEmpty().allSatisfy(observation -> {
                        assertThat(observation.language()).isEqualTo(RequestContext.EN);
                        assertThat(observation.identity()).isEqualTo(RECORD_IDENTITY);
                    });
            assertThat(this.gateStore.decisionObservations()).as("HTTP inline 到期决策使用记录语言 EN")
                    .allSatisfy(observation -> {
                        assertThat(observation.language()).isEqualTo(RequestContext.EN);
                        assertThat(observation.identity()).isEqualTo(RECORD_IDENTITY);
                    });
        }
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

    @FunctionalInterface
    private interface CheckedSupplier<T> {

        T get() throws Exception;
    }
}
