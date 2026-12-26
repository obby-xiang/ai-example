package com.example.configmgr.ai.recovery;

import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.AiStateUnavailableException;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Redis 恢复 work 键面与 Lua 脚本。
 *
 * <p>全局 ready/work-index 索引只走单键 Lua；per-run 的 due/payload/claim 三键共享同一 run hash tag，
 * 只走同槽 Lua；两类键绝不进入同一条 Lua。
 */
@Slf4j
public class RecoveryWorkStore {

    public static final String READY_KEY = "ai:recovery:work:ready";

    public static final String WORK_INDEX_KEY = "ai:recovery:work:index";

    public static final String WORK_KEY_PREFIX = "ai:recovery:work:";

    public static final int MAX_READY_MEMBERS = 1024;

    public static final int MAX_CHAINS_PER_RUN = 16;

    public static final int MAX_PAYLOAD_BYTES = 64 * 1024;

    public static final int MAX_BATCH_CHAINS = 4;

    public static final long CLAIM_TTL_MS = 30_000L;

    public static final long WORK_TTL_MS = 15 * 60_000L;

    private static final RedisScript<List> READY_RESERVE_SCRIPT = new DefaultRedisScript<>("""
            -- READY_RESERVE: member 已存在只按较小 score 更新；新成员严格受 ZCARD 上限约束
            local existing = redis.call('ZSCORE', KEYS[1], ARGV[1])
            if existing then
              if tonumber(ARGV[2]) < tonumber(existing) then
                redis.call('ZADD', KEYS[1], ARGV[2], ARGV[1])
              end
              redis.call('PEXPIRE', KEYS[1], ARGV[4])
              return {1}
            end
            if redis.call('ZCARD', KEYS[1]) >= tonumber(ARGV[3]) then
              return {0}
            end
            redis.call('ZADD', KEYS[1], ARGV[2], ARGV[1])
            redis.call('PEXPIRE', KEYS[1], ARGV[4])
            return {2}
            """, List.class);

    private static final RedisScript<Long> READY_UPDATE_SCRIPT = new DefaultRedisScript<>("""
            -- READY_UPDATE: 只更新已有成员，不新占名额
            if redis.call('ZSCORE', KEYS[1], ARGV[1]) then
              redis.call('ZADD', KEYS[1], ARGV[2], ARGV[1])
              redis.call('PEXPIRE', KEYS[1], ARGV[3])
              return 1
            end
            return 0
            """, Long.class);

    private static final RedisScript<Long> READY_CAS_UPDATE_SCRIPT = new DefaultRedisScript<>("""
            -- READY_CAS_UPDATE: 仅当前 score 等于预期值时更新
            local cur = redis.call('ZSCORE', KEYS[1], ARGV[1])
            if cur and tonumber(cur) == tonumber(ARGV[2]) then
              redis.call('ZADD', KEYS[1], ARGV[3], ARGV[1])
              redis.call('PEXPIRE', KEYS[1], ARGV[4])
              return 1
            end
            return 0
            """, Long.class);

    private static final RedisScript<Long> READY_CAS_REMOVE_SCRIPT = new DefaultRedisScript<>("""
            local cur = redis.call('ZSCORE', KEYS[1], ARGV[1])
            if cur and tonumber(cur) == tonumber(ARGV[2]) then
              local removed = redis.call('ZREM', KEYS[1], ARGV[1])
              redis.call('PEXPIRE', KEYS[1], ARGV[3])
              return removed
            end
            return 0
            """, Long.class);

    private static final RedisScript<List> READY_PAGE_SCRIPT = new DefaultRedisScript<>("""
            -- READY_PAGE: score+member 游标分页（ready 或 work-index 单键）
            local total = redis.call('ZCARD', KEYS[1])
            if total == 0 then return {0, 0, 0} end
            local start = 0
            if ARGV[1] == '1' then
              local cs = tonumber(ARGV[2])
              local cm = ARGV[3]
              local lo = 0
              local hi = total
              while lo < hi do
                local mid = math.floor((lo + hi) / 2)
                local item = redis.call('ZRANGE', KEYS[1], mid, mid, 'WITHSCORES')
                local sc = tonumber(item[2])
                local mem = item[1]
                if sc > cs or (sc == cs and mem > cm) then
                  hi = mid
                else
                  lo = mid + 1
                end
              end
              start = lo
              if start >= total then start = 0 end
            end
            local pageSize = tonumber(ARGV[4])
            local entries = redis.call('ZRANGE', KEYS[1], start, start + pageSize - 1, 'WITHSCORES')
            local res = {total, start, #entries / 2}
            for i = 1, #entries do res[#res + 1] = entries[i] end
            return res
            """, List.class);

    private static final RedisScript<Long> INDEX_ADD_SCRIPT = new DefaultRedisScript<>("""
            redis.call('ZADD', KEYS[1], 0, ARGV[1])
            redis.call('PEXPIRE', KEYS[1], ARGV[2])
            return 1
            """, Long.class);

    private static final RedisScript<Long> INDEX_REMOVE_SCRIPT = new DefaultRedisScript<>("""
            local removed = redis.call('ZREM', KEYS[1], ARGV[1])
            redis.call('PEXPIRE', KEYS[1], ARGV[2])
            return removed
            """, Long.class);

    private static final RedisScript<List> PER_RUN_DISCARD_INVALID_SCRIPT = new DefaultRedisScript<>("""
            -- PER_RUN_DISCARD_INVALID: 按 claim owner+epoch+revision 淘汰不可解码链
            -- KEYS: due, payload, claim
            -- ARGV: owner, epoch, chainKey, expectedRevision, ttlMs
            local owner = redis.call('HGET', KEYS[3], 'owner')
            local epoch = tonumber(redis.call('HGET', KEYS[3], 'epoch') or 0)
            if owner ~= ARGV[1] or epoch ~= tonumber(ARGV[2]) then return {0, 'STALE_CLAIM'} end
            if redis.call('HEXISTS', KEYS[2], ARGV[3]) == 0 then return {0, 'MISSING_CHAIN'} end
            local rev = tonumber(redis.call('HGET', KEYS[3], 'revision:' .. ARGV[3]) or 0)
            if rev ~= tonumber(ARGV[4]) then return {0, 'STALE_REVISION'} end
            redis.call('ZREM', KEYS[1], ARGV[3])
            redis.call('HDEL', KEYS[2], ARGV[3])
            redis.call('HDEL', KEYS[3], 'generation:' .. ARGV[3], 'revision:' .. ARGV[3])
            if redis.call('HLEN', KEYS[2]) == 0 then
              redis.call('DEL', KEYS[1], KEYS[2], KEYS[3])
              return {1, 0, 0}
            end
            redis.call('PEXPIRE', KEYS[1], ARGV[5])
            redis.call('PEXPIRE', KEYS[2], ARGV[5])
            redis.call('PEXPIRE', KEYS[3], ARGV[5])
            local first = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
            local minDue = #first > 0 and tonumber(first[2]) or 0
            local cu = tonumber(redis.call('HGET', KEYS[3], 'claimUntil') or 0)
            return {2, minDue, cu}
            """, List.class);

    private static final RedisScript<List> PER_RUN_OFFER_SCRIPT = new DefaultRedisScript<>("""
            -- PER_RUN_OFFER: 只更新目标链，保留同 run 其他链与 claim；每次覆盖递增 revision
            -- guardActiveClaim=1 且目标链已存在、claimUntil>now 时返回 IN_PROGRESS，不写任何键
            -- KEYS: due, payload, claim
            -- ARGV: chainKey, payloadJson, dueAt, maxChains, maxPayloadBytes, ttlMs, generation, onlyIfAbsent, guardActiveClaim, nowMs
            local existing = redis.call('HEXISTS', KEYS[2], ARGV[1])
            local rev = tonumber(redis.call('HGET', KEYS[3], 'revision:' .. ARGV[1]) or 0)
            if existing == 1 and ARGV[9] == '1' then
              local cu = tonumber(redis.call('HGET', KEYS[3], 'claimUntil') or 0)
              if cu > tonumber(ARGV[10]) then
                local first = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
                local minDue = #first > 0 and tonumber(first[2]) or 0
                local co = redis.call('HGET', KEYS[3], 'owner') or ''
                return {4, minDue, cu, co, rev}
              end
            end
            if existing == 1 and ARGV[8] == '1' then
              local first = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
              local minDue = #first > 0 and tonumber(first[2]) or 0
              local cu = tonumber(redis.call('HGET', KEYS[3], 'claimUntil') or 0)
              local co = redis.call('HGET', KEYS[3], 'owner') or ''
              return {3, minDue, cu, co, rev}
            end
            local count = redis.call('HLEN', KEYS[2])
            if existing == 0 and count >= tonumber(ARGV[4]) then
              return {-1, 0, 0, '', 0}
            end
            local all = redis.call('HGETALL', KEYS[2])
            local totalLen = 0
            for i = 2, #all, 2 do
              if all[i - 1] ~= ARGV[1] then
                totalLen = totalLen + string.len(all[i])
              end
            end
            totalLen = totalLen + string.len(ARGV[2])
            if totalLen > tonumber(ARGV[5]) then
              return {-2, 0, 0, '', 0}
            end
            local newRev = rev + 1
            redis.call('HSET', KEYS[2], ARGV[1], ARGV[2])
            redis.call('ZADD', KEYS[1], ARGV[3], ARGV[1])
            redis.call('HSET', KEYS[3], 'generation:' .. ARGV[1], ARGV[7], 'revision:' .. ARGV[1], newRev)
            redis.call('PEXPIRE', KEYS[1], ARGV[6])
            redis.call('PEXPIRE', KEYS[2], ARGV[6])
            redis.call('PEXPIRE', KEYS[3], ARGV[6])
            local first = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
            local minDue = #first > 0 and tonumber(first[2]) or 0
            local cu = tonumber(redis.call('HGET', KEYS[3], 'claimUntil') or 0)
            local co = redis.call('HGET', KEYS[3], 'owner') or ''
            return {1, minDue, cu, co, newRev}
            """, List.class);

    private static final RedisScript<List> PER_RUN_CLAIM_SCRIPT = new DefaultRedisScript<>("""
            -- PER_RUN_CLAIM: 同槽 CAS 获取 owner/claimEpoch，返回至多 N 条到期链及 revision
            -- KEYS: due, payload, claim
            -- ARGV: owner, now, claimTtlMs, maxBatch, ttlMs
            if redis.call('EXISTS', KEYS[2]) == 0 then return {-1, 0, 0} end
            local now = tonumber(ARGV[2])
            local cu = tonumber(redis.call('HGET', KEYS[3], 'claimUntil') or 0)
            if cu > now then return {0, cu, 0} end
            local entries = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', ARGV[2], 'LIMIT', 0, tonumber(ARGV[4]))
            if #entries == 0 then
              local first = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
              local minDue = #first > 0 and tonumber(first[2]) or 0
              return {-2, minDue, 0}
            end
            local epoch = tonumber(redis.call('HGET', KEYS[3], 'epoch') or 0) + 1
            local untilMs = now + tonumber(ARGV[3])
            redis.call('HSET', KEYS[3], 'owner', ARGV[1], 'epoch', epoch, 'claimUntil', untilMs)
            redis.call('PEXPIRE', KEYS[1], ARGV[5])
            redis.call('PEXPIRE', KEYS[2], ARGV[5])
            redis.call('PEXPIRE', KEYS[3], ARGV[5])
            local res = {1, epoch, untilMs, 0}
            for i = 1, #entries do
              local k = entries[i]
              local p = redis.call('HGET', KEYS[2], k)
              if p then
                local r = tonumber(redis.call('HGET', KEYS[3], 'revision:' .. k) or 0)
                res[#res + 1] = k
                res[#res + 1] = p
                res[#res + 1] = r
              else
                redis.call('ZREM', KEYS[1], k)
              end
            end
            res[4] = (#res - 4) / 3
            return res
            """, List.class);

    private static final RedisScript<List> PER_RUN_RETRY_SCRIPT = new DefaultRedisScript<>("""
            -- PER_RUN_RETRY: owner+claimEpoch+业务代次+payload revision CAS 写回真实 dueAt
            -- KEYS: due, payload, claim
            -- ARGV: owner, epoch, chainKey, payloadJson, nextDueAt, ttlMs, generation, maxPayloadBytes, expectedRevision
            local owner = redis.call('HGET', KEYS[3], 'owner')
            local epoch = tonumber(redis.call('HGET', KEYS[3], 'epoch') or 0)
            if owner ~= ARGV[1] or epoch ~= tonumber(ARGV[2]) then return {0, 'STALE_CLAIM'} end
            if redis.call('HEXISTS', KEYS[2], ARGV[3]) == 0 then return {0, 'MISSING_CHAIN'} end
            local gen = redis.call('HGET', KEYS[3], 'generation:' .. ARGV[3])
            if not gen or gen ~= ARGV[7] then return {0, 'STALE_GENERATION'} end
            local rev = tonumber(redis.call('HGET', KEYS[3], 'revision:' .. ARGV[3]) or 0)
            if rev ~= tonumber(ARGV[9]) then return {0, 'STALE_REVISION'} end
            local all = redis.call('HGETALL', KEYS[2])
            local totalLen = 0
            for i = 2, #all, 2 do
              if all[i - 1] ~= ARGV[3] then
                totalLen = totalLen + string.len(all[i])
              end
            end
            totalLen = totalLen + string.len(ARGV[4])
            if totalLen > tonumber(ARGV[8]) then return {0, 'PAYLOAD_LIMIT'} end
            redis.call('HSET', KEYS[2], ARGV[3], ARGV[4])
            redis.call('ZADD', KEYS[1], ARGV[5], ARGV[3])
            redis.call('PEXPIRE', KEYS[1], ARGV[6])
            redis.call('PEXPIRE', KEYS[2], ARGV[6])
            redis.call('PEXPIRE', KEYS[3], ARGV[6])
            local first = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
            local minDue = #first > 0 and tonumber(first[2]) or 0
            local cu = tonumber(redis.call('HGET', KEYS[3], 'claimUntil') or 0)
            return {1, minDue, cu, 0}
            """, List.class);

    private static final RedisScript<List> PER_RUN_REMOVE_CHAIN_SCRIPT = new DefaultRedisScript<>("""
            -- PER_RUN_REMOVE_CHAIN: complete/handoff 只移除目标 chainKey；最后一条链才删除三键
            -- KEYS: due, payload, claim
            -- ARGV: owner, epoch, chainKey, generation, ttlMs, expectedRevision
            local owner = redis.call('HGET', KEYS[3], 'owner')
            local epoch = tonumber(redis.call('HGET', KEYS[3], 'epoch') or 0)
            if owner ~= ARGV[1] or epoch ~= tonumber(ARGV[2]) then return {0, 'STALE_CLAIM'} end
            if redis.call('HEXISTS', KEYS[2], ARGV[3]) == 0 then return {0, 'MISSING_CHAIN'} end
            local gen = redis.call('HGET', KEYS[3], 'generation:' .. ARGV[3])
            if not gen or gen ~= ARGV[4] then return {0, 'STALE_GENERATION'} end
            local rev = tonumber(redis.call('HGET', KEYS[3], 'revision:' .. ARGV[3]) or 0)
            if rev ~= tonumber(ARGV[6]) then return {0, 'STALE_REVISION'} end
            redis.call('ZREM', KEYS[1], ARGV[3])
            redis.call('HDEL', KEYS[2], ARGV[3])
            redis.call('HDEL', KEYS[3], 'generation:' .. ARGV[3], 'revision:' .. ARGV[3])
            if redis.call('HLEN', KEYS[2]) == 0 then
              redis.call('DEL', KEYS[1], KEYS[2], KEYS[3])
              return {1, 0, 0, 0}
            end
            redis.call('PEXPIRE', KEYS[1], ARGV[5])
            redis.call('PEXPIRE', KEYS[2], ARGV[5])
            redis.call('PEXPIRE', KEYS[3], ARGV[5])
            local first = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
            local minDue = #first > 0 and tonumber(first[2]) or 0
            local cu = tonumber(redis.call('HGET', KEYS[3], 'claimUntil') or 0)
            return {2, minDue, cu, redis.call('HLEN', KEYS[2])}
            """, List.class);

    private static final RedisScript<List> PER_RUN_RELEASE_SCRIPT = new DefaultRedisScript<>("""
            -- PER_RUN_RELEASE: owner+epoch CAS 释放 claim（保留单调 epoch），返回剩余最早 due
            -- KEYS: due, payload, claim
            -- ARGV: owner, epoch, ttlMs
            if redis.call('EXISTS', KEYS[2]) == 0 then return {1, 0, 0} end
            local owner = redis.call('HGET', KEYS[3], 'owner')
            local epoch = tonumber(redis.call('HGET', KEYS[3], 'epoch') or 0)
            if owner ~= ARGV[1] or epoch ~= tonumber(ARGV[2]) then return {0, 0, 0} end
            redis.call('HSET', KEYS[3], 'owner', '', 'claimUntil', 0)
            redis.call('PEXPIRE', KEYS[1], ARGV[3])
            redis.call('PEXPIRE', KEYS[2], ARGV[3])
            redis.call('PEXPIRE', KEYS[3], ARGV[3])
            local first = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
            local minDue = #first > 0 and tonumber(first[2]) or 0
            return {1, minDue, 1}
            """, List.class);

    private static final RedisScript<List> PER_RUN_CANCEL_CHAIN_SCRIPT = new DefaultRedisScript<>("""
            -- PER_RUN_CANCEL_CHAIN: 业务取消（不要求 claim），必须匹配业务代次
            -- KEYS: due, payload, claim
            -- ARGV: chainKey, businessGeneration, ttlMs
            if redis.call('EXISTS', KEYS[2]) == 0 then return {0, 0, 0, 0} end
            if redis.call('HEXISTS', KEYS[2], ARGV[1]) == 0 then return {0, 0, 0, 0} end
            local gen = redis.call('HGET', KEYS[3], 'generation:' .. ARGV[1])
            if not gen or gen ~= ARGV[2] then return {-1, 0, 0, 0} end
            redis.call('ZREM', KEYS[1], ARGV[1])
            redis.call('HDEL', KEYS[2], ARGV[1])
            redis.call('HDEL', KEYS[3], 'generation:' .. ARGV[1], 'revision:' .. ARGV[1])
            if redis.call('HLEN', KEYS[2]) == 0 then
              redis.call('DEL', KEYS[1], KEYS[2], KEYS[3])
              return {1, 1, 0, 0}
            end
            redis.call('PEXPIRE', KEYS[1], ARGV[3])
            redis.call('PEXPIRE', KEYS[2], ARGV[3])
            redis.call('PEXPIRE', KEYS[3], ARGV[3])
            local first = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
            local minDue = #first > 0 and tonumber(first[2]) or 0
            local cu = tonumber(redis.call('HGET', KEYS[3], 'claimUntil') or 0)
            return {1, 0, minDue, redis.call('HLEN', KEYS[2]), cu}
            """, List.class);

    private static final RedisScript<List> PER_RUN_READ_SCRIPT = new DefaultRedisScript<>("""
            -- PER_RUN_READ: 只读状态，不续期 TTL
            -- KEYS: due, payload, claim
            if redis.call('EXISTS', KEYS[2]) == 0 then return {0, 0, 0, 0} end
            local first = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
            local minDue = #first > 0 and tonumber(first[2]) or 0
            local cu = tonumber(redis.call('HGET', KEYS[3], 'claimUntil') or 0)
            return {1, minDue, cu, redis.call('HLEN', KEYS[2])}
            """, List.class);

    private static final RedisScript<Long> PER_RUN_VERIFY_CLAIM_SCRIPT = new DefaultRedisScript<>("""
            -- PER_RUN_VERIFY_CLAIM: 只读核对 claim owner/epoch、目标链、业务代次与 payload revision
            -- KEYS: payload, claim
            -- ARGV: owner, epoch, chainKey, generation, expectedRevision
            local owner = redis.call('HGET', KEYS[2], 'owner')
            local epoch = tonumber(redis.call('HGET', KEYS[2], 'epoch') or 0)
            if owner ~= ARGV[1] or epoch ~= tonumber(ARGV[2]) then return 0 end
            if redis.call('HEXISTS', KEYS[1], ARGV[3]) == 0 then return 0 end
            local gen = redis.call('HGET', KEYS[2], 'generation:' .. ARGV[3])
            if not gen or gen ~= ARGV[4] then return 0 end
            local rev = tonumber(redis.call('HGET', KEYS[2], 'revision:' .. ARGV[3]) or 0)
            if rev ~= tonumber(ARGV[5]) then return 0 end
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;

    public RecoveryWorkStore(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public String dueKey(long tenantId, long userId, String runId) {
        return WORK_KEY_PREFIX + RunKeyScope.tag(tenantId, userId, runId) + ":due";
    }

    public String payloadKey(long tenantId, long userId, String runId) {
        return WORK_KEY_PREFIX + RunKeyScope.tag(tenantId, userId, runId) + ":payload";
    }

    public String claimKey(long tenantId, long userId, String runId) {
        return WORK_KEY_PREFIX + RunKeyScope.tag(tenantId, userId, runId) + ":claim";
    }

    public List<String> keys(long tenantId, long userId, String runId) {
        return List.of(dueKey(tenantId, userId, runId), payloadKey(tenantId, userId, runId),
                claimKey(tenantId, userId, runId));
    }

    public static RunKeyScope.RunRef parsePayloadKey(String key) {
        String suffix = ":payload";
        if (key == null || !Strings.CS.startsWith(key, WORK_KEY_PREFIX) || !Strings.CS.endsWith(key, suffix)) {
            return null;
        }
        String tag = StringUtils.substring(key, WORK_KEY_PREFIX.length(), key.length() - suffix.length());
        if (!Strings.CS.startsWith(tag, "{") || !Strings.CS.endsWith(tag, "}")) {
            return null;
        }
        return RunKeyScope.parseScopedKey(WORK_KEY_PREFIX, WORK_KEY_PREFIX + tag);
    }

    public ReadyReserveResult reserveReady(TenantUser identity, String runId, long score) {
        String member = RunKeyScope.indexMember(identity, runId);
        try {
            List<?> result = this.redis.execute(READY_RESERVE_SCRIPT, List.of(READY_KEY), member,
                    String.valueOf(score), String.valueOf(MAX_READY_MEMBERS), String.valueOf(WORK_TTL_MS));
            if (CollectionUtils.isEmpty(result)) {
                log.warn("recovery ready reserve returned malformed result runId={} member={}", runId, member);
                return ReadyReserveResult.error();
            }
            long code = asLong(result.getFirst());
            if (code == 2L) {
                return ReadyReserveResult.reservedNew();
            }
            if (code == 1L) {
                return ReadyReserveResult.existing();
            }
            return ReadyReserveResult.full();
        } catch (RuntimeException ex) {
            log.warn("recovery ready reserve failed runId={} member={}", runId, member, ex);
            return ReadyReserveResult.error();
        }
    }

    public boolean isReadyUpdated(TenantUser identity, String runId, long score) {
        String member = RunKeyScope.indexMember(identity, runId);
        try {
            Long updated = this.redis.execute(READY_UPDATE_SCRIPT, List.of(READY_KEY), member,
                    String.valueOf(score), String.valueOf(WORK_TTL_MS));
            return updated != null && updated > 0L;
        } catch (RuntimeException ex) {
            log.warn("recovery ready update failed runId={} member={}", runId, member, ex);
            return false;
        }
    }

    public boolean isReadyCasUpdated(TenantUser identity, String runId, long expectedScore, long newScore) {
        String member = RunKeyScope.indexMember(identity, runId);
        try {
            Long updated = this.redis.execute(READY_CAS_UPDATE_SCRIPT, List.of(READY_KEY), member,
                    String.valueOf(expectedScore), String.valueOf(newScore), String.valueOf(WORK_TTL_MS));
            return updated != null && updated > 0L;
        } catch (RuntimeException ex) {
            log.warn("recovery ready cas update failed runId={} member={}", runId, member, ex);
            return false;
        }
    }

    public boolean isReadyCasRemoved(TenantUser identity, String runId, long expectedScore) {
        String member = RunKeyScope.indexMember(identity, runId);
        try {
            Long removed = this.redis.execute(READY_CAS_REMOVE_SCRIPT, List.of(READY_KEY), member,
                    String.valueOf(expectedScore), String.valueOf(WORK_TTL_MS));
            return removed != null && removed > 0L;
        } catch (RuntimeException ex) {
            log.warn("recovery ready cas remove failed runId={} member={}", runId, member, ex);
            return false;
        }
    }

    public Double readyScore(TenantUser identity, String runId) {
        try {
            return this.redis.opsForZSet().score(READY_KEY, RunKeyScope.indexMember(identity, runId));
        } catch (RuntimeException ex) {
            log.warn("recovery ready score read failed runId={}", runId, ex);
            return null;
        }
    }

    public boolean isWorkIndexAdded(TenantUser identity, String runId) {
        String member = RunKeyScope.indexMember(identity, runId);
        try {
            Long added = this.redis.execute(INDEX_ADD_SCRIPT, List.of(WORK_INDEX_KEY), member,
                    String.valueOf(WORK_TTL_MS));
            return added != null && added > 0L;
        } catch (RuntimeException ex) {
            log.warn("recovery work index add failed runId={} member={}", runId, member, ex);
            return false;
        }
    }

    public boolean hasWorkIndex(TenantUser identity, String runId) {
        try {
            return this.redis.opsForZSet().score(WORK_INDEX_KEY, RunKeyScope.indexMember(identity, runId)) != null;
        } catch (RuntimeException ex) {
            log.warn("recovery work index membership read failed runId={}", runId, ex);
            return false;
        }
    }

    public boolean isWorkIndexRemoved(TenantUser identity, String runId) {
        String member = RunKeyScope.indexMember(identity, runId);
        try {
            Long removed = this.redis.execute(INDEX_REMOVE_SCRIPT, List.of(WORK_INDEX_KEY), member,
                    String.valueOf(WORK_TTL_MS));
            return removed != null && removed > 0L;
        } catch (RuntimeException ex) {
            log.warn("recovery work index remove failed runId={} member={}", runId, member, ex);
            return false;
        }
    }

    public ReadyPage pageReady(long cursorScore, String cursorMember, int pageSize) {
        return pageZset(READY_KEY, cursorScore, cursorMember, pageSize, true);
    }

    public ReadyPage pageWorkIndex(String cursorMember, int pageSize) {
        return pageZset(WORK_INDEX_KEY, 0L, cursorMember, pageSize, false);
    }

    private ReadyPage pageZset(String key, long cursorScore, String cursorMember, int pageSize,
                               boolean parseScore) {
        boolean hasCursor = cursorMember != null;
        try {
            List<?> result = this.redis.execute(READY_PAGE_SCRIPT, List.of(key),
                    hasCursor ? "1" : "0", String.valueOf(cursorScore), cursorMember == null ? "" : cursorMember,
                    String.valueOf(pageSize));
            if (result == null || result.size() < 3) {
                log.warn("recovery page returned malformed result key={}", key);
                return ReadyPage.empty();
            }
            long total = asLong(result.getFirst());
            long count = asLong(result.get(2));
            List<ReadyEntry> entries = new ArrayList<>();
            int index = 3;
            for (int i = 0; i < count && index + 1 < result.size(); i++) {
                String member = String.valueOf(result.get(index));
                String scoreText = String.valueOf(result.get(index + 1));
                index += 2;
                RunKeyScope.IndexRef ref = RunKeyScope.parseIndexMember(member);
                if (ref != null) {
                    long parsed = parseScore ? (long) Double.parseDouble(scoreText) : 0L;
                    entries.add(new ReadyEntry(ref.identity(), ref.runId(), member, parsed));
                }
            }
            return new ReadyPage(total, List.copyOf(entries));
        } catch (RuntimeException ex) {
            log.warn("recovery page failed key={}", key, ex);
            return ReadyPage.empty();
        }
    }

    public OfferStoreResult offerChain(long tenantId, long userId, String runId, RecoveryChain chain,
                                       boolean onlyIfAbsent, boolean guardActiveClaim, long nowMs) {
        String json;
        try {
            json = chain.toJson();
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException ex) {
            log.warn("recovery chain serialize failed runId={} chainKey={} type={}", runId, chain.chainKey(),
                    chain.type(), ex);
            return new OfferStoreResult(OfferStatus.REJECTED_PAYLOAD, 0L, 0L, "", 0L);
        }
        long trimmedDueAt = Math.max(1L, chain.dueAtMs());
        try {
            List<?> result = this.redis.execute(PER_RUN_OFFER_SCRIPT,
                    keys(tenantId, userId, runId), chain.chainKey(), json, String.valueOf(trimmedDueAt),
                    String.valueOf(MAX_CHAINS_PER_RUN), String.valueOf(MAX_PAYLOAD_BYTES),
                    String.valueOf(WORK_TTL_MS), String.valueOf(chain.businessGeneration()),
                    onlyIfAbsent ? "1" : "0", guardActiveClaim ? "1" : "0", String.valueOf(nowMs));
            return parseOffer(runId, chain, result);
        } catch (RuntimeException ex) {
            log.warn("recovery chain offer failed runId={} chainKey={} type={}", runId, chain.chainKey(),
                    chain.type(), ex);
            return new OfferStoreResult(OfferStatus.ERROR, 0L, 0L, "", 0L);
        }
    }

    private OfferStoreResult parseOffer(String runId, RecoveryChain chain, List<?> result) {
        if (CollectionUtils.isEmpty(result)) {
            log.warn("recovery chain offer returned malformed result runId={} chainKey={}", runId, chain.chainKey());
            return new OfferStoreResult(OfferStatus.ERROR, 0L, 0L, "", 0L);
        }
        long code = asLong(result.getFirst());
        long minDue = result.size() > 1 ? asLong(result.get(1)) : 0L;
        long claimUntil = result.size() > 2 ? asLong(result.get(2)) : 0L;
        String claimOwner = result.size() > 3 ? String.valueOf(result.get(3)) : "";
        long revision = result.size() > 4 ? asLong(result.get(4)) : 0L;
        if (code == 3L) {
            return new OfferStoreResult(OfferStatus.EXISTING, minDue, claimUntil, claimOwner, revision);
        }
        if (code == 4L) {
            return new OfferStoreResult(OfferStatus.IN_PROGRESS, minDue, claimUntil, claimOwner, revision);
        }
        if (code == -1L) {
            log.warn("recovery chain offer rejected: max chains per run reached runId={} chainKey={} type={} maxChains={}",
                    runId, chain.chainKey(), chain.type(), MAX_CHAINS_PER_RUN);
            return new OfferStoreResult(OfferStatus.REJECTED_CHAINS, 0L, 0L, "", 0L);
        }
        if (code == -2L) {
            log.warn("recovery chain offer rejected: payload limit reached runId={} chainKey={} type={} maxBytes={}",
                    runId, chain.chainKey(), chain.type(), MAX_PAYLOAD_BYTES);
            return new OfferStoreResult(OfferStatus.REJECTED_PAYLOAD, 0L, 0L, "", 0L);
        }
        return new OfferStoreResult(OfferStatus.OFFERED, minDue, claimUntil, claimOwner, revision);
    }

    public ClaimStoreResult claim(TenantUser identity, String runId, String owner, long nowMs) {
        try {
            List<?> result = this.redis.execute(PER_RUN_CLAIM_SCRIPT,
                    keys(identity.tenantId(), identity.userId(), runId), owner, String.valueOf(nowMs),
                    String.valueOf(CLAIM_TTL_MS), String.valueOf(MAX_BATCH_CHAINS), String.valueOf(WORK_TTL_MS));
            if (result == null || result.size() < 3) {
                return ClaimStoreResult.error();
            }
            long code = asLong(result.getFirst());
            long next = asLong(result.get(1));
            if (code == -1L) {
                return new ClaimStoreResult(ClaimStatus.NO_WORK, 0L, 0L, 0L, List.of(), List.of());
            }
            if (code == 0L) {
                return new ClaimStoreResult(ClaimStatus.CLAIMED_ACTIVE, 0L, 0L, next, List.of(), List.of());
            }
            if (code == -2L) {
                return new ClaimStoreResult(ClaimStatus.NOT_DUE, 0L, 0L, next, List.of(), List.of());
            }
            return parseClaim(runId, result, next);
        } catch (RuntimeException ex) {
            log.warn("recovery claim failed runId={} owner={}", runId, owner, ex);
            return ClaimStoreResult.error();
        }
    }

    private ClaimStoreResult parseClaim(String runId, List<?> result, long epoch) {
        long claimUntil = asLong(result.get(2));
        long count = asLong(result.get(3));
        List<RecoveryChain> chains = new ArrayList<>();
        List<InvalidClaim> invalid = new ArrayList<>();
        int index = 4;
        for (int i = 0; i < count && index + 2 < result.size(); i++) {
            String chainKey = String.valueOf(result.get(index));
            String payload = String.valueOf(result.get(index + 1));
            long revision = asLong(result.get(index + 2));
            index += 3;
            RecoveryChain chain = decodeClaimedChain(runId, chainKey, payload, revision);
            if (chain != null) {
                chains.add(chain);
            } else {
                invalid.add(new InvalidClaim(chainKey, revision));
            }
        }
        return new ClaimStoreResult(ClaimStatus.CLAIMED, epoch, claimUntil, 0L, List.copyOf(chains),
                List.copyOf(invalid));
    }

    public TransitionStoreResult discardInvalidChain(TenantUser identity, String runId, String owner, long epoch,
                                                     String chainKey, long expectedRevision) {
        try {
            List<?> result = this.redis.execute(PER_RUN_DISCARD_INVALID_SCRIPT,
                    keys(identity.tenantId(), identity.userId(), runId), owner, String.valueOf(epoch), chainKey,
                    String.valueOf(expectedRevision), String.valueOf(WORK_TTL_MS));
            if (CollectionUtils.isEmpty(result)) {
                log.warn("recovery discard invalid chain returned malformed result runId={} chainKey={}", runId,
                        chainKey);
                return TransitionStoreResult.rejected("MALFORMED");
            }
            long code = asLong(result.getFirst());
            if (code == 0L) {
                String reason = result.size() > 1 ? String.valueOf(result.get(1)) : "STALE_CLAIM";
                return TransitionStoreResult.rejected(reason);
            }
            boolean last = code == 1L;
            long minDue = result.size() > 1 ? asLong(result.get(1)) : 0L;
            long claimUntil = result.size() > 2 ? asLong(result.get(2)) : 0L;
            return new TransitionStoreResult(last ? TransitionStatus.REMOVED_LAST : TransitionStatus.APPLIED, last,
                    minDue, claimUntil, last ? 0 : 1, "OK");
        } catch (RuntimeException ex) {
            log.warn("recovery discard invalid chain failed runId={} chainKey={}", runId, chainKey, ex);
            return TransitionStoreResult.rejected("ERROR");
        }
    }

    private RecoveryChain decodeClaimedChain(String runId, String chainKey, String payload, long revision) {
        try {
            RecoveryChain chain = RecoveryChain.fromJson(payload);
            if (chain.isValid() && chain.chainKey().equals(chainKey)) {
                return chain.withPayloadRevision(revision);
            }
            log.warn("recovery claim returned invalid chain runId={} chainKey={} type={}", runId, chainKey,
                    chain.type());
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException ex) {
            log.warn("recovery claim chain decode failed runId={} chainKey={}", runId, chainKey, ex);
        }
        return null;
    }

    public TransitionStoreResult retryChain(TenantUser identity, String runId, String owner, long epoch,
                                            RecoveryChain chain) {
        String json;
        try {
            json = chain.toJson();
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException ex) {
            log.warn("recovery retry chain serialize failed runId={} chainKey={}", runId, chain.chainKey(), ex);
            return TransitionStoreResult.rejected("SERIALIZE");
        }
        try {
            List<?> result = this.redis.execute(PER_RUN_RETRY_SCRIPT,
                    keys(identity.tenantId(), identity.userId(), runId), owner, String.valueOf(epoch),
                    chain.chainKey(), json, String.valueOf(chain.dueAtMs()), String.valueOf(WORK_TTL_MS),
                    String.valueOf(chain.businessGeneration()), String.valueOf(MAX_PAYLOAD_BYTES),
                    String.valueOf(chain.payloadRevision()));
            return parseRetry(result, runId, chain.chainKey());
        } catch (RuntimeException ex) {
            log.warn("recovery retry failed runId={} chainKey={}", runId, chain.chainKey(), ex);
            return TransitionStoreResult.rejected("ERROR");
        }
    }

    private TransitionStoreResult parseRetry(List<?> result, String runId, String chainKey) {
        if (CollectionUtils.isEmpty(result)) {
            log.warn("recovery RETRY returned malformed result runId={} chainKey={}", runId, chainKey);
            return TransitionStoreResult.rejected("MALFORMED");
        }
        long code = asLong(result.getFirst());
        if (code == 0L) {
            String reason = result.size() > 1 ? String.valueOf(result.get(1)) : "STALE_CLAIM";
            return TransitionStoreResult.rejected(reason);
        }
        long minDue = result.size() > 1 ? asLong(result.get(1)) : 0L;
        long claimUntil = result.size() > 2 ? asLong(result.get(2)) : 0L;
        return new TransitionStoreResult(TransitionStatus.APPLIED, false, minDue, claimUntil, 0, "OK");
    }

    public TransitionStoreResult removeChain(TenantUser identity, String runId, String owner, long epoch,
                                             String chainKey, long businessGeneration, long expectedRevision) {
        try {
            List<?> result = this.redis.execute(PER_RUN_REMOVE_CHAIN_SCRIPT,
                    keys(identity.tenantId(), identity.userId(), runId), owner, String.valueOf(epoch), chainKey,
                    String.valueOf(businessGeneration), String.valueOf(WORK_TTL_MS),
                    String.valueOf(expectedRevision));
            TransitionStoreResult parsed = parseTransition(result, "REMOVE");
            if (!parsed.isApplied() || parsed.lastRemoved()) {
                return parsed;
            }
            return new TransitionStoreResult(TransitionStatus.REMOVED_REMAINING, false, parsed.minDueMs(),
                    parsed.claimUntilMs(), parsed.remaining(), parsed.reason());
        } catch (RuntimeException ex) {
            log.warn("recovery remove chain failed runId={} chainKey={}", runId, chainKey, ex);
            return TransitionStoreResult.rejected("ERROR");
        }
    }

    public ReleaseStoreResult releaseClaim(TenantUser identity, String runId, String owner, long epoch) {
        try {
            List<?> result = this.redis.execute(PER_RUN_RELEASE_SCRIPT,
                    keys(identity.tenantId(), identity.userId(), runId), owner, String.valueOf(epoch),
                    String.valueOf(WORK_TTL_MS));
            if (CollectionUtils.isEmpty(result)) {
                return new ReleaseStoreResult(false, 0L, false);
            }
            long code = asLong(result.getFirst());
            long minDue = result.size() > 1 ? asLong(result.get(1)) : 0L;
            boolean workRemaining = result.size() > 2 && asLong(result.get(2)) > 0L;
            return new ReleaseStoreResult(code == 1L, minDue, workRemaining);
        } catch (RuntimeException ex) {
            log.warn("recovery release claim failed runId={} owner={} epoch={}", runId, owner, epoch, ex);
            return new ReleaseStoreResult(false, 0L, false);
        }
    }

    public CancelStoreResult cancelChain(TenantUser identity, String runId, String chainKey,
                                         long businessGeneration) {
        try {
            List<?> result = this.redis.execute(PER_RUN_CANCEL_CHAIN_SCRIPT,
                    keys(identity.tenantId(), identity.userId(), runId), chainKey,
                    String.valueOf(businessGeneration), String.valueOf(WORK_TTL_MS));
            if (CollectionUtils.isEmpty(result)) {
                return CancelStoreResult.notFound();
            }
            long code = asLong(result.getFirst());
            if (code == 0L) {
                return new CancelStoreResult(CancelStatus.NOT_FOUND, false, 0L, 0, 0L);
            }
            if (code == -1L) {
                return new CancelStoreResult(CancelStatus.GENERATION_MISMATCH, false, 0L, 0, 0L);
            }
            boolean last = asLong(result.get(1)) == 1L;
            long minDue = result.size() > 2 ? asLong(result.get(2)) : 0L;
            int remaining = result.size() > 3 ? (int) asLong(result.get(3)) : 0;
            long claimUntil = result.size() > 4 ? asLong(result.get(4)) : 0L;
            return new CancelStoreResult(CancelStatus.CANCELLED, last, minDue, remaining, claimUntil);
        } catch (RuntimeException ex) {
            log.warn("recovery cancel chain failed runId={} chainKey={}", runId, chainKey, ex);
            return new CancelStoreResult(CancelStatus.ERROR, false, 0L, 0, 0L);
        }
    }

    public boolean isClaimVerified(TenantUser identity, String runId, String owner, long epoch, String chainKey,
                                   long businessGeneration, long expectedRevision) {
        Long verified;
        try {
            verified = this.redis.execute(PER_RUN_VERIFY_CLAIM_SCRIPT,
                    List.of(payloadKey(identity.tenantId(), identity.userId(), runId),
                            claimKey(identity.tenantId(), identity.userId(), runId)),
                    owner, String.valueOf(epoch), chainKey, String.valueOf(businessGeneration),
                    String.valueOf(expectedRevision));
        } catch (RuntimeException ex) {
            log.warn("recovery verify claim failed runId={} chainKey={} (state unknown, fail closed)", runId, chainKey, ex);
            throw new AiStateUnavailableException(
                    "Failed to verify recovery work claim state runId=" + runId + " chainKey=" + chainKey, ex);
        }
        if (verified == null) {
            log.warn("recovery verify claim returned null runId={} chainKey={} (state unknown, fail closed)",
                    runId, chainKey);
            throw new AiStateUnavailableException(
                    "Recovery work claim verification returned no result runId=" + runId + " chainKey=" + chainKey);
        }
        return verified > 0L;
    }

    public String readGeneration(TenantUser identity, String runId, String chainKey) {
        if (identity == null || StringUtils.isBlank(runId) || StringUtils.isBlank(chainKey)) {
            return null;
        }
        try {
            Object value = this.redis.opsForHash().get(claimKey(identity.tenantId(), identity.userId(), runId),
                    "generation:" + chainKey);
            return value == null ? null : String.valueOf(value);
        } catch (RuntimeException ex) {
            log.warn("recovery chain generation read failed runId={} chainKey={}", runId, chainKey, ex);
            return null;
        }
    }

    public Map<String, String> listChainGenerations(TenantUser identity, String runId) {
        if (identity == null || StringUtils.isBlank(runId)) {
            return Map.of();
        }
        try {
            String payloadKey = payloadKey(identity.tenantId(), identity.userId(), runId);
            Set<Object> chainKeys = this.redis.opsForHash().keys(payloadKey);
            if (CollectionUtils.isEmpty(chainKeys)) {
                return Map.of();
            }
            String claimKey = claimKey(identity.tenantId(), identity.userId(), runId);
            Map<String, String> generations = new LinkedHashMap<>();
            for (Object rawKey : chainKeys) {
                String chainKey = String.valueOf(rawKey);
                Object gen = this.redis.opsForHash().get(claimKey, "generation:" + chainKey);
                if (gen != null) {
                    generations.put(chainKey, String.valueOf(gen));
                }
            }
            return generations;
        } catch (RuntimeException ex) {
            log.warn("recovery chain list failed runId={}", runId, ex);
            return Map.of();
        }
    }

    public WorkReadResult readWork(TenantUser identity, String runId) {
        try {
            List<?> result = this.redis.execute(PER_RUN_READ_SCRIPT,
                    keys(identity.tenantId(), identity.userId(), runId));
            if (CollectionUtils.isEmpty(result)) {
                log.warn("recovery work read returned malformed result runId={}", runId);
                return WorkReadResult.error();
            }
            long exists = asLong(result.getFirst());
            if (exists == 0L) {
                return WorkReadResult.absent();
            }
            long minDue = result.size() > 1 ? asLong(result.get(1)) : 0L;
            long claimUntil = result.size() > 2 ? asLong(result.get(2)) : 0L;
            int chains = result.size() > 3 ? (int) asLong(result.get(3)) : 0;
            return new WorkReadResult(WorkReadStatus.EXISTS, minDue, claimUntil, chains);
        } catch (RuntimeException ex) {
            log.warn("recovery work read failed runId={} (treated as uncertain, fail closed)", runId, ex);
            return WorkReadResult.error();
        }
    }

    private TransitionStoreResult parseTransition(List<?> result, String operation) {
        if (CollectionUtils.isEmpty(result)) {
            log.warn("recovery {} returned malformed result", operation);
            return TransitionStoreResult.rejected("MALFORMED");
        }
        long code = asLong(result.getFirst());
        if (code == 0L) {
            String reason = result.size() > 1 ? String.valueOf(result.get(1)) : "STALE_CLAIM";
            return TransitionStoreResult.rejected(reason);
        }
        boolean last = code == 1L;
        long minDue = result.size() > 1 ? asLong(result.get(1)) : 0L;
        long claimUntil = result.size() > 2 ? asLong(result.get(2)) : 0L;
        int remaining = result.size() > 3 ? (int) asLong(result.get(3)) : 0;
        return new TransitionStoreResult(last ? TransitionStatus.REMOVED_LAST : TransitionStatus.APPLIED, last,
                minDue, claimUntil, remaining, "OK");
    }

    private static long asLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        String text = String.valueOf(value);
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException ex) {
            try {
                return (long) Double.parseDouble(text);
            } catch (NumberFormatException doubleEx) {
                doubleEx.addSuppressed(ex);
                log.warn("recovery work script returned a non-numeric value (fail closed)", doubleEx);
                throw new IllegalStateException("Malformed recovery work numeric result", doubleEx);
            }
        }
    }

    public record ReadyEntry(TenantUser identity, String runId, String member, long score) {
    }

    public record ReadyPage(long total, List<ReadyEntry> entries) {

        public static ReadyPage empty() {
            return new ReadyPage(0L, List.of());
        }
    }

    public record ReadyReserveResult(ReadyReserveStatus status) {

        public static ReadyReserveResult full() {
            return new ReadyReserveResult(ReadyReserveStatus.FULL);
        }

        public static ReadyReserveResult existing() {
            return new ReadyReserveResult(ReadyReserveStatus.EXISTING);
        }

        public static ReadyReserveResult reservedNew() {
            return new ReadyReserveResult(ReadyReserveStatus.RESERVED_NEW);
        }

        public static ReadyReserveResult error() {
            return new ReadyReserveResult(ReadyReserveStatus.ERROR);
        }

        @JsonIgnore
        public boolean isAccepted() {
            return this.status == ReadyReserveStatus.EXISTING || this.status == ReadyReserveStatus.RESERVED_NEW;
        }

        @JsonIgnore
        public boolean isReservedNewMember() {
            return this.status == ReadyReserveStatus.RESERVED_NEW;
        }
    }

    public enum ReadyReserveStatus {
        FULL, EXISTING, RESERVED_NEW, ERROR
    }

    public enum OfferStatus {
        OFFERED, EXISTING, IN_PROGRESS, REJECTED_CHAINS, REJECTED_PAYLOAD, ERROR
    }

    public record OfferStoreResult(OfferStatus status, long minDueMs, long claimUntilMs, String claimOwner,
                                   long revision) {
    }

    public enum ClaimStatus {
        CLAIMED, CLAIMED_ACTIVE, NOT_DUE, NO_WORK, ERROR
    }

    public record InvalidClaim(String chainKey, long revision) {
    }

    public record ClaimStoreResult(ClaimStatus status, long epoch, long claimUntilMs, long nextDueMs,
                                   List<RecoveryChain> chains, List<InvalidClaim> invalidChains) {

        public static ClaimStoreResult error() {
            return new ClaimStoreResult(ClaimStatus.ERROR, 0L, 0L, 0L, List.of(), List.of());
        }
    }

    public enum TransitionStatus {
        APPLIED, REMOVED_LAST, REMOVED_REMAINING, REJECTED
    }

    public record TransitionStoreResult(TransitionStatus status, boolean lastRemoved, long minDueMs,
                                        long claimUntilMs, int remaining, String reason) {

        public static TransitionStoreResult rejected(String reason) {
            return new TransitionStoreResult(TransitionStatus.REJECTED, false, 0L, 0L, 0, reason);
        }

        @JsonIgnore
        public boolean isApplied() {
            return this.status != TransitionStatus.REJECTED;
        }
    }

    public record ReleaseStoreResult(boolean released, long minDueMs, boolean workRemaining) {
    }

    public enum CancelStatus {
        CANCELLED, NOT_FOUND, GENERATION_MISMATCH, ERROR
    }

    public record CancelStoreResult(CancelStatus status, boolean lastRemoved, long minDueMs, int remaining,
                                    long claimUntilMs) {

        public static CancelStoreResult notFound() {
            return new CancelStoreResult(CancelStatus.NOT_FOUND, false, 0L, 0, 0L);
        }
    }

    public enum WorkReadStatus {
        EXISTS, ABSENT, ERROR
    }

    public record WorkReadResult(WorkReadStatus status, long minDueMs, long claimUntilMs, int chains) {

        public static WorkReadResult absent() {
            return new WorkReadResult(WorkReadStatus.ABSENT, 0L, 0L, 0);
        }

        public static WorkReadResult error() {
            return new WorkReadResult(WorkReadStatus.ERROR, 0L, 0L, 0);
        }

        @JsonIgnore
        public boolean hasExistingWork() {
            return this.status == WorkReadStatus.EXISTS;
        }

        @JsonIgnore
        public boolean isFailed() {
            return this.status == WorkReadStatus.ERROR;
        }
    }

}
