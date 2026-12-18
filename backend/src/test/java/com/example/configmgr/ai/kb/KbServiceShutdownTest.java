package com.example.configmgr.ai.kb;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.common.TestLogCapture;
import org.apache.lucene.analysis.Analyzer;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ConcurrentTaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class KbServiceShutdownTest {

    @Test
    void twoArgOwnedSchedulerIsBoundedInterruptsInflightTaskAndWarns() throws Exception {
        KbService service = new KbService(properties(), mock(KbSource.class));
        Object taskExecutor = ReflectionTestUtils.getField(service, "taskExecutor");
        Object taskScheduler = ReflectionTestUtils.getField(service, "taskScheduler");
        assertThat(taskExecutor).isSameAs(taskScheduler).isInstanceOf(ThreadPoolTaskScheduler.class);
        ScheduledExecutorService executor = (ScheduledExecutorService) ReflectionTestUtils.getField(
                service, "ownedExecutor");
        assertThat(((ThreadPoolTaskScheduler) taskExecutor).getScheduledExecutor()).isSameAs(executor);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        executor.execute(() -> {
            started.countDown();
            boolean released = false;
            while (!released) {
                try {
                    released = release.await(10L, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ex) {
                    interrupted.set(true);
                }
            }
        });
        try {
            assertThat(started.await(5L, TimeUnit.SECONDS)).isTrue();
            try (TestLogCapture logs = TestLogCapture.attachTo(KbService.class)) {
                long begin = System.nanoTime();

                service.stop();

                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
                assertThat(elapsedMs).as("两参自有调度器 2 秒总预算（Guava 半预算强停）")
                        .isBetween(1_500L, 4_500L);
                assertThat(interrupted).as("超时后强制中断在飞刷新任务").isTrue();
                assertThat(executor.isShutdown()).isTrue();
                assertThat(logs.messages(Level.WARN)).anySatisfy(message -> assertThat(message)
                        .contains("kb-refresh").contains("scheduler").contains("2000"));
            }
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void threeArgInjectedSchedulerIsNotClosedOnStop() {
        ScheduledThreadPoolExecutor nativeExecutor = new ScheduledThreadPoolExecutor(1);
        ConcurrentTaskScheduler scheduler = new ConcurrentTaskScheduler(nativeExecutor);
        KbService service = new KbService(properties(), mock(KbSource.class), scheduler);
        try {
            assertThat(ReflectionTestUtils.getField(service, "taskExecutor")).isSameAs(scheduler);
            assertThat(ReflectionTestUtils.getField(service, "taskScheduler")).isSameAs(scheduler);
            assertThat(ReflectionTestUtils.getField(service, "ownedExecutor")).isNull();

            service.stop();

            assertThat(nativeExecutor.isShutdown())
                    .as("注入池由容器生命周期关闭，KbService 不得反查/关闭").isFalse();
        } finally {
            nativeExecutor.shutdownNow();
        }
    }

    @Test
    void firstRuntimeFailureStillReleasesCachedSnapshotAndAnalyzerWithSuppressed() {
        assertFirstStopFailureIsolated(new IllegalStateException("scheduler close runtime failure"),
                new IllegalStateException("source close runtime failure"));
    }

    @Test
    void firstErrorStillReleasesCachedSnapshotAndAnalyzer() {
        assertFirstStopFailureIsolated(new AssertionError("scheduler close error failure"), null);
    }

    private static void assertFirstStopFailureIsolated(Throwable schedulerFailure, Throwable sourceFailure) {
        List<String> events = new ArrayList<>();
        AiProperties properties = properties();
        FakeKbSource delegate = new FakeKbSource()
                .put("doc-1", "Doc One", "# Doc One\n\nhello shutdown chain");
        RecordingCachedKbSource source = new RecordingCachedKbSource(delegate,
                new KbCache(new InMemoryKbCacheStore()), properties.getKb(), events, sourceFailure);
        KbService service = new KbService(properties, source);
        ScheduledExecutorService originalExecutor = null;
        try {
            assertThat(service.isRefreshedNow()).as("先建立真实快照用于观察 retire").isTrue();
            originalExecutor = (ScheduledExecutorService) ReflectionTestUtils.getField(service, "ownedExecutor");
            Object snapshotBefore = ReflectionTestUtils.getField(service, "snapshot");
            assertThat(snapshotBefore).isNotNull();
            AtomicBoolean retired = (AtomicBoolean) ReflectionTestUtils.getField(snapshotBefore, "retired");
            assertThat(retired).isFalse();

            ScheduledExecutorService failingExecutor = mock(ScheduledExecutorService.class);
            doThrow(schedulerFailure).when(failingExecutor).shutdown();
            ReflectionTestUtils.setField(service, "ownedExecutor", failingExecutor);
            Analyzer analyzer = mock(Analyzer.class);
            doAnswer(invocation -> {
                events.add("analyzer-closed");
                return null;
            }).when(analyzer).close();
            ReflectionTestUtils.setField(service, "analyzer", analyzer);

            try (TestLogCapture logs = TestLogCapture.attachTo(KbService.class)) {
                service.stop();

                assertThat(events).as("缓存源先关闭，分析器最后关闭")
                        .containsExactly("source-closed", "analyzer-closed");
                assertThat(retired).as("快照 retire 不得被前项 Error/RuntimeException 跳过").isTrue();
                assertThat(ReflectionTestUtils.getField(service, "snapshot")).isNull();
                assertThat(logs.events(Level.WARN)).anySatisfy(event -> assertWarnThrowable(
                        event, schedulerFailure, sourceFailure));
            }
        } finally {
            if (originalExecutor != null) {
                originalExecutor.shutdown();
            }
        }
    }

    private static void assertWarnThrowable(ILoggingEvent event, Throwable primary, Throwable suppressed) {
        IThrowableProxy throwable = event.getThrowableProxy();
        assertThat(throwable).isNotNull();
        assertThat(throwable.getClassName()).isEqualTo(primary.getClass().getName());
        assertThat(throwable.getMessage()).isEqualTo(primary.getMessage());
        if (suppressed == null) {
            assertThat(throwable.getSuppressed()).isNullOrEmpty();
        } else {
            assertThat(throwable.getSuppressed()).isNotNull().hasSize(1);
            assertThat(throwable.getSuppressed()[0].getClassName())
                    .isEqualTo(suppressed.getClass().getName());
            assertThat(throwable.getSuppressed()[0].getMessage()).isEqualTo(suppressed.getMessage());
        }
    }

    private static AiProperties properties() {
        try {
            return KbTestSupport.props(KbTestSupport.tempDir("kb-shutdown-chain-"),
                    KbTestSupport.tempDir("kb-shutdown-chain-idx-"));
        } catch (Exception ex) {
            throw new IllegalStateException("failed to create temp KB dirs", ex);
        }
    }

    private static final class RecordingCachedKbSource extends CachedKbSource {

        private final List<String> events;

        private final RuntimeException closeRuntimeFailure;

        private final Error closeErrorFailure;

        private RecordingCachedKbSource(KbSource delegate, KbCache cache, AiProperties.Kb kb,
                                        List<String> events, Throwable closeFailure) {
            super(delegate, cache, kb);
            this.events = events;
            this.closeRuntimeFailure = closeFailure instanceof RuntimeException runtime ? runtime : null;
            this.closeErrorFailure = closeFailure instanceof Error error ? error : null;
        }

        @Override
        public void close() {
            this.events.add("source-closed");
            try {
                super.close();
            } finally {
                if (this.closeRuntimeFailure != null) {
                    throw this.closeRuntimeFailure;
                }
                if (this.closeErrorFailure != null) {
                    throw this.closeErrorFailure;
                }
            }
        }
    }
}
