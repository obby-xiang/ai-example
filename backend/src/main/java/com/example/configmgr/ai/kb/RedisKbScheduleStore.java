package com.example.configmgr.ai.kb;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * {@link KbScheduleStore} 的 Redis 实现：所有键共用 {@code {kb:schedule}} 槽。
 */
public class RedisKbScheduleStore implements KbScheduleStore {

    private static final RedisScript<Long> REGISTER_ACTIVITY = new DefaultRedisScript<>("""
            -- KB_SCHEDULE_REGISTER_ACTIVITY
            redis.call('ZADD', KEYS[1], ARGV[2], ARGV[1])
            redis.call('ZADD', KEYS[2], 'NX', ARGV[2], ARGV[1])
            redis.call('PEXPIRE', KEYS[1], ARGV[3])
            redis.call('PEXPIRE', KEYS[2], ARGV[3])
            if redis.call('EXISTS', KEYS[3]) == 1 then
              local current = redis.call('PTTL', KEYS[3])
              if (not current) or current < tonumber(ARGV[3]) then
                redis.call('PEXPIRE', KEYS[3], ARGV[3])
              end
            end
            return 1
            """, Long.class);

    private static final RedisScript<Long> ADVANCE_DUE = new DefaultRedisScript<>("""
            -- KB_SCHEDULE_ADVANCE_DUE
            if redis.call('ZSCORE', KEYS[1], ARGV[1]) then
              redis.call('ZADD', KEYS[1], ARGV[2], ARGV[1])
              return 1
            end
            return 0
            """, Long.class);

    private static final RedisScript<Long> TOUCH_LAST_REFRESH = new DefaultRedisScript<>("""
            -- KB_SCHEDULE_TOUCH_LAST_REFRESH_ATTEMPT
            local ttl = redis.call('PTTL', KEYS[1])
            if (not ttl) or ttl <= 0 then
              return 0
            end
            redis.call('HSET', KEYS[2], ARGV[1], ARGV[2])
            local current = redis.call('PTTL', KEYS[2])
            if (not current) or current < ttl then
              redis.call('PEXPIRE', KEYS[2], ttl)
            end
            return 1
            """, Long.class);

    private static final RedisScript<Long> REMOVE_INACTIVE = new DefaultRedisScript<>("""
            -- KB_SCHEDULE_REMOVE_INACTIVE_IF_SCORE
            local current = redis.call('ZSCORE', KEYS[1], ARGV[1])
            if (not current) or tonumber(current) ~= tonumber(ARGV[2]) then
              return 0
            end
            redis.call('ZREM', KEYS[1], ARGV[1])
            redis.call('ZREM', KEYS[2], ARGV[1])
            redis.call('HDEL', KEYS[3], ARGV[1])
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;

    public RedisKbScheduleStore(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public void registerActivity(long tenantId, long nowMillis) {
        this.redis.execute(REGISTER_ACTIVITY,
                List.of(ACTIVE_KEY, DUE_KEY, LAST_REFRESH_KEY),
                String.valueOf(tenantId), String.valueOf(nowMillis), String.valueOf(ACTIVITY_TTL_MILLIS));
    }

    @Override
    public List<DueTenant> dueBefore(long nowMillis, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        Set<ZSetOperations.TypedTuple<String>> rows = this.redis.opsForZSet()
                .rangeByScoreWithScores(DUE_KEY, Double.NEGATIVE_INFINITY, (double) nowMillis, 0, limit);
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        List<DueTenant> out = new ArrayList<>(rows.size());
        for (ZSetOperations.TypedTuple<String> row : rows) {
            if (row.getValue() == null || row.getScore() == null) {
                continue;
            }
            try {
                out.add(new DueTenant(Long.parseLong(row.getValue()), row.getScore()));
            } catch (NumberFormatException ignored) {
                // 非数字 member 不属于本租户调度域，跳过。
            }
        }
        return out;
    }

    @Override
    public void advanceDue(long tenantId, long nextMillis) {
        this.redis.execute(ADVANCE_DUE, List.of(DUE_KEY), String.valueOf(tenantId), String.valueOf(nextMillis));
    }

    @Override
    public Long lastRefreshAt(long tenantId) {
        Object raw = this.redis.opsForHash().get(LAST_REFRESH_KEY, String.valueOf(tenantId));
        if (raw == null) {
            return null;
        }
        try {
            return Long.parseLong(String.valueOf(raw));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    @Override
    public void touchLastRefreshAttempt(long tenantId, long nowMillis) {
        this.redis.execute(TOUCH_LAST_REFRESH, List.of(ACTIVE_KEY, LAST_REFRESH_KEY),
                String.valueOf(tenantId), String.valueOf(nowMillis));
    }

    @Override
    public List<ActiveTenant> expiredActive(long cutoffExclusiveMillis, int limit) {
        if (limit <= 0 || cutoffExclusiveMillis <= 0L) {
            return List.of();
        }
        double max = Math.nextDown((double) cutoffExclusiveMillis);
        Set<ZSetOperations.TypedTuple<String>> rows = this.redis.opsForZSet()
                .rangeByScoreWithScores(ACTIVE_KEY, Double.NEGATIVE_INFINITY, max, 0, limit);
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        List<ActiveTenant> out = new ArrayList<>(rows.size());
        for (ZSetOperations.TypedTuple<String> row : rows) {
            if (row.getValue() == null || row.getScore() == null) {
                continue;
            }
            try {
                out.add(new ActiveTenant(Long.parseLong(row.getValue()), row.getScore()));
            } catch (NumberFormatException ignored) {
                // 忽略非法 member。
            }
        }
        return out;
    }

    @Override
    public boolean removeInactiveIfScore(long tenantId, double expectedScore) {
        Long removed = this.redis.execute(REMOVE_INACTIVE, List.of(ACTIVE_KEY, DUE_KEY, LAST_REFRESH_KEY),
                String.valueOf(tenantId), Double.toString(expectedScore));
        return removed != null && removed > 0L;
    }
}
