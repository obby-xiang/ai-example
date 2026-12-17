package com.example.configmgr.common;

import com.google.common.base.Stopwatch;
import com.google.common.base.Ticker;
import com.google.common.util.concurrent.RateLimiter;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.event.Level;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LogRateLimitsTest {

    @Test
    void disabledLevelReturnsFalseWithoutClockOrState() {
        FakeTicker ticker = new FakeTicker();
        LogRateLimits.State state = newState(ticker);
        Logger logger = mock(Logger.class);
        when(logger.getName()).thenReturn("test.disabled");
        when(logger.isWarnEnabled()).thenReturn(false);

        assertThat(state.shouldLog(logger, Level.WARN, "key")).isFalse();
        assertThat(state.size()).isZero();
        assertThat(ticker.reads()).isZero();
        verify(logger, never()).isDebugEnabled();
    }

    @Test
    void debugEffectiveLevelEmitsEveryEventWithoutClockOrState() {
        FakeTicker ticker = new FakeTicker();
        LogRateLimits.State state = newState(ticker);
        Logger logger = mock(Logger.class);
        when(logger.getName()).thenReturn("test.debug");
        when(logger.isWarnEnabled()).thenReturn(true);
        when(logger.isDebugEnabled()).thenReturn(true);

        for (int i = 0; i < 10; i++) {
            assertThat(state.shouldLog(logger, Level.WARN, "key")).isTrue();
        }
        assertThat(state.size()).isZero();
        assertThat(ticker.reads()).isZero();
    }

    @Test
    void firstAllowedThenSuppressedAt59999msAndAllowedAt60s() {
        FakeTicker ticker = new FakeTicker();
        LogRateLimits.State state = newState(ticker);
        Logger logger = enabledLogger("test.window");

        assertThat(state.shouldLog(logger, Level.WARN, "key")).isTrue();
        ticker.advance(Duration.ofMillis(59_999L));
        assertThat(state.shouldLog(logger, Level.WARN, "key")).isFalse();
        ticker.advance(Duration.ofMillis(1L));
        assertThat(state.shouldLog(logger, Level.WARN, "key")).isTrue();
    }

    @Test
    void loggerLevelAndKeyAreIsolated() {
        FakeTicker ticker = new FakeTicker();
        LogRateLimits.State state = newState(ticker);
        Logger first = enabledLogger("test.first");
        Logger second = enabledLogger("test.second");

        assertThat(state.shouldLog(first, Level.WARN, "key")).isTrue();
        assertThat(state.shouldLog(first, Level.WARN, "other")).isTrue();
        assertThat(state.shouldLog(second, Level.WARN, "key")).isTrue();
        assertThat(state.shouldLog(first, Level.ERROR, "key")).isTrue();
        assertThat(state.shouldLog(first, Level.WARN, "key")).isFalse();
        assertThat(state.size()).isEqualTo(4);
    }

    @Test
    void cacheExpiresAfterTenMinutesOfAccess() {
        FakeTicker ticker = new FakeTicker();
        LogRateLimits.State state = newState(ticker);
        Logger logger = enabledLogger("test.expire");

        assertThat(state.shouldLog(logger, Level.WARN, "key")).isTrue();
        ticker.advance(Duration.ofMinutes(9));
        assertThat(state.shouldLog(logger, Level.WARN, "key")).isTrue();
        ticker.advance(Duration.ofMinutes(9));
        assertThat(state.size()).isEqualTo(1);
        ticker.advance(Duration.ofMinutes(1).plusMillis(1));
        assertThat(state.size()).isZero();
    }

    @Test
    void cacheCapacityIs256AndEvictsOldestKey() {
        FakeTicker ticker = new FakeTicker();
        LogRateLimits.State state = newState(ticker);
        Logger logger = enabledLogger("test.capacity");

        for (int i = 0; i < 300; i++) {
            assertThat(state.shouldLog(logger, Level.WARN, "key-" + i)).isTrue();
        }
        assertThat(state.size()).isLessThanOrEqualTo(256);
        assertThat(state.shouldLog(logger, Level.WARN, "key-299")).isFalse();
    }

    @Test
    void clearRemovesAllState() {
        FakeTicker ticker = new FakeTicker();
        LogRateLimits.State state = newState(ticker);
        Logger logger = enabledLogger("test.clear");

        assertThat(state.shouldLog(logger, Level.WARN, "key")).isTrue();
        assertThat(state.size()).isEqualTo(1);
        state.clear();
        assertThat(state.size()).isZero();
        assertThat(state.shouldLog(logger, Level.WARN, "key")).isTrue();
    }

    @Test
    void judgingLogsCreatesNoThreads() {
        FakeTicker ticker = new FakeTicker();
        LogRateLimits.State state = newState(ticker);
        Logger logger = enabledLogger("test.threads");
        Set<Long> before = threadIds();

        for (int i = 0; i < 100; i++) {
            state.shouldLog(logger, Level.WARN, "key-" + i);
        }

        assertThat(threadIds()).isEqualTo(before);
    }

    private static LogRateLimits.State newState(FakeTicker ticker) {
        return new LogRateLimits.State(tickerLimiter(ticker), ticker);
    }

    private static Supplier<RateLimiter> tickerLimiter(Ticker ticker) {
        return () -> {
            Class<?> stopwatchType;
            try {
                stopwatchType = Class.forName("com.google.common.util.concurrent.RateLimiter$SleepingStopwatch");
            } catch (ClassNotFoundException ex) {
                throw new IllegalStateException(ex);
            }
            Object sleeping = ReflectionTestUtils.invokeMethod(stopwatchType, "createFromSystemTimer");
            ReflectionTestUtils.setField(sleeping, "stopwatch", Stopwatch.createStarted(ticker));
            return ReflectionTestUtils.invokeMethod(RateLimiter.class, "create", 1.0d / 60.0d, sleeping);
        };
    }

    private static Logger enabledLogger(String name) {
        Logger logger = mock(Logger.class);
        when(logger.getName()).thenReturn(name);
        when(logger.isWarnEnabled()).thenReturn(true);
        when(logger.isErrorEnabled()).thenReturn(true);
        when(logger.isDebugEnabled()).thenReturn(false);
        return logger;
    }

    private static Set<Long> threadIds() {
        return Thread.getAllStackTraces().keySet().stream().map(Thread::threadId).collect(Collectors.toSet());
    }

    private static final class FakeTicker extends Ticker {

        private final AtomicLong nanos = new AtomicLong();

        private final AtomicInteger reads = new AtomicInteger();

        @Override
        public long read() {
            this.reads.incrementAndGet();
            return this.nanos.get();
        }

        void advance(Duration duration) {
            this.nanos.addAndGet(duration.toNanos());
        }

        int reads() {
            return this.reads.get();
        }
    }
}
