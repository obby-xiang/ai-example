package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.recovery.ClaimToken;
import com.example.configmgr.ai.recovery.RecoveryChain;
import com.example.configmgr.ai.recovery.RecoveryChainType;
import com.example.configmgr.ai.recovery.RecoveryOfferResult;
import com.example.configmgr.ai.recovery.RecoveryShutdownClock;
import com.example.configmgr.ai.recovery.RecoveryWorkQueue;
import com.example.configmgr.ai.recovery.RecoveryWorkStore;
import com.example.configmgr.ai.recovery.RedisRecoveryWorkQueue;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextTaskDecorator;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Constructor;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 国际化最终验收 §10 缺口 D 与批次 B1 记录语言：
 * - 手工 HTTP {@code scan(true)} 为 REQUEST_INLINE：即使配置共享队列也在请求线程直接执行真实
 *   ResumeService 路径，保留请求语言并返回真实结局，不伪装 QUEUED；同一 run 的权威语言由
 *   ResumeService 记录语言决定，新请求头不覆盖旧 run。
 * - 自动启动私有扫描与运行期 {@code sweep()} 不再强设 ZH 外层作用域；扫描与恢复准备由记录语言
 *   决定，池线程预置语言不覆盖。
 */
class StartupResumeLanguageDefaultTest {

    private static final String RUN_ID = "run-startup-language-zh";

    private static final String SESSION_ID = "1001";

    private static final long TENANT_ID = 1L;

    private static final long USER_ID = 101L;

    private static final TenantUser RECORD_IDENTITY = new TenantUser(TENANT_ID, USER_ID);

    private static final long AGED_AT_MS = System.currentTimeMillis() - 600_000L;

    private final AiProperties properties = new AiProperties();

    private final MessageJsonCodec codec = new MessageJsonCodec();

    @AfterEach
    void resetContexts() {
        LocaleContextHolder.resetLocaleContext();
        rawHolder().remove();
    }

    @Test
    void manualInlineScanWithoutQueueResumesInEnglishAndReturnsRealOutcome() throws Exception {
        ResumeService service = mock(ResumeService.class);
        RunStore store = mock(RunStore.class);
        when(store.instanceId()).thenReturn("inst-a");
        when(store.leaseService()).thenReturn(null);
        when(service.listRunsForRecoveryAfter(anyInt(), anyLong(), any()))
                .thenReturn(List.of(candidate(RUN_ID, RunSnapshot.SUSPENDED, System.currentTimeMillis())));
        List<ResumeEntry> entries = new ArrayList<>();
        when(service.resume(eq(RUN_ID), anyBoolean())).thenAnswer(invocation -> {
            entries.add(new ResumeEntry(RequestContextUtils.currentLocale(), RequestContextUtils.currentOrNull()));
            return new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED,
                    new LinkedHashMap<>(Map.of("runId", RUN_ID, "resumed", true, "marker", "real-outcome")));
        });
        StartupResumeRunner runner = new StartupResumeRunner(service, store, this.properties, alwaysAvailable());

        Map<String, Object> report;
        try (RequestContextUtils.SafeCloseable requestScope =
                     RequestContextUtils.useContext(RECORD_IDENTITY, RequestContext.EN)) {
            report = runner.scan(true);
            assertThat(RequestContextUtils.currentLocale()).as("请求结束仍保持调用者上下文").isEqualTo(RequestContext.EN);
        }

        assertSingleResumedRealOutcome(report);
        assertThat(entries).singleElement().satisfies(entry -> {
            assertThat(entry.language()).isEqualTo(RequestContext.EN);
            assertThat(entry.identity()).isEqualTo(RECORD_IDENTITY);
        });
        assertThat(rawHolder().get()).isNull();
    }

    @Test
    void manualInlineScanWithSharedQueueRunsInlineSkipsOfferAndReturnsRealOutcome() throws Exception {
        ResumeService service = mock(ResumeService.class);
        RunStore store = mock(RunStore.class);
        when(store.instanceId()).thenReturn("inst-a");
        when(store.leaseService()).thenReturn(null);
        when(service.listRunsForRecoveryAfter(anyInt(), anyLong(), any()))
                .thenReturn(List.of(candidate(RUN_ID, RunSnapshot.SUSPENDED, System.currentTimeMillis())));
        List<ResumeEntry> entries = new ArrayList<>();
        when(service.resume(eq(RUN_ID), anyBoolean())).thenAnswer(invocation -> {
            entries.add(new ResumeEntry(RequestContextUtils.currentLocale(), RequestContextUtils.currentOrNull()));
            return new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED,
                    new LinkedHashMap<>(Map.of("runId", RUN_ID, "resumed", true, "marker", "real-outcome")));
        });
        RecoveryWorkQueue queue = mock(RecoveryWorkQueue.class);
        when(queue.offerIfAbsent(any(), eq(RUN_ID), any())).thenReturn(RecoveryOfferResult.offered());
        StartupResumeRunner runner = new StartupResumeRunner(service, store, this.properties, alwaysAvailable());
        runner.setRecoveryWorkQueue(queue);

        Map<String, Object> report;
        try (RequestContextUtils.SafeCloseable requestScope =
                     RequestContextUtils.useContext(RECORD_IDENTITY, RequestContext.EN)) {
            report = runner.scan(true);
            assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.EN);
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(RECORD_IDENTITY);
        }

        assertSingleResumedRealOutcome(report);
        assertThat(entries).singleElement().satisfies(entry -> {
            assertThat(entry.language()).as("有共享队列时手工首次实际恢复仍保留请求 EN").isEqualTo(RequestContext.EN);
            assertThat(entry.identity()).isEqualTo(RECORD_IDENTITY);
        });
        verify(queue, never()).offer(any(), anyString(), any());
        verify(queue, never()).offerIfAbsent(any(), anyString(), any());
        assertThat(rawHolder().get()).isNull();
    }

    @Test
    void manualInlineLeaseHeldReturnsRealOutcomeAndSchedulesSystemFollowUp() throws Exception {
        ResumeService service = mock(ResumeService.class);
        RunStore store = mock(RunStore.class);
        when(store.instanceId()).thenReturn("inst-a");
        when(store.leaseService()).thenReturn(null);
        when(service.listRunsForRecoveryAfter(anyInt(), anyLong(), any()))
                .thenReturn(List.of(candidate(RUN_ID, RunSnapshot.SUSPENDED, System.currentTimeMillis())));
        List<ResumeEntry> entries = new ArrayList<>();
        when(service.resume(eq(RUN_ID), anyBoolean())).thenAnswer(invocation -> {
            entries.add(new ResumeEntry(RequestContextUtils.currentLocale(), RequestContextUtils.currentOrNull()));
            return new ResumeService.ResumeResult(ResumeService.Outcome.LEASE_HELD_ELSEWHERE,
                    new LinkedHashMap<>(Map.of("runId", RUN_ID, "resumed", false,
                            "reason", "LEASE_HELD_ELSEWHERE")));
        });
        RecoveryWorkQueue queue = mock(RecoveryWorkQueue.class);
        when(queue.offer(any(), eq(RUN_ID), any())).thenReturn(RecoveryOfferResult.offered());
        when(queue.offerIfAbsent(any(), eq(RUN_ID), any())).thenReturn(RecoveryOfferResult.offered());
        StartupResumeRunner runner = new StartupResumeRunner(service, store, this.properties, alwaysAvailable());
        runner.setRecoveryWorkQueue(queue);

        long before = System.currentTimeMillis();
        Map<String, Object> report;
        try (RequestContextUtils.SafeCloseable requestScope =
                     RequestContextUtils.useContext(RECORD_IDENTITY, RequestContext.EN)) {
            report = runner.scan(true);
        }
        long after = System.currentTimeMillis();

        assertThat((List<?>) report.get("resumed")).singleElement().satisfies(item -> {
            Map<String, Object> entry = asMap(item);
            assertThat(entry.get("outcome")).isEqualTo("LEASE_HELD_ELSEWHERE");
            assertThat(String.valueOf(entry.get("outcome"))).isNotEqualTo("QUEUED");
            assertThat(asMap(entry.get("body"))).containsEntry("reason", "LEASE_HELD_ELSEWHERE");
        });
        assertThat(entries).singleElement().satisfies(entry -> {
            assertThat(entry.language()).isEqualTo(RequestContext.EN);
            assertThat(entry.identity()).isEqualTo(RECORD_IDENTITY);
        });
        ArgumentCaptor<RecoveryChain> chainCaptor = ArgumentCaptor.forClass(RecoveryChain.class);
        verify(queue).offer(eq(RECORD_IDENTITY), eq(RUN_ID), chainCaptor.capture());
        RecoveryChain followUp = chainCaptor.getValue();
        assertThat(followUp.type()).isEqualTo(RecoveryChainType.STARTUP_FOLLOW_UP);
        assertThat(followUp.attempt()).isEqualTo(1);
        assertThat(followUp.startup().forceTakeover()).isFalse();
        assertThat(followUp.dueAtMs()).isBetween(before + 700L, after + 2_000L);
        assertThat(rawHolder().get()).isNull();
    }

    @Test
    void autoStartupPrivateScanNoLongerForcesZhOnPreloadedEnglishThread() throws Exception {
        ResumeService service = mock(ResumeService.class);
        RunStore store = mock(RunStore.class);
        when(store.instanceId()).thenReturn("inst-a");
        when(store.leaseService()).thenReturn(null);
        when(service.listRunsForRecoveryAfter(anyInt(), anyLong(), any()))
                .thenReturn(List.of(candidate(RUN_ID, RunSnapshot.SUSPENDED, System.currentTimeMillis())));
        List<ResumeEntry> entries = Collections.synchronizedList(new ArrayList<>());
        when(service.resume(eq(RUN_ID), anyBoolean())).thenAnswer(invocation -> {
            entries.add(new ResumeEntry(RequestContextUtils.currentLocale(), RequestContextUtils.currentOrNull()));
            return new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED, Map.of("runId", RUN_ID));
        });
        StartupResumeRunner runner = new StartupResumeRunner(service, store, this.properties, alwaysAvailable());

        Map<String, Object> lastScan = runOnPreloadedEnglishThread(() -> {
            ReflectionTestUtils.invokeMethod(runner, "startupScan");
            return runner.lastScan();
        });

        assertThat((List<?>) lastScan.get("resumed")).as("自动启动私有扫描应走系统队列/直接恢复路径").hasSize(1);
        assertThat(entries).singleElement().satisfies(entry -> {
            assertThat(entry.language()).as("自动启动扫描不再强设外层 ZH，入口继承池线程 EN；权威语言由记录决定")
                    .isEqualTo(RequestContext.EN);
            assertThat(entry.identity()).isEqualTo(RECORD_IDENTITY);
        });
    }

    @Test
    void autoStartupPrivateScanWithSharedQueueOffersSystemStartupFollowUp() throws Exception {
        ResumeService service = mock(ResumeService.class);
        RunStore store = mock(RunStore.class);
        when(store.instanceId()).thenReturn("inst-a");
        when(store.leaseService()).thenReturn(null);
        stubVersionSnapshot(store);
        when(service.listRunsForRecoveryAfter(anyInt(), anyLong(), any()))
                .thenReturn(List.of(candidate(RUN_ID, RunSnapshot.SUSPENDED, System.currentTimeMillis())));
        RecoveryWorkQueue queue = mock(RecoveryWorkQueue.class);
        when(queue.offerIfAbsent(any(), eq(RUN_ID), any())).thenReturn(RecoveryOfferResult.offered());
        StartupResumeRunner runner = new StartupResumeRunner(service, store, this.properties, alwaysAvailable());
        runner.setRecoveryWorkQueue(queue);

        Map<String, Object> lastScan = runOnPreloadedEnglishThread(() -> {
            ReflectionTestUtils.invokeMethod(runner, "startupScan");
            return runner.lastScan();
        });

        assertThat((List<?>) lastScan.get("resumed")).singleElement().satisfies(item ->
                assertThat(asMap(item)).containsEntry("outcome", "QUEUED"));
        verify(service, never()).resume(anyString(), anyBoolean());
        ArgumentCaptor<RecoveryChain> chainCaptor = ArgumentCaptor.forClass(RecoveryChain.class);
        verify(queue).offerIfAbsent(eq(RECORD_IDENTITY), eq(RUN_ID), chainCaptor.capture());
        assertThat(chainCaptor.getValue().type()).isEqualTo(RecoveryChainType.STARTUP_FOLLOW_UP);
    }

    @Test
    void runtimeSweepNoLongerForcesZhOnPreloadedEnglishThread() throws Exception {
        ResumeService service = mock(ResumeService.class);
        RunStore store = mock(RunStore.class);
        when(store.instanceId()).thenReturn("inst-a");
        when(store.leaseService()).thenReturn(null);
        when(service.listRunsForRecoveryAfter(anyInt(), anyLong(), any()))
                .thenReturn(List.of(candidate(RUN_ID, RunSnapshot.SUSPENDED, AGED_AT_MS)));
        List<ResumeEntry> entries = Collections.synchronizedList(new ArrayList<>());
        when(service.resume(eq(RUN_ID), anyBoolean())).thenAnswer(invocation -> {
            entries.add(new ResumeEntry(RequestContextUtils.currentLocale(), RequestContextUtils.currentOrNull()));
            return new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED, Map.of("runId", RUN_ID));
        });
        StartupResumeRunner runner = new StartupResumeRunner(service, store, this.properties, alwaysAvailable());

        Map<String, Object> report = runOnPreloadedEnglishThread(runner::sweep);

        assertThat((List<?>) report.get("resumed")).hasSize(1);
        assertThat(entries).singleElement().satisfies(entry -> {
            assertThat(entry.language()).as("运行期 sweep 不再强设外层 ZH，入口继承池线程 EN；权威语言由记录决定")
                    .isEqualTo(RequestContext.EN);
            assertThat(entry.identity()).isEqualTo(RECORD_IDENTITY);
        });
    }

    @Test
    void runtimeSweepWithSharedQueueOffersSystemStartupFollowUp() throws Exception {
        ResumeService service = mock(ResumeService.class);
        RunStore store = mock(RunStore.class);
        when(store.instanceId()).thenReturn("inst-a");
        when(store.leaseService()).thenReturn(null);
        stubVersionSnapshot(store);
        when(service.listRunsForRecoveryAfter(anyInt(), anyLong(), any()))
                .thenReturn(List.of(candidate(RUN_ID, RunSnapshot.SUSPENDED, AGED_AT_MS)));
        RecoveryWorkQueue queue = mock(RecoveryWorkQueue.class);
        when(queue.offerIfAbsent(any(), eq(RUN_ID), any())).thenReturn(RecoveryOfferResult.offered());
        StartupResumeRunner runner = new StartupResumeRunner(service, store, this.properties, alwaysAvailable());
        runner.setRecoveryWorkQueue(queue);

        Map<String, Object> report = runOnPreloadedEnglishThread(runner::sweep);

        assertThat((List<?>) report.get("resumed")).singleElement().satisfies(item ->
                assertThat(asMap(item)).containsEntry("outcome", "QUEUED"));
        verify(service, never()).resume(anyString(), anyBoolean());
        verify(queue).offerIfAbsent(eq(RECORD_IDENTITY), eq(RUN_ID), any());
    }

    @Test
    void autoStartupParkExpiryCompensationNoLongerForcesZhOnPreloadedEnglishThread() throws Exception {
        ParkCompensationHarness harness = new ParkCompensationHarness();
        harness.runnerMockStore(candidate(RUN_ID, RunSnapshot.SUSPENDED, System.currentTimeMillis()),
                List.of(recoveryCandidate()));
        runOnPreloadedEnglishThread(() -> {
            ReflectionTestUtils.invokeMethod(harness.runner, "startupScan");
            return null;
        });
        harness.assertCompensationInEn();
    }

    @Test
    void runtimeSweepParkExpiryCompensationNoLongerForcesZhOnPreloadedEnglishThread() throws Exception {
        ParkCompensationHarness harness = new ParkCompensationHarness();
        harness.runnerMockStore(candidate(RUN_ID, RunSnapshot.SUSPENDED, System.currentTimeMillis()), List.of());
        Map<String, Object> report = runOnPreloadedEnglishThread(harness.runner::sweep);
        assertThat((List<?>) report.get("expired")).as("运行期 sweep 直接 park 到期补偿已执行").hasSize(1);
        harness.assertCompensationInEn();
    }

    @Test
    void twoInstancesConcurrentRequestInlineScanDrivesOnceAndDoesNotReviveTerminal() throws Exception {
        FakeLeaseRedis fake = new FakeLeaseRedis();
        LeaseService leaseA = new LeaseService(fake.redis, this.properties, new FakeRenewScheduler(), "instance-a");
        LeaseService leaseB = new LeaseService(fake.redis, this.properties, new FakeRenewScheduler(), "instance-b");
        RunStore storeA = new RunStore(fake.redis, this.properties, leaseA);
        RunStore storeB = new RunStore(fake.redis, this.properties, leaseB);
        long dueAtMs = seedSuspendedRun(fake, storeA, RUN_ID, SESSION_ID);
        assertThat(dueAtMs).isPositive();

        AtomicInteger driveCount = new AtomicInteger();
        AtomicReference<String> driveLanguage = new AtomicReference<>();
        ResilientChatService chatA = driveRecordingChatMock(storeA, driveCount, driveLanguage);
        ResilientChatService chatB = driveRecordingChatMock(storeB, driveCount, driveLanguage);
        List<Runnable> dispatchedDrives = Collections.synchronizedList(new ArrayList<>());
        ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);
        doAnswer(invocation -> {
            dispatchedDrives.add(invocation.getArgument(0, Runnable.class));
            return null;
        }).when(executor).execute(any(Runnable.class));

        RecoveryWorkStore backgroundStore = mock(RecoveryWorkStore.class);
        stubBackgroundStore(backgroundStore);
        RedisRecoveryWorkQueue sharedQueue = spy(sharedRecoveryQueue(backgroundStore));
        List<OfferCapture> offers = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger offerIfAbsentCalls = new AtomicInteger();
        doAnswer(invocation -> {
            offers.add(new OfferCapture(invocation.getArgument(0), invocation.getArgument(2)));
            return RecoveryOfferResult.offered();
        }).when(sharedQueue).offer(any(), eq(RUN_ID), any());
        doAnswer(invocation -> {
            offerIfAbsentCalls.incrementAndGet();
            return RecoveryOfferResult.offered();
        }).when(sharedQueue).offerIfAbsent(any(), eq(RUN_ID), any());

        CancellationRegistry cancellations = mock(CancellationRegistry.class);
        when(cancellations.cancelState(anyString()))
                .thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        RunRegistry registry = mock(RunRegistry.class);
        when(registry.of(RUN_ID)).thenReturn(mock(SseChatEmitter.class));
        ToolResultLimiter limiter = new ToolResultLimiter(this.properties);
        List<ResumeEntry> entries = Collections.synchronizedList(new ArrayList<>());
        ResumeService serviceA = resumeSpy(storeA, registry, chatA, executor, cancellations, limiter, entries);
        ResumeService serviceB = resumeSpy(storeB, registry, chatB, executor, cancellations, limiter, entries);
        StartupResumeRunner runnerA = new StartupResumeRunner(serviceA, storeA, this.properties, alwaysAvailable());
        StartupResumeRunner runnerB = new StartupResumeRunner(serviceB, storeB, this.properties, alwaysAvailable());
        runnerA.setRecoveryWorkQueue(sharedQueue);
        runnerB.setRecoveryWorkQueue(sharedQueue);

        AtomicReference<Map<String, Object>> reportA = new AtomicReference<>();
        AtomicReference<Map<String, Object>> reportB = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(2);
        Thread threadA = new Thread(() -> runConcurrentScan(runnerA, start, finished, reportA, failure),
                "request-inline-runner-a");
        Thread threadB = new Thread(() -> runConcurrentScan(runnerB, start, finished, reportB, failure),
                "request-inline-runner-b");
        long scanStartedAt = System.currentTimeMillis();
        threadA.start();
        threadB.start();
        start.countDown();
        assertThat(finished.await(10, TimeUnit.SECONDS)).as("两个 runner 的并发 scan(true) 均完成").isTrue();
        long scanFinishedAt = System.currentTimeMillis();
        threadA.join(10_000L);
        threadB.join(10_000L);
        assertThat(threadA.isAlive()).isFalse();
        assertThat(threadB.isAlive()).isFalse();
        assertThat(failure.get()).isNull();

        Map<String, Object> itemA = singleResumedItem(reportA.get());
        Map<String, Object> itemB = singleResumedItem(reportB.get());
        assertThat(List.of(itemA.get("outcome"), itemB.get("outcome")))
                .as("两个实例并发 REQUEST_INLINE 手工扫描：一个真实 ACCEPTED，一个真实 LEASE_HELD_ELSEWHERE")
                .containsExactlyInAnyOrder("ACCEPTED", "LEASE_HELD_ELSEWHERE");
        Map<String, Object> acceptedItem = "ACCEPTED".equals(itemA.get("outcome")) ? itemA : itemB;
        Map<String, Object> leaseHeldItem = acceptedItem == itemA ? itemB : itemA;
        assertThat(String.valueOf(acceptedItem.get("outcome"))).isNotEqualTo("QUEUED");
        assertThat(String.valueOf(leaseHeldItem.get("outcome"))).isNotEqualTo("QUEUED");
        assertThat(asMap(acceptedItem.get("body"))).containsEntry("resumed", true);
        assertThat(asMap(leaseHeldItem.get("body")))
                .containsEntry("resumed", false)
                .containsEntry("reason", "LEASE_HELD_ELSEWHERE");
        assertThat(List.of(itemA.get("tenantId"), itemB.get("tenantId"))).containsOnly(TENANT_ID);
        assertThat(List.of(itemA.get("userId"), itemB.get("userId"))).containsOnly(USER_ID);
        List<ResumeEntry> initialEntries = new ArrayList<>(entries);
        assertThat(initialEntries).hasSize(2).allSatisfy(entry -> {
            assertThat(entry.language()).as("REQUEST_INLINE 入口调用仍处于请求线程 EN 上下文")
                    .isEqualTo(RequestContext.EN);
            assertThat(entry.identity()).isEqualTo(RECORD_IDENTITY);
        });
        assertThat(offerIfAbsentCalls.get()).as("首次手工恢复不进入系统 offerIfAbsent").isZero();
        assertThat(offers).singleElement().satisfies(capture -> {
            assertThat(capture.identity()).isEqualTo(RECORD_IDENTITY);
            RecoveryChain followUp = capture.chain();
            assertThat(followUp.type()).isEqualTo(RecoveryChainType.STARTUP_FOLLOW_UP);
            assertThat(followUp.attempt()).isEqualTo(1);
            assertThat(followUp.startup().forceTakeover()).isFalse();
            assertThat(followUp.dueAtMs()).isBetween(scanStartedAt + 700L, scanFinishedAt + 2_000L);
        });
        assertThat(dispatchedDrives).as("并发扫描阶段只交棒一个真实驱动任务").hasSize(1);
        assertThat(driveCount.get()).isZero();

        try (RequestContextUtils.SafeCloseable driveScope =
                     RequestContextUtils.useContext(RECORD_IDENTITY, RequestContext.EN)) {
            dispatchedDrives.getFirst().run();
            assertThat(RequestContextUtils.currentLocale()).as("驱动任务结束恢复调用线程 EN").isEqualTo(RequestContext.EN);
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(RECORD_IDENTITY);
        }
        assertThat(driveCount.get()).as("两个实例并发 REQUEST_INLINE 只允许一次真实 driveResumed").isEqualTo(1);
        assertThat(driveLanguage.get()).as("驱动实际消费必须使用快照记录语言 ZH，而不是请求线程 EN")
                .isEqualTo(RequestContext.ZH);
        assertThat(storeA.get(RUN_ID, TENANT_ID, USER_ID).getStatus()).isEqualTo(RunSnapshot.DONE);

        Map<String, Object> terminalReport;
        try (RequestContextUtils.SafeCloseable requestScope =
                     RequestContextUtils.useContext(RECORD_IDENTITY, RequestContext.EN)) {
            terminalReport = runnerA.scan(true);
            assertThat(RequestContextUtils.currentLocale()).as("终态重入请求结束仍保持调用者 EN").isEqualTo(RequestContext.EN);
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(RECORD_IDENTITY);
        }
        Map<String, Object> terminalItem = singleResumedItem(terminalReport);
        assertThat(terminalItem.get("outcome")).as("终态幂等：已完成轮次再次手工扫描不得复活驱动")
                .isEqualTo("ALREADY_DONE");
        assertThat(asMap(terminalItem.get("body"))).containsEntry("reason", "ALREADY_DONE");
        assertThat(driveCount.get()).as("终态重入不产生重复模型副作用").isEqualTo(1);
        assertThat(dispatchedDrives).hasSize(1);
        assertThat(storeA.get(RUN_ID, TENANT_ID, USER_ID).getStatus()).isEqualTo(RunSnapshot.DONE);

        ClaimToken token = new ClaimToken(RECORD_IDENTITY, RUN_ID, "owner-follow-up", 2L,
                System.currentTimeMillis() + 30_000L);
        runOnPreloadedEnglishThread(() -> ReflectionTestUtils.invokeMethod(sharedQueue, "runClaimedChain",
                token, offers.getFirst().chain()));

        List<ResumeEntry> allEntries = new ArrayList<>(entries);
        assertThat(allEntries).hasSize(4);
        assertThat(allEntries.subList(0, 3)).allSatisfy(entry -> {
            assertThat(entry.language()).isEqualTo(RequestContext.EN);
            assertThat(entry.identity()).isEqualTo(RECORD_IDENTITY);
        });
        assertThat(allEntries.get(3).language()).as("LEASE_HELD 后的后台 STARTUP_FOLLOW_UP 固定 ZH")
                .isEqualTo(RequestContext.ZH);
        assertThat(allEntries.get(3).identity()).isEqualTo(RECORD_IDENTITY);
        verify(backgroundStore, never()).retryChain(any(), anyString(), anyString(), anyLong(), any());
        verify(backgroundStore).removeChain(eq(RECORD_IDENTITY), eq(RUN_ID), eq("owner-follow-up"), eq(2L),
                anyString(), anyLong(), anyLong());
        assertThat(driveCount.get()).as("follow-up 后台执行不引入第二次真实驱动").isEqualTo(1);
        assertThat(dispatchedDrives).hasSize(1);
        assertThat(storeA.get(RUN_ID, TENANT_ID, USER_ID).getStatus()).isEqualTo(RunSnapshot.DONE);
        assertThat(rawHolder().get()).isNull();
    }

    private static void runConcurrentScan(StartupResumeRunner runner, CountDownLatch start, CountDownLatch finished,
                                          AtomicReference<Map<String, Object>> report,
                                          AtomicReference<Throwable> failure) {
        try {
            start.await();
            try (RequestContextUtils.SafeCloseable requestScope =
                         RequestContextUtils.useContext(RECORD_IDENTITY, RequestContext.EN)) {
                report.set(runner.scan(true));
                assertThat(RequestContextUtils.currentLocale()).as("手工请求结束仍保持调用者 EN")
                        .isEqualTo(RequestContext.EN);
                assertThat(RequestContextUtils.currentOrNull()).isEqualTo(RECORD_IDENTITY);
            }
        }
        catch (Throwable ex) {
            failure.compareAndSet(null, ex);
        }
        finally {
            finished.countDown();
        }
    }

    private ResumeService resumeSpy(RunStore store, RunRegistry registry, ResilientChatService chat,
                                    ThreadPoolTaskExecutor executor, CancellationRegistry cancellations,
                                    ToolResultLimiter limiter, List<ResumeEntry> entries) {
        ResumeService service = spy(new ResumeService(store, registry, this.codec, chat,
                mock(SpToolCallingManager.class), executor, this.properties, cancellations, limiter));
        doReturn(List.of(candidate(RUN_ID, RunSnapshot.SUSPENDED, System.currentTimeMillis())))
                .when(service).listRunsForRecoveryAfter(anyInt(), anyLong(), any());
        doAnswer(invocation -> {
            entries.add(new ResumeEntry(RequestContextUtils.currentLocale(), RequestContextUtils.currentOrNull()));
            return invocation.callRealMethod();
        }).when(service).resume(anyString(), anyBoolean());
        return service;
    }

    private static Map<String, Object> singleResumedItem(Map<String, Object> report) {
        assertThat(report).containsEntry("scanned", true);
        assertThat(report.get("deferred")).as("不能用扫描单飞让位代替真实并发结果").isNull();
        assertThat((List<?>) report.get("resumed")).hasSize(1);
        return asMap(((List<?>) report.get("resumed")).getFirst());
    }

    private static ResilientChatService driveRecordingChatMock(RunStore store, AtomicInteger driveCount,
                                                              AtomicReference<String> driveLanguage) {
        ResilientChatService chat = mock(ResilientChatService.class);
        when(chat.systemPromptText(any(AiContext.class))).thenReturn("SYSTEM");
        when(chat.capabilityRulesText(any(AiContext.class))).thenReturn("RULES");
        when(chat.workspaceStateText(any(AiContext.class))).thenReturn("WORKSPACE");
        when(chat.memoryWindowSnapshot(anyString())).thenReturn(null);
        when(chat.isDriving(anyString())).thenReturn(false);
        when(chat.buildResumedPrompt(anyString(), anyString(), any(AiContext.class), anyList()))
                .thenReturn(new Prompt(List.of()));
        when(chat.recoverTerminalTranscript(any(RunSnapshot.class), any(java.util.function.BooleanSupplier.class)))
                .thenReturn(new ResilientChatService.TerminalTranscriptRecovery(false, false));
        doAnswer(invocation -> {
            driveCount.incrementAndGet();
            driveLanguage.set(RequestContextUtils.currentLocale());
            RunSnapshot snapshot = store.get(RUN_ID);
            snapshot.setStatus(RunSnapshot.DONE);
            store.save(snapshot);
            return null;
        }).when(chat).driveResumed(anyString(), anyString(), any(AiContext.class), anyList(),
                any(SseChatEmitter.class));
        return chat;
    }

    private static RedisRecoveryWorkQueue sharedRecoveryQueue(RecoveryWorkStore backgroundStore) {
        try {
            Constructor<RedisRecoveryWorkQueue> constructor = RedisRecoveryWorkQueue.class.getDeclaredConstructor(
                    StringRedisTemplate.class, AiProperties.class, RunStore.class, Executor.class,
                    TaskScheduler.class, RecoveryShutdownClock.class, RecoveryWorkStore.class);
            constructor.setAccessible(true);
            return constructor.newInstance(mock(StringRedisTemplate.class), new AiProperties(), mock(RunStore.class),
                    (Executor) Runnable::run, null, new RecoveryShutdownClock(Duration.ofSeconds(5)), backgroundStore);
        }
        catch (ReflectiveOperationException ex) {
            throw new IllegalStateException(ex);
        }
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

    @Test
    void startupScanWithoutThreadContextResumesInZhAndPreservesRecordIdentity() throws Exception {
        FakeLeaseRedis fake = new FakeLeaseRedis();
        RunStore store = new RunStore(fake.redis, this.properties);
        long dueAtMs = seedSuspendedRun(fake, store, RUN_ID, SESSION_ID);

        CancellationRegistry cancellations = mock(CancellationRegistry.class);
        when(cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        ResumeService real = new ResumeService(store, null, this.codec, null, null, null, this.properties,
                cancellations, null);
        ResumeService service = spy(real);
        List<ResumeEntry> entries = new ArrayList<>();
        doAnswer(invocation -> {
            entries.add(new ResumeEntry(RequestContextUtils.currentLocale(), RequestContextUtils.currentOrNull()));
            return new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED, Map.of());
        }).when(service).resume(eq(RUN_ID), anyBoolean());

        assertThat(rawHolder().get()).as("前置：扫描线程原始上下文缺失").isNull();
        seedRecoveryDue(fake, RUN_ID, dueAtMs);
        StartupResumeRunner runner = new StartupResumeRunner(service, store, this.properties, alwaysAvailable());
        Map<String, Object> report = runner.scan(true);

        assertThat(report).containsEntry("candidates", 1);
        assertThat((List<?>) report.get("resumed")).hasSize(1);
        assertThat(entries).singleElement().satisfies(entry -> {
            assertThat(entry.language()).isEqualTo(RequestContext.ZH);
            assertThat(entry.identity()).isEqualTo(RECORD_IDENTITY);
        });
        assertThat(RequestContextUtils.currentOrNull()).as("扫描结束不得残留身份").isNull();
        RunSnapshot stored = store.get(RUN_ID, TENANT_ID, USER_ID);
        assertThat(stored).isNotNull();
        assertThat(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(stored))
                .as("RunSnapshot 持久化的唯一权威语言是记录语言 ZH")
                .contains("\"language\":\"ZH\"")
                .doesNotContain("\"locale\"");
        assertThat(RecoveryChain.startupFollowUp(1_000L, 0, false).toJson())
                .as("RecoveryChain 不持久化语言字段")
                .doesNotContain("\"language\"")
                .doesNotContain("\"locale\"");
        assertThat(RecoveryChain.parkExpiry("call", "navigate_to", 120, 1_000L, 0, 0).toJson())
                .doesNotContain("\"language\"")
                .doesNotContain("\"locale\"");
    }

    @Test
    void twoInstanceIdentitiesAndTwoRunnersTakeOverTheSameRecordInZh() throws Exception {
        FakeLeaseRedis fake = new FakeLeaseRedis();
        LeaseService leaseA = new LeaseService(fake.redis, this.properties, new FakeRenewScheduler(), "instance-a");
        LeaseService leaseB = new LeaseService(fake.redis, this.properties, new FakeRenewScheduler(), "instance-b");
        RunStore storeA = new RunStore(fake.redis, this.properties, leaseA);
        RunStore storeB = new RunStore(fake.redis, this.properties, leaseB);
        long dueAtMs = seedSuspendedRun(fake, storeA, RUN_ID, SESSION_ID);

        CancellationRegistry cancellations = mock(CancellationRegistry.class);
        when(cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        ResumeService serviceA = spy(new ResumeService(storeA, null, this.codec, null, null, null, this.properties,
                cancellations, null));
        ResumeService serviceB = spy(new ResumeService(storeB, null, this.codec, null, null, null, this.properties,
                cancellations, null));
        List<ResumeEntry> entries = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        doAnswer(invocation -> {
            entries.add(new ResumeEntry(RequestContextUtils.currentLocale(), RequestContextUtils.currentOrNull()));
            ResumeService.Outcome outcome = calls.getAndIncrement() == 0
                    ? ResumeService.Outcome.LEASE_HELD_ELSEWHERE : ResumeService.Outcome.ACCEPTED;
            return new ResumeService.ResumeResult(outcome, Map.of("runId", RUN_ID));
        }).when(serviceA).resume(eq(RUN_ID), anyBoolean());
        doAnswer(invocation -> {
            entries.add(new ResumeEntry(RequestContextUtils.currentLocale(), RequestContextUtils.currentOrNull()));
            return new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED, Map.of("runId", RUN_ID));
        }).when(serviceB).resume(eq(RUN_ID), anyBoolean());

        StartupResumeRunner runnerA = new StartupResumeRunner(serviceA, storeA, this.properties, alwaysAvailable());
        StartupResumeRunner runnerB = new StartupResumeRunner(serviceB, storeB, this.properties, alwaysAvailable());
        Map<String, Object> reportA;
        Map<String, Object> reportB;
        try (RequestContextUtils.SafeCloseable requestScope =
                     RequestContextUtils.useContext(RECORD_IDENTITY, RequestContext.ZH)) {
            seedRecoveryDue(fake, RUN_ID, dueAtMs);
            reportA = runnerA.scan(true);
            seedRecoveryDue(fake, RUN_ID, dueAtMs);
            reportB = runnerB.scan(true);
        }

        assertThat(reportA).containsEntry("instanceId", "instance-a").containsEntry("candidates", 1);
        assertThat(reportB).containsEntry("instanceId", "instance-b").containsEntry("candidates", 1);
        assertThat(entries).hasSize(2).allSatisfy(entry -> {
            assertThat(entry.language()).isEqualTo(RequestContext.ZH);
            assertThat(entry.identity()).isEqualTo(RECORD_IDENTITY);
        });
        assertThat(storeA.instanceId()).isNotEqualTo(storeB.instanceId());
    }

    @Test
    void autoStartupScanResumesEnglishRecordInEnglishOnPreloadedChineseThread() throws Exception {
        FakeLeaseRedis fake = new FakeLeaseRedis();
        RunStore store = new RunStore(fake.redis, this.properties);
        seedSuspendedRun(fake, store, RUN_ID, SESSION_ID, RequestContext.EN);

        AtomicInteger driveCount = new AtomicInteger();
        AtomicReference<String> driveLanguage = new AtomicReference<>();
        ResilientChatService chat = driveRecordingChatMock(store, driveCount, driveLanguage);
        RunRegistry registry = mock(RunRegistry.class);
        when(registry.of(RUN_ID)).thenReturn(mock(SseChatEmitter.class));
        ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);
        doAnswer(invocation -> {
            invocation.getArgument(0, Runnable.class).run();
            return null;
        }).when(executor).execute(any(Runnable.class));
        CancellationRegistry cancellations = mock(CancellationRegistry.class);
        when(cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        ResumeService service = new ResumeService(store, registry, this.codec, chat, mock(SpToolCallingManager.class),
                executor, this.properties, cancellations, new ToolResultLimiter(this.properties));
        StartupResumeRunner runner = new StartupResumeRunner(service, store, this.properties, alwaysAvailable());

        runOnPreloadedThread(RequestContext.ZH, () -> {
            ReflectionTestUtils.invokeMethod(runner, "startupScan");
            return null;
        });

        assertThat(driveCount.get()).as("自动启动扫描必须驱动一次").isEqualTo(1);
        assertThat(driveLanguage.get()).as("EN 记录在预置 ZH 线程上恢复必须使用记录语言 EN")
                .isEqualTo(RequestContext.EN);
        assertThat(store.get(RUN_ID, TENANT_ID, USER_ID).getStatus()).isEqualTo(RunSnapshot.DONE);
    }

    @Test
    void runtimeSweepResumesChineseRecordInChineseOnPreloadedEnglishThread() throws Exception {
        FakeLeaseRedis fake = new FakeLeaseRedis();
        RunStore store = new RunStore(fake.redis, this.properties);
        seedSuspendedRun(fake, store, RUN_ID, SESSION_ID, RequestContext.ZH);

        AtomicInteger driveCount = new AtomicInteger();
        AtomicReference<String> driveLanguage = new AtomicReference<>();
        ResilientChatService chat = driveRecordingChatMock(store, driveCount, driveLanguage);
        RunRegistry registry = mock(RunRegistry.class);
        when(registry.of(RUN_ID)).thenReturn(mock(SseChatEmitter.class));
        ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);
        doAnswer(invocation -> {
            invocation.getArgument(0, Runnable.class).run();
            return null;
        }).when(executor).execute(any(Runnable.class));
        CancellationRegistry cancellations = mock(CancellationRegistry.class);
        when(cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        ResumeService service = new ResumeService(store, registry, this.codec, chat, mock(SpToolCallingManager.class),
                executor, this.properties, cancellations, new ToolResultLimiter(this.properties));
        StartupResumeRunner runner = new StartupResumeRunner(service, store, this.properties, alwaysAvailable());

        runOnPreloadedEnglishThread(runner::sweep);

        assertThat(driveCount.get()).as("运行期 sweep 必须驱动一次").isEqualTo(1);
        assertThat(driveLanguage.get()).as("ZH 记录在预置 EN 线程上恢复必须使用记录语言 ZH")
                .isEqualTo(RequestContext.ZH);
        assertThat(store.get(RUN_ID, TENANT_ID, USER_ID).getStatus()).isEqualTo(RunSnapshot.DONE);
    }

    private void assertSingleResumedRealOutcome(Map<String, Object> report) {
        assertThat((List<?>) report.get("resumed")).singleElement().satisfies(item -> {
            Map<String, Object> entry = asMap(item);
            assertThat(entry.get("outcome")).isEqualTo("ACCEPTED");
            assertThat(String.valueOf(entry.get("outcome"))).isNotEqualTo("QUEUED");
            assertThat(asMap(entry.get("body"))).containsEntry("marker", "real-outcome");
        });
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }

    private static void stubVersionSnapshot(RunStore store) {
        when(store.get(any(), anyLong(), anyLong())).thenAnswer(invocation -> {
            RunSnapshot snapshot = new RunSnapshot();
            snapshot.setRunId(invocation.getArgument(0));
            snapshot.setTenantId(invocation.getArgument(1));
            snapshot.setUserId(invocation.getArgument(2));
            snapshot.setSessionId(SESSION_ID);
            snapshot.setLanguage(RequestContext.EN);
            snapshot.setStatus(RunSnapshot.SUSPENDED);
            snapshot.setContext(AiContext.empty().toMap());
            return snapshot;
        });
    }

    private long seedSuspendedRun(FakeLeaseRedis fake, RunStore store, String runId, String sessionId)
            throws Exception {
        return seedSuspendedRun(fake, store, runId, sessionId, RequestContext.ZH);
    }

    private long seedSuspendedRun(FakeLeaseRedis fake, RunStore store, String runId, String sessionId,
                                  String language) throws Exception {
        try (RequestContextUtils.SafeCloseable ignored =
                     RequestContextUtils.useContext(RECORD_IDENTITY, language)) {
            fake.strings.put(AiSessionService.keyFor(sessionId, TENANT_ID, USER_ID),
                    "{\"sessionId\":\"" + sessionId + "\",\"conversationVersion\":1}");
            store.create(runId, sessionId, AiContext.empty(),
                    List.of(), this.codec, null, "test-model",
                    new RunSnapshot.FrozenParams(null, null, 4096, false), null, "恢复扫描",
                    System.currentTimeMillis());
            RunSnapshot snapshot = store.get(runId);
            assertThat(snapshot).isNotNull();
            snapshot.setStatus(RunSnapshot.SUSPENDED);
            snapshot.setMessageJson(this.codec.serializeAll(List.of(
                    new SystemMessage("当前 UI locale：" + language), new UserMessage("continue"))));
            store.save(snapshot);
            snapshot.setUpdatedAtMs(AGED_AT_MS);
            fake.strings.put(store.runKey(runId), AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot));
            long dueAtMs = AGED_AT_MS + this.properties.getResume().getZombieAge().toMillis();
            seedRecoveryDue(fake, runId, dueAtMs);
            return dueAtMs;
        }
    }

    private static void seedRecoveryDue(FakeLeaseRedis fake, String runId, long dueAtMs) {
        String member = RunKeyScope.indexMember(TENANT_ID, USER_ID, runId);
        fake.zsetsByKey.computeIfAbsent(RunStore.RECOVERY_DUE_INDEX, key -> new ConcurrentHashMap<>())
                .put(member, (double) dueAtMs);
        fake.zsetsByKey
                .computeIfAbsent(RunStore.RECOVERY_DUE_IDENTITY_PREFIX + TENANT_ID + ":" + USER_ID,
                        key -> new ConcurrentHashMap<>())
                .put(runId, (double) dueAtMs);
    }

    private static Map<String, Object> candidate(String runId, String status, long updatedAtMs) {
        Map<String, Object> run = new LinkedHashMap<>();
        run.put("runId", runId);
        run.put("tenantId", TENANT_ID);
        run.put("userId", USER_ID);
        run.put("sessionId", SESSION_ID);
        run.put("status", status);
        run.put("cancelled", false);
        run.put("unresolvedExternal", List.of());
        run.put("zombieRunning", false);
        run.put("updatedAtMs", updatedAtMs);
        run.put("activeAtMs", updatedAtMs);
        return run;
    }

    private static RunStore.RecoveryCandidate recoveryCandidate() {
        return new RunStore.RecoveryCandidate(
                new RunKeyScope.IndexRef(TENANT_ID, USER_ID, RUN_ID), System.currentTimeMillis(),
                RunKeyScope.indexMember(TENANT_ID, USER_ID, RUN_ID));
    }

    private static <T> T runOnPreloadedEnglishThread(CheckedSupplier<T> action) throws Exception {
        return runOnPreloadedThread(RequestContext.EN, action);
    }

    private static <T> T runOnPreloadedThread(String language, CheckedSupplier<T> action) throws Exception {
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        Thread thread = new Thread(() -> {
            rawHolder().remove();
            LocaleContextHolder.resetLocaleContext();
            try (RequestContextUtils.SafeCloseable preloaded =
                         RequestContextUtils.useContext((TenantUser) null, language)) {
                result.set(action.get());
                assertThat(RequestContextUtils.currentLocale()).as("系统入口作用域结束后恢复池线程预置语言")
                        .isEqualTo(language);
            }
            catch (Throwable ex) {
                failure.set(ex);
            }
            finally {
                done.countDown();
            }
        }, "startup-resume-pool-preloaded-" + language.toLowerCase(java.util.Locale.ROOT));
        thread.start();
        assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
        thread.join(2_000L);
        assertThat(failure.get()).isNull();
        return result.get();
    }

    private static AiAvailability alwaysAvailable() {
        AiConfigService configService = mock(AiConfigService.class);
        when(configService.availability())
                .thenReturn(new AiConfigService.Availability(true, "AI_AVAILABLE", "ok"));
        return new AiAvailability(configService);
    }

    @SuppressWarnings("unchecked")
    private static ThreadLocal<RequestContext> rawHolder() {
        return (ThreadLocal<RequestContext>) ReflectionTestUtils.getField(RequestContextUtils.class, "HOLDER");
    }

    private record ResumeEntry(String language, TenantUser identity) {
    }

    private record OfferCapture(TenantUser identity, RecoveryChain chain) {
    }

    @FunctionalInterface
    private interface CheckedSupplier<T> {

        T get() throws Exception;
    }

    private static final class ParkCompensationHarness {

        private final InMemoryRunStore gateStore = new InMemoryRunStore(true);

        private final AtomicReference<String> triggerSubmissionLanguage = new AtomicReference<>();

        private final AtomicReference<String> resumeLanguage = new AtomicReference<>();

        private final AtomicReference<TenantUser> resumeIdentity = new AtomicReference<>();

        private final AtomicInteger resumeCalls = new AtomicInteger();

        private final StartupResumeRunner runner;

        private ParkCompensationHarness() {
            try (RequestContextUtils.SafeCloseable ignored =
                         RequestContextUtils.useContext(RECORD_IDENTITY, RequestContext.ZH)) {
                RunSnapshot snapshot = this.gateStore.seedRun(RUN_ID, SESSION_ID);
                snapshot.setTenantId(TENANT_ID);
                snapshot.setUserId(USER_ID);
                snapshot.setStatus(RunSnapshot.SUSPENDED);
                snapshot.setLanguage(RequestContext.EN);
                snapshot.setContext(AiContext.empty().toMap());
                this.gateStore.save(snapshot);
                PendingToolCall pending = new PendingToolCall();
                pending.setToolCallId("call-park-1");
                pending.setName("navigate_to");
                pending.setType("function");
                pending.setArguments("{}");
                pending.setKind(PendingToolCall.KIND_FRONTEND);
                pending.setStatus(PendingToolCall.PENDING);
                long now = System.currentTimeMillis();
                pending.setAtMs(now - 1_000L);
                pending.setExpiresAt(now - 100L);
                pending.setReq(Boolean.TRUE);
                this.gateStore.putPending(RUN_ID, pending);
            }
            ResumeService resumeService = mock(ResumeService.class);
            when(resumeService.isResuming(anyString())).thenReturn(false);
            when(resumeService.resume(anyString())).thenAnswer(invocation -> {
                this.resumeCalls.incrementAndGet();
                this.resumeLanguage.set(RequestContextUtils.currentLocale());
                this.resumeIdentity.set(RequestContextUtils.currentOrNull());
                return new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED,
                        Map.of("runId", RUN_ID, "resumed", true));
            });
            ObjectProvider<ResumeService> provider = mock(ObjectProvider.class);
            when(provider.getIfAvailable()).thenReturn(resumeService);
            CancellationRegistry cancellations = mock(CancellationRegistry.class);
            when(cancellations.cancelState(anyString()))
                    .thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
            AiProperties gateProperties = new AiProperties();
            gateProperties.getPark().setEnabled(true);
            ConfirmGate gate = new ConfirmGate(this.gateStore, TestRunRegistryFactory.create(this.gateStore, null),
                    gateProperties, cancellations, new ToolActivityBeacon(), List.of(), provider,
                    runnable -> {
                        this.triggerSubmissionLanguage.set(RequestContextUtils.currentLocale());
                        new RequestContextTaskDecorator().decorate(runnable).run();
                    }, null, null);
            ResumeService discoveryService = mock(ResumeService.class);
            this.runner = new StartupResumeRunner(discoveryService, mock(RunStore.class), new AiProperties(),
                    alwaysAvailable());
            ReflectionTestUtils.setField(this.runner, "confirmGate", gate);
        }

        private void runnerMockStore(Map<String, Object> candidate, List<RunStore.RecoveryCandidate> dueCandidates) {
            RunStore mockStore = (RunStore) ReflectionTestUtils.getField(this.runner, "store");
            ResumeService discoveryService = (ResumeService) ReflectionTestUtils.getField(this.runner, "resumeService");
            when(mockStore.instanceId()).thenReturn("inst-a");
            when(mockStore.leaseService()).thenReturn(null);
            when(mockStore.recoveryDueRecordsAfter(anyLong(), anyLong(), any(), anyInt()))
                    .thenReturn(dueCandidates);
            when(discoveryService.listRunsForRecoveryAfter(anyInt(), anyLong(), any()))
                    .thenReturn(List.of(candidate));
        }

        private void assertCompensationInEn() {
            assertThat(this.resumeCalls.get()).as("park 到期补偿只触发一次真实续跑请求").isEqualTo(1);
            assertThat(this.triggerSubmissionLanguage.get()).as("park 补偿不再被扫描外层强设 ZH，保留池线程 EN")
                    .isEqualTo(RequestContext.EN);
            assertThat(this.resumeLanguage.get()).as("park 补偿触发的准备/驱动保留池线程 EN").isEqualTo(RequestContext.EN);
            assertThat(this.resumeIdentity.get()).isEqualTo(RECORD_IDENTITY);
        }
    }
}
