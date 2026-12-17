package com.example.configmgr.common;

import com.google.common.base.Ticker;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.util.concurrent.RateLimiter;
import org.slf4j.Logger;
import org.slf4j.event.Level;

import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 统一的高频日志放行判断：每个 (loggerName, level, key) 每分钟最多放行一次。
 * 只判断、不输出、不保存异常或消息、不补发、不启动线程。
 */
public final class LogRateLimits {

    private static final double PERMITS_PER_SECOND = 1.0d / 60.0d;

    private static final int MAX_ENTRIES = 256;

    private static final long EXPIRE_AFTER_ACCESS_MINUTES = 10L;

    static final State STATE = new State(() -> RateLimiter.create(PERMITS_PER_SECOND), Ticker.systemTicker());

    private LogRateLimits() {
    }

    public static boolean shouldLog(Logger logger, Level level, String key) {
        return STATE.shouldLog(logger, level, key);
    }

    /**
     * 仅供测试清理限流状态。
     */
    public static void clear() {
        STATE.clear();
    }

    static final class State {

        private final Supplier<RateLimiter> limiterFactory;

        private final Ticker ticker;

        private final Cache<Key, RateLimiter> limiters;

        State(Supplier<RateLimiter> limiterFactory, Ticker ticker) {
            this.limiterFactory = limiterFactory;
            this.ticker = ticker;
            this.limiters = CacheBuilder.newBuilder()
                    .maximumSize(MAX_ENTRIES)
                    .expireAfterAccess(EXPIRE_AFTER_ACCESS_MINUTES, TimeUnit.MINUTES)
                    .ticker(ticker)
                    .build();
        }

        boolean shouldLog(Logger logger, Level level, String key) {
            if (logger == null || level == null || !isEnabled(logger, level)) {
                return false;
            }
            if (level == Level.DEBUG || level == Level.TRACE || logger.isDebugEnabled()) {
                return true;
            }
            Key cacheKey = new Key(logger.getName(), level, key);
            RateLimiter limiter = this.limiters.asMap().computeIfAbsent(cacheKey,
                    ignored -> this.limiterFactory.get());
            return limiter.tryAcquire();
        }

        void clear() {
            this.limiters.invalidateAll();
        }

        int size() {
            if (this.limiters.asMap().isEmpty()) {
                return 0;
            }
            this.limiters.cleanUp();
            return Math.toIntExact(this.limiters.size());
        }

        private static boolean isEnabled(Logger logger, Level level) {
            return switch (level) {
                case TRACE -> logger.isTraceEnabled();
                case DEBUG -> logger.isDebugEnabled();
                case INFO -> logger.isInfoEnabled();
                case WARN -> logger.isWarnEnabled();
                case ERROR -> logger.isErrorEnabled();
            };
        }

        private record Key(String loggerName, Level level, String key) {
        }
    }
}
