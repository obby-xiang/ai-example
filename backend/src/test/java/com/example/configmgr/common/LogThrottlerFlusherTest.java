package com.example.configmgr.common;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class LogThrottlerFlusherTest {

    @Test
    void defaultFlusherOwnsSingleDaemonSchedulerWithRemoveOnCancelAndFiveSecondInterval() {
        LogThrottlerFlusher flusher = new LogThrottlerFlusher();
        try {
            assertThat(LogThrottlerFlusher.FLUSH_INTERVAL).isEqualTo(Duration.ofSeconds(5));
            assertThat(flusher.executor().getCorePoolSize()).isEqualTo(1);
            assertThat(flusher.executor().getRemoveOnCancelPolicy()).isTrue();
            assertThat((Object) flusher.future()).isNotNull();
            assertThat(flusher.future().isCancelled()).isFalse();
        }
        finally {
            flusher.close();
        }
        assertThat(flusher.future().isCancelled()).isTrue();
        assertThat(flusher.executor().isTerminated()).isTrue();
    }

    @Test
    void periodicTickFailureIsWarnedWithThrowableAndNextTickStillRuns() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch secondTick = new CountDownLatch(1);
        LogThrottler.State state = new LogThrottler.State(Clock.fixed(Instant.ofEpochMilli(1_700_000_000_000L),
            ZoneOffset.UTC), () -> 0L) {
            @Override
            void flushExpired() {
                if (calls.incrementAndGet() == 1) {
                    throw new IllegalStateException("tick boom");
                }
                secondTick.countDown();
                super.flushExpired();
            }
        };
        Logger safeLogger = (Logger) LogThrottlerFlusher.SAFE_LOG;
        CapturingAppender appender = attach(safeLogger);
        LogThrottlerFlusher flusher = new LogThrottlerFlusher(state, Duration.ofMillis(10), Duration.ofMillis(20));
        try {
            assertThat(secondTick.await(3, TimeUnit.SECONDS)).as("scheduled tick continues after failure").isTrue();
            assertThat(calls.get()).isGreaterThanOrEqualTo(2);
            assertThat(appender.events).anySatisfy(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).contains("periodic flush failed");
                assertThat(event.getThrowableProxy()).isNotNull();
                assertThat(event.getThrowableProxy().getClassName()).isEqualTo(IllegalStateException.class.getName());
                assertThat(event.getThrowableProxy().getMessage()).isEqualTo("tick boom");
            });
        }
        finally {
            flusher.close();
            detach(safeLogger, appender);
        }
    }

    @Test
    void tickFlushFailureAndSafeAlertFailureAreBothTrackedAndNextTickStillRuns() throws Exception {
        AtomicInteger flushCalls = new AtomicInteger();
        CountDownLatch secondTick = new CountDownLatch(1);
        LogThrottler.State state = new LogThrottler.State(
            Clock.fixed(Instant.ofEpochMilli(1_700_000_000_000L), ZoneOffset.UTC), () -> 0L) {
            @Override
            void flushExpired() {
                if (flushCalls.incrementAndGet() == 1) {
                    throw new IllegalStateException("tick boom");
                }
                secondTick.countDown();
                super.flushExpired();
            }
        };
        Logger safeLogger = (Logger) LogThrottlerFlusher.SAFE_LOG;
        ThrowingOnceAppender appender = new ThrowingOnceAppender("safe appender down");
        appender.start();
        safeLogger.addAppender(appender);
        LogThrottlerFlusher flusher = new LogThrottlerFlusher(state, Duration.ofMillis(10), Duration.ofMillis(20));
        try {
            assertThat(secondTick.await(2, TimeUnit.SECONDS))
                .as("next tick must continue after flush and safe alert both fail")
                .isTrue();
            assertThat(flushCalls.get()).isGreaterThanOrEqualTo(2);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (appender.events.isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(10L);
            }
            assertThat(appender.events).as("deferred report must preserve both failures").isNotEmpty();
            ILoggingEvent report = appender.events.get(0);
            assertThat(report.getLevel()).isEqualTo(Level.WARN);
            assertThat(report.getFormattedMessage()).contains("periodic flush failed");
            assertThat(report.getThrowableProxy()).isNotNull();
            assertThat(report.getThrowableProxy().getClassName())
                .isEqualTo(IllegalStateException.class.getName());
            assertThat(report.getThrowableProxy().getMessage()).isEqualTo("tick boom");
            assertThat(report.getThrowableProxy().getSuppressed()).anySatisfy(suppressed -> {
                assertThat(suppressed.getClassName()).isEqualTo(AssertionError.class.getName());
                assertThat(suppressed.getMessage()).isEqualTo("safe appender down");
            });
        }
        finally {
            flusher.close();
            safeLogger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void closeDuringUninterruptibleInFlightTickWaitsBoundedlyWarnsAndFlushesLast() throws Exception {
        UninterruptibleTickState state = new UninterruptibleTickState();
        Logger testLogger = (Logger) LoggerFactory.getLogger("test.log-throttler.flusher.inflight");
        testLogger.setLevel(Level.INFO);
        testLogger.setAdditive(false);
        Logger safeLogger = (Logger) LogThrottlerFlusher.SAFE_LOG;
        CapturingAppender appender = new CapturingAppender();
        appender.start();
        testLogger.addAppender(appender);
        safeLogger.addAppender(appender);
        LogThrottlerFlusher flusher = new LogThrottlerFlusher(state, Duration.ofMillis(10), Duration.ofMillis(50));
        AtomicReference<Throwable> closeFailure = new AtomicReference<>();
        long elapsedMillis;
        try {
            state.warn(testLogger, "k", "first");
            state.warn(testLogger, "k", "last");
            assertThat(state.tickStarted.await(2, TimeUnit.SECONDS)).as("scheduled tick is in flight").isTrue();
            Thread closer = new Thread(() -> {
                try {
                    flusher.close();
                }
                catch (Throwable ex) {
                    closeFailure.set(ex);
                }
            });
            long started = System.nanoTime();
            closer.start();
            closer.join(6_000L);
            elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertThat(closer.isAlive()).as("close returns within bounded wait").isFalse();
            assertThat(flusher.future().isCancelled()).isTrue();
            assertThat(closeFailure.get()).isNull();
            assertThat(elapsedMillis).as("bounded two-second shutdown wait").isBetween(1_500L, 4_500L);
            assertThat(state.interruptObserved.get()).as("shutdownNow interrupts in-flight tick").isTrue();
            assertThat(appender.events).anySatisfy(event -> {
                assertThat(event.getLoggerName()).isEqualTo(LogThrottlerFlusher.class.getName());
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).contains("did not terminate");
            });
            int warnIndex = indexOfLogger(appender.events, LogThrottlerFlusher.class.getName());
            int summaryIndex = indexOfMessageContaining(appender.events, "last suppressedCount=1");
            assertThat(warnIndex).isGreaterThanOrEqualTo(0);
            assertThat(summaryIndex).isGreaterThan(warnIndex);
        }
        finally {
            state.release.countDown();
            flusher.executor().awaitTermination(2, TimeUnit.SECONDS);
            testLogger.detachAppender(appender);
            safeLogger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void interruptedCloseRestoresInterruptFlagLogsWarningAndFlushes() throws Exception {
        LogThrottler.State state = new LogThrottler.State(Clock.fixed(Instant.ofEpochMilli(1_700_000_000_000L),
            ZoneOffset.UTC), () -> 0L);
        Logger testLogger = (Logger) LoggerFactory.getLogger("test.log-throttler.flusher.interrupted");
        testLogger.setLevel(Level.INFO);
        testLogger.setAdditive(false);
        Logger safeLogger = (Logger) LogThrottlerFlusher.SAFE_LOG;
        CapturingAppender appender = new CapturingAppender();
        appender.start();
        testLogger.addAppender(appender);
        safeLogger.addAppender(appender);
        LogThrottlerFlusher flusher = new LogThrottlerFlusher(state, Duration.ofHours(1), Duration.ofHours(1));
        CountDownLatch taskStarted = new CountDownLatch(1);
        CountDownLatch taskRelease = new CountDownLatch(1);
        CountDownLatch taskInterrupted = new CountDownLatch(1);
        Future<?> blocking = flusher.executor().submit(() -> {
            taskStarted.countDown();
            try {
                taskRelease.await();
            }
            catch (InterruptedException ex) {
                taskInterrupted.countDown();
                Thread.currentThread().interrupt();
            }
        });
        try {
            state.warn(testLogger, "k", "first");
            state.warn(testLogger, "k", "last");
            assertThat(taskStarted.await(2, TimeUnit.SECONDS)).isTrue();
            AtomicBoolean interruptAfterClose = new AtomicBoolean();
            AtomicReference<Throwable> closeFailure = new AtomicReference<>();
            CountDownLatch closeReturned = new CountDownLatch(1);
            Thread closer = new Thread(() -> {
                try {
                    flusher.close();
                }
                catch (Throwable ex) {
                    closeFailure.set(ex);
                }
                finally {
                    interruptAfterClose.set(Thread.currentThread().isInterrupted());
                    closeReturned.countDown();
                }
            });
            closer.start();
            Thread.sleep(150L);
            closer.interrupt();
            assertThat(closeReturned.await(3, TimeUnit.SECONDS)).as("interrupted close returns").isTrue();
            closer.join(1_000L);
            assertThat(closeFailure.get()).isNull();
            assertThat(interruptAfterClose.get()).as("Guava helper restores interrupt flag").isTrue();
            assertThat(taskInterrupted.await(1, TimeUnit.SECONDS)).as("shutdownNow interrupts task").isTrue();
            assertThat(appender.events).anySatisfy(event -> {
                assertThat(event.getLoggerName()).isEqualTo(LogThrottlerFlusher.class.getName());
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).contains("did not terminate");
            });
            assertThat(appender.events).anySatisfy(event -> {
                assertThat(event.getFormattedMessage()).startsWith("last suppressedCount=1 ");
            });
        }
        finally {
            taskRelease.countDown();
            blocking.cancel(true);
            flusher.executor().awaitTermination(2, TimeUnit.SECONDS);
            testLogger.detachAppender(appender);
            safeLogger.detachAppender(appender);
            appender.stop();
        }
    }

    private static int indexOfLogger(List<ILoggingEvent> events, String loggerName) {
        for (int i = 0; i < events.size(); i++) {
            if (loggerName.equals(events.get(i).getLoggerName())) {
                return i;
            }
        }
        return -1;
    }

    private static int indexOfMessageContaining(List<ILoggingEvent> events, String text) {
        for (int i = 0; i < events.size(); i++) {
            if (events.get(i).getFormattedMessage().contains(text)) {
                return i;
            }
        }
        return -1;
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

        @Override
        protected void append(ILoggingEvent event) {
            events.add(event);
        }
    }

    private static final class ThrowingOnceAppender extends AppenderBase<ILoggingEvent> {

        private final List<ILoggingEvent> events = Collections.synchronizedList(new ArrayList<>());

        private final String failureMessage;

        private final AtomicBoolean thrown = new AtomicBoolean();

        private ThrowingOnceAppender(String failureMessage) {
            this.failureMessage = failureMessage;
        }

        @Override
        protected void append(ILoggingEvent event) {
            if (this.thrown.compareAndSet(false, true)) {
                throw new AssertionError(this.failureMessage);
            }
            this.events.add(event);
        }
    }

    private static final class UninterruptibleTickState extends LogThrottler.State {

        private final CountDownLatch tickStarted = new CountDownLatch(1);

        private final CountDownLatch release = new CountDownLatch(1);

        private final AtomicBoolean interruptObserved = new AtomicBoolean();

        private UninterruptibleTickState() {
            super(Clock.fixed(Instant.ofEpochMilli(1_700_000_000_000L), ZoneOffset.UTC), () -> 0L);
        }

        @Override
        void flushExpired() {
            tickStarted.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
            while (release.getCount() > 0 && System.nanoTime() < deadline) {
                try {
                    release.await(20L, TimeUnit.MILLISECONDS);
                }
                catch (InterruptedException ex) {
                    interruptObserved.set(true);
                }
            }
        }
    }
}
