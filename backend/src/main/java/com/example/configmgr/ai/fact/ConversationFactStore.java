package com.example.configmgr.ai.fact;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.ProtocolJson;
import com.example.configmgr.ai.memory.SessionKeyCodec;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunIdentityScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.AiStateUnavailableException;
import com.fasterxml.jackson.core.JsonProcessingException;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 会话事实存储契约（B1，目标替换实现；B2 才接生产）。
 *
 * <p>所有会话键使用 {@code ai:v1:{c:<conversationId>}} 同槽；owner 写入 meta，键名不携带
 * tenant/user。所有写路径在同一 Lua/CAS 内完成 guard、过期检查、写入与 TTL 设置；
 * standalone 与 Cluster 走同一套命令。
 */
@Slf4j
public class ConversationFactStore {

    public static final String PREFIX = "ai:v1:";

    public static final int SCHEMA_VERSION = 1;

    /**
     * meta-only owner 校验结果：正常不存在、跨身份、过期与清理中都由结果值表达，不进入异常路径。
     */
    public enum OwnerAccess {

        OWNED, NOT_FOUND, EXPIRED, PURGING

    }

    static final int BATCH_SIZE = 64;

    static final Duration META_GRACE = Duration.ofMinutes(5);

    static final Duration CONTENT_GRACE = Duration.ofMinutes(30);

    static final Duration GUARD_TTL = Duration.ofHours(48);

    static final Duration THROTTLE_TTL = Duration.ofSeconds(60);

    private static final String DUE_KEY = PREFIX + "due";

    /**
     * KEYS: meta, turns, turn, guard。
     * ARGV: tenant, user, now, createExpiresAt, metaGrace, contentGrace, turnId, factJson,
     * requestedEpoch, clientRequestId。
     */
    private static final RedisScript<Long> CREATE_SCRIPT = new DefaultRedisScript<>("""
            -- FACT_CREATE
            if redis.call('EXISTS', KEYS[2]) == 1 then return -1 end
            local owner = redis.call('HGET', KEYS[1], 'tenantId')
            if owner then
              if owner ~= ARGV[1] or redis.call('HGET', KEYS[1], 'userId') ~= ARGV[2] then return -2 end
              if redis.call('HGET', KEYS[1], 'schemaVersion') ~= '1' then return -3 end
              return 0
            end
            redis.call('HSET', KEYS[1], 'tenantId', ARGV[1], 'userId', ARGV[2],
              'createdAt', ARGV[3], 'lastUserActivityAt', ARGV[3], 'expiresAt', ARGV[4],
              'state', 'ACTIVE', 'schemaVersion', '1', 'epoch', '1', 'version', '0',
              'turnSeq', '0', 'messageSeq', '0')
            redis.call('PEXPIRE', KEYS[1], ARGV[5])
            return 1
            """, Long.class);

    private static final RedisScript<Long> APPEND_SCRIPT = new DefaultRedisScript<>("""
            -- FACT_APPEND
            -- CLAIM_GATE: KEYS[5]=会话 claim 键, ARGV[11]=期望值（- = 不校验）
            if ARGV[11] ~= '-' and redis.call('GET', KEYS[5]) ~= ARGV[11] then return -13 end
            if redis.call('EXISTS', KEYS[4]) == 1 then return -1 end
            local now = tonumber(ARGV[3])
            local expiresAt = tonumber(redis.call('HGET', KEYS[1], 'expiresAt'))
            if not expiresAt then return -2 end
            if now >= expiresAt then return -5 end
            if redis.call('HGET', KEYS[1], 'tenantId') ~= ARGV[1]
               or redis.call('HGET', KEYS[1], 'userId') ~= ARGV[2] then return -2 end
            if redis.call('HGET', KEYS[1], 'schemaVersion') ~= '1' then return -6 end
            local currentEpoch = tonumber(redis.call('HGET', KEYS[1], 'epoch')) or 1
            local clientRequestId = ARGV[10]
            if clientRequestId ~= '' then
              local requestKey = 'req:' .. clientRequestId
              local prior = redis.call('HGET', KEYS[1], requestKey)
              if prior then
                if prior ~= ARGV[7] then return -3 end
                return tonumber(redis.call('HGET', KEYS[3], 'epoch')) or currentEpoch
              end
            end
            local requestedEpoch = tonumber(ARGV[9])
            if requestedEpoch <= 0 or requestedEpoch ~= currentEpoch then return -4 end
            local fact = cjson.decode(ARGV[8])
            local calls = {}
            local results = {}
            local previousKind = nil
            local previousId = nil
            if type(fact.messages) == 'table' then
              for _, message in ipairs(fact.messages) do
                if type(message.parts) == 'table' then
                  for _, part in ipairs(message.parts) do
                    local kind = part.kind
                    local partId = part.partId
                    if kind == 'tool_call' then
                      if calls[partId] then return -10 end
                      local priorTurn = redis.call('HGET', KEYS[1], 'tool:' .. partId)
                      if priorTurn and priorTurn ~= ARGV[7] then return -7 end
                      calls[partId] = true
                    elseif kind == 'tool_result' or kind == 'artifact_ref' then
                      if results[partId] then return -8 end
                      if not calls[partId] then return -9 end
                      if previousKind ~= 'tool_call' or previousId ~= partId then return -12 end
                      results[partId] = true
                    end
                    previousKind = kind
                    previousId = partId
                  end
                end
              end
            end
            if fact.status == 'DONE' or fact.status == 'FINAL' then
              for partId in pairs(calls) do
                if not results[partId] then
                  if not redis.call('HGET', KEYS[1], 'pendingTool:' .. partId) then return -11 end
                end
              end
            end
            local nextEpoch = currentEpoch + 1
            local seq = redis.call('HINCRBY', KEYS[1], 'turnSeq', 1)
            fact.turnSeq = seq
            fact.epoch = nextEpoch
            if type(fact.messages) == 'table' then
              for i, message in ipairs(fact.messages) do
                message.messageSeq = i
                if type(message.parts) == 'table' then
                  for j, part in ipairs(message.parts) do part.partSeq = j end
                end
              end
            end
            redis.call('HSET', KEYS[3], 'fact', cjson.encode(fact), 'turnSeq', seq, 'epoch', nextEpoch)
            redis.call('ZADD', KEYS[2], seq, ARGV[7])
            for partId in pairs(calls) do
              redis.call('HSET', KEYS[1], 'tool:' .. partId, ARGV[7])
            end
            if clientRequestId ~= '' then
              redis.call('HSET', KEYS[1], 'req:' .. clientRequestId, ARGV[7])
            end
            redis.call('HSET', KEYS[1], 'epoch', nextEpoch)
            redis.call('HINCRBY', KEYS[1], 'version', 1)
            redis.call('PEXPIRE', KEYS[1], expiresAt + tonumber(ARGV[5]) - now)
            redis.call('PEXPIRE', KEYS[2], expiresAt + tonumber(ARGV[6]) - now)
            redis.call('PEXPIRE', KEYS[3], expiresAt + tonumber(ARGV[6]) - now)
            return nextEpoch
            """, Long.class);

    /**
     * 同一 turnId 的完整替换（B1 same-turn replace）：owner/epoch/status/schema/guard 与
     * tool 配对校验同 {@link #APPEND_SCRIPT}；同一 turn 已存在时保留其 turnSeq，不再递增，
     * 也不再按 {@code tool:<partId> != clientRequestId} 拒绝同 turn 的 tool_call。
     *
     * <p>KEYS/ARGV 与 {@link #APPEND_SCRIPT} 相同。
     */
    private static final RedisScript<Long> REPLACE_SCRIPT = new DefaultRedisScript<>("""
            -- FACT_REPLACE
            -- CLAIM_GATE: KEYS[5]=会话 claim 键, ARGV[11]=期望值（- = 不校验）
            if ARGV[11] ~= '-' and redis.call('GET', KEYS[5]) ~= ARGV[11] then return -13 end
            if redis.call('EXISTS', KEYS[4]) == 1 then return -1 end
            local now = tonumber(ARGV[3])
            local expiresAt = tonumber(redis.call('HGET', KEYS[1], 'expiresAt'))
            if not expiresAt then return -2 end
            if now >= expiresAt then return -5 end
            if redis.call('HGET', KEYS[1], 'tenantId') ~= ARGV[1]
               or redis.call('HGET', KEYS[1], 'userId') ~= ARGV[2] then return -2 end
            if redis.call('HGET', KEYS[1], 'schemaVersion') ~= '1' then return -6 end
            local currentEpoch = tonumber(redis.call('HGET', KEYS[1], 'epoch')) or 1
            local requestedEpoch = tonumber(ARGV[9])
            if requestedEpoch <= 0 or requestedEpoch ~= currentEpoch then return -4 end
            local fact = cjson.decode(ARGV[8])
            local calls = {}
            local results = {}
            local previousKind = nil
            local previousId = nil
            if type(fact.messages) == 'table' then
              for _, message in ipairs(fact.messages) do
                if type(message.parts) == 'table' then
                  for _, part in ipairs(message.parts) do
                    local kind = part.kind
                    local partId = part.partId
                    if kind == 'tool_call' then
                      if calls[partId] then return -10 end
                      local priorTurn = redis.call('HGET', KEYS[1], 'tool:' .. partId)
                      if priorTurn and priorTurn ~= ARGV[7] then return -7 end
                      calls[partId] = true
                    elseif kind == 'tool_result' or kind == 'artifact_ref' then
                      if results[partId] then return -8 end
                      if not calls[partId] then return -9 end
                      if previousKind ~= 'tool_call' or previousId ~= partId then return -12 end
                      results[partId] = true
                    end
                    previousKind = kind
                    previousId = partId
                  end
                end
              end
            end
            if fact.status == 'DONE' or fact.status == 'FINAL' then
              for partId in pairs(calls) do
                if not results[partId] then
                  if not redis.call('HGET', KEYS[1], 'pendingTool:' .. partId) then return -11 end
                end
              end
            end
            local nextEpoch = currentEpoch + 1
            local seq = tonumber(redis.call('HGET', KEYS[3], 'turnSeq'))
            if not seq then
              seq = redis.call('HINCRBY', KEYS[1], 'turnSeq', 1)
            end
            fact.turnSeq = seq
            fact.epoch = nextEpoch
            if type(fact.messages) == 'table' then
              for i, message in ipairs(fact.messages) do
                message.messageSeq = i
                if type(message.parts) == 'table' then
                  for j, part in ipairs(message.parts) do part.partSeq = j end
                end
              end
            end
            redis.call('HSET', KEYS[3], 'fact', cjson.encode(fact), 'turnSeq', seq, 'epoch', nextEpoch)
            redis.call('ZADD', KEYS[2], seq, ARGV[7])
            for partId in pairs(calls) do
              redis.call('HSET', KEYS[1], 'tool:' .. partId, ARGV[7])
            end
            if ARGV[10] ~= '' then
              redis.call('HSET', KEYS[1], 'req:' .. ARGV[10], ARGV[7])
            end
            redis.call('HSET', KEYS[1], 'epoch', nextEpoch)
            redis.call('HINCRBY', KEYS[1], 'version', 1)
            redis.call('PEXPIRE', KEYS[1], expiresAt + tonumber(ARGV[5]) - now)
            redis.call('PEXPIRE', KEYS[2], expiresAt + tonumber(ARGV[6]) - now)
            redis.call('PEXPIRE', KEYS[3], expiresAt + tonumber(ARGV[6]) - now)
            return nextEpoch
            """, Long.class);

    /**
     * KEYS: meta, turns, guard, turn:*（≤64）, summary, feedback, pending, artifactRefs。
     * ARGV: now, sessionTtl, metaGrace, turnCount, contentGrace。
     */
    private static final RedisScript<Long> TOUCH_SCRIPT = new DefaultRedisScript<>("""
            -- FACT_TOUCH
            if redis.call('EXISTS', KEYS[3]) == 1 then return -1 end
            if redis.call('HGET', KEYS[1], 'schemaVersion') ~= '1' then return -3 end
            local activity = tonumber(ARGV[1])
            local now = tonumber(ARGV[2])
            local current = tonumber(redis.call('HGET', KEYS[1], 'expiresAt'))
            if not current or now >= current then return -2 end
            local effective = current
            local proposed = activity + tonumber(ARGV[3])
            if proposed > current then
              redis.call('HSET', KEYS[1], 'lastUserActivityAt', ARGV[1], 'expiresAt', proposed)
              effective = proposed
            end
            local metaTtl = effective + tonumber(ARGV[4]) - now
            redis.call('PEXPIRE', KEYS[1], metaTtl)
            redis.call('PEXPIRE', KEYS[2], metaTtl)
            local turnCount = tonumber(ARGV[5])
            for i = 4, 3 + turnCount do redis.call('PEXPIRE', KEYS[i], metaTtl) end
            local contentTtl = effective + tonumber(ARGV[6]) - now
            for i = 4 + turnCount, #KEYS do redis.call('PEXPIRE', KEYS[i], contentTtl) end
            return 1
            """, Long.class);

    /**
     * KEYS: meta, summary, guard。ARGV: viewJson, coveredSeq, now, contentGrace。
     */
    private static final RedisScript<Long> SUMMARY_PUT_SCRIPT = new DefaultRedisScript<>("""
            -- FACT_SUMMARY_PUT
            if redis.call('EXISTS', KEYS[3]) == 1 then return -1 end
            local now = tonumber(ARGV[3])
            local expiresAt = tonumber(redis.call('HGET', KEYS[1], 'expiresAt'))
            if not expiresAt or now >= expiresAt then return -2 end
            local epoch = tonumber(redis.call('HGET', KEYS[1], 'epoch'))
            if tonumber(ARGV[5]) <= 0 or tonumber(ARGV[5]) ~= epoch then return -4 end
            local current = tonumber(redis.call('HGET', KEYS[2], 'coveredSeq'))
            if current and tonumber(ARGV[2]) < current then return -3 end
            redis.call('HSET', KEYS[2], 'view', ARGV[1], 'coveredSeq', ARGV[2])
            redis.call('PEXPIRE', KEYS[2], expiresAt + tonumber(ARGV[4]) - now)
            redis.call('HSET', KEYS[1], 'epoch', epoch + 1)
            redis.call('HINCRBY', KEYS[1], 'version', 1)
            return epoch + 1
            """, Long.class);

    /**
     * KEYS: meta, summary, guard。ARGV: coveredSeq, now, contentGrace。
     */
    private static final RedisScript<Long> SUMMARY_ADVANCE_SCRIPT = new DefaultRedisScript<>("""
            -- FACT_SUMMARY_ADVANCE
            if redis.call('EXISTS', KEYS[3]) == 1 then return -1 end
            local now = tonumber(ARGV[2])
            local expiresAt = tonumber(redis.call('HGET', KEYS[1], 'expiresAt'))
            if not expiresAt or now >= expiresAt then return -2 end
            local epoch = tonumber(redis.call('HGET', KEYS[1], 'epoch'))
            if tonumber(ARGV[4]) <= 0 or tonumber(ARGV[4]) ~= epoch then return -4 end
            if redis.call('HEXISTS', KEYS[2], 'view') == 0 then return -3 end
            local current = tonumber(redis.call('HGET', KEYS[2], 'coveredSeq')) or 0
            if tonumber(ARGV[1]) <= current then return epoch end
            redis.call('HSET', KEYS[2], 'coveredSeq', ARGV[1])
            redis.call('PEXPIRE', KEYS[2], expiresAt + tonumber(ARGV[3]) - now)
            redis.call('HSET', KEYS[1], 'epoch', epoch + 1)
            redis.call('HINCRBY', KEYS[1], 'version', 1)
            return epoch + 1
            """, Long.class);

    /**
     * KEYS: meta, feedback, guard。
     * ARGV: messageId, feedbackId, rating, reasonCode, createdAt, now, contentGrace。
     */
    private static final RedisScript<Long> FEEDBACK_PUT_SCRIPT = new DefaultRedisScript<>("""
            -- FACT_FEEDBACK_PUT
            if redis.call('EXISTS', KEYS[3]) == 1 then return -1 end
            local now = tonumber(ARGV[6])
            local expiresAt = tonumber(redis.call('HGET', KEYS[1], 'expiresAt'))
            if not expiresAt or now >= expiresAt then return -2 end
            local epoch = tonumber(redis.call('HGET', KEYS[1], 'epoch'))
            if tonumber(ARGV[8]) <= 0 or tonumber(ARGV[8]) ~= epoch then return -4 end
            local ttl = expiresAt + tonumber(ARGV[7]) - now
            local existingRaw = redis.call('HGET', KEYS[2], ARGV[1])
            if existingRaw then
              local existing = cjson.decode(existingRaw)
              if tonumber(existing.rating) == tonumber(ARGV[3])
                 and tostring(existing.reasonCode or '') == tostring(ARGV[4] or '') then
                redis.call('PEXPIRE', KEYS[2], ttl)
                return epoch
              end
              redis.call('HSET', KEYS[2], ARGV[1], cjson.encode({
                feedbackId = existing.feedbackId or ARGV[2],
                messageId = ARGV[1],
                rating = tonumber(ARGV[3]),
                reasonCode = ARGV[4],
                createdAt = existing.createdAt or ARGV[5]
              }))
            else
              redis.call('HSET', KEYS[2], ARGV[1], cjson.encode({
                feedbackId = ARGV[2],
                messageId = ARGV[1],
                rating = tonumber(ARGV[3]),
                reasonCode = ARGV[4],
                createdAt = ARGV[5]
              }))
            end
            redis.call('PEXPIRE', KEYS[2], ttl)
            redis.call('HSET', KEYS[1], 'epoch', epoch + 1)
            redis.call('HINCRBY', KEYS[1], 'version', 1)
            return epoch + 1
            """, Long.class);

    /**
     * KEYS: meta, feedback, guard。ARGV: messageId, now, contentGrace, expectedEpoch。
     */
    private static final RedisScript<Long> FEEDBACK_REMOVE_SCRIPT = new DefaultRedisScript<>("""
            -- FACT_FEEDBACK_REMOVE
            if redis.call('EXISTS', KEYS[3]) == 1 then return -1 end
            local now = tonumber(ARGV[2])
            local expiresAt = tonumber(redis.call('HGET', KEYS[1], 'expiresAt'))
            if not expiresAt or now >= expiresAt then return -2 end
            local epoch = tonumber(redis.call('HGET', KEYS[1], 'epoch'))
            if tonumber(ARGV[4]) <= 0 or tonumber(ARGV[4]) ~= epoch then return -4 end
            local removed = redis.call('HDEL', KEYS[2], ARGV[1])
            if redis.call('EXISTS', KEYS[2]) == 1 then
              redis.call('PEXPIRE', KEYS[2], expiresAt + tonumber(ARGV[3]) - now)
            end
            if removed == 0 then return epoch end
            redis.call('HSET', KEYS[1], 'epoch', epoch + 1)
            redis.call('HINCRBY', KEYS[1], 'version', 1)
            return epoch + 1
            """, Long.class);

    /**
     * KEYS: meta, pending, guard, 会话claim。
     * ARGV: cardId, cardJson, status, now, contentGrace, expectedEpoch, toolCallId, 期望会话claim。
     */
    private static final RedisScript<Long> PENDING_PUT_SCRIPT = new DefaultRedisScript<>("""
            -- FACT_PENDING_PUT
            -- CLAIM_GATE: KEYS[4]=会话 claim 键, ARGV[8]=期望值（- = 不校验）
            if ARGV[8] ~= '-' and redis.call('GET', KEYS[4]) ~= ARGV[8] then return -13 end
            if redis.call('EXISTS', KEYS[3]) == 1 then return -1 end
            local now = tonumber(ARGV[4])
            local expiresAt = tonumber(redis.call('HGET', KEYS[1], 'expiresAt'))
            if not expiresAt or now >= expiresAt then return -2 end
            local epoch = tonumber(redis.call('HGET', KEYS[1], 'epoch'))
            if tonumber(ARGV[6]) <= 0 or tonumber(ARGV[6]) ~= epoch then return -4 end
            if ARGV[3] ~= 'PENDING' then return -3 end
            if redis.call('HEXISTS', KEYS[2], ARGV[1]) == 1 then return epoch end
            redis.call('HSET', KEYS[2], ARGV[1], ARGV[2])
            if ARGV[7] ~= '' then
              redis.call('HSET', KEYS[1], 'pendingTool:' .. ARGV[7], ARGV[1])
            end
            redis.call('PEXPIRE', KEYS[2], expiresAt + tonumber(ARGV[5]) - now)
            redis.call('HSET', KEYS[1], 'epoch', epoch + 1)
            redis.call('HINCRBY', KEYS[1], 'version', 1)
            return epoch + 1
            """, Long.class);

    /**
     * KEYS: meta, pending, guard, 会话claim。ARGV: cardId, status, decision, now, contentGrace, expectedEpoch, 期望claim。
     */
    private static final RedisScript<Long> PENDING_CLOSE_SCRIPT = new DefaultRedisScript<>("""
            -- FACT_PENDING_CLOSE
            -- CLAIM_GATE: KEYS[4]=会话 claim 键, ARGV[7]=期望值（- = 不校验）
            if ARGV[7] ~= '-' and redis.call('GET', KEYS[4]) ~= ARGV[7] then return -13 end
            if redis.call('EXISTS', KEYS[3]) == 1 then return -1 end
            local now = tonumber(ARGV[4])
            local expiresAt = tonumber(redis.call('HGET', KEYS[1], 'expiresAt'))
            if not expiresAt or now >= expiresAt then return -2 end
            local epoch = tonumber(redis.call('HGET', KEYS[1], 'epoch'))
            if tonumber(ARGV[6]) <= 0 or tonumber(ARGV[6]) ~= epoch then return -4 end
            local raw = redis.call('HGET', KEYS[2], ARGV[1])
            if not raw then return -3 end
            local card = cjson.decode(raw)
            if card.status ~= 'PENDING' then return epoch end
            card.status = ARGV[2]
            card.decision = ARGV[3]
            redis.call('HSET', KEYS[2], ARGV[1], cjson.encode(card))
            if card.toolCallId and card.toolCallId ~= '' then
              redis.call('HDEL', KEYS[1], 'pendingTool:' .. card.toolCallId)
            end
            redis.call('PEXPIRE', KEYS[2], expiresAt + tonumber(ARGV[5]) - now)
            redis.call('HSET', KEYS[1], 'epoch', epoch + 1)
            redis.call('HINCRBY', KEYS[1], 'version', 1)
            return epoch + 1
            """, Long.class);

    /**
     * 版本化卡关闭（显式用户决策）：KEYS meta/pending/guard/会话claim。
     * ARGV: cardId, status, decision, now, contentGrace, expectedEpoch, expectedVersion, 期望claim。
     * 返回新 epoch；-3 卡缺失（陈旧）、-5 版本不匹配、-6 已终态且非精确重放（陈旧）。
     * 精确重放返回首次关闭结果，不重复写、不推进 epoch。
     */
    private static final RedisScript<Long> PENDING_CLOSE_VERSIONED_SCRIPT = new DefaultRedisScript<>("""
            -- FACT_PENDING_CLOSE_VERSIONED
            -- CLAIM_GATE: KEYS[4]=会话 claim 键, ARGV[8]=期望值（- = 不校验）
            if ARGV[8] ~= '-' and redis.call('GET', KEYS[4]) ~= ARGV[8] then return -13 end
            if redis.call('EXISTS', KEYS[3]) == 1 then return -1 end
            local now = tonumber(ARGV[4])
            local expiresAt = tonumber(redis.call('HGET', KEYS[1], 'expiresAt'))
            if not expiresAt or now >= expiresAt then return -2 end
            local epoch = tonumber(redis.call('HGET', KEYS[1], 'epoch'))
            local raw = redis.call('HGET', KEYS[2], ARGV[1])
            if not raw then return -3 end
            local card = cjson.decode(raw)
            local expectedVersion = tonumber(ARGV[7])
            local cardVersion = tonumber(card.version) or 0
            if card.status ~= 'PENDING' then
              if card.status == ARGV[2] and cardVersion == expectedVersion then
                return tonumber(redis.call('HGET', KEYS[1], 'cardClosedEpoch:' .. ARGV[1])) or epoch
              end
              return -6
            end
            if tonumber(ARGV[6]) <= 0 or tonumber(ARGV[6]) ~= epoch then return -4 end
            if cardVersion ~= expectedVersion then return -5 end
            card.status = ARGV[2]
            card.decision = ARGV[3]
            redis.call('HSET', KEYS[2], ARGV[1], cjson.encode(card))
            redis.call('HSET', KEYS[1], 'cardClosedEpoch:' .. ARGV[1], epoch + 1)
            if card.toolCallId and card.toolCallId ~= '' then
              redis.call('HDEL', KEYS[1], 'pendingTool:' .. card.toolCallId)
            end
            redis.call('PEXPIRE', KEYS[2], expiresAt + tonumber(ARGV[5]) - now)
            redis.call('HSET', KEYS[1], 'epoch', epoch + 1)
            redis.call('HINCRBY', KEYS[1], 'version', 1)
            return epoch + 1
            """, Long.class);

    /**
     * 单条 artifact 引用写入（B5b）：KEYS meta/artifactRefs/guard。
     * ARGV: tenant, user, now, expectedEpoch, field, refJson, contentGrace。
     * owner/schema/guard/expiry 校验后先读 existing：完整信封精确重放（含原 expectedEpoch）
     * 刷新既定 TTL 并返回当前 epoch；同 field 不同信封返回 -3 且不写；只有新 field 才校验
     * expectedEpoch 并推进 epoch/version。不更新 {@code lastUserActivityAt}。
     */
    private static final RedisScript<Long> ARTIFACT_PUT_SCRIPT = new DefaultRedisScript<>("""
            -- FACT_ARTIFACT_PUT
            if redis.call('EXISTS', KEYS[3]) == 1 then return -1 end
            local now = tonumber(ARGV[3])
            local expiresAt = tonumber(redis.call('HGET', KEYS[1], 'expiresAt'))
            if not expiresAt then return -2 end
            if now >= expiresAt then return -5 end
            if redis.call('HGET', KEYS[1], 'tenantId') ~= ARGV[1]
               or redis.call('HGET', KEYS[1], 'userId') ~= ARGV[2] then return -2 end
            if redis.call('HGET', KEYS[1], 'schemaVersion') ~= '1' then return -6 end
            local epoch = tonumber(redis.call('HGET', KEYS[1], 'epoch')) or 1
            local ttl = expiresAt + tonumber(ARGV[7]) - now
            local existing = redis.call('HGET', KEYS[2], ARGV[5])
            if existing then
              if existing ~= ARGV[6] then return -3 end
              redis.call('PEXPIRE', KEYS[2], ttl)
              return epoch
            end
            if tonumber(ARGV[4]) <= 0 or tonumber(ARGV[4]) ~= epoch then return -4 end
            redis.call('HSET', KEYS[2], ARGV[5], ARGV[6])
            redis.call('PEXPIRE', KEYS[2], ttl)
            redis.call('HSET', KEYS[1], 'epoch', epoch + 1)
            redis.call('HINCRBY', KEYS[1], 'version', 1)
            return epoch + 1
            """, Long.class);

    /**
     * KEYS: guard, meta。ARGV: fence, now, ttlMs。
     */
    private static final RedisScript<String> ZSCORE_EXISTS_SCRIPT = new DefaultRedisScript<>("""
            -- FACT_ZSCORE_EXISTS
            return redis.call('ZSCORE', KEYS[1], ARGV[1]) and '1' or '0'
            """, String.class);

    private static final RedisScript<Long> GUARD_ACQUIRE_SCRIPT = new DefaultRedisScript<>("""
            -- FACT_GUARD_ACQUIRE
            local fence = ARGV[1]
            local tenant = ARGV[2]
            local existing = redis.call('GET', KEYS[1])
            if existing then
              local state, valueFence, valueTenant = string.match(existing, '^([A-Z]+):(%d+):(%d+)$')
              if not state then return -2 end
              if state == 'PURGED' then
                if valueFence == fence and valueTenant == tenant then return 0 end
                return -2
              end
              if valueFence == fence and valueTenant == tenant then return 1 end
              return -1
            end
            redis.call('SET', KEYS[1], 'PURGING:' .. fence .. ':' .. tenant, 'PX', ARGV[3], 'NX')
            return 1
            """, Long.class);

    /**
     * KEYS: guard。ARGV: fence, tenantId。Redis 5.0 兼容：PTTL + SET XX PX。
     */
    private static final RedisScript<Long> GUARD_FINISH_SCRIPT = new DefaultRedisScript<>("""
            -- FACT_GUARD_FINISH
            local expected = 'PURGING:' .. ARGV[1] .. ':' .. ARGV[2]
            if redis.call('GET', KEYS[1]) ~= expected then return 0 end
            local ttl = redis.call('PTTL', KEYS[1])
            if ttl <= 0 then return 0 end
            redis.call('SET', KEYS[1], 'PURGED:' .. ARGV[1] .. ':' .. ARGV[2], 'XX', 'PX', ttl)
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;

    private final Duration sessionTtl;

    private final Clock clock;

    public ConversationFactStore(StringRedisTemplate redis, AiProperties properties, Clock clock) {
        this.redis = redis;
        this.sessionTtl = AiProperties.effectiveSessionTtl(properties.getSessionTtl());
        this.clock = clock;
    }

    public ConversationSnapshot load(String conversationId) {
        TenantUser owner = RequestContextUtils.require();
        checkGuard(conversationId);
        Map<Object, Object> meta = this.redis.opsForHash().entries(metaKey(conversationId));
        if (meta == null || meta.isEmpty()) {
            if (BooleanUtils.isTrue(this.redis.hasKey(turnsKey(conversationId)))) {
                throw FactAccessException.expired();
            }
            return ConversationSnapshot.empty(conversationId);
        }
        if (!owns(meta, owner)) {
            return ConversationSnapshot.empty(conversationId);
        }
        int schemaVersion = requireSchema(meta);
        long epoch = Long.parseLong(string(meta.get("epoch")));
        long version = Long.parseLong(string(meta.get("version")));
        String turnsKey = turnsKey(conversationId);
        Long total = this.redis.opsForZSet().zCard(turnsKey);
        long count = total == null ? 0L : total;
        int batches = (int) ((count + BATCH_SIZE - 1) / BATCH_SIZE);
        List<TurnFact> turns = new ArrayList<>();
        for (int batch = 0; batch < batches; batch++) {
            long start = (long) batch * BATCH_SIZE;
            Set<String> ids = this.redis.opsForZSet().range(turnsKey, start, start + BATCH_SIZE - 1);
            if (ids == null || ids.isEmpty()) {
                break;
            }
            turns.addAll(readTurns(conversationId, ids));
        }
        checkGuard(conversationId);
        Object versionAfter = this.redis.opsForHash().get(metaKey(conversationId), "version");
        if (versionAfter == null) {
            checkGuard(conversationId);
            throw FactAccessException.expired();
        }
        if (Long.parseLong(versionAfter.toString()) != version) {
            throw FactAccessException.conflict("conversation changed while loading");
        }
        turns.sort(Comparator.comparingLong(TurnFact::turnSeq));
        SummaryView summaryView = readSummaryView(conversationId);
        List<FeedbackFact> feedback = readFeedback(conversationId);
        return new ConversationSnapshot(conversationId,
                Long.parseLong(string(meta.get("tenantId"))),
                Long.parseLong(string(meta.get("userId"))),
                Instant.ofEpochMilli(Long.parseLong(string(meta.get("createdAt")))),
                Instant.ofEpochMilli(Long.parseLong(string(meta.get("lastUserActivityAt")))),
                Instant.ofEpochMilli(Long.parseLong(string(meta.get("expiresAt")))),
                string(meta.get("state")), schemaVersion, epoch, turns, summaryView, feedback);
    }

    /**
     * 有界投影读口：只取末尾 {@code maxTurns} 个 turn，meta/epoch/version 校验与 {@link #load} 同口径。
     */
    public ConversationSnapshot loadTail(String conversationId, int maxTurns) {
        return loadTail(conversationId, maxTurns, Set.of());
    }

    /**
     * 有界投影读口 + 必读 turn 补齐：pending 卡可能落在最近 {@code maxTurns} 轮之外，
     * 只按 id 追加读取这些 turn；读取上界 = {@code maxTurns + requiredTurnIds.size()}，
     * 仍是单次 ZREVRANGE + 按 id 的 HGET 批读，不新增键或命令类型。
     */
    public ConversationSnapshot loadTail(String conversationId, int maxTurns, Set<String> requiredTurnIds) {
        if (maxTurns <= 0 && CollectionUtils.isEmpty(requiredTurnIds)) {
            return ConversationSnapshot.empty(conversationId);
        }
        TenantUser owner = RequestContextUtils.require();
        checkGuard(conversationId);
        Map<Object, Object> meta = this.redis.opsForHash().entries(metaKey(conversationId));
        if (meta == null || meta.isEmpty()) {
            if (BooleanUtils.isTrue(this.redis.hasKey(turnsKey(conversationId)))) {
                throw FactAccessException.expired();
            }
            return ConversationSnapshot.empty(conversationId);
        }
        if (!owns(meta, owner)) {
            return ConversationSnapshot.empty(conversationId);
        }
        int schemaVersion = requireSchema(meta);
        long epoch = Long.parseLong(string(meta.get("epoch")));
        long version = Long.parseLong(string(meta.get("version")));
        Set<String> ids = new LinkedHashSet<>();
        if (maxTurns > 0) {
            Set<String> tail = this.redis.opsForZSet()
                    .reverseRange(turnsKey(conversationId), 0, maxTurns - 1L);
            if (tail != null) {
                ids.addAll(tail);
            }
        }
        if (requiredTurnIds != null) {
            ids.addAll(requiredTurnIds);
        }
        List<TurnFact> turns = ids.isEmpty() ? new ArrayList<>() : readTurns(conversationId, ids);
        checkGuard(conversationId);
        Object versionAfter = this.redis.opsForHash().get(metaKey(conversationId), "version");
        if (versionAfter == null) {
            checkGuard(conversationId);
            throw FactAccessException.expired();
        }
        if (Long.parseLong(versionAfter.toString()) != version) {
            throw FactAccessException.conflict("conversation changed while loading tail");
        }
        turns.sort(Comparator.comparingLong(TurnFact::turnSeq));
        return new ConversationSnapshot(conversationId,
                Long.parseLong(string(meta.get("tenantId"))),
                Long.parseLong(string(meta.get("userId"))),
                Instant.ofEpochMilli(Long.parseLong(string(meta.get("createdAt")))),
                Instant.ofEpochMilli(Long.parseLong(string(meta.get("lastUserActivityAt")))),
                Instant.ofEpochMilli(Long.parseLong(string(meta.get("expiresAt")))),
                string(meta.get("state")), schemaVersion, epoch, turns,
                readSummaryView(conversationId), readFeedback(conversationId));
    }

    public void create(String conversationId, Instant createdAt) {
        TenantUser owner = RequestContextUtils.require();
        Instant created = createdAt == null ? this.clock.instant() : createdAt;
        long expiresAt = created.plus(this.sessionTtl).toEpochMilli();
        long ttl = this.sessionTtl.plus(META_GRACE).toMillis();
        Long result = this.redis.execute(CREATE_SCRIPT,
                List.of(metaKey(conversationId), guardKey(conversationId)),
                String.valueOf(owner.tenantId()), String.valueOf(owner.userId()),
                String.valueOf(created.toEpochMilli()), String.valueOf(expiresAt),
                String.valueOf(ttl));
        if (result == null) {
            throw new IllegalStateException("create did not return a result");
        }
        if (result == -1L) {
            throw FactAccessException.purging();
        }
        if (result == -2L) {
            throw FactAccessException.notFound();
        }
        if (result == -3L) {
            throw FactAccessException.schemaUnsupported(SCHEMA_VERSION + 1);
        }
    }

    /**
     * 组合写门的事实写前置：会话 claim 现值必须等于 {@code <fence>|<ownerToken>}。
     * 仅用于显式传入 claim 的执行链；null 保持旧行为。
     */
    private void requireClaim(String conversationId, ClaimToken claim) {
        if (claim == null) {
            return;
        }
        String current;
        try {
            current = this.redis.opsForValue().get(ClaimCoordinator.claimKey(conversationId));
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("conversation claim read failed conversationId="
                    + conversationId, ex);
        }
        if (!claimExpected(claim).equals(current)) {
            throw new AiStateUnavailableException("conversation claim lost; refusing fact write conversationId="
                    + conversationId);
        }
    }

    private static String claimExpected(ClaimToken claim) {
        return claim == null ? "-" : claim.fence() + "|" + claim.ownerToken();
    }

    public long append(String conversationId, TurnFact turn) {
        return append(conversationId, turn, null);
    }

    /**
     * 组合写门事实追加：claim 期望值在 Java 预检与 Lua 同槽校验双重把关。
     */
    public long append(String conversationId, TurnFact turn, ClaimToken claim) {
        requireClaim(conversationId, claim);
        validateTurnForWrite(turn);
        TenantUser owner = RequestContextUtils.require();
        Instant now = this.clock.instant();
        long nowMs = now.toEpochMilli();
        long expiresAt = now.plus(this.sessionTtl).toEpochMilli();
        Long result = this.redis.execute(APPEND_SCRIPT,
                List.of(metaKey(conversationId), turnsKey(conversationId),
                        turnKey(conversationId, turn.turnId()), guardKey(conversationId),
                        ClaimCoordinator.claimKey(conversationId)),
                String.valueOf(owner.tenantId()), String.valueOf(owner.userId()),
                String.valueOf(nowMs), String.valueOf(expiresAt),
                String.valueOf(META_GRACE.toMillis()), String.valueOf(META_GRACE.toMillis()),
                turn.turnId(), write(turn), String.valueOf(turn.epoch()),
                StringUtils.defaultString(turn.clientRequestId()), claimExpected(claim));
        if (result == null) {
            throw new IllegalStateException("append did not return a turn sequence");
        }
        if (result == -13L) {
            throw new AiStateUnavailableException("conversation claim lost; refusing fact append conversationId="
                    + conversationId);
        }
        if (result == -1L) {
            throw FactAccessException.purging();
        }
        if (result == -2L) {
            throw FactAccessException.notFound();
        }
        if (result == -3L) {
            throw FactAccessException.conflict("clientRequestId already used by another turn");
        }
        if (result == -4L) {
            throw FactAccessException.staleEpoch();
        }
        if (result == -5L) {
            throw FactAccessException.expired();
        }
        if (result == -6L) {
            throw FactAccessException.schemaUnsupported(SCHEMA_VERSION + 1);
        }
        if (result == -7L || result == -10L) {
            throw FactAccessException.conflict("toolCallId reused across turns");
        }
        if (result == -8L || result == -9L || result == -11L || result == -12L) {
            throw FactAccessException.conflict("tool_call/tool_result pairing is invalid");
        }
        return result;
    }

    /**
     * 同一 {@code turnId} 的完整替换：工具批与最终终态共用同一 B1 turn，后写覆盖前写，
     * turnSeq 不重复增加；不同 {@code clientRequestId} 不再触发跨轮 tool_call 拒绝。
     */
    public long replaceTurn(String conversationId, TurnFact turn) {
        return replaceTurn(conversationId, turn, null);
    }

    /**
     * 组合写门同 turn 替换：claim 期望值在 Java 预检与 Lua 同槽校验双重把关。
     */
    public long replaceTurn(String conversationId, TurnFact turn, ClaimToken claim) {
        requireClaim(conversationId, claim);
        validateTurnForWrite(turn);
        TenantUser owner = RequestContextUtils.require();
        Instant now = this.clock.instant();
        long nowMs = now.toEpochMilli();
        long expiresAt = now.plus(this.sessionTtl).toEpochMilli();
        Long result = this.redis.execute(REPLACE_SCRIPT,
                List.of(metaKey(conversationId), turnsKey(conversationId),
                        turnKey(conversationId, turn.turnId()), guardKey(conversationId),
                        ClaimCoordinator.claimKey(conversationId)),
                String.valueOf(owner.tenantId()), String.valueOf(owner.userId()),
                String.valueOf(nowMs), String.valueOf(expiresAt),
                String.valueOf(META_GRACE.toMillis()), String.valueOf(META_GRACE.toMillis()),
                turn.turnId(), write(turn), String.valueOf(turn.epoch()),
                StringUtils.defaultString(turn.clientRequestId()), claimExpected(claim));
        if (result == null) {
            throw new IllegalStateException("replaceTurn did not return a turn sequence");
        }
        if (result == -13L) {
            throw new AiStateUnavailableException("conversation claim lost; refusing fact replace conversationId="
                    + conversationId);
        }
        if (result == -1L) {
            throw FactAccessException.purging();
        }
        if (result == -2L) {
            throw FactAccessException.notFound();
        }
        if (result == -4L) {
            throw FactAccessException.staleEpoch();
        }
        if (result == -5L) {
            throw FactAccessException.expired();
        }
        if (result == -6L) {
            throw FactAccessException.schemaUnsupported(SCHEMA_VERSION + 1);
        }
        if (result == -7L || result == -10L) {
            throw FactAccessException.conflict("toolCallId reused across turns");
        }
        if (result == -8L || result == -9L || result == -11L || result == -12L) {
            throw FactAccessException.conflict("tool_call/tool_result pairing is invalid");
        }
        return result;
    }

    /**
     * meta-only owner 校验：只读 guard 与 meta，不读取 turn/message/part 正文。
     *
     * <p>正常不存在、跨身份、过期与清理中都用结果表达；schema 不支持属于状态不可确认，
     * 仍抛 {@link FactAccessException#schemaUnsupported(int)}，由调用方按不可用处理。
     */
    public OwnerAccess ownerAccess(String conversationId) {
        OwnerMeta meta = ownerMeta(conversationId);
        return meta.access() == OwnerAccess.OWNED ? guardAccess(conversationId) : meta.access();
    }

    public long currentEpoch(String conversationId) {
        OwnerMeta meta = ownerMeta(conversationId);
        if (meta.access() != OwnerAccess.OWNED) {
            throw accessFailure(meta.access());
        }
        return Long.parseLong(string(meta.meta().get("epoch")));
    }

    private static FactAccessException accessFailure(OwnerAccess access) {
        return switch (access) {
            case NOT_FOUND -> FactAccessException.notFound();
            case EXPIRED -> FactAccessException.expired();
            case PURGING -> FactAccessException.purging();
            case OWNED -> throw new IllegalStateException("OWNED has no access failure");
        };
    }

    private OwnerMeta ownerMeta(String conversationId) {
        TenantUser owner = RequestContextUtils.require();
        Map<Object, Object> meta = this.redis.opsForHash().entries(metaKey(conversationId));
        if (MapUtils.isEmpty(meta) || !owns(meta, owner)) {
            return new OwnerMeta(OwnerAccess.NOT_FOUND, Map.of());
        }
        int schemaVersion = Integer.parseInt(string(meta.get("schemaVersion")));
        if (schemaVersion != SCHEMA_VERSION) {
            throw FactAccessException.schemaUnsupported(schemaVersion);
        }
        if (this.clock.instant().toEpochMilli() >= Long.parseLong(string(meta.get("expiresAt")))) {
            return new OwnerMeta(OwnerAccess.EXPIRED, meta);
        }
        return new OwnerMeta(OwnerAccess.OWNED, meta);
    }

    private OwnerAccess guardAccess(String conversationId) {
        String guard = this.redis.opsForValue().get(guardKey(conversationId));
        if (guard == null) {
            return OwnerAccess.OWNED;
        }
        GuardState state = parseGuard(guard);
        if (state == null) {
            return OwnerAccess.EXPIRED;
        }
        if (Objects.equals(state.state(), "PURGING")) {
            return OwnerAccess.PURGING;
        }
        return Objects.equals(state.state(), "PURGED") ? OwnerAccess.EXPIRED : OwnerAccess.OWNED;
    }

    private record OwnerMeta(OwnerAccess access, Map<Object, Object> meta) {
    }

    /**
     * B4/system 只读入口：只读 meta.tenantId/epoch 或 guard 的 epoch/tenantId，
     * 不读取 turn/message/part 正文；内部建立 system 作用域。absent 返回 null。
     */
    public Long currentEpochForSystem(String conversationId) {
        Object tenantValue = this.redis.opsForHash().get(metaKey(conversationId), "tenantId");
        Object epochValue = this.redis.opsForHash().get(metaKey(conversationId), "epoch");
        if (tenantValue != null && epochValue != null) {
            return epochUnderSystemScope(Long.parseLong(tenantValue.toString()),
                    Long.parseLong(epochValue.toString()));
        }
        String guard = this.redis.opsForValue().get(guardKey(conversationId));
        if (guard == null) {
            return null;
        }
        GuardState state = parseGuard(guard);
        if (state == null || (!state.state().equals("PURGING") && !state.state().equals("PURGED"))) {
            return null;
        }
        return epochUnderSystemScope(state.tenantId(), state.fence());
    }

    private long epochUnderSystemScope(long tenantId, long epoch) {
        try (RunIdentityScope.Scope ignored =
                     RunIdentityScope.open(tenantId, TenantUser.SYSTEM_USER_ID)) {
            TenantUser current = RequestContextUtils.currentOrNull();
            if (current == null || current.userId() != TenantUser.SYSTEM_USER_ID
                    || current.tenantId() != tenantId) {
                throw FactAccessException.unauthorized();
            }
            return epoch;
        }
    }

    public long putSummaryView(String conversationId, SummaryView view, long expectedEpoch) {
        if (view == null) {
            throw new IllegalArgumentException("summary view is required");
        }
        requireOwned(conversationId);
        Long result = this.redis.execute(SUMMARY_PUT_SCRIPT,
                List.of(metaKey(conversationId), summaryKey(conversationId), guardKey(conversationId)),
                write(view), String.valueOf(view.summaryCoveredSeq()),
                String.valueOf(this.clock.instant().toEpochMilli()),
                String.valueOf(CONTENT_GRACE.toMillis()), String.valueOf(expectedEpoch));
        checkWriteResult(result, "summary does not advance");
        return result;
    }

    public long advanceSummaryCoveredSeq(String conversationId, long summaryCoveredSeq,
                                         long expectedEpoch) {
        requireOwned(conversationId);
        Long result = this.redis.execute(SUMMARY_ADVANCE_SCRIPT,
                List.of(metaKey(conversationId), summaryKey(conversationId), guardKey(conversationId)),
                String.valueOf(summaryCoveredSeq), String.valueOf(this.clock.instant().toEpochMilli()),
                String.valueOf(CONTENT_GRACE.toMillis()), String.valueOf(expectedEpoch));
        if (result == null) {
            throw new IllegalStateException("summary advance did not return a result");
        }
        checkWriteResult(result, "summary view is required");
        return result;
    }

    public long putFeedback(String conversationId, FeedbackFact feedback, long expectedEpoch) {
        if (feedback == null || StringUtils.isBlank(feedback.messageId())) {
            throw new IllegalArgumentException("feedback and messageId are required");
        }
        if (feedback.rating() != 1 && feedback.rating() != -1) {
            throw new IllegalArgumentException("rating must be 1 or -1");
        }
        requireOwned(conversationId);
        Long result = this.redis.execute(FEEDBACK_PUT_SCRIPT,
                List.of(metaKey(conversationId), feedbackKey(conversationId), guardKey(conversationId)),
                feedback.messageId(), feedback.feedbackId(), String.valueOf(feedback.rating()),
                StringUtils.defaultString(feedback.reasonCode()),
                String.valueOf(feedback.createdAt() == null ? this.clock.instant().toEpochMilli()
                        : feedback.createdAt().toEpochMilli()),
                String.valueOf(this.clock.instant().toEpochMilli()),
                String.valueOf(CONTENT_GRACE.toMillis()), String.valueOf(expectedEpoch));
        checkWriteResult(result, "feedback write failed");
        return result;
    }

    public long cancelFeedback(String conversationId, String messageId, long expectedEpoch) {
        if (StringUtils.isBlank(messageId)) {
            throw new IllegalArgumentException("messageId is required");
        }
        requireOwned(conversationId);
        Long result = this.redis.execute(FEEDBACK_REMOVE_SCRIPT,
                List.of(metaKey(conversationId), feedbackKey(conversationId), guardKey(conversationId)),
                messageId, String.valueOf(this.clock.instant().toEpochMilli()),
                String.valueOf(CONTENT_GRACE.toMillis()), String.valueOf(expectedEpoch));
        if (result == null) {
            throw new IllegalStateException("feedback cancel did not return a result");
        }
        checkWriteResult(result, "feedback cancel failed");
        return result;
    }

    /**
     * 无会话 claim 的挂起卡写口；新执行链必须走四参重载（见
     * {@link #putPending(String, PendingCardFact, long, ClaimToken)}）。
     */
    public long putPending(String conversationId, PendingCardFact card, long expectedEpoch) {
        return putPending(conversationId, card, expectedEpoch, null);
    }

    /**
     * 组合写门挂起卡写入：claim 期望值在 Java 预检（{@link #requireClaim}）与同槽 Lua 的
     * {@code CLAIM_GATE} 双重把关；claim 丢失/被接管时抛 {@link AiStateUnavailableException}，
     * 不写卡、不推进 epoch。
     */
    public long putPending(String conversationId, PendingCardFact card, long expectedEpoch, ClaimToken claim) {
        if (card == null || StringUtils.isBlank(card.cardId())) {
            throw new IllegalArgumentException("pending card and cardId are required");
        }
        if (card.status() != PendingStatus.PENDING) {
            throw new IllegalArgumentException("pending card must start as PENDING");
        }
        if (card.schemaVersion() != SCHEMA_VERSION) {
            throw new IllegalArgumentException("unsupported pending schemaVersion");
        }
        requireClaim(conversationId, claim);
        requireOwned(conversationId);
        Long result = this.redis.execute(PENDING_PUT_SCRIPT,
                List.of(metaKey(conversationId), pendingKey(conversationId), guardKey(conversationId),
                        ClaimCoordinator.claimKey(conversationId)),
                card.cardId(), write(card), card.status().name(),
                String.valueOf(this.clock.instant().toEpochMilli()),
                String.valueOf(CONTENT_GRACE.toMillis()), String.valueOf(expectedEpoch),
                StringUtils.defaultString(card.toolCallId()), claimExpected(claim));
        if (result != null && result == -13L) {
            throw new AiStateUnavailableException("conversation claim lost; refusing pending card write conversationId="
                    + conversationId);
        }
        checkWriteResult(result, "pending card must start as PENDING");
        return result;
    }

    /**
     * 完整待决卡事实读口（恢复用）：供协调器判断 run 归属、卡版本与陈旧卡；
     * 模型侧仍只消费 {@link #listPending(String)} 的最小视图。
     */
    public List<PendingCardFact> listPendingFacts(String conversationId) {
        TenantUser owner = RequestContextUtils.require();
        checkGuard(conversationId);
        Map<Object, Object> meta = this.redis.opsForHash().entries(metaKey(conversationId));
        if (meta == null || meta.isEmpty() || !owns(meta, owner)) {
            return List.of();
        }
        requireSchema(meta);
        if (this.clock.instant().toEpochMilli() >= Long.parseLong(string(meta.get("expiresAt")))) {
            throw FactAccessException.expired();
        }
        List<PendingCardFact> facts = new ArrayList<>();
        for (Object raw : this.redis.opsForHash().entries(pendingKey(conversationId)).values()) {
            facts.add(read(raw.toString(), PendingCardFact.class));
        }
        facts.sort(Comparator.comparing(PendingCardFact::createdAt,
                        Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(PendingCardFact::cardId));
        return List.copyOf(facts);
    }

    public List<PendingCard> listPending(String conversationId) {
        return listPendingFacts(conversationId).stream()
                .map(fact -> new PendingCard(fact.cardId(), fact.type(), fact.status(),
                        fact.turnId()))
                .toList();
    }

    public long closeCard(String conversationId, String cardId, PendingStatus status,
                          long expectedEpoch) {
        return closeCard(conversationId, cardId, status, expectedEpoch, (ClaimToken) null);
    }

    /**
     * 组合写门卡关闭：claim 期望值在 Java 预检与同槽 Lua 双重校验。
     */
    public long closeCard(String conversationId, String cardId, PendingStatus status,
                          long expectedEpoch, ClaimToken claim) {
        if (StringUtils.isBlank(cardId)) {
            throw new IllegalArgumentException("cardId is required");
        }
        if (status == null || !status.isTerminal()) {
            throw new IllegalArgumentException("closeCard requires a terminal status");
        }
        requireClaim(conversationId, claim);
        requireOwned(conversationId);
        Long result = this.redis.execute(PENDING_CLOSE_SCRIPT,
                List.of(metaKey(conversationId), pendingKey(conversationId), guardKey(conversationId),
                        ClaimCoordinator.claimKey(conversationId)),
                cardId, status.name(), StringUtils.defaultString(status.name()),
                String.valueOf(this.clock.instant().toEpochMilli()),
                String.valueOf(CONTENT_GRACE.toMillis()), String.valueOf(expectedEpoch),
                claimExpected(claim));
        if (result != null && result == -13L) {
            throw new AiStateUnavailableException("conversation claim lost; refusing card close conversationId="
                    + conversationId);
        }
        if (result == null || result == -3L) {
            throw FactAccessException.notFound();
        }
        checkWriteResult(result, "card already closed");
        return result;
    }

    /**
     * 版本化卡关闭（显式用户决策）：同一脚本内校验 owner/epoch/卡版本/PENDING。
     * 版本不匹配与陈旧卡分别以 {@link FactAccessException.Reason#VERSION_MISMATCH} /
     * {@link FactAccessException.Reason#STALE_CARD} 区分；精确重放返回首次关闭结果。
     */
    public long closeCard(String conversationId, String cardId, PendingStatus status,
                          long expectedEpoch, int expectedVersion) {
        return closeCard(conversationId, cardId, status, expectedEpoch, expectedVersion, null);
    }

    /**
     * 组合写门版本化卡关闭：claim 期望值在 Java 预检与同槽 Lua 双重校验。
     */
    public long closeCard(String conversationId, String cardId, PendingStatus status,
                          long expectedEpoch, int expectedVersion, ClaimToken claim) {
        if (StringUtils.isBlank(cardId)) {
            throw new IllegalArgumentException("cardId is required");
        }
        if (status == null || !status.isTerminal()) {
            throw new IllegalArgumentException("closeCard requires a terminal status");
        }
        if (expectedVersion <= 0) {
            throw new IllegalArgumentException("expectedVersion must be positive");
        }
        requireClaim(conversationId, claim);
        requireOwned(conversationId);
        Long result = this.redis.execute(PENDING_CLOSE_VERSIONED_SCRIPT,
                List.of(metaKey(conversationId), pendingKey(conversationId), guardKey(conversationId),
                        ClaimCoordinator.claimKey(conversationId)),
                cardId, status.name(), StringUtils.defaultString(status.name()),
                String.valueOf(this.clock.instant().toEpochMilli()),
                String.valueOf(CONTENT_GRACE.toMillis()), String.valueOf(expectedEpoch),
                String.valueOf(expectedVersion), claimExpected(claim));
        if (result != null && result == -13L) {
            throw new AiStateUnavailableException("conversation claim lost; refusing card close conversationId="
                    + conversationId);
        }
        if (result == null) {
            throw new IllegalStateException("versioned card close did not return a result");
        }
        if (result == -3L || result == -6L) {
            throw FactAccessException.staleCard(cardId);
        }
        if (result == -5L) {
            throw FactAccessException.versionMismatch(expectedVersion);
        }
        checkWriteResult(result, "card already closed");
        return result;
    }

    /**
     * 登记一条 artifact 引用（B5b）：单条同槽 Lua 校验 owner/schema/guard/expiry，
     * owner/schema/guard/expiry 后先读 existing；完整信封精确重放（含原 expectedEpoch）
     * 刷新既定 TTL 并返回当前 epoch，不同信封 CONFLICT，只有新 field 才校验 expectedEpoch
     * 并推进。TTL={@code meta.expiresAt+contentGrace-now}。
     */
    public long putArtifactRef(String conversationId, ArtifactRef ref, long expectedEpoch) {
        if (ref == null) {
            throw new IllegalArgumentException("artifact ref is required");
        }
        TenantUser owner = RequestContextUtils.require();
        Long result = this.redis.execute(ARTIFACT_PUT_SCRIPT,
                List.of(metaKey(conversationId), artifactRefsKey(conversationId),
                        guardKey(conversationId)),
                String.valueOf(owner.tenantId()), String.valueOf(owner.userId()),
                String.valueOf(this.clock.instant().toEpochMilli()), String.valueOf(expectedEpoch),
                ref.storageField(), write(ref), String.valueOf(CONTENT_GRACE.toMillis()));
        if (result == null) {
            throw new IllegalStateException("artifact ref write did not return a result");
        }
        if (result == -1L) {
            throw FactAccessException.purging();
        }
        if (result == -2L) {
            throw FactAccessException.notFound();
        }
        if (result == -3L) {
            throw FactAccessException.conflict(
                    "artifact ref already stored with a different envelope");
        }
        if (result == -4L) {
            throw FactAccessException.staleEpoch();
        }
        if (result == -5L) {
            throw FactAccessException.expired();
        }
        if (result == -6L) {
            throw FactAccessException.schemaUnsupported(SCHEMA_VERSION + 1);
        }
        return result;
    }

    /**
     * 单条 artifact 引用读取；不存在返回 {@code null}（缺失项由调用方 fail-closed 处理）。
     */
    public ArtifactRef findArtifactRef(String conversationId, String artifactId, long version) {
        String field = ArtifactRef.storageField(artifactId, version);
        return findArtifactRefs(conversationId, List.of(field)).get(field);
    }

    /**
     * 按投影窗口的 field 集合批量 HMGET；只返回请求且存在的引用，坏 JSON fail-closed。
     * 不提供 HGETALL / listArtifactRefs。
     */
    public Map<String, ArtifactRef> findArtifactRefs(String conversationId,
                                                     Collection<String> fields) {
        if (CollectionUtils.isEmpty(fields)) {
            return Map.of();
        }
        requireReadable(conversationId);
        LinkedHashSet<String> requested = new LinkedHashSet<>();
        for (String field : fields) {
            if (StringUtils.isNotBlank(field)) {
                requested.add(field);
            }
        }
        if (requested.isEmpty()) {
            return Map.of();
        }
        List<String> fieldList = new ArrayList<>(requested);
        List<Object> results = this.redis.executePipelined((RedisCallback<Object>) connection -> {
            byte[][] fieldBytes = new byte[fieldList.size()][];
            for (int index = 0; index < fieldList.size(); index++) {
                fieldBytes[index] = fieldList.get(index).getBytes(StandardCharsets.UTF_8);
            }
            connection.hMGet(artifactRefsKey(conversationId).getBytes(StandardCharsets.UTF_8),
                    fieldBytes);
            return null;
        });
        if (results == null || results.isEmpty()
                || !(results.getFirst() instanceof List<?> values)) {
            throw new IllegalStateException("artifact ref read did not return values");
        }
        Map<String, ArtifactRef> refs = new LinkedHashMap<>();
        for (int index = 0; index < fieldList.size() && index < values.size(); index++) {
            Object raw = values.get(index);
            if (raw == null) {
                continue;
            }
            refs.put(fieldList.get(index), read(text(raw), ArtifactRef.class));
        }
        return refs;
    }

    /**
     * B4 系统 purge：不依赖用户请求上下文，只按 meta.owner 与当前 meta.epoch 授权。
     * 第二参数是当前 meta.epoch；purge 不推进 epoch。B1 负责事实键顺序
     * {@code pending→summary→feedback→artifactRefs→turn:*→turns→meta→due}；
     * B4 在此前处理 stream/lease/compaction-lease/run。分批删除同槽会话键；
     * 任何一批失败都保留 PURGING，返回 partial。
     */
    public PurgeResult delete(String conversationId, long expectedEpoch) {
        if (expectedEpoch <= 0L) {
            return PurgeResult.staleFence();
        }
        Map<Object, Object> meta = this.redis.opsForHash().entries(metaKey(conversationId));
        if (meta == null || meta.isEmpty()) {
            return resumeFromGuard(conversationId, expectedEpoch);
        }
        if (StringUtils.isAnyBlank(string(meta.get("tenantId")), string(meta.get("userId")))) {
            return PurgeResult.absent();
        }
        long tenantId = Long.parseLong(string(meta.get("tenantId")));
        authorizeSystem(tenantId);
        long metaEpoch = Long.parseLong(string(meta.get("epoch")));
        if (expectedEpoch != metaEpoch) {
            return PurgeResult.staleFence();
        }
        long fence = expectedEpoch;
        Instant now = this.clock.instant();
        long expiresAt = Long.parseLong(string(meta.get("expiresAt")));
        long guardTtl = Math.max(1L, expiresAt + GUARD_TTL.toMillis() - now.toEpochMilli());
        Long acquired = this.redis.execute(GUARD_ACQUIRE_SCRIPT,
                List.of(guardKey(conversationId)),
                String.valueOf(fence), String.valueOf(tenantId), String.valueOf(guardTtl));
        if (acquired == null || acquired == -2L) {
            return PurgeResult.staleFence();
        }
        if (acquired == -1L) {
            return PurgeResult.inProgress();
        }
        if (acquired == 0L) {
            return PurgeResult.completed(0);
        }
        try (RunIdentityScope.Scope ignored =
                     RunIdentityScope.open(tenantId, TenantUser.SYSTEM_USER_ID)) {
            return runPurge(conversationId, fence, tenantId);
        }
    }

    private PurgeResult resumeFromGuard(String conversationId, long fence) {
        String guard = this.redis.opsForValue().get(guardKey(conversationId));
        if (guard == null) {
            return PurgeResult.absent();
        }
        GuardState state = parseGuard(guard);
        if (state == null) {
            return PurgeResult.staleFence();
        }
        authorizeSystem(state.tenantId());
        if (state.state().equals("PURGED")) {
            return state.fence() == fence ? PurgeResult.completed(0) : PurgeResult.staleFence();
        }
        if (state.fence() != fence) {
            return PurgeResult.inProgress();
        }
        try (RunIdentityScope.Scope ignored =
                     RunIdentityScope.open(state.tenantId(), TenantUser.SYSTEM_USER_ID)) {
            return runPurge(conversationId, fence, state.tenantId());
        }
    }

    private PurgeResult runPurge(String conversationId, long fence, long tenantId) {
        PurgeProgress progress = new PurgeProgress();
        try {
            purgeFactKeys(conversationId, progress);
            progress.phase = "guard";
            Long finished = this.redis.execute(GUARD_FINISH_SCRIPT,
                    List.of(guardKey(conversationId)),
                    String.valueOf(fence), String.valueOf(tenantId));
            if (finished == null || finished == 0L) {
                return PurgeResult.partial(progress.phase, progress.deleted,
                        List.of(guardKey(conversationId)));
            }
            return PurgeResult.completed(progress.deleted);
        } catch (RuntimeException ex) {
            log.warn("conversation purge failed conversationId={} fence={} tenantId={} phase={}",
                    conversationId, fence, tenantId, progress.phase, ex);
            return PurgeResult.partial(progress.phase, progress.deleted, List.of(conversationId));
        }
    }

    private void purgeFactKeys(String conversationId, PurgeProgress progress) {
        progress.phase = "pending";
        progress.deleted += deleteKey(pendingKey(conversationId));
        progress.phase = "summary";
        progress.deleted += deleteKey(summaryKey(conversationId));
        progress.phase = "feedback";
        progress.deleted += deleteKey(feedbackKey(conversationId));
        progress.phase = "artifactRefs";
        progress.deleted += deleteKey(artifactRefsKey(conversationId));
        progress.phase = "turn";
        deleteTurnBatches(conversationId, progress);
        progress.phase = "turns";
        progress.deleted += deleteKey(turnsKey(conversationId));
        progress.phase = "meta";
        progress.deleted += deleteKey(metaKey(conversationId));
        progress.phase = "due";
        if (zScoreExists(DUE_KEY, conversationId)) {
            Long removed = this.redis.opsForZSet().remove(DUE_KEY, conversationId);
            if ((removed == null || removed == 0L) && zScoreExists(DUE_KEY, conversationId)) {
                throw new IllegalStateException("due removal failed");
            }
        }
        if (zScoreExists(DUE_KEY, conversationId)) {
            throw new IllegalStateException("due still present after removal");
        }
    }

    private void deleteTurnBatches(String conversationId, PurgeProgress progress) {
        String turnsKey = turnsKey(conversationId);
        while (true) {
            Set<String> ids = this.redis.opsForZSet().range(turnsKey, 0, BATCH_SIZE - 1);
            if (ids == null || ids.isEmpty()) {
                return;
            }
            List<String> keys = new ArrayList<>(ids.size());
            for (String turnId : ids) {
                keys.add(turnKey(conversationId, turnId));
            }
            int existing = existingCount(keys);
            Long removed = this.redis.delete(keys);
            int actual = removed == null ? 0 : removed.intValue();
            if (actual != existing || existingCount(keys) != 0) {
                throw new IllegalStateException("turn batch delete verification failed");
            }
            progress.deleted += actual;
            Long zremoved = this.redis.opsForZSet().remove(turnsKey, ids.toArray());
            if (zremoved == null) {
                throw new IllegalStateException("turn index removal failed");
            }
            for (String turnId : ids) {
                if (zScoreExists(turnsKey, turnId)) {
                    throw new IllegalStateException("turn index still present: " + turnId);
                }
            }
        }
    }

    private boolean zScoreExists(String key, String member) {
        return "1".equals(this.redis.execute(ZSCORE_EXISTS_SCRIPT, List.of(key), member));
    }

    public void touch(String conversationId, Instant activityAt) {
        TenantUser owner = RequestContextUtils.require();
        Map<Object, Object> meta = this.redis.opsForHash().entries(metaKey(conversationId));
        if (meta == null || meta.isEmpty() || !owns(meta, owner)) {
            return;
        }
        requireSchema(meta);
        Instant now = this.clock.instant();
        if (now.toEpochMilli() >= Long.parseLong(string(meta.get("expiresAt")))) {
            return;
        }
        if (BooleanUtils.isTrue(this.redis.hasKey(guardKey(conversationId)))) {
            return;
        }
        String throttle = throttleKey(conversationId);
        String token = UUID.randomUUID().toString();
        if (!BooleanUtils.isTrue(this.redis.opsForValue()
                .setIfAbsent(throttle, token, THROTTLE_TTL))) {
            return;
        }
        Instant effectiveActivity = activityAt.isAfter(now) ? now : activityAt;
        int offset = 0;
        boolean firstBatch = true;
        while (true) {
            int touched = touchBatch(conversationId, offset, effectiveActivity, now, firstBatch);
            if (touched == 0) {
                return;
            }
            offset += touched;
            firstBatch = false;
        }
    }

    private int touchBatch(String conversationId, int offset, Instant activity, Instant now,
                           boolean firstBatch) {
        Set<String> turnIds = this.redis.opsForZSet()
                .range(turnsKey(conversationId), offset, offset + BATCH_SIZE - 1);
        int turnCount = turnIds == null ? 0 : turnIds.size();
        List<String> keys = new ArrayList<>(4 + turnCount + 4);
        keys.add(metaKey(conversationId));
        keys.add(turnsKey(conversationId));
        keys.add(guardKey(conversationId));
        if (turnIds != null) {
            for (String turnId : turnIds) {
                keys.add(turnKey(conversationId, turnId));
            }
        }
        if (firstBatch) {
            keys.add(summaryKey(conversationId));
            keys.add(feedbackKey(conversationId));
            keys.add(pendingKey(conversationId));
            keys.add(artifactRefsKey(conversationId));
        }
        Long result = this.redis.execute(TOUCH_SCRIPT, keys,
                String.valueOf(activity.toEpochMilli()),
                String.valueOf(now.toEpochMilli()), String.valueOf(this.sessionTtl.toMillis()),
                String.valueOf(META_GRACE.toMillis()), String.valueOf(turnCount),
                String.valueOf(CONTENT_GRACE.toMillis()));
        if (result != null && result == -3L) {
            throw FactAccessException.schemaUnsupported(SCHEMA_VERSION + 1);
        }
        return turnCount;
    }

    public static String baseKey(String conversationId) {
        return PREFIX + "{c:" + SessionKeyCodec.escapedId(conversationId) + "}";
    }

    public static String metaKey(String conversationId) {
        return baseKey(conversationId) + ":meta";
    }

    public static String turnsKey(String conversationId) {
        return baseKey(conversationId) + ":turns";
    }

    public static String turnKey(String conversationId, String turnId) {
        return baseKey(conversationId) + ":turn:" + turnId;
    }

    public static String summaryKey(String conversationId) {
        return baseKey(conversationId) + ":summary";
    }

    public static String feedbackKey(String conversationId) {
        return baseKey(conversationId) + ":feedback";
    }

    public static String pendingKey(String conversationId) {
        return baseKey(conversationId) + ":pending";
    }

    public static String artifactRefsKey(String conversationId) {
        return baseKey(conversationId) + ":artifactRefs";
    }

    public static String guardKey(String conversationId) {
        return baseKey(conversationId) + ":guard";
    }

    public static String throttleKey(String conversationId) {
        return baseKey(conversationId) + ":throttle";
    }

    private SummaryView readSummaryView(String conversationId) {
        Object summaryRaw = this.redis.opsForHash().get(summaryKey(conversationId), "view");
        if (summaryRaw == null) {
            return null;
        }
        SummaryView view = read(summaryRaw.toString(), SummaryView.class);
        Object covered = this.redis.opsForHash().get(summaryKey(conversationId), "coveredSeq");
        return covered == null ? view : view.withCoveredSeq(Long.parseLong(covered.toString()));
    }

    private List<FeedbackFact> readFeedback(String conversationId) {
        List<FeedbackFact> feedback = new ArrayList<>();
        for (Object raw : this.redis.opsForHash().entries(feedbackKey(conversationId)).values()) {
            feedback.add(read(raw.toString(), FeedbackFact.class));
        }
        return feedback;
    }

    private static int requireSchema(Map<Object, Object> meta) {
        int schemaVersion = Integer.parseInt(string(meta.get("schemaVersion")));
        if (schemaVersion != SCHEMA_VERSION) {
            throw FactAccessException.schemaUnsupported(schemaVersion);
        }
        return schemaVersion;
    }

    private List<TurnFact> readTurns(String conversationId, Set<String> ids) {
        List<String> idList = new ArrayList<>(ids);
        List<Object> results = this.redis.executePipelined((RedisCallback<Object>) connection -> {
            for (String turnId : idList) {
                connection.hMGet(turnKey(conversationId, turnId).getBytes(StandardCharsets.UTF_8),
                        new byte[][]{"fact".getBytes(StandardCharsets.UTF_8),
                                "turnSeq".getBytes(StandardCharsets.UTF_8)});
            }
            return null;
        });
        List<TurnFact> turns = new ArrayList<>(idList.size());
        for (int i = 0; i < idList.size() && i < results.size(); i++) {
            Object raw = results.get(i);
            if (!(raw instanceof List<?> values) || values.isEmpty() || values.getFirst() == null) {
                continue;
            }
            TurnFact fact = read(text(values.getFirst()), TurnFact.class);
            long seq = values.size() > 1 && values.get(1) != null
                    ? Long.parseLong(text(values.get(1))) : fact.turnSeq();
            turns.add(fact.withTurnSeq(seq));
        }
        return turns;
    }

    private int deleteKey(String key) {
        int existing = existingCount(List.of(key));
        Boolean removed = this.redis.delete(key);
        int actual = BooleanUtils.isTrue(removed) ? 1 : 0;
        if (actual != existing || existingCount(List.of(key)) != 0) {
            throw new IllegalStateException("delete failed for " + key);
        }
        return actual;
    }

    private int existingCount(List<String> keys) {
        Long count = this.redis.countExistingKeys(keys);
        return count == null ? 0 : count.intValue();
    }

    private void checkWriteResult(Long result, String conflictMessage) {
        if (result == null) {
            throw new IllegalStateException("write did not return a result");
        }
        if (result == -1L) {
            throw FactAccessException.purging();
        }
        if (result == -2L) {
            throw FactAccessException.expired();
        }
        if (result == -3L) {
            throw new IllegalArgumentException(conflictMessage);
        }
        if (result == -4L) {
            throw FactAccessException.staleEpoch();
        }
    }

    private Map<Object, Object> requireOwned(String conversationId) {
        OwnerMeta meta = ownerMeta(conversationId);
        if (meta.access() != OwnerAccess.OWNED) {
            throw accessFailure(meta.access());
        }
        return meta.meta();
    }

    private void requireReadable(String conversationId) {
        TenantUser owner = RequestContextUtils.require();
        checkGuard(conversationId);
        Map<Object, Object> meta = this.redis.opsForHash().entries(metaKey(conversationId));
        if (MapUtils.isEmpty(meta) || !owns(meta, owner)) {
            throw FactAccessException.notFound();
        }
        requireSchema(meta);
        if (this.clock.instant().toEpochMilli()
                >= Long.parseLong(string(meta.get("expiresAt")))) {
            throw FactAccessException.expired();
        }
    }

    private static void validateTurnForWrite(TurnFact turn) {
        if (turn == null || StringUtils.isBlank(turn.turnId())) {
            throw new IllegalArgumentException("turn and turnId are required");
        }
        validateArtifactParts(turn);
    }

    private static void validateArtifactParts(TurnFact turn) {
        for (MessageFact message : turn.messages()) {
            for (PartFact part : message.parts()) {
                if ("artifact_ref".equals(part.kind())) {
                    ArtifactRef.pointerField(part.payload());
                }
            }
        }
    }

    private static boolean owns(Map<Object, Object> meta, TenantUser owner) {
        return String.valueOf(owner.tenantId()).equals(string(meta.get("tenantId")))
                && String.valueOf(owner.userId()).equals(string(meta.get("userId")));
    }

    private static String string(Object value) {
        return value == null ? null : value.toString();
    }

    private static String text(Object value) {
        if (value instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return String.valueOf(value);
    }

    private String write(Object value) {
        try {
            return ProtocolJson.WRITER.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            log.warn("failed to serialize fact type={}", value.getClass().getSimpleName(), ex);
            throw new IllegalStateException("Failed to write fact", ex);
        }
    }

    private void checkGuard(String conversationId) {
        String guard = this.redis.opsForValue().get(guardKey(conversationId));
        if (guard == null) {
            return;
        }
        GuardState state = parseGuard(guard);
        if (state == null) {
            throw FactAccessException.expired();
        }
        if (state.state().equals("PURGING")) {
            throw FactAccessException.purging();
        }
        if (state.state().equals("PURGED")) {
            throw FactAccessException.expired();
        }
    }

    private static void authorizeSystem(long tenantId) {
        TenantUser current = RequestContextUtils.currentOrNull();
        if (current == null || current.userId() != TenantUser.SYSTEM_USER_ID
                || current.tenantId() != tenantId) {
            throw FactAccessException.unauthorized();
        }
    }

    private static GuardState parseGuard(String value) {
        String[] parts = value.split(":");
        if (parts.length != 3) {
            return null;
        }
        try {
            return new GuardState(parts[0], Long.parseLong(parts[1]), Long.parseLong(parts[2]));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private record GuardState(String state, long fence, long tenantId) {
    }

    private static final class PurgeProgress {
        int deleted;
        String phase = "start";
    }

    private <T> T read(String raw, Class<T> type) {
        try {
            return ProtocolJson.READER.forType(type).readValue(raw);
        } catch (JsonProcessingException ex) {
            log.warn("failed to deserialize fact type={}", type.getSimpleName(), ex);
            throw new IllegalStateException("Failed to read " + type.getSimpleName(), ex);
        }
    }
}
