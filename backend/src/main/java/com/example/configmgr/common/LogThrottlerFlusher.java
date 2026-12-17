package com.example.configmgr.common;

import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 周期性补发日志节流窗口的末事件，并在关闭时取消调度、有界停机并最终刷新。
 */
@Component
public class LogThrottlerFlusher {

    static final Duration FLUSH_INTERVAL = Duration.ofSeconds(5);

    static final Logger SAFE_LOG = LoggerFactory.getLogger(LogThrottlerFlusher.class);

    private static final long SHUTDOWN_TIMEOUT_SECONDS = 2L;

    private static final int MAX_PENDING_SUPPRESSED = 4;

    private final LogThrottler.State state;

    private final ScheduledThreadPoolExecutor executor;

    private final ScheduledFuture<?> future;

    private final Logger safeLog;

    private final Object failureReportLock = new Object();

    private Throwable pendingTickFailure;

    private long pendingTickOverflow;

    @Autowired
    public LogThrottlerFlusher() {
        this(LogThrottler.STATE, FLUSH_INTERVAL, FLUSH_INTERVAL);
    }

    LogThrottlerFlusher(LogThrottler.State state, Duration initialDelay, Duration period) {
        this(state, initialDelay, period, SAFE_LOG);
    }

    LogThrottlerFlusher(LogThrottler.State state, Duration initialDelay, Duration period, Logger safeLog) {
        this.state = state;
        this.safeLog = safeLog;
        this.executor = new ScheduledThreadPoolExecutor(1,
                new ThreadFactoryBuilder().setDaemon(true).setNameFormat("log-throttler-flusher-%d").build());
        this.executor.setRemoveOnCancelPolicy(true);
        this.future = this.executor.scheduleWithFixedDelay(this::runTick, initialDelay.toMillis(), period.toMillis(),
                TimeUnit.MILLISECONDS);
    }

    ScheduledThreadPoolExecutor executor() {
        return this.executor;
    }

    ScheduledFuture<?> future() {
        return this.future;
    }

    @PreDestroy
    public void close() {
        this.future.cancel(false);
        try {
            boolean terminated = MoreExecutors.shutdownAndAwaitTermination(this.executor, SHUTDOWN_TIMEOUT_SECONDS,
                    TimeUnit.SECONDS);
            if (!terminated) {
                this.safeLog.warn("Log throttle flusher did not terminate within {} seconds; forced shutdown and flushing pending windows",
                        SHUTDOWN_TIMEOUT_SECONDS);
            }
        } finally {
            this.state.flush();
        }
    }

    void runTick() {
        reportPendingTickFailure();
        Throwable flushFailure = null;
        try {
            this.state.flushExpired();
        } catch (Throwable ex) {
            flushFailure = ex;
        }
        if (flushFailure != null) {
            reportTickFailure(flushFailure);
        }
    }

    private void reportTickFailure(Throwable failure) {
        try {
            this.safeLog.warn("Log throttle periodic flush failed; next tick continues", new Object[]{failure});
        } catch (Throwable alertFailure) {
            addSuppressedBounded(failure, alertFailure);
            stashPendingTickFailure(failure);
        }
    }

    private void reportPendingTickFailure() {
        Throwable failure;
        long overflow;
        synchronized (this.failureReportLock) {
            failure = this.pendingTickFailure;
            overflow = this.pendingTickOverflow;
        }
        if (failure == null) {
            return;
        }
        try {
            this.safeLog.warn("Log throttle periodic flush failed (deferred report; additionalFailures={})",
                    new Object[]{overflow, failure});
            synchronized (this.failureReportLock) {
                if (this.pendingTickFailure == failure) {
                    this.pendingTickFailure = null;
                    this.pendingTickOverflow = 0L;
                }
            }
        } catch (Throwable alertFailure) {
            synchronized (this.failureReportLock) {
                if (this.pendingTickFailure == failure) {
                    if (!addSuppressedBounded(failure, alertFailure)) {
                        incrementOverflow();
                    }
                }
            }
        }
    }

    private void stashPendingTickFailure(Throwable failure) {
        synchronized (this.failureReportLock) {
            if (this.pendingTickFailure == null) {
                this.pendingTickFailure = failure;
                this.pendingTickOverflow = 0L;
                return;
            }
            if (this.pendingTickFailure != failure && !addSuppressedBounded(this.pendingTickFailure, failure)) {
                incrementOverflow();
            }
        }
    }

    private void incrementOverflow() {
        if (this.pendingTickOverflow < Long.MAX_VALUE) {
            this.pendingTickOverflow++;
        }
    }

    private static boolean addSuppressedBounded(Throwable target, Throwable extra) {
        if (target == extra) {
            return false;
        }
        Throwable[] suppressed = target.getSuppressed();
        for (Throwable existing : suppressed) {
            if (existing == extra) {
                return false;
            }
        }
        if (suppressed.length >= MAX_PENDING_SUPPRESSED) {
            return false;
        }
        target.addSuppressed(extra);
        return true;
    }

    static void warnOutputFailure(String key, String levelName, Throwable failure) {
        try {
            SAFE_LOG.warn("Log throttle output failed key={} level={} (remaining deliveries continue)", key, levelName,
                    failure);
        } catch (Throwable safeFailure) {
            if (safeFailure != failure) {
                failure.addSuppressed(safeFailure);
            }
        }
    }
}
