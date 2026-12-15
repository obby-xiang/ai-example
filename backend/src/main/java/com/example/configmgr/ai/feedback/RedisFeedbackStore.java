package com.example.configmgr.ai.feedback;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import com.example.configmgr.common.AiStateUnavailableException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lettuce.core.MapScanCursor;
import io.lettuce.core.ScanArgs;
import io.lettuce.core.ScanCursor;
import io.lettuce.core.api.async.RedisHashAsyncCommands;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 对话内赞踩反馈的 Redis 权威存储（R2）。
 *
 * <h2>键与值</h2>
 * <ul>
 * <li>键：{@code ai:fb:<tenantId>:<userId>:<sessionId>}（会话级 HASH，身份段进键；单键命令，无需 hash tag）；</li>
 * <li>field = {@code messageId}，value = JSON（只含 {@code r}/{@code q}/{@code x}：rating / reason / excerpt，
 * 可选字段缺省即不写；不保存创建/更新时间、createdBy 或任何列表字段）。</li>
 * </ul>
 *
 * <p><b>TTL</b>：每次写/取消都按会话内容 TTL（{@link AiProperties#getEffectiveSessionContentTtl()}，
 * 口子 + 固定 2h，默认 26h）整键续期；不存在永久键。取消用 {@code HDEL}，重复取消返回 false。
 *
 * <p><b>无读取列表</b>：只保留对话内 POST 的写与取消，不建身份级索引、不做跨会话 GET/top100。
 * 无身份上下文拼键直接失败（{@link TenantKeyScope}）。
 *
 * <p><b>失败语义</b>：Redis 命令失败统一抛 {@link AiStateUnavailableException}（由全局处理器映射
 * 503），不得返回"空成功"；序列化失败发生在写 Redis 之前。
 */
@Slf4j
@Component
public class RedisFeedbackStore {

    /**
     * 反馈键前缀（{@code ai:fb:<tenantId>:<userId>:<sessionId>}）。
     */
    public static final String KEY_PREFIX = "ai:fb:";

    /**
     * 单键写入：HSET 返回 1 表示新增 field（saved=true），0 表示覆盖已有（saved=false）；同一脚本续满 TTL。
     *
     * @param KEYS[1] 会话反馈 HASH、ARGV[1] messageId、ARGV[2] JSON、ARGV[3] TTL（毫秒）
     */
    private static final RedisScript<Long> UPSERT_SCRIPT = new DefaultRedisScript<>("""
            -- FEEDBACK_UPSERT
            local added = redis.call('HSET', KEYS[1], ARGV[1], ARGV[2])
            redis.call('PEXPIRE', KEYS[1], ARGV[3])
            return added
            """, Long.class);

    /**
     * 单键取消：HDEL 返回删除的 field 数；键仍存在时续 TTL（空 HASH 由 Redis 自动删除）。
     *
     * @param KEYS[1] 会话反馈 HASH、ARGV[1] messageId、ARGV[2] TTL（毫秒）
     */
    private static final RedisScript<Long> CANCEL_SCRIPT = new DefaultRedisScript<>("""
            -- FEEDBACK_CANCEL
            local removed = redis.call('HDEL', KEYS[1], ARGV[1])
            if redis.call('EXISTS', KEYS[1]) == 1 then
              redis.call('PEXPIRE', KEYS[1], ARGV[2])
            end
            return removed
            """, Long.class);

    static final int FEEDBACK_SCAN_HINT = 128;

    static final int FEEDBACK_SCAN_MAX_FIELDS = 4096;

    static final int FEEDBACK_SCAN_MAX_PAGES = 256;

    record HscanPage(String cursor, List<Map.Entry<String, String>> entries) {
    }

    private final StringRedisTemplate redis;

    private final AiProperties properties;

    private final ObjectMapper mapper = AiJsonUtils.OBJECT_MAPPER;

    public RedisFeedbackStore(StringRedisTemplate redis, AiProperties properties) {
        this.redis = redis;
        this.properties = properties;
    }

    /**
     * 会话反馈键（显式身份；无身份/非法身份直接失败）。
     */
    public static String keyFor(String sessionId, long tenantId, long userId) {
        return TenantKeyScope.scoped(KEY_PREFIX, tenantId, userId, sessionId);
    }

    /**
     * 写入一条反馈（完整新值：未携 reason/excerpt 就不写 q/x，不保留旧值合并）。
     *
     * @return true = 新增 field；false = 覆盖同一 messageId 的已有反馈
     */
    public boolean upsert(String sessionId, String messageId, int rating, String reason, String excerpt,
                          long tenantId, long userId) {
        String value = valueJson(rating, reason, excerpt);
        try {
            Long added = this.redis.execute(UPSERT_SCRIPT, List.of(keyFor(sessionId, tenantId, userId)), messageId,
                    value, String.valueOf(ttlMillis()));
            return added != null && added > 0L;
        } catch (RuntimeException ex) {
            log.warn("failed to write session feedback sessionId={} messageId={}", sessionId, messageId, ex);
            throw new AiStateUnavailableException("Failed to write session feedback", ex);
        }
    }

    /**
     * 取消（删除）一条反馈；不存在时返回 false。
     */
    public boolean cancel(String sessionId, String messageId, long tenantId, long userId) {
        try {
            Long removed = this.redis.execute(CANCEL_SCRIPT, List.of(keyFor(sessionId, tenantId, userId)), messageId,
                    String.valueOf(ttlMillis()));
            return removed != null && removed > 0L;
        } catch (RuntimeException ex) {
            log.warn("failed to cancel session feedback sessionId={} messageId={}", sessionId, messageId, ex);
            throw new AiStateUnavailableException("Failed to cancel session feedback", ex);
        }
    }

    /**
     * 删除整个会话反馈 HASH（会话销毁/写后竞态清理；删不存在键为正常 no-op）。
     */
    public boolean deleteSession(String sessionId, long tenantId, long userId) {
        try {
            return Boolean.TRUE.equals(this.redis.delete(keyFor(sessionId, tenantId, userId)));
        } catch (RuntimeException ex) {
            log.warn("failed to delete session feedback sessionId={}", sessionId, ex);
            throw new AiStateUnavailableException("Failed to delete session feedback", ex);
        }
    }

    /**
     * 读取会话内已存评分：有界 {@code HSCAN}（不续 TTL、不建索引、不逐消息查询）。
     *
     * <p>只返回整数 {@code 1}/{@code -1}：未评价、取消（{@code 0}）、缺少 {@code r} 或非整数 {@code r}
     * 一律不输出。扫描失败、游标异常或字段/页预算耗尽统一抛 {@link AiStateUnavailableException}，
     * 不返回部分 Map；值 JSON 解析失败按读取异常抛出，由 history 侧统一降级为空映射并留 WARN。
     */
    public Map<String, Integer> ratingsByMessage(String sessionId, long tenantId, long userId) {
        String key = keyFor(sessionId, tenantId, userId);
        try {
            Map<String, Integer> ratings = scanRatings(key);
            return ratings.isEmpty() ? Map.of() : ratings;
        } catch (FeedbackParseException ex) {
            throw ex;
        } catch (AiStateUnavailableException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("Failed to read session feedback", ex);
        }
    }

    private Map<String, Integer> scanRatings(String key) {
        Map<String, Integer> ratings = new LinkedHashMap<>();
        String cursor = "0";
        int pages = 0;
        int fields = 0;
        while (true) {
            if (pages >= FEEDBACK_SCAN_MAX_PAGES) {
                throw new AiStateUnavailableException("Session feedback scan page budget exceeded", null);
            }
            HscanPage page = readFeedbackScanPage(key, cursor);
            pages++;
            if (page == null || StringUtils.isBlank(page.cursor())) {
                throw new AiStateUnavailableException("Session feedback scan returned an invalid cursor", null);
            }
            fields = collectPageRatings(page, ratings, fields);
            String next = page.cursor();
            if (!"0".equals(next) && next.equals(cursor)) {
                throw new AiStateUnavailableException("Session feedback scan cursor did not advance", null);
            }
            cursor = next;
            if ("0".equals(cursor)) {
                return ratings;
            }
        }
    }

    private int collectPageRatings(HscanPage page, Map<String, Integer> ratings, int fields) {
        for (Map.Entry<String, String> entry : CollectionUtils.emptyIfNull(page.entries())) {
            fields++;
            if (fields > FEEDBACK_SCAN_MAX_FIELDS) {
                throw new AiStateUnavailableException("Session feedback scan field budget exceeded", null);
            }
            int rating = parseRating(entry.getValue());
            if (rating == 1 || rating == -1) {
                ratings.put(String.valueOf(entry.getKey()), rating);
            }
        }
        return fields;
    }

    private int parseRating(String value) {
        try {
            JsonNode ratingNode = this.mapper.readTree(String.valueOf(value)).path("r");
            if (!ratingNode.isIntegralNumber() || !ratingNode.canConvertToInt()) {
                return 0;
            }
            return ratingNode.intValue();
        } catch (JsonProcessingException ex) {
            throw new FeedbackParseException("Failed to parse session feedback", ex);
        }
    }

    private HscanPage readFeedbackScanPage(String key, String cursor) {
        Object result = this.redis.execute((RedisCallback<Object>) connection -> {
            Object nativeConnection = connection.getNativeConnection();
            if (!(nativeConnection instanceof RedisHashAsyncCommands<?, ?> rawCommands)) {
                throw new AiStateUnavailableException("Native Redis HSCAN commands unavailable", null);
            }
            @SuppressWarnings("unchecked")
            RedisHashAsyncCommands<byte[], byte[]> commands = (RedisHashAsyncCommands<byte[], byte[]>) rawCommands;
            MapScanCursor<byte[], byte[]> scan;
            try {
                scan = commands.hscan(key.getBytes(StandardCharsets.UTF_8), ScanCursor.of(cursor),
                        ScanArgs.Builder.limit(FEEDBACK_SCAN_HINT)).toCompletableFuture().join();
            } catch (RuntimeException ex) {
                throw new AiStateUnavailableException("Failed to read session feedback", ex);
            }
            if (scan == null || scan.getMap() == null) {
                throw new AiStateUnavailableException("Session feedback scan returned no page", null);
            }
            List<Map.Entry<String, String>> entries = new ArrayList<>();
            for (Map.Entry<byte[], byte[]> entry : scan.getMap().entrySet()) {
                String field = entry.getKey() == null ? null : new String(entry.getKey(), StandardCharsets.UTF_8);
                String value = entry.getValue() == null ? null : new String(entry.getValue(), StandardCharsets.UTF_8);
                entries.add(new AbstractMap.SimpleImmutableEntry<>(field, value));
            }
            return new HscanPage(scan.getCursor(), entries);
        });
        if (!(result instanceof HscanPage page)) {
            throw new AiStateUnavailableException("Failed to read session feedback: invalid HSCAN page", null);
        }
        return page;
    }

    private static final class FeedbackParseException extends IllegalStateException {

        private FeedbackParseException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private String valueJson(int rating, String reason, String excerpt) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("r", rating);
        if (reason != null) {
            value.put("q", reason);
        }
        if (excerpt != null) {
            value.put("x", excerpt);
        }
        try {
            return this.mapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize session feedback", ex);
        }
    }

    private long ttlMillis() {
        return Math.max(1L, this.properties.getEffectiveSessionContentTtl().toMillis());
    }
}
