package com.example.configmgr.ai.session;

import com.example.configmgr.common.AiStateUnavailableException;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.ScanArgs;
import io.lettuce.core.ScanCursor;
import io.lettuce.core.ValueScanCursor;
import io.lettuce.core.cluster.api.async.RedisClusterAsyncCommands;
import org.apache.commons.lang3.StringUtils;
import org.springframework.data.redis.connection.RedisClusterConnection;
import org.springframework.data.redis.connection.RedisClusterNode;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Cluster 安全的通用有界 SCAN：standalone 单连接，Cluster 逐 master；任何失败都不返回部分结果。
 *
 * <p>每次调用同时受三项固定预算约束：全局唯一结果键数、{@code hasNext()} 游标推进次数、
 * 包含空页遍历在内的总工作时间。{@code ScanOptions.count()} 只是 Redis 单页提示，不能代替这些上限。
 */
public final class RedisClusterScanSupport {

    private static final int DEFAULT_MAX_KEYS = 1024;

    private static final int DEFAULT_MAX_CURSOR_ADVANCES = 4096;

    private static final Duration DEFAULT_MAX_WORK = Duration.ofSeconds(2);

    private RedisClusterScanSupport() {
    }

    /**
     * 以有界缺省预算扫描：非正 {@code maxKeys} 使用有界缺省，不表示无界。
     */
    public static List<String> scan(StringRedisTemplate template, ScanOptions options, int maxKeys) {
        return scan(template, options, ScanBudget.of(maxKeys > 0 ? maxKeys : DEFAULT_MAX_KEYS,
                DEFAULT_MAX_CURSOR_ADVANCES, DEFAULT_MAX_WORK));
    }

    /**
     * 扫描匹配 {@code options.pattern()} 的键并全局去重。
     *
     * @throws AiStateUnavailableException 连接、拓扑、任一 master、游标关闭失败，或任一预算超限
     */
    public static List<String> scan(StringRedisTemplate template, ScanOptions options, ScanBudget budget) {
        Objects.requireNonNull(budget, "budget");
        if (template == null) {
            throw new AiStateUnavailableException("SCAN failed: StringRedisTemplate is not configured", null);
        }
        ScanWork work = new ScanWork(budget);
        RedisConnectionFactory factory;
        try {
            factory = template.getConnectionFactory();
            work.checkDeadline();
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("SCAN failed: unable to obtain Redis connection factory", ex);
        }
        if (factory == null) {
            throw new AiStateUnavailableException("SCAN failed: Redis connection factory is not configured", null);
        }
        try (RedisConnection connection = factory.getConnection()) {
            work.checkDeadline();
            if (connection instanceof RedisClusterConnection cluster) {
                return scanCluster(cluster, options, budget, work);
            }
            return scanSingle(connection, options, budget, work);
        } catch (AiStateUnavailableException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("SCAN failed (connection/node unavailable)", ex);
        }
    }

    /**
     * 按 key 路由扫描单个 SET；standalone 与 Redis Cluster 走同一套单键 SSCAN。
     *
     * <p>每次真实 Redis 请求（含首次页与空页）计一次游标预算并检查截止时间；单页等待不超过剩余
     * 工作时间；跨页按非 blank 唯一成员去重。超限、非法页或游标、读取/超时/连接异常均失败关闭，
     * 不返回部分结果。连接由 {@code StringRedisTemplate.execute} 管理并释放。
     *
     * @throws AiStateUnavailableException 任意读取失败、非法页/游标或预算超限
     */
    public static List<String> scanSet(StringRedisTemplate template, String key, ScanOptions options,
                                       ScanBudget budget) {
        if (template == null) {
            throw new AiStateUnavailableException("SET SCAN failed: StringRedisTemplate is not configured", null);
        }
        if (StringUtils.isBlank(key)) {
            throw new AiStateUnavailableException("SET SCAN failed: key is blank", null);
        }
        if (options == null) {
            throw new AiStateUnavailableException("SET SCAN failed: ScanOptions is not configured", null);
        }
        if (budget == null) {
            throw new AiStateUnavailableException("SET SCAN failed: ScanBudget is not configured", null);
        }
        ScanWork work = new ScanWork(budget);
        ScanArgs scanArgs = setScanArgs(options);
        try {
            List<String> members = template.execute((RedisCallback<List<String>>) connection ->
                    scanSetPages(connection, key, scanArgs, budget, work));
            if (members == null) {
                throw new AiStateUnavailableException("SET SCAN failed: missing result", null);
            }
            return members;
        } catch (AiStateUnavailableException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("SET SCAN failed (connection/read unavailable)", ex);
        }
    }

    private static List<String> scanSetPages(RedisConnection connection, String key, ScanArgs scanArgs,
                                             ScanBudget budget, ScanWork work) {
        RedisClusterAsyncCommands<byte[], byte[]> commands = setScanCommands(connection);
        byte[] rawKey = key.getBytes(StandardCharsets.UTF_8);
        Set<String> members = new LinkedHashSet<>();
        String cursor = "0";
        while (true) {
            work.noteCursorAdvance();
            ValueScanCursor<byte[]> page = awaitSetPage(commands.sscan(rawKey, ScanCursor.of(cursor), scanArgs),
                    work);
            mergeSetPage(page, members, budget);
            work.checkDeadline();
            if ("0".equals(page.getCursor())) {
                return List.copyOf(members);
            }
            cursor = page.getCursor();
        }
    }

    private static ValueScanCursor<byte[]> awaitSetPage(RedisFuture<ValueScanCursor<byte[]>> future,
                                                        ScanWork work) {
        if (future == null) {
            throw new AiStateUnavailableException("SET SCAN failed: Redis future is null", null);
        }
        CompletableFuture<ValueScanCursor<byte[]>> completable = future.toCompletableFuture();
        if (completable == null) {
            throw new AiStateUnavailableException("SET SCAN failed: Redis future is not awaitable", null);
        }
        long remainingNanos = work.remainingNanos();
        if (remainingNanos <= 0L) {
            cancelSetPage(future, completable);
            throw new AiStateUnavailableException("SET SCAN work budget exceeded waiting for page", null);
        }
        try {
            return validateSetPage(completable.get(remainingNanos, TimeUnit.NANOSECONDS));
        } catch (TimeoutException ex) {
            cancelSetPage(future, completable);
            throw new AiStateUnavailableException("SET SCAN timed out waiting for page", ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            cancelSetPage(future, completable);
            throw new AiStateUnavailableException("SET SCAN interrupted waiting for page", ex);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            if (cause instanceof AiStateUnavailableException unavailable) {
                throw unavailable;
            }
            throw new AiStateUnavailableException("SET SCAN read failed", cause);
        }
    }

    private static void cancelSetPage(RedisFuture<?> future, CompletableFuture<?> completable) {
        future.cancel(true);
        completable.cancel(true);
    }

    private static ValueScanCursor<byte[]> validateSetPage(Object raw) {
        if (!(raw instanceof ValueScanCursor<?> cursor)) {
            throw new AiStateUnavailableException("SET SCAN failed: unexpected page type", null);
        }
        @SuppressWarnings("unchecked")
        ValueScanCursor<byte[]> page = (ValueScanCursor<byte[]>) cursor;
        if (page.getValues() == null) {
            throw new AiStateUnavailableException("SET SCAN failed: page values are null", null);
        }
        if (!isValidSetCursor(page.getCursor())) {
            throw new AiStateUnavailableException("SET SCAN failed: invalid next cursor",
                    new NumberFormatException("cursor is not a valid unsigned decimal string"));
        }
        return page;
    }

    private static void mergeSetPage(ValueScanCursor<byte[]> page, Set<String> members, ScanBudget budget) {
        for (Object value : page.getValues()) {
            if (!(value instanceof byte[] raw)) {
                throw new AiStateUnavailableException("SET SCAN failed: member is not bytes", null);
            }
            String member = new String(raw, StandardCharsets.UTF_8);
            if (StringUtils.isBlank(member)) {
                continue;
            }
            members.add(member);
            if (members.size() > budget.maxKeys()) {
                throw new AiStateUnavailableException("SET SCAN result limit exceeded: " + budget.maxKeys(), null);
            }
        }
    }

    private static boolean isValidSetCursor(String cursor) {
        if (StringUtils.isEmpty(cursor) || !isAsciiDigits(cursor)) {
            return false;
        }
        if (cursor.length() > 1 && cursor.charAt(0) == '0') {
            return false;
        }
        if (cursor.length() > 20) {
            return false;
        }
        try {
            Long.parseUnsignedLong(cursor);
            return true;
        } catch (NumberFormatException ex) {
            throw new AiStateUnavailableException("SET SCAN failed: invalid next cursor", ex);
        }
    }

    private static boolean isAsciiDigits(String value) {
        return value.chars().allMatch(ch -> ch >= '0' && ch <= '9');
    }

    private static ScanArgs setScanArgs(ScanOptions options) {
        ScanArgs args = new ScanArgs();
        if (options.getCount() != null) {
            args.limit(options.getCount());
        }
        byte[] pattern = options.getBytePattern();
        if (pattern != null) {
            args.match(pattern);
        }
        return args;
    }

    @SuppressWarnings("unchecked")
    private static RedisClusterAsyncCommands<byte[], byte[]> setScanCommands(RedisConnection connection) {
        Object nativeConnection = connection.getNativeConnection();
        if (!(nativeConnection instanceof RedisClusterAsyncCommands<?, ?>)) {
            throw new AiStateUnavailableException("SET SCAN failed: Lettuce async commands are not available",
                    null);
        }
        return (RedisClusterAsyncCommands<byte[], byte[]>) nativeConnection;
    }

    private static List<String> scanSingle(RedisConnection connection, ScanOptions options, ScanBudget budget,
                                           ScanWork work) {
        Set<String> keys = new LinkedHashSet<>();
        try (Cursor<byte[]> cursor = connection.keyCommands().scan(options)) {
            if (cursor == null) {
                work.checkDeadline();
                return List.of();
            }
            drain(cursor, keys, budget, work);
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("SCAN failed (standalone)", ex);
        }
        work.checkDeadline();
        return List.copyOf(keys);
    }

    private static List<String> scanCluster(RedisClusterConnection cluster, ScanOptions options, ScanBudget budget,
                                            ScanWork work) {
        Iterable<RedisClusterNode> nodes;
        try {
            nodes = cluster.clusterGetNodes();
            work.checkDeadline();
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("SCAN failed: unable to read cluster topology", ex);
        }
        if (nodes == null) {
            throw new AiStateUnavailableException("SCAN failed: cluster topology is empty", null);
        }
        Set<String> keys = new LinkedHashSet<>();
        boolean anyMaster = false;
        Iterator<RedisClusterNode> iterator = nodes.iterator();
        while (iterator.hasNext()) {
            RedisClusterNode node = iterator.next();
            if (node == null || !node.isMaster()) {
                continue;
            }
            anyMaster = true;
            try (Cursor<byte[]> cursor = cluster.scan(node, options)) {
                if (cursor != null) {
                    drain(cursor, keys, budget, work);
                }
                work.checkDeadline();
            } catch (RuntimeException ex) {
                throw new AiStateUnavailableException("SCAN failed: cluster master " + node.getHost() + ":"
                        + node.getPort(), ex);
            }
            work.checkDeadline();
        }
        if (!anyMaster) {
            throw new AiStateUnavailableException("SCAN failed: no available cluster master", null);
        }
        work.checkDeadline();
        return List.copyOf(keys);
    }

    private static void drain(Cursor<byte[]> cursor, Set<String> keys, ScanBudget budget, ScanWork work) {
        while (true) {
            work.checkDeadline();
            boolean hasNext = cursor.hasNext();
            work.noteCursorAdvance();
            if (!hasNext) {
                return;
            }
            byte[] raw = cursor.next();
            if (raw != null) {
                keys.add(new String(raw, StandardCharsets.UTF_8));
            }
            if (keys.size() > budget.maxKeys()) {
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

        private long remainingNanos() {
            return this.budget.maxWorkNanos() - (System.nanoTime() - this.startedAtNanos);
        }

    }

}
