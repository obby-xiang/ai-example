package com.example.configmgr.common;

import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

public final class LogThrottler {

    static final long WINDOW_NANOS = Duration.ofMinutes(1).toNanos();

    static final int MAX_WINDOWS = 1024;

    private static final String SUMMARY_MESSAGE_SUFFIX =
            " suppressedCount={} windowStartedAtEpochMs={} windowEndedAtEpochMs={}";

    static final State STATE = new State(Clock.systemUTC(), System::nanoTime);

    private LogThrottler() {
    }

    public static void info(Logger logger, String key, String message, Object... args) {
        STATE.info(logger, key, message, args);
    }

    public static void warn(Logger logger, String key, String message, Object... args) {
        STATE.warn(logger, key, message, args);
    }

    public static void error(Logger logger, String key, String message, Object... args) {
        STATE.error(logger, key, message, args);
    }

    public static void flush() {
        STATE.flush();
    }

    static class State {

        private final Clock clock;

        private final LongSupplier monotonicNanos;

        private final ReentrantLock lock = new ReentrantLock();

        private final LinkedHashMap<WindowKey, Window> windows = new LinkedHashMap<>(16, 0.75f, true);

        State(Clock clock, LongSupplier monotonicNanos) {
            this.clock = clock;
            this.monotonicNanos = monotonicNanos;
        }

        void info(Logger logger, String key, String message, Object... args) {
            write(logger, Level.INFO, key, message, args);
        }

        void warn(Logger logger, String key, String message, Object... args) {
            write(logger, Level.WARN, key, message, args);
        }

        void error(Logger logger, String key, String message, Object... args) {
            write(logger, Level.ERROR, key, message, args);
        }

        void flush() {
            List<PendingOutput> pending = new ArrayList<>();
            this.lock.lock();
            try {
                Iterator<Map.Entry<WindowKey, Window>> iterator = this.windows.entrySet().iterator();
                while (iterator.hasNext()) {
                    Map.Entry<WindowKey, Window> entry = iterator.next();
                    iterator.remove();
                    addSummary(pending, entry.getKey(), entry.getValue());
                }
            } finally {
                this.lock.unlock();
            }
            drain(pending);
        }

        void flushExpired() {
            long nowNanos = this.monotonicNanos.getAsLong();
            List<PendingOutput> pending = new ArrayList<>();
            this.lock.lock();
            try {
                Iterator<Map.Entry<WindowKey, Window>> iterator = this.windows.entrySet().iterator();
                while (iterator.hasNext()) {
                    Map.Entry<WindowKey, Window> entry = iterator.next();
                    if (nowNanos - entry.getValue().startedAtNanos >= WINDOW_NANOS) {
                        iterator.remove();
                        addSummary(pending, entry.getKey(), entry.getValue());
                    }
                }
            } finally {
                this.lock.unlock();
            }
            drain(pending);
        }

        int windowCount() {
            this.lock.lock();
            try {
                return this.windows.size();
            } finally {
                this.lock.unlock();
            }
        }

        private void write(Logger logger, Level level, String key, String message, Object[] args) {
            if (!isEnabled(logger, level)) {
                return;
            }
            if (logger.isDebugEnabled()) {
                emit(new PendingOutput(logger, level, key, message, args));
                return;
            }
            long nowNanos = this.monotonicNanos.getAsLong();
            long nowMillis = this.clock.millis();
            WindowKey windowKey = new WindowKey(logger.getName(), level, key);
            List<PendingOutput> pending = new ArrayList<>();
            this.lock.lock();
            try {
                Window current = this.windows.get(windowKey);
                if (current != null && nowNanos - current.startedAtNanos >= WINDOW_NANOS) {
                    this.windows.remove(windowKey);
                    addSummary(pending, windowKey, current);
                    current = null;
                }
                if (current == null) {
                    if (!this.windows.containsKey(windowKey) && this.windows.size() >= MAX_WINDOWS) {
                        Iterator<Map.Entry<WindowKey, Window>> iterator = this.windows.entrySet().iterator();
                        if (iterator.hasNext()) {
                            Map.Entry<WindowKey, Window> eldest = iterator.next();
                            iterator.remove();
                            addSummary(pending, eldest.getKey(), eldest.getValue());
                        }
                    }
                    this.windows.put(windowKey, new Window(nowNanos, nowMillis, logger));
                    pending.add(new PendingOutput(logger, level, key, message, copyArgs(args)));
                } else {
                    current.suppress(message, copyArgs(args), nowMillis);
                }
            } finally {
                this.lock.unlock();
            }
            drain(pending);
        }

        private void addSummary(List<PendingOutput> pending, WindowKey key, Window window) {
            if (window.suppressedCount == 0L) {
                return;
            }
            String message = StringUtils.join(new Object[]{window.lastMessage, SUMMARY_MESSAGE_SUFFIX}, "");
            Object[] args = withMetadata(window.lastArgs, window.suppressedCount, window.startedAtEpochMs,
                    window.lastSuppressedAtEpochMs);
            pending.add(new PendingOutput(window.logger, key.level, key.key, message, args));
        }

        private void drain(List<PendingOutput> pending) {
            Throwable firstFailure = null;
            for (PendingOutput output : pending) {
                try {
                    emit(output);
                } catch (Throwable failure) {
                    reportOutputFailure(output, failure);
                    if (firstFailure == null) {
                        firstFailure = failure;
                    } else if (firstFailure != failure) {
                        firstFailure.addSuppressed(failure);
                    }
                }
            }
            if (firstFailure != null) {
                if (firstFailure instanceof RuntimeException runtime) {
                    throw runtime;
                }
                if (firstFailure instanceof Error error) {
                    throw error;
                }
                throw new IllegalStateException("Log output failed", firstFailure);
            }
        }

        private void reportOutputFailure(PendingOutput output, Throwable failure) {
            LogThrottlerFlusher.warnOutputFailure(output.key, output.level.name(), failure);
        }

        private static boolean isEnabled(Logger logger, Level level) {
            return switch (level) {
                case INFO -> logger.isInfoEnabled();
                case WARN -> logger.isWarnEnabled();
                case ERROR -> logger.isErrorEnabled();
            };
        }

        private static void emit(PendingOutput output) {
            switch (output.level) {
                case INFO -> output.logger.info(output.message, output.args);
                case WARN -> output.logger.warn(output.message, output.args);
                case ERROR -> output.logger.error(output.message, output.args);
            }
        }

        private static Object[] copyArgs(Object[] args) {
            return args == null ? null : args.clone();
        }

        private static Object[] withMetadata(Object[] args, long suppressedCount, long startedAtEpochMs,
                                             long endedAtEpochMs) {
            int length = ArrayUtils.getLength(args);
            Object[] result = new Object[length + 3];
            boolean hasThrowable = length > 0 && args[length - 1] instanceof Throwable;
            int originalCount = hasThrowable ? length - 1 : length;
            if (originalCount > 0) {
                System.arraycopy(args, 0, result, 0, originalCount);
            }
            result[originalCount] = suppressedCount;
            result[originalCount + 1] = startedAtEpochMs;
            result[originalCount + 2] = endedAtEpochMs;
            if (hasThrowable) {
                result[length + 2] = args[length - 1];
            }
            return result;
        }
    }

    private enum Level {
        INFO, WARN, ERROR
    }

    private record WindowKey(String loggerName, Level level, String key) {
    }

    private record PendingOutput(Logger logger, Level level, String key, String message, Object[] args) {
    }

    private static final class Window {

        private final long startedAtNanos;

        private final long startedAtEpochMs;

        private final Logger logger;

        private long suppressedCount;

        private long lastSuppressedAtEpochMs;

        private String lastMessage;

        private Object[] lastArgs;

        private Window(long startedAtNanos, long startedAtEpochMs, Logger logger) {
            this.startedAtNanos = startedAtNanos;
            this.startedAtEpochMs = startedAtEpochMs;
            this.logger = logger;
            this.lastSuppressedAtEpochMs = startedAtEpochMs;
        }

        private void suppress(String message, Object[] args, long nowMillis) {
            if (this.suppressedCount < Long.MAX_VALUE) {
                this.suppressedCount++;
            }
            this.lastSuppressedAtEpochMs = nowMillis;
            this.lastMessage = message;
            this.lastArgs = args;
        }
    }
}
