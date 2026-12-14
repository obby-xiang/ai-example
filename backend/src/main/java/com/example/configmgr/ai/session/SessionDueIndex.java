package com.example.configmgr.ai.session;

import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.common.AiStateUnavailableException;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 会话到期索引 {@code ai:v1:due}：member=conversationId，score=expiresAt 毫秒。
 *
 * <p>只前移、不回退；Redis 5 不支持 {@code ZADD GT}，因此用单键 Lua
 * {@code ZSCORE + 比较 + ZADD} 实现。查询固定 {@code ZRANGEBYSCORE ... LIMIT}，单页最多 100。
 * 孤儿回收只移除既无 meta 也无 guard 的到期成员；guard 存在时保留给 purge/sweeper 幂等处理。
 */
public final class SessionDueIndex {

    public static final String DUE_KEY = "ai:v1:due";

    public static final int MAX_BATCH = 100;

    /**
     * due 必须比最晚 guard 活得更久：guard = expiresAt + 48h。
     */
    public static final Duration DUE_TTL_GRACE = Duration.ofHours(48);

    /**
     * KEYS[1]=due；ARGV[1]=conversationId，ARGV[2]=目标 score，ARGV[3]=guard 宽限毫秒。
     * ZADD 只前移；同一 Lua 内按当前最晚 member score + 宽限维护 due TTL，PTTL 只增。
     */
    private static final RedisScript<Long> PUT_FORWARD = new DefaultRedisScript<>("""
            -- DUE_PUT_FORWARD
            local now = redis.call('TIME')
            local nowMs = tonumber(now[1]) * 1000 + math.floor(tonumber(now[2]) / 1000)
            local current = redis.call('ZSCORE', KEYS[1], ARGV[1])
            local target = tonumber(ARGV[2])
            local changed = 0
            if (not current) or tonumber(current) < target then
                redis.call('ZADD', KEYS[1], target, ARGV[1])
                changed = 1
            end
            local latest = redis.call('ZREVRANGE', KEYS[1], 0, 0, 'WITHSCORES')
            if #latest == 0 then
                redis.call('DEL', KEYS[1])
                return changed
            end
            local ttl = math.floor(tonumber(latest[2]) + tonumber(ARGV[3]) - nowMs)
            if ttl < 1 then
                ttl = 1
            end
            local currentTtl = redis.call('PTTL', KEYS[1])
            if currentTtl == -1 or currentTtl < ttl then
                redis.call('PEXPIRE', KEYS[1], ttl)
            end
            return changed
            """, Long.class);

    /**
     * KEYS[1]=due；ARGV[1]=conversationId，ARGV[2]=查询时 score。仅 score 未前移才删除。
     */
    private static final RedisScript<Long> REMOVE_IF_SCORE = new DefaultRedisScript<>("""
            -- DUE_REMOVE_IF_SCORE
            local current = redis.call('ZSCORE', KEYS[1], ARGV[1])
            if not current then
                return 0
            end
            if tonumber(current) ~= tonumber(ARGV[2]) then
                return -1
            end
            local removed = redis.call('ZREM', KEYS[1], ARGV[1])
            if redis.call('ZCARD', KEYS[1]) == 0 then
                redis.call('DEL', KEYS[1])
            end
            return removed
            """, Long.class);

    /**
     * 显式删除：保留无条件 ZREM 语义；删空后删除 due 键，避免空键无生命周期。
     */
    private static final RedisScript<Long> REMOVE = new DefaultRedisScript<>("""
            -- DUE_REMOVE
            local removed = redis.call('ZREM', KEYS[1], ARGV[1])
            if redis.call('ZCARD', KEYS[1]) == 0 then
                redis.call('DEL', KEYS[1])
            end
            return removed
            """, Long.class);

    private final StringRedisTemplate redis;

    private final RedisSessionClock clock;

    public SessionDueIndex(StringRedisTemplate redis, RedisSessionClock clock) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public boolean register(String conversationId, Instant expiresAt) {
        return putForward(conversationId, expiresAt);
    }

    public boolean rescheduleForward(String conversationId, Instant expiresAt) {
        return putForward(conversationId, expiresAt);
    }

    public List<DueEntry> findDue(int limit) {
        int pageSize = effectiveLimit(limit);
        long nowMs = this.clock.nowMillis();
        try {
            Set<ZSetOperations.TypedTuple<String>> rows = this.redis.opsForZSet()
                    .rangeByScoreWithScores(DUE_KEY, Double.NEGATIVE_INFINITY, nowMs, 0L, pageSize);
            if (rows == null) {
                throw new AiStateUnavailableException("due index query returned no result");
            }
            if (rows.isEmpty()) {
                return List.of();
            }
            List<DueEntry> due = new ArrayList<>(rows.size());
            for (ZSetOperations.TypedTuple<String> row : rows) {
                if (row == null || row.getValue() == null || row.getScore() == null) {
                    throw new AiStateUnavailableException("due index query returned incomplete tuple");
                }
                due.add(new DueEntry(row.getValue(), row.getScore().longValue()));
            }
            return List.copyOf(due);
        } catch (AiStateUnavailableException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("due index query failed", ex);
        }
    }

    public boolean remove(String conversationId) {
        String id = requireConversationId(conversationId);
        try {
            Long removed = this.redis.execute(REMOVE, List.of(DUE_KEY), id);
            if (removed == null) {
                throw new AiStateUnavailableException("due index removal returned no result conversationId=" + id);
            }
            return removed > 0L;
        } catch (AiStateUnavailableException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("due index removal failed conversationId=" + id, ex);
        }
    }

    /**
     * 回收既无 meta 也无 guard 的到期成员。查不到存在性时失败关闭，不凭猜测删除。
     */
    public OrphanSweepResult removeOrphans(int limit) {
        try {
            List<DueEntry> due = findDue(limit);
            int removed = 0;
            for (DueEntry entry : due) {
                String base;
                try {
                    base = ConversationFactStore.baseKey(entry.conversationId());
                } catch (IllegalArgumentException ex) {
                    if (removeIfScore(entry.conversationId(), entry.expiresAtEpochMs())) {
                        removed++;
                    }
                    continue;
                }
                Boolean hasMeta = this.redis.hasKey(base + ":meta");
                Boolean hasGuard = this.redis.hasKey(base + ":guard");
                if (hasMeta == null || hasGuard == null) {
                    throw new AiStateUnavailableException(
                            "due orphan check returned no result conversationId=" + entry.conversationId());
                }
                if (BooleanUtils.isFalse(hasMeta) && BooleanUtils.isFalse(hasGuard)
                        && removeIfScore(entry.conversationId(), entry.expiresAtEpochMs())) {
                    removed++;
                }
            }
            return new OrphanSweepResult(due.size(), removed);
        } catch (AiStateUnavailableException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("due orphan cleanup failed", ex);
        }
    }

    private boolean putForward(String conversationId, Instant expiresAt) {
        String id = requireConversationId(conversationId);
        Objects.requireNonNull(expiresAt, "expiresAt");
        try {
            Long result = this.redis.execute(PUT_FORWARD, List.of(DUE_KEY), id,
                    String.valueOf(expiresAt.toEpochMilli()), String.valueOf(DUE_TTL_GRACE.toMillis()));
            if (result == null) {
                throw new AiStateUnavailableException("due index write returned no result conversationId=" + id);
            }
            return result > 0L;
        } catch (AiStateUnavailableException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("due index write failed conversationId=" + id, ex);
        }
    }

    /**
     * 按读取时的 score 做 CAS：查询后 score 被其他实例前移时不删除新 due。
     */
    public boolean removeIfScore(String conversationId, long expectedScore) {
        String id = requireConversationId(conversationId);
        try {
            Long result = this.redis.execute(REMOVE_IF_SCORE, List.of(DUE_KEY), id,
                    String.valueOf(expectedScore));
            if (result == null) {
                throw new AiStateUnavailableException(
                        "due score-cas removal returned no result conversationId=" + id);
            }
            return result > 0L;
        } catch (AiStateUnavailableException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("due score-cas removal failed conversationId=" + id, ex);
        }
    }

    private static int effectiveLimit(int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("due query limit must be positive");
        }
        return Math.min(limit, MAX_BATCH);
    }

    private static String requireConversationId(String conversationId) {
        if (StringUtils.isBlank(conversationId)) {
            throw new IllegalArgumentException("conversationId must not be blank");
        }
        return conversationId;
    }

    public record DueEntry(String conversationId, long expiresAtEpochMs) {
    }

    public record OrphanSweepResult(int scanned, int removed) {
    }
}
