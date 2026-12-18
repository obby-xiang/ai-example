package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StartupResumeFollowUpTest {

    private static final String RUN_ID = "run-startup-follow";
    private static final long TENANT = 1L;
    private static final long USER = 101L;

    @Test
    void leaseHeldElsewhereSchedulesAsyncBoundedFollowUpWithIdentityWithoutBlocking() {
        ResumeService service = mock(ResumeService.class);
        RunStore store = mock(RunStore.class);
        when(store.instanceId()).thenReturn("inst-a");
        when(store.leaseService()).thenReturn(null);
        when(store.recoveryDueRecordsAfter(anyLong(), anyLong(), any(), anyInt())).thenReturn(List.of());
        when(service.listRunsForRecoveryAfter(anyInt(), anyLong(),
                org.mockito.ArgumentMatchers.isNull())).thenReturn(List.of(Map.of(
                "runId", RUN_ID, "tenantId", TENANT, "userId", USER,
                "status", RunSnapshot.SUSPENDED, "updatedAtMs", System.currentTimeMillis(),
                "activeAtMs", System.currentTimeMillis(), "cancelled", false,
                "zombieRunning", false, "unresolvedExternal", List.of())));
        when(service.resume(eq(RUN_ID), anyBoolean())).thenReturn(new ResumeService.ResumeResult(
                ResumeService.Outcome.LEASE_HELD_ELSEWHERE, Map.of("runId", RUN_ID)));
        AiProperties properties = new AiProperties();
        properties.getResume().setOnStartup(true);
        properties.getResume().setMaxOnStartup(1);
        StartupResumeRunner runner = new StartupResumeRunner(service, store, properties, alwaysAvailable());
        RecordingScheduledExecutor scheduler = new RecordingScheduledExecutor();
        attachQueue(runner, scheduler);

        long started = System.nanoTime();
        Map<String, Object> report = runner.scan(true);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertThat(report.get("deferred")).isNotEqualTo(Boolean.TRUE);
        assertThat((List<?>) report.get("resumed")).hasSize(1);
        assertThat(scheduler.scheduled).hasSize(1);
        assertThat(scheduler.delays.get(0)).isEqualTo(Duration.ZERO);
        assertThat(elapsedMs).as("扫描不得在单线程执行器内 sleep 等待").isLessThan(2_000L);
        scheduler.runNext();
        assertThat(scheduler.delays.get(scheduler.delays.size() - 1)).isEqualTo(Duration.ofSeconds(1));
        AtomicReference<TenantUser> observedIdentity = new AtomicReference<>();
        when(service.resume(eq(RUN_ID), anyBoolean())).thenAnswer(invocation -> {
            observedIdentity.set(RequestContextUtils.currentOrNull());
            return new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED, Map.of());
        });
        scheduler.runNext();
        assertThat(observedIdentity.get()).isEqualTo(new TenantUser(TENANT, USER));
    }

    @Test
    void leaseHeldFollowUpChainIsBoundedAndStopsAfterSixBeats() {
        ResumeService service = mock(ResumeService.class);
        RunStore store = mock(RunStore.class);
        when(store.instanceId()).thenReturn("inst-a");
        when(store.leaseService()).thenReturn(null);
        when(store.recoveryDueRecordsAfter(anyLong(), anyLong(), any(), anyInt())).thenReturn(List.of());
        when(service.listRunsForRecoveryAfter(anyInt(), anyLong(),
                org.mockito.ArgumentMatchers.isNull())).thenReturn(List.of(Map.of(
                "runId", RUN_ID, "tenantId", TENANT, "userId", USER,
                "status", RunSnapshot.SUSPENDED, "updatedAtMs", System.currentTimeMillis(),
                "activeAtMs", System.currentTimeMillis(), "cancelled", false,
                "zombieRunning", false, "unresolvedExternal", List.of())));
        AtomicInteger resumes = new AtomicInteger();
        when(service.resume(eq(RUN_ID), anyBoolean())).thenAnswer(invocation -> {
            resumes.incrementAndGet();
            return new ResumeService.ResumeResult(ResumeService.Outcome.LEASE_HELD_ELSEWHERE,
                    Map.of("runId", RUN_ID));
        });
        AiProperties properties = new AiProperties();
        properties.getResume().setOnStartup(true);
        properties.getResume().setMaxOnStartup(1);
        StartupResumeRunner runner = new StartupResumeRunner(service, store, properties, alwaysAvailable());
        RecordingScheduledExecutor scheduler = new RecordingScheduledExecutor();
        attachQueue(runner, scheduler);

        runner.scan(true);
        scheduler.runNext();

        long[] expectedSeconds = {1L, 2L, 4L, 8L, 16L, 32L};
        for (long expected : expectedSeconds) {
            int index = scheduler.delays.size() - 1;
            assertThat(scheduler.delays.get(index)).isEqualTo(Duration.ofSeconds(expected));
            scheduler.runNext();
        }
        assertThat(scheduler.scheduled).isEmpty();
        assertThat(scheduler.delays).containsExactly(Duration.ZERO, Duration.ofSeconds(1), Duration.ofSeconds(2),
                Duration.ofSeconds(4), Duration.ofSeconds(8), Duration.ofSeconds(16), Duration.ofSeconds(32));
        assertThat(resumes.get()).isEqualTo(7);
    }

    @Test
    void zombieFollowUpChainKeepsForceTakeoverTrueForAllSixBeats() {
        ResumeService service = mock(ResumeService.class);
        RunStore store = mock(RunStore.class);
        when(store.instanceId()).thenReturn("inst-a");
        when(store.leaseService()).thenReturn(null);
        when(store.recoveryDueRecordsAfter(anyLong(), anyLong(), any(), anyInt())).thenReturn(List.of());
        when(service.listRunsForRecoveryAfter(anyInt(), anyLong(),
                org.mockito.ArgumentMatchers.isNull())).thenReturn(List.of(Map.of(
                "runId", RUN_ID, "tenantId", TENANT, "userId", USER,
                "status", RunSnapshot.RUNNING, "updatedAtMs", System.currentTimeMillis() - 600_000L,
                "activeAtMs", System.currentTimeMillis() - 600_000L, "cancelled", false,
                "zombieRunning", true, "unresolvedExternal", List.of())));
        List<Boolean> forceFlags = new ArrayList<>();
        when(service.resume(eq(RUN_ID), anyBoolean())).thenAnswer(invocation -> {
            forceFlags.add(invocation.getArgument(1, Boolean.class));
            return new ResumeService.ResumeResult(ResumeService.Outcome.LEASE_HELD_ELSEWHERE,
                    Map.of("runId", RUN_ID));
        });
        AiProperties properties = new AiProperties();
        properties.getResume().setOnStartup(true);
        properties.getResume().setMaxOnStartup(1);
        StartupResumeRunner runner = new StartupResumeRunner(service, store, properties, alwaysAvailable());
        RecordingScheduledExecutor scheduler = new RecordingScheduledExecutor();
        attachQueue(runner, scheduler);

        Map<String, Object> report = runner.scan(true);

        assertThat((List<Map<String, Object>>) report.get("resumed")).singleElement()
                .satisfies(item -> assertThat(item).containsEntry("zombieTakeover", true));
        scheduler.runNext();
        long[] expectedSeconds = {1L, 2L, 4L, 8L, 16L, 32L};
        for (long expected : expectedSeconds) {
            assertThat(scheduler.delays.get(scheduler.delays.size() - 1)).isEqualTo(Duration.ofSeconds(expected));
            scheduler.runNext();
        }
        assertThat(scheduler.scheduled).as("zombie 63 秒链有界").isEmpty();
        assertThat(scheduler.delays).containsExactly(Duration.ZERO, Duration.ofSeconds(1), Duration.ofSeconds(2),
                Duration.ofSeconds(4), Duration.ofSeconds(8), Duration.ofSeconds(16), Duration.ofSeconds(32));
        assertThat(forceFlags).as("初始扫描与六拍后续都保持 forceTakeover=true").hasSize(7).containsOnly(true);
    }

    @Test
    void zombieFollowUpChainStopsAndTakesOverOnceHolderDiesAfterTtl() {
        ResumeService service = mock(ResumeService.class);
        RunStore store = mock(RunStore.class);
        when(store.instanceId()).thenReturn("inst-a");
        when(store.leaseService()).thenReturn(null);
        when(store.recoveryDueRecordsAfter(anyLong(), anyLong(), any(), anyInt())).thenReturn(List.of());
        when(service.listRunsForRecoveryAfter(anyInt(), anyLong(),
                org.mockito.ArgumentMatchers.isNull())).thenReturn(List.of(Map.of(
                "runId", RUN_ID, "tenantId", TENANT, "userId", USER,
                "status", RunSnapshot.RUNNING, "updatedAtMs", System.currentTimeMillis() - 600_000L,
                "activeAtMs", System.currentTimeMillis() - 600_000L, "cancelled", false,
                "zombieRunning", true, "unresolvedExternal", List.of())));
        AtomicInteger calls = new AtomicInteger();
        List<Boolean> forceFlags = new ArrayList<>();
        when(service.resume(eq(RUN_ID), anyBoolean())).thenAnswer(invocation -> {
            int call = calls.incrementAndGet();
            forceFlags.add(invocation.getArgument(1, Boolean.class));
            return new ResumeService.ResumeResult(call <= 3
                    ? ResumeService.Outcome.LEASE_HELD_ELSEWHERE : ResumeService.Outcome.ACCEPTED,
                    Map.of("runId", RUN_ID));
        });
        AiProperties properties = new AiProperties();
        properties.getResume().setOnStartup(true);
        properties.getResume().setMaxOnStartup(1);
        StartupResumeRunner runner = new StartupResumeRunner(service, store, properties, alwaysAvailable());
        RecordingScheduledExecutor scheduler = new RecordingScheduledExecutor();
        attachQueue(runner, scheduler);

        runner.scan(true);
        scheduler.runNext();
        scheduler.runNext();
        scheduler.runNext();
        scheduler.runNext();

        assertThat(calls.get()).as("初始 + 3 拍后 TTL 到期接管成功即停止").isEqualTo(4);
        assertThat(forceFlags).hasSize(4).containsOnly(true);
        assertThat(scheduler.delays).containsExactly(Duration.ZERO, Duration.ofSeconds(1), Duration.ofSeconds(2),
                Duration.ofSeconds(4));
        assertThat(scheduler.scheduled).as("接管成功后链停止，不再排后续").isEmpty();
    }

    @Test
    void startupSingleFlightDeferralSchedulesAsyncRetryWithoutBlocking() {
        ResumeService service = mock(ResumeService.class);
        RunStore store = mock(RunStore.class);
        when(store.instanceId()).thenReturn("inst-a");
        LeaseService leases = mock(LeaseService.class);
        when(store.leaseService()).thenReturn(leases);
        AiProperties properties = new AiProperties();
        properties.getResume().setOnStartup(true);
        StartupResumeRunner runner = new StartupResumeRunner(service, store, properties, alwaysAvailable());
        RecordingScheduledExecutor scheduler = new RecordingScheduledExecutor();
        org.springframework.test.util.ReflectionTestUtils.setField(runner, "sweepExecutor", scheduler);

        long started = System.nanoTime();
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(runner, "startupScan");
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertThat(elapsedMs).as("单飞让位不得在扫描线程内 sleep 等待").isLessThan(1_000L);
        assertThat(scheduler.scheduled).hasSize(1);
        assertThat(scheduler.delays).hasSize(1);
        assertThat(scheduler.delays.get(0)).isBetween(Duration.ofMillis(500), Duration.ofMillis(1_000));
    }

    private static void attachQueue(StartupResumeRunner runner, RecordingScheduledExecutor scheduler) {
        com.example.configmgr.ai.recovery.TestRecoveryWorkQueue queue =
                new com.example.configmgr.ai.recovery.TestRecoveryWorkQueue((task, delay) -> {
                    long millis = delay == null ? 0L : Math.max(0L, delay.toMillis());
                    java.util.concurrent.ScheduledFuture<?> future =
                            scheduler.schedule(task, millis, TimeUnit.MILLISECONDS);
                    return () -> future.cancel(false);
                });
        runner.setRecoveryWorkQueueForTest(queue);
    }

    private static AiAvailability alwaysAvailable() {
        AiConfigService configService = mock(AiConfigService.class);
        when(configService.availability()).thenReturn(new AiConfigService.Availability(true, "AI_AVAILABLE", "ok"));
        return new AiAvailability(configService);
    }

    private static final class RecordingScheduledExecutor extends AbstractExecutorService
            implements ScheduledExecutorService {

        private final List<Runnable> scheduled = new ArrayList<>();
        private final List<Duration> delays = new ArrayList<>();
        private final AtomicInteger sequence = new AtomicInteger();

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            this.scheduled.add(command);
            this.delays.add(Duration.ofMillis(unit.toMillis(delay)));
            final int id = this.sequence.incrementAndGet();
            return new ScheduledFuture<>() {
                @Override
                public long getDelay(TimeUnit unit) {
                    return 0;
                }

                @Override
                public int compareTo(Delayed other) {
                    return 0;
                }

                @Override
                public boolean cancel(boolean mayInterruptIfRunning) {
                    return false;
                }

                @Override
                public boolean isCancelled() {
                    return false;
                }

                @Override
                public boolean isDone() {
                    return false;
                }

                @Override
                public Object get() {
                    return id;
                }

                @Override
                public Object get(long timeout, TimeUnit unit) {
                    return id;
                }
            };
        }

        void runNext() {
            if (!this.scheduled.isEmpty()) {
                this.scheduled.remove(0).run();
            }
        }

        @Override
        public <V> ScheduledFuture<V> schedule(java.util.concurrent.Callable<V> callable, long delay, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay, TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void shutdown() {
        }

        @Override
        public List<Runnable> shutdownNow() {
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return false;
        }

        @Override
        public boolean isTerminated() {
            return false;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }

        @Override
        public void execute(Runnable command) {
            command.run();
        }

    }

}
