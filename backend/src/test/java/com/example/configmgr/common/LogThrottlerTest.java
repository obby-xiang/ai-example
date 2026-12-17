package com.example.configmgr.common;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LogThrottlerTest {

    private static final long MINUTE_NANOS = Duration.ofMinutes(1).toNanos();

    @Test
    void disabledLevelsDoNotReadClockCreateWindowOrOutput() {
        Clock clock = mock(Clock.class);
        LongSupplier nanos = mock(LongSupplier.class);
        LogThrottler.State state = new LogThrottler.State(clock, nanos);
        org.slf4j.Logger logger = mock(org.slf4j.Logger.class);
        when(logger.isInfoEnabled()).thenReturn(false);
        when(logger.isWarnEnabled()).thenReturn(false);
        when(logger.isErrorEnabled()).thenReturn(false);

        state.info(logger, "k", "info");
        state.warn(logger, "k", "warn");
        state.error(logger, "k", "error");

        assertThat(state.windowCount()).isZero();
        verify(clock, never()).millis();
        verify(nanos, never()).getAsLong();
        verify(logger, never()).isDebugEnabled();
        verify(logger, never()).info(anyString(), any(Object[].class));
        verify(logger, never()).warn(anyString(), any(Object[].class));
        verify(logger, never()).error(anyString(), any(Object[].class));
    }

    @Test
    void debugAndTraceEffectiveLevelsEmitEveryEventDirectlyWithoutWindowOrClock() {
        for (Level level : new Level[] {Level.DEBUG, Level.TRACE}) {
            Clock clock = mock(Clock.class);
            LongSupplier nanos = mock(LongSupplier.class);
            LogThrottler.State state = new LogThrottler.State(clock, nanos);
            Logger logger = logbackLogger("test.log-throttler.direct." + level, level);
            CapturingAppender appender = attach(logger);
            RuntimeException failure = new RuntimeException("boom");

            state.info(logger, "k", "info {}", new Object[] {"1"});
            state.warn(logger, "k", "warn {}", new Object[] {"2"});
            state.error(logger, "k", "error {}", new Object[] {"3", failure});

            assertThat(appender.events).hasSize(3);
            assertThat(appender.events.get(0).getFormattedMessage()).isEqualTo("info 1");
            assertThat(appender.events.get(0).getLevel()).isEqualTo(Level.INFO);
            assertThat(appender.events.get(1).getFormattedMessage()).isEqualTo("warn 2");
            assertThat(appender.events.get(1).getLevel()).isEqualTo(Level.WARN);
            assertThat(appender.events.get(2).getFormattedMessage()).isEqualTo("error 3");
            assertThat(appender.events.get(2).getLevel()).isEqualTo(Level.ERROR);
            assertThat(appender.events.get(2).getThrowableProxy()).isNotNull();
            assertThat(appender.events.get(2).getThrowableProxy().getClassName())
                .isEqualTo(RuntimeException.class.getName());
            assertThat(appender.events.get(2).getThrowableProxy().getStackTraceElementProxyArray()).isNotEmpty();
            assertThat(state.windowCount()).isZero();
            verify(clock, never()).millis();
            verify(nanos, never()).getAsLong();
            detach(logger, appender);
        }
    }

    @Test
    void firstImmediateLastSuppressedExpiryReemissionKeepsExactEventTimesCountAndThrowable() {
        MutableClock clock = new MutableClock(1_700_000_000_000L);
        AtomicLong nanos = new AtomicLong(0L);
        LogThrottler.State state = new LogThrottler.State(clock, nanos::get);
        Logger logger = logbackLogger("test.log-throttler.window", Level.INFO);
        CapturingAppender appender = attach(logger);

        state.warn(logger, "k", "first value={}", new Object[] {"a"});
        assertThat(appender.events).hasSize(1);
        assertThat(appender.events.get(0).getFormattedMessage()).isEqualTo("first value=a");
        assertThat(appender.events.get(0).getThrowableProxy()).isNull();
        assertThat(appender.events.get(0).getLevel()).isEqualTo(Level.WARN);

        clock.setMillis(1_700_000_000_100L);
        nanos.set(TimeUnit.MILLISECONDS.toNanos(100L));
        RuntimeException firstFailure = new RuntimeException("failure-1");
        state.warn(logger, "k", "suppressed one value={}", new Object[] {"b", firstFailure});
        assertThat(appender.events).hasSize(1);

        clock.setMillis(1_700_000_000_350L);
        nanos.set(TimeUnit.MILLISECONDS.toNanos(350L));
        RuntimeException lastFailure = new RuntimeException("failure-2");
        state.warn(logger, "k", "suppressed last value={}", new Object[] {"c", lastFailure});
        assertThat(appender.events).hasSize(1);

        clock.setMillis(1_700_000_090_000L);
        nanos.set(MINUTE_NANOS + TimeUnit.MILLISECONDS.toNanos(5_000L));
        state.flushExpired();

        assertThat(appender.events).hasSize(2);
        ILoggingEvent summary = appender.events.get(1);
        assertThat(summary.getLevel()).isEqualTo(Level.WARN);
        assertThat(summary.getFormattedMessage()).isEqualTo(
            "suppressed last value=c suppressedCount=2 windowStartedAtEpochMs=1700000000000 windowEndedAtEpochMs=1700000000350");
        assertThat(summary.getThrowableProxy()).isNotNull();
        assertThat(summary.getThrowableProxy().getClassName()).isEqualTo(RuntimeException.class.getName());
        assertThat(summary.getThrowableProxy().getMessage()).isEqualTo("failure-2");
        assertThat(summary.getThrowableProxy().getStackTraceElementProxyArray()).isNotEmpty();
        assertThat(state.windowCount()).isZero();
        detach(logger, appender);
    }

    @Test
    void crossWindowEventFlushesOldLastThenEmitsNewFirstAndResetsCount() {
        MutableClock clock = new MutableClock(1_700_000_000_000L);
        AtomicLong nanos = new AtomicLong(0L);
        LogThrottler.State state = new LogThrottler.State(clock, nanos::get);
        Logger logger = logbackLogger("test.log-throttler.cross", Level.INFO);
        CapturingAppender appender = attach(logger);

        state.warn(logger, "k", "old-first");
        clock.setMillis(1_700_000_000_010L);
        nanos.set(TimeUnit.MILLISECONDS.toNanos(10L));
        state.warn(logger, "k", "old-last");
        assertThat(appender.events).hasSize(1);

        clock.setMillis(1_700_000_061_000L);
        nanos.set(MINUTE_NANOS + TimeUnit.MILLISECONDS.toNanos(1_000L));
        state.warn(logger, "k", "new-first");

        assertThat(appender.events).hasSize(3);
        assertThat(appender.events.get(1).getFormattedMessage()).isEqualTo(
            "old-last suppressedCount=1 windowStartedAtEpochMs=1700000000000 windowEndedAtEpochMs=1700000000010");
        assertThat(appender.events.get(2).getFormattedMessage()).isEqualTo("new-first");
        assertThat(state.windowCount()).isEqualTo(1);

        clock.setMillis(1_700_000_061_100L);
        nanos.set(MINUTE_NANOS + TimeUnit.MILLISECONDS.toNanos(1_100L));
        state.warn(logger, "k", "new-last");
        clock.setMillis(1_700_000_090_000L);
        nanos.set(MINUTE_NANOS + MINUTE_NANOS + TimeUnit.MILLISECONDS.toNanos(2_000L));
        state.flushExpired();
        assertThat(appender.events).hasSize(4);
        assertThat(appender.events.get(3).getFormattedMessage()).isEqualTo(
            "new-last suppressedCount=1 windowStartedAtEpochMs=1700000061000 windowEndedAtEpochMs=1700000061100");
        detach(logger, appender);
    }

    @Test
    void capacityEvictionFlushesOldestOnceAndKeepsMapBoundedAt1024() {
        MutableClock clock = new MutableClock(1_700_000_000_000L);
        AtomicLong nanos = new AtomicLong(0L);
        LogThrottler.State state = new LogThrottler.State(clock, nanos::get);
        Logger logger = logbackLogger("test.log-throttler.capacity", Level.INFO);
        CapturingAppender appender = attach(logger);

        for (int i = 0; i < 1024; i++) {
            state.warn(logger, "key-" + i, "first-" + i);
            state.warn(logger, "key-" + i, "last-" + i);
        }
        assertThat(state.windowCount()).isEqualTo(1024);
        assertThat(appender.events).hasSize(1024);

        state.warn(logger, "key-extra", "first-extra");
        assertThat(state.windowCount()).isEqualTo(1024);
        assertThat(appender.events).hasSize(1026);
        assertThat(appender.events.get(1024).getFormattedMessage()).isEqualTo(
            "last-0 suppressedCount=1 windowStartedAtEpochMs=1700000000000 windowEndedAtEpochMs=1700000000000");
        assertThat(appender.events.get(1025).getFormattedMessage()).isEqualTo("first-extra");

        state.flush();
        assertThat(state.windowCount()).isZero();
        assertThat(appender.events).hasSize(1026 + 1023);
        long key0Summaries = appender.events.stream()
            .filter(event -> event.getFormattedMessage().startsWith("last-0 suppressedCount=")).count();
        assertThat(key0Summaries).isEqualTo(1);
        int beforeSecondFlush = appender.events.size();
        state.flush();
        assertThat(appender.events).hasSize(beforeSecondFlush);
        detach(logger, appender);
    }

    @Test
    void flushHandsOffAtMost1024Summaries() {
        MutableClock clock = new MutableClock(1_700_000_000_000L);
        AtomicLong nanos = new AtomicLong(0L);
        LogThrottler.State state = new LogThrottler.State(clock, nanos::get);
        Logger logger = logbackLogger("test.log-throttler.flushmax", Level.INFO);
        CapturingAppender appender = attach(logger);
        for (int i = 0; i < 1024; i++) {
            state.warn(logger, "key-" + i, "first-" + i);
            state.warn(logger, "key-" + i, "last-" + i);
        }
        int before = appender.events.size();
        state.flush();
        assertThat(appender.events).hasSize(before + 1024);
        assertThat(state.windowCount()).isZero();
        detach(logger, appender);
    }

    @Test
    @Timeout(10)
    void concurrentSameKeyWritesSerializeAndFlushEmitsExactlyOnceWithTotalConserved() throws Exception {
        MutableClock clock = new MutableClock(1_700_000_000_000L);
        LogThrottler.State state = new LogThrottler.State(clock, () -> 0L);
        Logger logger = logbackLogger("test.log-throttler.concurrent", Level.INFO);
        CapturingAppender appender = attach(logger);
        int threads = 4;
        int perThread = 50;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        state.warn(logger, "same-key", "event");
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(5, TimeUnit.SECONDS);
            }
        }
        finally {
            pool.shutdownNow();
        }
        assertThat(appender.events).hasSize(1);
        state.flush();
        assertThat(appender.events).hasSize(2);
        assertThat(appender.events.get(1).getFormattedMessage()).isEqualTo(
            "event suppressedCount=199 windowStartedAtEpochMs=1700000000000 windowEndedAtEpochMs=1700000000000");
        assertThat(state.windowCount()).isZero();
        detach(logger, appender);
    }

    @Test
    @Timeout(15)
    void concurrentWritesAndFlushInterleaveExactlyOnceConserveCountAndFinalFlushDoesNotDuplicate() throws Exception {
        MutableClock clock = new MutableClock(1_700_000_000_000L);
        LogThrottler.State state = new LogThrottler.State(clock, () -> 0L);
        Logger logger = logbackLogger("test.log-throttler.race-flush", Level.INFO);
        CapturingAppender appender = attach(logger);
        int writers = 4;
        int perWriter = 100;
        int totalWrites = writers * perWriter;
        ExecutorService pool = Executors.newFixedThreadPool(writers + 2);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch writersDone = new CountDownLatch(writers);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int w = 0; w < writers; w++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < perWriter; i++) {
                        state.warn(logger, "race-flush-key", "event");
                    }
                    writersDone.countDown();
                    return null;
                }));
            }
            for (int f = 0; f < 2; f++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    while (writersDone.getCount() > 0L) {
                        state.flush();
                        Thread.yield();
                    }
                    state.flush();
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
        }
        finally {
            pool.shutdownNow();
        }
        state.flush();
        assertThat(state.windowCount()).isZero();
        int afterFinalFlush = appender.events.size();
        state.flush();
        assertThat(appender.events).as("repeated flush must not duplicate summaries").hasSize(afterFinalFlush);
        long firstEvents = appender.events.stream().filter(event -> !isSummary(event)).count();
        long summaryCount = appender.events.stream().mapToLong(LogThrottlerTest::summaryCount).sum();
        assertThat(firstEvents).isPositive();
        assertThat(firstEvents + summaryCount).as("every write is either a first event or counted suppression")
            .isEqualTo(totalWrites);
        assertThat(appender.events).hasSizeLessThanOrEqualTo(totalWrites);
        detach(logger, appender);
    }

    @Test
    @Timeout(15)
    void concurrentWritesAndCapacityEvictionInterleaveKeepMapBoundedAndConserveCount() throws Exception {
        MutableClock clock = new MutableClock(1_700_000_000_000L);
        LogThrottler.State state = new LogThrottler.State(clock, () -> 0L);
        Logger logger = logbackLogger("test.log-throttler.race-capacity", Level.INFO);
        CapturingAppender appender = attach(logger);
        int writers = 4;
        int perWriter = 350;
        int totalWrites = writers * perWriter * 2;
        AtomicInteger maxWindowCount = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int w = 0; w < writers; w++) {
                int writer = w;
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < perWriter; i++) {
                        String key = "race-cap-" + (writer * perWriter + i);
                        state.warn(logger, key, "first");
                        state.warn(logger, key, "last");
                        int windows = state.windowCount();
                        maxWindowCount.accumulateAndGet(windows, Math::max);
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
        }
        finally {
            pool.shutdownNow();
        }
        assertThat(maxWindowCount.get()).as("capacity pressure reaches and respects the 1024 bound")
            .isEqualTo(LogThrottler.MAX_WINDOWS);
        assertThat(state.windowCount()).isLessThanOrEqualTo(LogThrottler.MAX_WINDOWS);
        long summariesBeforeFinalFlush = appender.events.stream().filter(LogThrottlerTest::isSummary).count();
        assertThat(summariesBeforeFinalFlush).as("eviction must hand off suppressed windows").isPositive();
        state.flush();
        assertThat(state.windowCount()).isZero();
        int afterFinalFlush = appender.events.size();
        state.flush();
        assertThat(appender.events).as("repeated flush must not duplicate summaries").hasSize(afterFinalFlush);
        long firstEvents = appender.events.stream().filter(event -> !isSummary(event)).count();
        long summaryCount = appender.events.stream().mapToLong(LogThrottlerTest::summaryCount).sum();
        assertThat(firstEvents + summaryCount).as("every write is either a first event or counted suppression")
            .isEqualTo(totalWrites);
        assertThat(appender.events).hasSizeLessThanOrEqualTo(totalWrites);
        detach(logger, appender);
    }

    @Test
    @Timeout(15)
    void concurrentWritesAndFlushExpiredInterleaveEmitExactlyOnceAndConserveCount() throws Exception {
        MutableClock clock = new MutableClock(1_700_000_000_000L);
        AtomicLong nanos = new AtomicLong(0L);
        LogThrottler.State state = new LogThrottler.State(clock, nanos::get);
        Logger logger = logbackLogger("test.log-throttler.race-expiry", Level.INFO);
        CapturingAppender appender = attach(logger);
        int writers = 4;
        int perWriter = 100;
        int totalWrites = writers * perWriter;
        AtomicBoolean running = new AtomicBoolean(true);
        ExecutorService pool = Executors.newFixedThreadPool(writers + 1);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch writersDone = new CountDownLatch(writers);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int w = 0; w < writers; w++) {
                int writer = w;
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < perWriter; i++) {
                        state.warn(logger, "race-exp-" + ((writer * perWriter + i) % 32), "event");
                    }
                    writersDone.countDown();
                    return null;
                }));
            }
            futures.add(pool.submit(() -> {
                start.await();
                while (writersDone.getCount() > 0L) {
                    nanos.addAndGet(MINUTE_NANOS + TimeUnit.MILLISECONDS.toNanos(1L));
                    state.flushExpired();
                    Thread.yield();
                }
                return null;
            }));
            start.countDown();
            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
        }
        finally {
            running.set(false);
            pool.shutdownNow();
        }
        nanos.addAndGet(MINUTE_NANOS + TimeUnit.MILLISECONDS.toNanos(1L));
        state.flushExpired();
        state.flush();
        assertThat(state.windowCount()).isZero();
        int afterFinalFlush = appender.events.size();
        state.flush();
        assertThat(appender.events).as("repeated flush must not duplicate summaries").hasSize(afterFinalFlush);
        long firstEvents = appender.events.stream().filter(event -> !isSummary(event)).count();
        long summaryCount = appender.events.stream().mapToLong(LogThrottlerTest::summaryCount).sum();
        assertThat(summaryCount).as("at least one expiry handoff happened").isPositive();
        assertThat(firstEvents + summaryCount).as("every write is either a first event or counted suppression")
            .isEqualTo(totalWrites);
        assertThat(appender.events).hasSizeLessThanOrEqualTo(totalWrites);
        detach(logger, appender);
    }

    @Test
    void suppressedCountSaturatesAtLongMaxValueInsteadOfOverflowing() {
        MutableClock clock = new MutableClock(1_700_000_000_000L);
        AtomicLong nanos = new AtomicLong(0L);
        LogThrottler.State state = new LogThrottler.State(clock, nanos::get);
        Logger logger = logbackLogger("test.log-throttler.saturation", Level.INFO);
        CapturingAppender appender = attach(logger);
        state.warn(logger, "sat-key", "first");
        @SuppressWarnings("unchecked")
        Map<Object, Object> windows = (Map<Object, Object>) ReflectionTestUtils.getField(state, "windows");
        assertThat(windows).hasSize(1);
        Object window = windows.values().iterator().next();
        ReflectionTestUtils.setField(window, "suppressedCount", Long.MAX_VALUE - 1L);

        state.warn(logger, "sat-key", "last-a");
        state.warn(logger, "sat-key", "last-b");
        nanos.set(MINUTE_NANOS + TimeUnit.MILLISECONDS.toNanos(1L));
        state.flushExpired();

        assertThat(appender.events).hasSize(2);
        assertThat(appender.events.get(1).getFormattedMessage())
            .startsWith("last-b suppressedCount=9223372036854775807 windowStartedAtEpochMs=");
        detach(logger, appender);
    }

    @Test
    void reentrantLoggerRunsWithoutHoldingLockAndCrossThreadCallCompletes() {
        MutableClock clock = new MutableClock(1_700_000_000_000L);
        LogThrottler.State state = new LogThrottler.State(clock, () -> 0L);
        Logger logger = logbackLogger("test.log-throttler.reentrant", Level.INFO);
        Logger otherLogger = logbackLogger("test.log-throttler.reentrant-other", Level.INFO);
        CapturingAppender appender = new CapturingAppender();
        CapturingAppender otherAppender = attach(otherLogger);
        AtomicReference<Throwable> nestedFailure = new AtomicReference<>();
        AtomicInteger outerEvents = new AtomicInteger();
        appender.start();
        appender.onAppend = event -> {
            if (outerEvents.getAndIncrement() == 0) {
                Thread other = new Thread(() -> {
                    try {
                        state.warn(otherLogger, "other-thread-key", "from-other-thread");
                    }
                    catch (Throwable ex) {
                        nestedFailure.set(ex);
                    }
                });
                other.start();
                try {
                    other.join(1_000L);
                }
                catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
                if (other.isAlive()) {
                    nestedFailure.set(new IllegalStateException("other thread blocked on lock"));
                }
                state.warn(otherLogger, "reentrant-same-thread", "from-same-thread");
            }
        };
        logger.addAppender(appender);
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(3), () -> state.warn(logger, "outer-key", "outer"));
        }
        finally {
            logger.detachAppender(appender);
            appender.stop();
            detach(otherLogger, otherAppender);
        }
        assertThat(nestedFailure.get()).isNull();
        assertThat(appender.events).extracting(ILoggingEvent::getFormattedMessage)
            .containsExactly("outer");
        assertThat(otherAppender.events).extracting(ILoggingEvent::getFormattedMessage)
            .containsExactly("from-other-thread", "from-same-thread");
    }

    @Test
    void loggerFailureAlertsWithOriginalThrowableAndContinuesRemainingDeliveries() {
        MutableClock clock = new MutableClock(1_700_000_000_000L);
        AtomicLong nanos = new AtomicLong(0L);
        LogThrottler.State state = new LogThrottler.State(clock, nanos::get);
        org.slf4j.Logger failing = mock(org.slf4j.Logger.class);
        when(failing.getName()).thenReturn("failing-logger");
        when(failing.isWarnEnabled()).thenReturn(true);
        when(failing.isDebugEnabled()).thenReturn(false);
        AtomicInteger attempts = new AtomicInteger();
        List<RuntimeException> attemptsSeen = Collections.synchronizedList(new ArrayList<>());
        doAnswer(invocation -> {
            int attempt = attempts.incrementAndGet();
            if (attempt > 1) {
                RuntimeException failure = new RuntimeException("append failed " + attempt);
                attemptsSeen.add(failure);
                throw failure;
            }
            return null;
        }).when(failing).warn(anyString(), any(Object[].class));
        Logger safeLogger = (Logger) LogThrottlerFlusher.SAFE_LOG;
        CapturingAppender safeAppender = attach(safeLogger);
        RuntimeException originalFailure = new RuntimeException("first failure");
        try {
            state.warn(failing, "k", "first", originalFailure);
            clock.setMillis(1_700_000_000_100L);
            nanos.set(TimeUnit.MILLISECONDS.toNanos(100L));
            state.warn(failing, "k", "last");
            clock.setMillis(1_700_000_061_000L);
            nanos.set(MINUTE_NANOS + TimeUnit.MILLISECONDS.toNanos(1_500L));

            assertThatThrownBy(() -> state.warn(failing, "k", "new-first"))
                .isSameAs(attemptsSeen.get(0))
                .satisfies(ex -> assertThat(ex.getSuppressed()).containsExactly(attemptsSeen.get(1)));

            assertThat(safeAppender.events).hasSize(2);
            assertThat(safeAppender.events).allSatisfy(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).contains("key=k").contains("level=WARN");
                assertThat(event.getThrowableProxy()).isNotNull();
                assertThat(event.getThrowableProxy().getClassName()).isEqualTo(RuntimeException.class.getName());
                assertThat(event.getThrowableProxy().getMessage()).startsWith("append failed ");
            });
        }
        finally {
            detach(safeLogger, safeAppender);
        }
    }

    @Test
    void differentLoggersAndLevelsKeepIndependentWindowsAndEmptyWindowsEmitNothing() {
        MutableClock clock = new MutableClock(1_700_000_000_000L);
        LogThrottler.State state = new LogThrottler.State(clock, () -> 0L);
        Logger loggerA = logbackLogger("test.log-throttler.scope-a", Level.INFO);
        Logger loggerB = logbackLogger("test.log-throttler.scope-b", Level.INFO);
        CapturingAppender appender = new CapturingAppender();
        appender.start();
        loggerA.addAppender(appender);
        loggerB.addAppender(appender);
        try {
            state.warn(loggerA, "same", "a-warn-first");
            state.error(loggerA, "same", "a-error-first");
            state.warn(loggerB, "same", "b-warn-first");
            state.warn(loggerA, "same", "a-warn-last");
            state.warn(loggerA, "same", "a-warn-last-2");
            state.error(loggerA, "same", "a-error-last");
            state.warn(loggerB, "same", "b-warn-last");
            state.warn(loggerA, "no-suppression", "only-once");
            assertThat(state.windowCount()).isEqualTo(4);

            state.flush();
            assertThat(state.windowCount()).isZero();
            assertThat(appender.events).extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly(
                    "a-warn-first", "a-error-first", "b-warn-first", "only-once",
                    "a-warn-last-2 suppressedCount=2 windowStartedAtEpochMs=1700000000000 windowEndedAtEpochMs=1700000000000",
                    "a-error-last suppressedCount=1 windowStartedAtEpochMs=1700000000000 windowEndedAtEpochMs=1700000000000",
                    "b-warn-last suppressedCount=1 windowStartedAtEpochMs=1700000000000 windowEndedAtEpochMs=1700000000000");
        }
        finally {
            loggerA.detachAppender(appender);
            loggerB.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void periodicFlushExpiredOnlyEmitsExpiredWindowsExactlyOnce() {
        MutableClock clock = new MutableClock(1_700_000_000_000L);
        AtomicLong nanos = new AtomicLong(0L);
        LogThrottler.State state = new LogThrottler.State(clock, nanos::get);
        Logger logger = logbackLogger("test.log-throttler.expiry", Level.INFO);
        CapturingAppender appender = attach(logger);

        state.warn(logger, "k1", "k1-first");
        nanos.set(TimeUnit.MILLISECONDS.toNanos(1_000L));
        state.warn(logger, "k1", "k1-last");

        nanos.set(TimeUnit.SECONDS.toNanos(10L));
        state.warn(logger, "k2", "k2-first");
        nanos.set(TimeUnit.SECONDS.toNanos(11L));
        state.warn(logger, "k2", "k2-last");
        assertThat(appender.events).hasSize(2);

        nanos.set(TimeUnit.SECONDS.toNanos(61L));
        state.flushExpired();
        assertThat(appender.events).hasSize(3);
        assertThat(appender.events.get(2).getFormattedMessage()).startsWith("k1-last suppressedCount=1 ");
        assertThat(state.windowCount()).isEqualTo(1);

        state.flushExpired();
        assertThat(appender.events).hasSize(3);

        nanos.set(TimeUnit.SECONDS.toNanos(71L));
        state.flushExpired();
        assertThat(appender.events).hasSize(4);
        assertThat(appender.events.get(3).getFormattedMessage()).startsWith("k2-last suppressedCount=1 ");
        assertThat(state.windowCount()).isZero();
        detach(logger, appender);
    }

    private static boolean isSummary(ILoggingEvent event) {
        return event.getFormattedMessage().contains(" suppressedCount=");
    }

    private static long summaryCount(ILoggingEvent event) {
        String message = event.getFormattedMessage();
        int marker = message.indexOf(" suppressedCount=");
        if (marker < 0) {
            return 0L;
        }
        int start = marker + " suppressedCount=".length();
        int end = message.indexOf(' ', start);
        return Long.parseLong(end < 0 ? message.substring(start) : message.substring(start, end));
    }

    private static Logger logbackLogger(String name, Level level) {
        Logger logger = (Logger) LoggerFactory.getLogger(name);
        logger.setLevel(level);
        logger.setAdditive(false);
        return logger;
    }

    private static CapturingAppender attach(Logger logger) {
        CapturingAppender appender = new CapturingAppender();
        appender.start();
        logger.addAppender(appender);
        return appender;
    }

    private static void detach(Logger logger, CapturingAppender appender) {
        logger.detachAppender(appender);
        appender.stop();
    }

    private static final class CapturingAppender extends AppenderBase<ILoggingEvent> {

        private final List<ILoggingEvent> events = Collections.synchronizedList(new ArrayList<>());

        private volatile java.util.function.Consumer<ILoggingEvent> onAppend;

        @Override
        protected void append(ILoggingEvent event) {
            events.add(event);
            java.util.function.Consumer<ILoggingEvent> hook = onAppend;
            if (hook != null) {
                hook.accept(event);
            }
        }
    }

    private static final class MutableClock extends Clock {

        private long millis;

        private MutableClock(long millis) {
            this.millis = millis;
        }

        private void setMillis(long millis) {
            this.millis = millis;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(this.millis);
        }

        @Override
        public long millis() {
            return this.millis;
        }
    }
}
