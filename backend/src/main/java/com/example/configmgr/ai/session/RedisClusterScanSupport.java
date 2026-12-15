package com.example.configmgr.ai.session;

import com.example.configmgr.common.AiStateUnavailableException;
import org.apache.commons.collections4.CollectionUtils;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 通用有界 SCAN：通过 {@link StringRedisTemplate#scan(ScanOptions)} 这一统一抽象执行扫描，
 * 不按连接类型或节点拓扑选择实现，也不做单机降级；standalone 与 Cluster 共享同一结果、
 * 错误和预算语义。
 *
 * <p>每次调用同时受三项固定预算约束：全局唯一结果键数、{@code hasNext()} 游标推进次数、
 * 包含空页遍历在内的总工作时间。{@code ScanOptions.count()} 只是 Redis 单页提示，不能代替这些上限。
 */
public final class RedisClusterScanSupport {

    private RedisClusterScanSupport() {
    }

    /**
     * 扫描匹配 {@code options.pattern()} 的键并全局去重。
     *
     * @throws AiStateUnavailableException 扫描或游标关闭失败、游标为空，或任一预算超限
     */
    public static List<String> scan(StringRedisTemplate template, ScanOptions options, ScanBudget budget) {
        Objects.requireNonNull(budget, "budget");
        if (template == null) {
            throw new AiStateUnavailableException("SCAN failed: StringRedisTemplate is not configured", null);
        }
        ScanWork work = new ScanWork(budget);
        Set<String> keys = new LinkedHashSet<>();
        try {
            Cursor<String> cursor = template.scan(options);
            if (cursor == null) {
                work.checkDeadline();
                throw new AiStateUnavailableException("SCAN failed: cursor is null", null);
            }
            try (cursor) {
                drain(cursor, keys, budget, work);
            }
            work.checkDeadline();
            return List.copyOf(keys);
        } catch (AiStateUnavailableException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("SCAN failed", ex);
        }
    }

    private static void drain(Cursor<String> cursor, Set<String> keys, ScanBudget budget, ScanWork work) {
        while (true) {
            work.checkDeadline();
            boolean hasNext = cursor.hasNext();
            work.noteCursorAdvance();
            if (!hasNext) {
                return;
            }
            String key = cursor.next();
            if (key != null) {
                keys.add(key);
            }
            if (CollectionUtils.size(keys) > budget.maxKeys()) {
                throw new AiStateUnavailableException("SCAN result limit exceeded: " + budget.maxKeys(), null);
            }
        }
    }

    /**
     * 单次扫描的三重硬预算；所有维度都必须为正，不提供无界形态。
     */
    public record ScanBudget(int maxKeys, int maxCursorAdvances, long maxWorkNanos) {

        public ScanBudget {
            if (maxKeys <= 0 || maxCursorAdvances <= 0 || maxWorkNanos <= 0L) {
                throw new IllegalArgumentException("SCAN budgets must be positive");
            }
        }

        public static ScanBudget of(int maxKeys, int maxCursorAdvances, Duration maxWork) {
            Objects.requireNonNull(maxWork, "maxWork");
            if (maxWork.isZero() || maxWork.isNegative()) {
                throw new IllegalArgumentException("maxWork must be positive");
            }
            return new ScanBudget(maxKeys, maxCursorAdvances, maxWork.toNanos());
        }

    }

    private static final class ScanWork {

        private final ScanBudget budget;

        private final long startedAtNanos;

        private int cursorAdvances;

        private ScanWork(ScanBudget budget) {
            this.budget = budget;
            this.startedAtNanos = System.nanoTime();
        }

        private void noteCursorAdvance() {
            this.cursorAdvances++;
            if (this.cursorAdvances > this.budget.maxCursorAdvances()) {
                throw new AiStateUnavailableException("SCAN cursor advance limit exceeded: "
                        + this.budget.maxCursorAdvances(), null);
            }
            checkDeadline();
        }

        private void checkDeadline() {
            if (System.nanoTime() - this.startedAtNanos > this.budget.maxWorkNanos()) {
                throw new AiStateUnavailableException("SCAN work budget exceeded: " + this.budget.maxWorkNanos()
                        + "ns", null);
            }
        }

    }

}
