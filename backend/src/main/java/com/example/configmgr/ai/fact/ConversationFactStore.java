package com.example.configmgr.ai.fact;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.ProtocolJson;
import com.example.configmgr.ai.memory.SessionKeyCodec;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.session.RedisSessionClock;
import com.example.configmgr.ai.session.SessionDueIndex;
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
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.math.NumberUtils;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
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

    /**
     * 活动续期的真实结局：{@code expiresAt} 是 meta 的权威值，{@code advanced} 表示本次是否前移。
     */
    public record TouchResult(TouchOutcome outcome, Instant expiresAt, boolean advanced,
                              String throttleToken, boolean scriptExecuted) {

        public TouchResult(TouchOutcome outcome, Instant expiresAt, boolean advanced) {
            this(outcome, expiresAt, advanced, null, false);
        }
    }

    /**
     * 活动续期的确定状态；未知脚本结果一律抛异常，不映射为成功/节流。
     */
    public enum TouchOutcome {

        RENEWED, THROTTLED, NOT_FOUND, EXPIRED, PURGING

    }

    /**
     * touch 失败携带本次 throttle token，供服务层 compare-and-delete 后立即重试。
     */
    public static final class ActivityTouchException extends AiStateUnavailableException {

        private final String throttleToken;

        public ActivityTouchException(String message, Throwable cause, String throttleToken) {
            super(message, cause);
            this.throttleToken = throttleToken;
        }

        public String throttleToken() {
            return this.throttleToken;
        }
    }

    /**
     * system-only 销毁目标。ABSENT 表示确认不存在；UNKNOWN 表示结果不可确认，调用方必须失败关闭。
     */
    public record PurgeTarget(Status status, long tenantId, long userId, long epoch, Instant expiresAt,
                              boolean metaPresent) {

        public enum Status {
            FOUND, ABSENT, UNKNOWN
        }

        public static PurgeTarget found(long tenantId, long userId, long epoch, Instant expiresAt,
                                        boolean metaPresent) {
            return new PurgeTarget(Status.FOUND, tenantId, userId, epoch, expiresAt, metaPresent);
        }

        public static PurgeTarget absent() {
            return new PurgeTarget(Status.ABSENT, 0L, 0L, 0L, Instant.EPOCH, false);
        }

        public static PurgeTarget unknown() {
            return new PurgeTarget(Status.UNKNOWN, 0L, 0L, 0L, Instant.EPOCH, false);
        }

        public boolean isFound() {
            return this.status == Status.FOUND;
        }
    }

    static final int BATCH_SIZE = 64;

    static final Duration META_GRACE = Duration.ofMinutes(5);

    static final Duration CONTENT_GRACE = Duration.ofMinutes(30);

    static final Duration THROTTLE_TTL = Duration.ofSeconds(60);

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
            redis.call('SET', KEYS[3], '0', 'PX', ARGV[5])
            return 1
            """, Long.class);

    /**
     * 无损 JSON 定位器：仅在原始 ProtocolJson 文本中定位顶层 turnSeq/epoch、
     * messages[].messageSeq 与 messages[].parts[].partSeq 的值区间并替换为服务端序号，
     * 其余字节（含 metadata 全类型、嵌套空数组、空 messages/parts 与转义）原样保留。
     */
    private static final String FACT_JSON_PATCH_LUA = """
            local function skip_ws(s, i)
              local n = #s
              while i <= n do
                local c = string.byte(s, i)
                if c == 32 or c == 9 or c == 10 or c == 13 then
                  i = i + 1
                else
                  break
                end
              end
              return i
            end
            
            local function scan_string(s, i)
              local n = #s
              if string.byte(s, i) ~= 34 then return nil end
              i = i + 1
              while i <= n do
                local c = string.byte(s, i)
                if c == 92 then
                  i = i + 2
                elseif c == 34 then
                  return i + 1
                else
                  i = i + 1
                end
              end
              return nil
            end
            
            local function scan_value(s, i, depth)
              if depth > 512 then return nil end
              i = skip_ws(s, i)
              local c = string.byte(s, i)
              if c == 123 then
                i = skip_ws(s, i + 1)
                if string.byte(s, i) == 125 then return i + 1 end
                while true do
                  i = skip_ws(s, i)
                  i = scan_string(s, i)
                  if not i then return nil end
                  i = skip_ws(s, i)
                  if string.byte(s, i) ~= 58 then return nil end
                  i = scan_value(s, i + 1, depth + 1)
                  if not i then return nil end
                  i = skip_ws(s, i)
                  local sep = string.byte(s, i)
                  if sep == 44 then
                    i = i + 1
                  elseif sep == 125 then
                    return i + 1
                  else
                    return nil
                  end
                end
              elseif c == 91 then
                i = skip_ws(s, i + 1)
                if string.byte(s, i) == 93 then return i + 1 end
                while true do
                  i = scan_value(s, i, depth + 1)
                  if not i then return nil end
                  i = skip_ws(s, i)
                  local sep = string.byte(s, i)
                  if sep == 44 then
                    i = i + 1
                  elseif sep == 93 then
                    return i + 1
                  else
                    return nil
                  end
                end
              elseif c == 34 then
                return scan_string(s, i)
              elseif c and (c == 45 or (c >= 48 and c <= 57) or c == 116 or c == 102 or c == 110) then
                local n = #s
                while i <= n do
                  local b = string.byte(s, i)
                  if b == 32 or b == 9 or b == 10 or b == 13 or b == 44 or b == 93 or b == 125 then
                    break
                  end
                  i = i + 1
                end
                return i
              end
              return nil
            end
            
            local function add_edit(edits, pos, stop, text)
              edits[#edits + 1] = {pos = pos, stop = stop, text = text}
            end
            
            local function patch_parts(s, i, edits)
              if string.byte(s, i) ~= 91 then return nil end
              i = skip_ws(s, i + 1)
              if string.byte(s, i) == 93 then return i + 1 end
              local index = 0
              while true do
                index = index + 1
                i = skip_ws(s, i)
                if string.byte(s, i) ~= 123 then return nil end
                i = skip_ws(s, i + 1)
                local seen_seq = false
                if string.byte(s, i) == 125 then return nil end
                while true do
                  i = skip_ws(s, i)
                  if string.byte(s, i) ~= 34 then return nil end
                  local key_start = i
                  local key_end = scan_string(s, i)
                  if not key_end then return nil end
                  local key = string.sub(s, key_start, key_end - 1)
                  i = skip_ws(s, key_end)
                  if string.byte(s, i) ~= 58 then return nil end
                  i = skip_ws(s, i + 1)
                  if key == '"partSeq"' then
                    if seen_seq then return nil end
                    local value_start = i
                    i = scan_value(s, i, 0)
                    if not i then return nil end
                    add_edit(edits, value_start, i - 1, string.format('%d', index))
                    seen_seq = true
                  else
                    i = scan_value(s, i, 0)
                    if not i then return nil end
                  end
                  i = skip_ws(s, i)
                  local sep = string.byte(s, i)
                  if sep == 44 then
                    i = i + 1
                  elseif sep == 125 then
                    i = i + 1
                    break
                  else
                    return nil
                  end
                end
                if not seen_seq then return nil end
                i = skip_ws(s, i)
                local sep = string.byte(s, i)
                if sep == 44 then
                  i = skip_ws(s, i + 1)
                elseif sep == 93 then
                  return i + 1
                else
                  return nil
                end
              end
            end
            
            local function patch_messages(s, i, edits)
              if string.byte(s, i) ~= 91 then return nil end
              i = skip_ws(s, i + 1)
              if string.byte(s, i) == 93 then return i + 1 end
              local index = 0
              while true do
                index = index + 1
                i = skip_ws(s, i)
                if string.byte(s, i) ~= 123 then return nil end
                i = skip_ws(s, i + 1)
                local seen_seq = false
                local seen_parts = false
                if string.byte(s, i) == 125 then return nil end
                while true do
                  i = skip_ws(s, i)
                  if string.byte(s, i) ~= 34 then return nil end
                  local key_start = i
                  local key_end = scan_string(s, i)
                  if not key_end then return nil end
                  local key = string.sub(s, key_start, key_end - 1)
                  i = skip_ws(s, key_end)
                  if string.byte(s, i) ~= 58 then return nil end
                  i = skip_ws(s, i + 1)
                  if key == '"messageSeq"' then
                    if seen_seq then return nil end
                    local value_start = i
                    i = scan_value(s, i, 0)
                    if not i then return nil end
                    add_edit(edits, value_start, i - 1, string.format('%d', index))
                    seen_seq = true
                  elseif key == '"parts"' then
                    if seen_parts then return nil end
                    i = patch_parts(s, i, edits)
                    if not i then return nil end
                    seen_parts = true
                  else
                    i = scan_value(s, i, 0)
                    if not i then return nil end
                  end
                  i = skip_ws(s, i)
                  local sep = string.byte(s, i)
                  if sep == 44 then
                    i = i + 1
                  elseif sep == 125 then
                    i = i + 1
                    break
                  else
                    return nil
                  end
                end
                if not seen_seq or not seen_parts then return nil end
                i = skip_ws(s, i)
                local sep = string.byte(s, i)
                if sep == 44 then
                  i = skip_ws(s, i + 1)
                elseif sep == 93 then
                  return i + 1
                else
                  return nil
                end
              end
            end
            
            local function patch_fact_json(raw, turn_seq, epoch)
              local seq_text = string.format('%d', turn_seq)
              local epoch_text = string.format('%d', epoch)
              local i = skip_ws(raw, 1)
              if string.byte(raw, i) ~= 123 then return nil end
              local edits = {}
              local seen_turn_seq = false
              local seen_epoch = false
              local seen_messages = false
              i = skip_ws(raw, i + 1)
              if string.byte(raw, i) == 125 then return nil end
              while true do
                i = skip_ws(raw, i)
                if string.byte(raw, i) ~= 34 then return nil end
                local key_start = i
                local key_end = scan_string(raw, i)
                if not key_end then return nil end
                local key = string.sub(raw, key_start, key_end - 1)
                i = skip_ws(raw, key_end)
                if string.byte(raw, i) ~= 58 then return nil end
                i = skip_ws(raw, i + 1)
                if key == '"turnSeq"' then
                  if seen_turn_seq then return nil end
                  local value_start = i
                  i = scan_value(raw, i, 0)
                  if not i then return nil end
                  add_edit(edits, value_start, i - 1, seq_text)
                  seen_turn_seq = true
                elseif key == '"epoch"' then
                  if seen_epoch then return nil end
                  local value_start = i
                  i = scan_value(raw, i, 0)
                  if not i then return nil end
                  add_edit(edits, value_start, i - 1, epoch_text)
                  seen_epoch = true
                elseif key == '"messages"' then
                  if seen_messages then return nil end
                  i = patch_messages(raw, i, edits)
                  if not i then return nil end
                  seen_messages = true
                else
                  i = scan_value(raw, i, 0)
                  if not i then return nil end
                end
                i = skip_ws(raw, i)
                local sep = string.byte(raw, i)
                if sep == 44 then
                  i = i + 1
                elseif sep == 125 then
                  i = i + 1
                  break
                else
                  return nil
                end
              end
              if skip_ws(raw, i) <= #raw then return nil end
              if not (seen_turn_seq and seen_epoch and seen_messages) then return nil end
              table.sort(edits, function(a, b) return a.pos > b.pos end)
              local patched = raw
              for _, edit in ipairs(edits) do
                patched = string.sub(patched, 1, edit.pos - 1) .. edit.text .. string.sub(patched, edit.stop + 1)
              end
              return patched
            end
            """;

    private static final RedisScript<Long> APPEND_SCRIPT = new DefaultRedisScript<>(FACT_JSON_PATCH_LUA + """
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
            local decoded, fact = pcall(cjson.decode, ARGV[8])
            if not decoded or type(fact) ~= 'table' then return -14 end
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
            local predictedSeq = (tonumber(redis.call('HGET', KEYS[1], 'turnSeq')) or 0) + 1
            local patched = patch_fact_json(ARGV[8], predictedSeq, nextEpoch)
            if not patched then return -14 end
            local seq = redis.call('HINCRBY', KEYS[1], 'turnSeq', 1)
            redis.call('HSET', KEYS[3], 'fact', patched, 'turnSeq', seq, 'epoch', nextEpoch)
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
    private static final RedisScript<Long> REPLACE_SCRIPT = new DefaultRedisScript<>(FACT_JSON_PATCH_LUA + """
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
            local decoded, fact = pcall(cjson.decode, ARGV[8])
            if not decoded or type(fact) ~= 'table' then return -14 end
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
            local allocateSeq = false
            if not seq then
              seq = (tonumber(redis.call('HGET', KEYS[1], 'turnSeq')) or 0) + 1
              allocateSeq = true
            end
            local patched = patch_fact_json(ARGV[8], seq, nextEpoch)
            if not patched then return -14 end
            if allocateSeq then
              seq = redis.call('HINCRBY', KEYS[1], 'turnSeq', 1)
            end
            redis.call('HSET', KEYS[3], 'fact', patched, 'turnSeq', seq, 'epoch', nextEpoch)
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
     * 活动续期单批脚本：先完成本批全部只读校验，再写入 meta 及各键过期时间，
     * 返回 {@code {code, effectiveExpiresAt, advanced, r1..rn}}；每个键的 r 为 0/1。
     * ARGV: activity, now, sessionTtl, metaGrace, contentGrace, batchTurnCount, expectedTotalTurns。
     */
    private static final RedisScript<List> ACTIVITY_TOUCH_SCRIPT = new DefaultRedisScript<>("""
            -- FACT_ACTIVITY_TOUCH
            if redis.call('EXISTS', KEYS[3]) == 1 then return {-1, 0, 0} end
            if redis.call('HGET', KEYS[1], 'schemaVersion') ~= '1' then return {-3, 0, 0} end
            local now = tonumber(ARGV[2])
            local current = tonumber(redis.call('HGET', KEYS[1], 'expiresAt'))
            if not current then return {-2, 0, 0} end
            if now >= current then return {-2, current, 0} end
            local activity = tonumber(ARGV[1])
            local proposed = activity + tonumber(ARGV[3])
            local effective = current
            local advanced = 0
            if proposed > current then
              effective = proposed
              advanced = 1
            end
            local metaTtl = effective + tonumber(ARGV[4]) - now
            local contentTtl = effective + tonumber(ARGV[5]) - now
            local turnCount = tonumber(ARGV[6])
            local expectedTotal = tonumber(ARGV[7])
            if redis.call('ZCARD', KEYS[2]) ~= expectedTotal then return {-8, 0, 0} end
            local keyCount = #KEYS
            local runCountKeyIndex = keyCount - 1
            local runsKeyIndex = keyCount
            local rawCount = redis.call('GET', KEYS[runCountKeyIndex])
            if not rawCount then return {-9, 0, 0} end
            local runCount = tonumber(rawCount)
            if not runCount or runCount ~= math.floor(runCount) or runCount < 0 then
              return {-9, 0, 0}
            end
            if redis.call('ZCARD', KEYS[runsKeyIndex]) ~= runCount then
              return {-10, 0, 0}
            end
            local targets = {}
            local results = {}
            for i = 1, keyCount do
              results[i] = 0
            end
            for i = 1, keyCount - 2 do
              if i ~= 3 then
                local missingAllowed = (i == 2 and turnCount == 0) or i > 3 + turnCount
                local optionalContent = i > 3 + turnCount
                local target = metaTtl
                if optionalContent then target = contentTtl end
                local pttl = redis.call('PTTL', KEYS[i])
                if pttl == -2 then
                  if not missingAllowed then return {-4, effective, advanced} end
                elseif pttl == -1 then
                  if not missingAllowed then return {-5, effective, advanced} end
                  targets[i] = target
                  results[i] = 1
                elseif target > pttl then
                  targets[i] = target
                  results[i] = 1
                end
              end
            end
            local countTarget = metaTtl
            if runCount > 0 then countTarget = contentTtl end
            local countPttl = redis.call('PTTL', KEYS[runCountKeyIndex])
            if countPttl == -2 then return {-9, effective, advanced} end
            if countPttl == -1 or (countPttl > 0 and countTarget > countPttl) then
              targets[runCountKeyIndex] = countTarget
              results[runCountKeyIndex] = 1
            end
            if runCount > 0 then
              local runsPttl = redis.call('PTTL', KEYS[runsKeyIndex])
              if runsPttl == -2 then return {-10, effective, advanced} end
              if runsPttl == -1 or (runsPttl > 0 and contentTtl > runsPttl) then
                targets[runsKeyIndex] = contentTtl
                results[runsKeyIndex] = 1
              end
            end
            if advanced == 1 then
              redis.call('HSET', KEYS[1], 'lastUserActivityAt', ARGV[1], 'expiresAt', effective)
            end
            for i = 1, keyCount do
              if results[i] == 1 then
                local set = redis.call('PEXPIRE', KEYS[i], targets[i])
                if set ~= 1 then return {-6, effective, advanced} end
              end
            end
            local response = {0, effective, advanced}
            for i = 1, keyCount do
              response[#response + 1] = results[i]
            end
            return response
            """, List.class);

    /**
     * KEYS[1]=throttle；ARGV[1]=token。仅 token 匹配才删除，失败页可立即重试。
     */
    private static final RedisScript<Long> THROTTLE_RELEASE_SCRIPT = new DefaultRedisScript<>("""
            -- FACT_THROTTLE_RELEASE
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('DEL', KEYS[1])
            end
            return 0
            """, Long.class);

    /**
     * 摘要唯一发布口。KEYS: meta, summary, guard, compaction-lease, compaction-lease:fence。
     * ARGV: viewJson, summaryId, expectedVersion, expectedEpoch, tenantId, userId, schemaVersion,
     * now, leaseToken, fence, contentGrace。
     * 返回 [1, nextVersion, nextEpoch, replayed] 或负错误码。
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static final RedisScript<List> SUMMARY_PUBLISH_SCRIPT = new DefaultRedisScript<>("""
            -- FACT_SUMMARY_PUBLISH
            local meta, summary, guard = KEYS[1], KEYS[2], KEYS[3]
            local lease, fenceKey = KEYS[4], KEYS[5]
            if redis.call('EXISTS', guard) == 1 then return {-1} end
            if redis.call('EXISTS', meta) == 0 then return {-2} end
            local tenant = redis.call('HGET', meta, 'tenantId')
            local user = redis.call('HGET', meta, 'userId')
            local schema = redis.call('HGET', meta, 'schemaVersion')
            if tenant ~= ARGV[5] or user ~= ARGV[6] then return {-3} end
            if tonumber(schema) ~= tonumber(ARGV[7]) then return {-4} end
            local expiresAt = tonumber(redis.call('HGET', meta, 'expiresAt'))
            local now = tonumber(ARGV[8])
            if not expiresAt or now >= expiresAt then return {-2} end
            local epoch = tonumber(redis.call('HGET', meta, 'epoch')) or 0
            local metaVersion = tonumber(redis.call('HGET', meta, 'version')) or 0
            local leaseVal = redis.call('GET', lease)
            local fenceVal = redis.call('GET', fenceKey)
            if not leaseVal or leaseVal ~= ARGV[9] or not fenceVal
               or tonumber(fenceVal) ~= tonumber(ARGV[10]) then return {-5} end
            local okCand, candidate = pcall(cjson.decode, ARGV[1])
            if not okCand or type(candidate) ~= 'table' then return {-10} end
            if candidate.reason ~= 'AUTO' and candidate.reason ~= 'MANUAL'
               and candidate.reason ~= 'OVERFLOW' then return {-11} end
            local summaryId = ARGV[2]
            local storedRaw = redis.call('HGET', summary, 'v:' .. summaryId)
            if storedRaw then
              local okStored, stored = pcall(cjson.decode, storedRaw)
              if not okStored or type(stored) ~= 'table' then return {-8} end
              if stored.status ~= 'ACTIVE' and stored.status ~= 'SUPERSEDED' then return {-8} end
              if stored.reason ~= 'AUTO' and stored.reason ~= 'MANUAL'
                 and stored.reason ~= 'OVERFLOW' then return {-11} end
              local fields = {'summaryId','version','summaryCoveredSeq','coveredHash','model',
                'promptVersion','inputTokens','outputTokens','createdAt','reason','content'}
              for _, f in ipairs(fields) do
                local a, b = stored[f], candidate[f]
                local same
                if a == nil and b == nil then same = true
                elseif a == nil or b == nil then same = false
                elseif type(a) == 'number' and type(b) == 'number' then same = (a == b)
                else same = tostring(a) == tostring(b) end
                if not same then return {-7} end
              end
              return {1, tonumber(stored.version) or 0, epoch, 1}
            end
            local candStatus = candidate.status
            if candStatus ~= 'ACTIVE' then return {-8} end
            if candidate.coveredHash == nil or tostring(candidate.coveredHash) == ''
               or candidate.content == nil or tostring(candidate.content) == '' then return {-10} end
            local expectedVersion = tonumber(ARGV[3])
            local expectedEpoch = tonumber(ARGV[4])
            if expectedEpoch == nil or expectedEpoch <= 0 or expectedEpoch ~= epoch then return {-9} end
            if expectedVersion == nil or tonumber(candidate.version) ~= expectedVersion + 1 then return {-6} end
            local activeId = redis.call('HGET', summary, 'activeId')
            if activeId and activeId ~= '' then
              local oldRaw = redis.call('HGET', summary, 'v:' .. activeId)
              if not oldRaw then return {-8} end
              local okOld, old = pcall(cjson.decode, oldRaw)
              if not okOld or type(old) ~= 'table' then return {-8} end
              if old.status ~= 'ACTIVE' then return {-8} end
              local oldVersion = tonumber(old.version) or 0
              local oldSeq = tonumber(old.summaryCoveredSeq) or 0
              if oldVersion ~= expectedVersion then return {-6} end
              if tonumber(candidate.summaryCoveredSeq) == nil
                 or tonumber(candidate.summaryCoveredSeq) <= oldSeq then return {-9} end
              old.status = 'SUPERSEDED'
              redis.call('HSET', summary, 'v:' .. activeId, cjson.encode(old))
            else
              if expectedVersion ~= 0 then return {-6} end
              if tonumber(candidate.summaryCoveredSeq) == nil
                 or tonumber(candidate.summaryCoveredSeq) <= 0 then return {-9} end
            end
            candidate.status = 'ACTIVE'
            redis.call('HSET', summary, 'v:' .. summaryId, cjson.encode(candidate), 'activeId', summaryId)
            local ttl = expiresAt + tonumber(ARGV[11]) - now
            if ttl < 1 then ttl = 1 end
            redis.call('PEXPIRE', summary, ttl)
            local newEpoch = epoch + 1
            local newVersion = metaVersion + 1
            redis.call('HSET', meta, 'epoch', newEpoch, 'version', newVersion)
            return {1, expectedVersion + 1, newEpoch, 0}
            """, List.class);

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

    private final StringRedisTemplate redis;

    private final Duration sessionTtl;

    private final Clock clock;

    private final SessionDueIndex due;

    public ConversationFactStore(StringRedisTemplate redis, AiProperties properties, Clock clock) {
        this(redis, properties, clock, new SessionDueIndex(redis, new RedisSessionClock(redis)));
    }

    public ConversationFactStore(StringRedisTemplate redis, AiProperties properties, Clock clock,
                                 SessionDueIndex due) {
        this.redis = redis;
        this.sessionTtl = AiProperties.effectiveSessionTtl(properties.getSessionTtl());
        this.clock = clock;
        this.due = Objects.requireNonNull(due, "due");
    }

    public ConversationSnapshot load(String conversationId) {
        TenantUser owner = RequestContextUtils.require();
        Map<Object, Object> meta = requireOwnedMeta(conversationId, owner);
        if (meta.isEmpty()) {
            return ConversationSnapshot.empty(conversationId);
        }
        int schemaVersion = requireSchema(meta);
        long epoch = Long.parseLong(string(meta.get("epoch")));
        long version = Long.parseLong(string(meta.get("version")));
        String turnsKey = turnsKey(conversationId);
        Long total = this.redis.opsForZSet().zCard(turnsKey);
        if (total == null) {
            throw factReadFailure(conversationId, "turn index cardinality returned null");
        }
        if (total < 0L) {
            throw factReadFailure(conversationId, "turn index cardinality invalid value=" + total);
        }
        long count = total;
        TurnRead turnRead = readTurnsPagewise(conversationId, turnsKey, count);
        boolean degraded = turnRead.missing();
        List<TurnFact> turns = new ArrayList<>(turnRead.turns());
        checkGuard(conversationId);
        SummaryView summaryView = readSummaryView(conversationId);
        Object versionAfter = this.redis.opsForHash().get(metaKey(conversationId), "version");
        if (versionAfter == null) {
            checkGuard(conversationId);
            throw FactAccessException.expired();
        }
        if (Long.parseLong(versionAfter.toString()) != version) {
            throw FactAccessException.conflict("conversation changed while loading");
        }
        turns.sort(Comparator.comparingLong(TurnFact::turnSeq));
        List<FeedbackFact> feedback = readFeedback(conversationId);
        return new ConversationSnapshot(conversationId,
                Long.parseLong(string(meta.get("tenantId"))),
                Long.parseLong(string(meta.get("userId"))),
                Instant.ofEpochMilli(Long.parseLong(string(meta.get("createdAt")))),
                Instant.ofEpochMilli(Long.parseLong(string(meta.get("lastUserActivityAt")))),
                Instant.ofEpochMilli(Long.parseLong(string(meta.get("expiresAt")))),
                string(meta.get("state")), schemaVersion, epoch, turns, summaryView, feedback, degraded);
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
        Map<Object, Object> meta = requireOwnedMeta(conversationId, owner);
        if (meta.isEmpty()) {
            return ConversationSnapshot.empty(conversationId);
        }
        int schemaVersion = requireSchema(meta);
        long epoch = Long.parseLong(string(meta.get("epoch")));
        long version = Long.parseLong(string(meta.get("version")));
        TurnRead turnRead = readTailTurns(conversationId, maxTurns, requiredTurnIds);
        boolean degraded = turnRead.missing();
        List<TurnFact> turns = new ArrayList<>(turnRead.turns());
        checkGuard(conversationId);
        SummaryView summaryView = readSummaryView(conversationId);
        verifyVersionAfter(conversationId, version, "conversation changed while loading tail");
        turns.sort(Comparator.comparingLong(TurnFact::turnSeq));
        return new ConversationSnapshot(conversationId,
                Long.parseLong(string(meta.get("tenantId"))),
                Long.parseLong(string(meta.get("userId"))),
                Instant.ofEpochMilli(Long.parseLong(string(meta.get("createdAt")))),
                Instant.ofEpochMilli(Long.parseLong(string(meta.get("lastUserActivityAt")))),
                Instant.ofEpochMilli(Long.parseLong(string(meta.get("expiresAt")))),
                string(meta.get("state")), schemaVersion, epoch, turns,
                summaryView, readFeedback(conversationId), degraded);
    }

    private Map<Object, Object> requireOwnedMeta(String conversationId, TenantUser owner) {
        checkGuard(conversationId);
        Map<Object, Object> meta = this.redis.opsForHash().entries(metaKey(conversationId));
        if (meta == null) {
            throw factReadFailure(conversationId, "meta entries returned null");
        }
        if (meta.isEmpty()) {
            if (BooleanUtils.isTrue(this.redis.hasKey(turnsKey(conversationId)))) {
                throw FactAccessException.expired();
            }
            return meta;
        }
        if (!owns(meta, owner)) {
            return Map.of();
        }
        return meta;
    }

    private void verifyVersionAfter(String conversationId, long version, String conflictMessage) {
        Object versionAfter = this.redis.opsForHash().get(metaKey(conversationId), "version");
        if (versionAfter == null) {
            checkGuard(conversationId);
            throw FactAccessException.expired();
        }
        if (Long.parseLong(versionAfter.toString()) != version) {
            throw FactAccessException.conflict(conflictMessage);
        }
    }

    public void create(String conversationId, Instant createdAt) {
        TenantUser owner = RequestContextUtils.require();
        Instant created = createdAt == null ? this.clock.instant() : createdAt;
        long expiresAt = created.plus(this.sessionTtl).toEpochMilli();
        long ttl = this.sessionTtl.plus(META_GRACE).toMillis();
        Long result = this.redis.execute(CREATE_SCRIPT,
                List.of(metaKey(conversationId), guardKey(conversationId), runCountKey(conversationId)),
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
        registerDueAfterCreate(conversationId);
    }

    /**
     * create 成功后把会话登记进到期索引：expiresAt 取权威 meta 字段，due 失败可观测且不回滚 meta。
     */
    private void registerDueAfterCreate(String conversationId) {
        Object raw;
        try {
            raw = this.redis.opsForHash().get(metaKey(conversationId), "expiresAt");
        } catch (RuntimeException ex) {
            log.warn("conversation fact create due expiresAt read failed conversationId={}", conversationId, ex);
            throw new AiStateUnavailableException("conversation fact meta expiresAt read failed conversationId="
                    + conversationId, ex);
        }
        long expiresAtMs = raw == null ? Long.MIN_VALUE
                : NumberUtils.toLong(String.valueOf(raw), Long.MIN_VALUE);
        if (expiresAtMs <= 0L) {
            log.warn("conversation fact create meta expiresAt unavailable conversationId={}", conversationId);
            throw new AiStateUnavailableException("conversation fact meta expiresAt unavailable conversationId="
                    + conversationId);
        }
        Instant expiresAt = Instant.ofEpochMilli(expiresAtMs);
        try {
            this.due.register(conversationId, expiresAt);
        } catch (RuntimeException ex) {
            log.warn("conversation fact create due register failed conversationId={} expiresAt={}",
                    conversationId, expiresAt, ex);
            throw ex;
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
        if (result == -14L) {
            throw new AiStateUnavailableException("fact json patch failed; refusing fact append conversationId="
                    + conversationId);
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
        if (result == -14L) {
            throw new AiStateUnavailableException("fact json patch failed; refusing fact replace conversationId="
                    + conversationId);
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
        return ownerAccess(conversationId, this.clock.instant());
    }

    /**
     * 活动链入口：使用同一 Redis TIME 快照判断到期，不回退实例时钟。
     */
    public OwnerAccess ownerAccess(String conversationId, Instant now) {
        Objects.requireNonNull(now, "now");
        OwnerMeta meta = ownerMeta(conversationId, now.toEpochMilli());
        return meta.access() == OwnerAccess.OWNED ? guardAccess(conversationId) : meta.access();
    }

    public long currentEpoch(String conversationId) {
        OwnerMeta meta = ownerMeta(conversationId);
        if (meta.access() != OwnerAccess.OWNED) {
            throw accessFailure(meta.access());
        }
        return Long.parseLong(string(meta.meta().get("epoch")));
    }

    /**
     * guard 感知的当前 epoch 读取：先执行 {@link #checkGuard(String)}，再复用
     * {@link #currentEpoch(String)} 的 ownerMeta/owner 校验和 epoch 返回；不改变
     * {@code currentEpoch} 与 {@code ownerAccess} 的既有语义。
     */
    public long currentEpochGuarded(String conversationId) {
        checkGuard(conversationId);
        return currentEpoch(conversationId);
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
        return ownerMeta(conversationId, this.clock.instant().toEpochMilli());
    }

    private OwnerMeta ownerMeta(String conversationId, long nowMillis) {
        TenantUser owner = RequestContextUtils.require();
        Map<Object, Object> meta = this.redis.opsForHash().entries(metaKey(conversationId));
        if (MapUtils.isEmpty(meta) || !owns(meta, owner)) {
            return new OwnerMeta(OwnerAccess.NOT_FOUND, Map.of());
        }
        int schemaVersion = Integer.parseInt(string(meta.get("schemaVersion")));
        if (schemaVersion != SCHEMA_VERSION) {
            throw FactAccessException.schemaUnsupported(schemaVersion);
        }
        if (nowMillis >= Long.parseLong(string(meta.get("expiresAt")))) {
            return new OwnerMeta(OwnerAccess.EXPIRED, meta);
        }
        return new OwnerMeta(OwnerAccess.OWNED, meta);
    }

    private OwnerAccess guardAccess(String conversationId) {
        String guard = this.redis.opsForValue().get(guardKey(conversationId));
        if (guard == null) {
            return OwnerAccess.OWNED;
        }
        ConversationPurgeGuard.GuardState state = ConversationPurgeGuard.parse(guard);
        if (state == null || state.corrupt()) {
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
        ConversationPurgeGuard.GuardState state = ConversationPurgeGuard.parse(guard);
        if (state == null || state.corrupt()
                || (!state.state().equals("PURGING") && !state.state().equals("PURGED"))) {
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

    /**
     * 摘要发布结果：新发布或精确重放后的下次代次/版本。
     */
    public record SummaryPublishResult(long nextEpoch, long nextVersion, boolean replayed) {
    }

    /**
     * 摘要唯一发布口：先 owner/schema/expiry/guard/lease/fence，再按不可变字段精确幂等重放，
     * 仅 summaryId 不存在时执行 expectedVersion/expectedEpoch/coveredSeq/version+1 新发布 CAS。
     */
    @SuppressWarnings("unchecked")
    public SummaryPublishResult publishSummary(String conversationId, SummaryView view, long expectedVersion,
                                               long expectedEpoch, ClaimToken leaseToken) {
        if (view == null || StringUtils.isBlank(view.summaryId())) {
            throw new IllegalArgumentException("summary view is required");
        }
        if (!isValidSummaryReason(view.reason())) {
            throw FactAccessException.conflict("summary reason invalid");
        }
        if (leaseToken == null || StringUtils.isBlank(leaseToken.ownerToken()) || leaseToken.fence() <= 0L) {
            throw FactAccessException.staleEpoch();
        }
        TenantUser owner = RequestContextUtils.require();
        SummaryView candidate = withMillisecondCreatedAt(view);
        List<?> result;
        try {
            result = this.redis.execute(SUMMARY_PUBLISH_SCRIPT,
                    List.of(metaKey(conversationId), summaryKey(conversationId), guardKey(conversationId),
                            compactionLeaseKey(conversationId), compactionLeaseFenceKey(conversationId)),
                    write(candidate), view.summaryId(), String.valueOf(expectedVersion),
                    String.valueOf(expectedEpoch), String.valueOf(owner.tenantId()),
                    String.valueOf(owner.userId()), String.valueOf(SCHEMA_VERSION),
                    String.valueOf(this.clock.instant().toEpochMilli()),
                    leaseToken.fence() + "|" + leaseToken.ownerToken(),
                    String.valueOf(leaseToken.fence()), String.valueOf(CONTENT_GRACE.toMillis()));
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("summary publish failed", ex);
        }
        if (result == null || result.isEmpty()) {
            throw new AiStateUnavailableException("summary publish returned no result");
        }
        return toPublishResult(result, expectedVersion);
    }

    private static SummaryView withMillisecondCreatedAt(SummaryView view) {
        Instant createdAt = view.createdAt();
        if (createdAt == null) {
            return view;
        }
        Instant truncated = createdAt.truncatedTo(ChronoUnit.MILLIS);
        if (truncated.equals(createdAt)) {
            return view;
        }
        return new SummaryView(view.summaryId(), view.version(), view.summaryCoveredSeq(), view.coveredHash(),
                view.model(), view.promptVersion(), view.status(), view.inputTokens(), view.outputTokens(),
                truncated, view.reason(), view.content());
    }

    private SummaryPublishResult toPublishResult(List<?> result, long expectedVersion) {
        long code = number(result.getFirst());
        if (code == 1L) {
            long version = result.size() > 1 ? number(result.get(1)) : 0L;
            long epoch = result.size() > 2 ? number(result.get(2)) : 0L;
            boolean replayed = result.size() > 3 && number(result.get(3)) == 1L;
            return new SummaryPublishResult(epoch, version, replayed);
        }
        throw switch ((int) code) {
            case -1 -> FactAccessException.purging();
            case -2 -> FactAccessException.expired();
            case -3 -> FactAccessException.unauthorized();
            case -4 -> FactAccessException.schemaUnsupported(SCHEMA_VERSION);
            case -5 -> FactAccessException.staleEpoch();
            case -6 -> FactAccessException.versionMismatch((int) expectedVersion);
            case -7 -> FactAccessException.conflict("summary immutable fields differ");
            case -8 -> FactAccessException.conflict("summary status invalid");
            case -9 -> FactAccessException.conflict("summary coveredSeq/epoch not advancing");
            case -10 -> FactAccessException.conflict("summary content/coveredHash invalid");
            case -11 -> FactAccessException.conflict("summary reason invalid");
            default -> new AiStateUnavailableException("summary publish unknown result " + code);
        };
    }

    private static long number(Object raw) {
        if (raw instanceof Number value) {
            return value.longValue();
        }
        if (raw instanceof byte[] bytes) {
            return Long.parseLong(new String(bytes, StandardCharsets.UTF_8));
        }
        return Long.parseLong(String.valueOf(raw));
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
        facts.sort(Comparator.comparingLong(PendingCardFact::createdAtMs)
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
     * 会话级只读 feedback 评分：只读 feedback HASH，不读取 turn 正文。
     */
    public Map<String, Integer> readFeedbackRatings(String conversationId) {
        TenantUser owner = RequestContextUtils.require();
        checkGuard(conversationId);
        Map<Object, Object> meta = this.redis.opsForHash().entries(metaKey(conversationId));
        if (MapUtils.isEmpty(meta) || !owns(meta, owner)) {
            return Map.of();
        }
        requireSchema(meta);
        if (this.clock.instant().toEpochMilli() >= Long.parseLong(string(meta.get("expiresAt")))) {
            throw FactAccessException.expired();
        }
        Map<String, Integer> ratings = new LinkedHashMap<>();
        for (Object raw : this.redis.opsForHash().entries(feedbackKey(conversationId)).values()) {
            FeedbackFact feedback = read(raw.toString(), FeedbackFact.class);
            ratings.put(feedback.messageId(), feedback.rating());
        }
        return Map.copyOf(ratings);
    }

    /**
     * 当前 B1 事实 meta.version 快照值（供新 TerminalCommit 的 expectedFactVersion CAS）。
     */
    public long currentFactVersion(String conversationId) {
        OwnerMeta meta = ownerMeta(conversationId);
        if (meta.access() != OwnerAccess.OWNED) {
            throw accessFailure(meta.access());
        }
        Object version = meta.meta().get("version");
        return version == null ? 0L : Long.parseLong(version.toString());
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
     * B4 编排唯一 B1 事实删除入口：只删
     * {@code pending→summary→feedback→artifactRefs→turn:*→turns→meta}，
     * 不获取/完成 guard，不操作 due/claim/run。meta 已被同一 PURGING/PURGED guard 删除时
     * 在有效 fence/tenant/SYSTEM 作用域下继续删除并核验 pending/summary/feedback/artifactRefs/
     * turn/turns，只有确认无残留才返回 completed；删除失败返回 partial，不得以 ABSENT 卡死。
     */
    public PurgeResult delete(String conversationId, long expectedEpoch) {
        if (expectedEpoch <= 0L) {
            return PurgeResult.staleFence();
        }
        Map<Object, Object> meta = this.redis.opsForHash().entries(metaKey(conversationId));
        if (meta == null) {
            log.warn("conversation fact purge meta read returned no result conversationId={} epoch={}",
                    conversationId, expectedEpoch);
            return PurgeResult.partial("meta", 0, List.of(conversationId));
        }
        if (meta.isEmpty()) {
            return deleteAfterMetaGone(conversationId, expectedEpoch);
        }
        if (StringUtils.isAnyBlank(string(meta.get("tenantId")), string(meta.get("userId")))) {
            return PurgeResult.absent();
        }
        long tenantId = Long.parseLong(string(meta.get("tenantId")));
        long userId = Long.parseLong(string(meta.get("userId")));
        authorizeSystem(tenantId);
        if (expectedEpoch != Long.parseLong(string(meta.get("epoch")))) {
            return PurgeResult.staleFence();
        }
        PurgeProgress progress = new PurgeProgress();
        try (RunIdentityScope.Scope ignored =
                     RunIdentityScope.open(tenantId, TenantUser.SYSTEM_USER_ID)) {
            progress.phase = "runKeys";
            validateRunIndexBeforeFactPurge(conversationId, meta);
            purgeFactKeys(conversationId, progress);
            return PurgeResult.completed(progress.deleted);
        } catch (RuntimeException ex) {
            log.warn("conversation fact purge failed conversationId={} epoch={} phase={}",
                    conversationId, expectedEpoch, progress.phase, ex);
            return PurgeResult.partial(progress.phase, progress.deleted, List.of(conversationId));
        }
    }

    /**
     * system-only、meta-only 的销毁目标读取：不读取 turn/message/part 正文。
     *
     * <p>meta 存在时返回记录身份、epoch 与 expiresAt；meta 已删除但仍有同 fence/tenant 的
     * PURGING/PURGED guard 时返回 guard 的租户/fence 并以 {@code SYSTEM_USER_ID} 作为删除身份；
     * 其余情况返回 ABSENT 或 UNKNOWN。null 结果一律 UNKNOWN，不按缺失推断。
     *
     * @param fallbackExpiresAt guard-only 目标的到期时间（sweeper 传 due score；可为 null）
     */
    public PurgeTarget purgeTargetForSystem(String conversationId, Instant fallbackExpiresAt) {
        Map<Object, Object> meta = this.redis.opsForHash().entries(metaKey(conversationId));
        if (meta == null) {
            log.warn("conversation purge target meta read returned no result conversationId={}",
                    conversationId);
            return PurgeTarget.unknown();
        }
        if (meta.isEmpty()) {
            return guardOnlyTarget(conversationId, fallbackExpiresAt);
        }
        return metaTarget(conversationId, meta);
    }

    private PurgeTarget guardOnlyTarget(String conversationId, Instant fallbackExpiresAt) {
        ConversationPurgeGuard.GuardState state = new ConversationPurgeGuard(this.redis).state(conversationId);
        if (state == null) {
            return PurgeTarget.absent();
        }
        if (state.corrupt()) {
            log.warn("conversation purge target guard is corrupt conversationId={}", conversationId);
            return PurgeTarget.unknown();
        }
        if (!Strings.CS.equals("PURGING", state.state()) && !Strings.CS.equals("PURGED", state.state())) {
            log.warn("conversation purge target guard state is unsupported conversationId={} state={}",
                    conversationId, state.state());
            return PurgeTarget.unknown();
        }
        Instant expiresAt = fallbackExpiresAt == null ? Instant.EPOCH : fallbackExpiresAt;
        epochUnderSystemScope(state.tenantId(), state.fence());
        return PurgeTarget.found(state.tenantId(), TenantUser.SYSTEM_USER_ID, state.fence(),
                expiresAt, false);
    }

    private PurgeTarget metaTarget(String conversationId, Map<Object, Object> meta) {
        String tenant = string(meta.get("tenantId"));
        String user = string(meta.get("userId"));
        String epoch = string(meta.get("epoch"));
        String expiresAt = string(meta.get("expiresAt"));
        if (StringUtils.isAnyBlank(tenant, user, epoch, expiresAt)) {
            log.warn("conversation purge target meta is incomplete conversationId={}", conversationId);
            return PurgeTarget.unknown();
        }
        long tenantId = NumberUtils.toLong(tenant, Long.MIN_VALUE);
        long userId = NumberUtils.toLong(user, Long.MIN_VALUE);
        long fence = NumberUtils.toLong(epoch, Long.MIN_VALUE);
        long expiresAtMs = NumberUtils.toLong(expiresAt, Long.MIN_VALUE);
        if (tenantId <= 0L || (userId <= 0L && userId != TenantUser.SYSTEM_USER_ID)
                || fence <= 0L || expiresAtMs <= 0L) {
            log.warn("conversation purge target meta is invalid conversationId={}", conversationId);
            return PurgeTarget.unknown();
        }
        epochUnderSystemScope(tenantId, fence);
        return PurgeTarget.found(tenantId, userId, fence, Instant.ofEpochMilli(expiresAtMs), true);
    }

    private PurgeResult deleteAfterMetaGone(String conversationId, long expectedEpoch) {
        ConversationPurgeGuard.GuardState state = new ConversationPurgeGuard(this.redis).state(conversationId);
        if (state == null || state.corrupt() || state.fence() != expectedEpoch
                || (!Strings.CS.equals("PURGING", state.state()) && !Strings.CS.equals("PURGED", state.state()))) {
            return PurgeResult.absent();
        }
        authorizeSystem(state.tenantId());
        PurgeProgress progress = new PurgeProgress();
        try (RunIdentityScope.Scope ignored =
                     RunIdentityScope.open(state.tenantId(), TenantUser.SYSTEM_USER_ID)) {
            progress.phase = "runKeys";
            validateRunIndexBeforeFactPurge(conversationId, null);
            purgeFactKeys(conversationId, progress);
            return PurgeResult.completed(progress.deleted);
        } catch (RuntimeException ex) {
            log.warn("conversation fact purge after meta gone failed conversationId={} epoch={} phase={}",
                    conversationId, expectedEpoch, progress.phase, ex);
            return PurgeResult.partial(progress.phase, progress.deleted, List.of(conversationId));
        }
    }

    private void validateRunIndexBeforeFactPurge(String conversationId, Map<Object, Object> meta) {
        long count = com.example.configmgr.ai.run.RunStore.readRunIndexCount(this.redis, conversationId);
        if (count != 0L) {
            throw new AiStateUnavailableException("conversation runs not cleared before fact purge conversationId="
                    + conversationId + " runCount=" + count);
        }
        if (meta != null && (StringUtils.isNotBlank(string(meta.get("activeRunId")))
                || StringUtils.isNotBlank(string(meta.get("terminalAttempt"))))) {
            throw new AiStateUnavailableException("conversation meta still references run before fact purge conversationId="
                    + conversationId);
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
        progress.phase = "events";
        progress.deleted += deleteKey(com.example.configmgr.ai.run.RedisConversationEventStore.eventsKey(conversationId));
        progress.deleted += deleteKey(com.example.configmgr.ai.run.RedisConversationEventStore.snapshotKey(conversationId));
        progress.deleted += deleteKey(com.example.configmgr.ai.run.RedisConversationEventStore.eventTrimKey(conversationId));
        progress.phase = "meta";
        progress.deleted += deleteKey(metaKey(conversationId));
    }

    private void deleteTurnBatches(String conversationId, PurgeProgress progress) {
        String turnsKey = turnsKey(conversationId);
        while (true) {
            Set<String> ids = this.redis.opsForZSet().range(turnsKey, 0, BATCH_SIZE - 1);
            if (ids == null) {
                throw new IllegalStateException("turn index range did not return a result");
            }
            if (ids.isEmpty()) {
                return;
            }
            List<String> keys = new ArrayList<>(ids.size());
            for (String turnId : ids) {
                keys.add(turnKey(conversationId, turnId));
            }
            int existing = existingCount(keys);
            Long removed = this.redis.delete(keys);
            if (removed == null) {
                throw new IllegalStateException("turn batch delete did not return a result");
            }
            int actual = removed.intValue();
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
        Object result = this.redis.execute(ZSCORE_EXISTS_SCRIPT, List.of(key), member);
        if (result == null) {
            throw new IllegalStateException("turn index check did not return a result");
        }
        return "1".equals(result);
    }

    public TouchResult touchActivity(String conversationId, Instant activityAt, Instant now) {
        Objects.requireNonNull(activityAt, "activityAt");
        Objects.requireNonNull(now, "now");
        OwnerMeta meta = ownerMeta(conversationId, now.toEpochMilli());
        Instant currentExpiry = expiry(meta.meta());
        if (meta.access() == OwnerAccess.NOT_FOUND) {
            return new TouchResult(TouchOutcome.NOT_FOUND, null, false);
        }
        if (meta.access() != OwnerAccess.OWNED) {
            return new TouchResult(TouchOutcome.valueOf(meta.access().name()), currentExpiry, false);
        }
        OwnerAccess guard = guardAccess(conversationId);
        if (guard != OwnerAccess.OWNED) {
            return new TouchResult(TouchOutcome.valueOf(guard.name()), currentExpiry, false);
        }
        String throttle = throttleKey(conversationId);
        String token = UUID.randomUUID().toString();
        Boolean acquired = this.redis.opsForValue()
                .setIfAbsent(throttle, token, THROTTLE_TTL);
        if (acquired == null) {
            throw activityFailure(conversationId, "throttle acquisition returned null");
        }
        if (!BooleanUtils.isTrue(acquired)) {
            return new TouchResult(TouchOutcome.THROTTLED, currentExpiry, false, null, false);
        }
        Instant effectiveActivity = activityAt.isAfter(now) ? now : activityAt;
        try {
            return touchActivityBatched(conversationId, effectiveActivity, now, token);
        } catch (ActivityTouchException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new ActivityTouchException("activity touch failed conversationId=" + conversationId,
                    ex, token);
        }
    }

    /**
     * 释放本次活动 throttle；null 结果必须 WARN 并失败关闭。仅按 token 精确删除。
     */
    public boolean releaseActivityThrottle(String conversationId, String token) {
        if (StringUtils.isBlank(token)) {
            return false;
        }
        try {
            Long released = this.redis.execute(THROTTLE_RELEASE_SCRIPT,
                    List.of(throttleKey(conversationId)), token);
            if (released == null) {
                log.warn("activity throttle release returned null conversationId={}", conversationId);
                throw new AiStateUnavailableException("activity throttle release returned null conversationId="
                        + conversationId);
            }
            return released > 0L;
        } catch (AiStateUnavailableException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            log.warn("activity throttle release failed conversationId={}", conversationId, ex);
            throw new AiStateUnavailableException("activity throttle release failed conversationId="
                    + conversationId, ex);
        }
    }

    private TouchResult touchActivityBatched(String conversationId, Instant activity, Instant now,
                                             String token) {
        Long totalTurns = this.redis.opsForZSet().zCard(turnsKey(conversationId));
        if (totalTurns == null) {
            throw activityFailure(conversationId, "turn count returned null", token);
        }
        long expectedTotal = totalTurns;
        long offset = 0L;
        boolean firstBatch = true;
        TouchResult first = null;
        TouchResult renewed = null;
        while (firstBatch || offset < expectedTotal) {
            Set<String> turnIds = activityTurnPage(conversationId, offset, expectedTotal, token);
            List<String> keys = activityKeys(conversationId, turnIds, firstBatch);
            List<?> raw = this.redis.execute(ACTIVITY_TOUCH_SCRIPT, keys,
                    String.valueOf(activity.toEpochMilli()),
                    String.valueOf(now.toEpochMilli()), String.valueOf(this.sessionTtl.toMillis()),
                    String.valueOf(META_GRACE.toMillis()), String.valueOf(CONTENT_GRACE.toMillis()),
                    String.valueOf(turnIds.size()), String.valueOf(expectedTotal));
            TouchResult result = activityResult(conversationId, raw, token, keys.size());
            if (first == null) {
                first = result;
            }
            if (result.outcome() == TouchOutcome.RENEWED && renewed == null) {
                renewed = result;
            }
            offset += turnIds.size();
            firstBatch = false;
        }
        return renewed != null ? renewed : first;
    }

    private Set<String> activityTurnPage(String conversationId, long offset, long expectedTotal,
                                         String token) {
        Set<String> turnIds = this.redis.opsForZSet()
                .range(turnsKey(conversationId), offset, offset + BATCH_SIZE - 1);
        if (turnIds == null) {
            throw activityFailure(conversationId, "turns range returned null", token);
        }
        if (turnIds.isEmpty() && offset < expectedTotal) {
            throw activityFailure(conversationId, "activity touch turn set changed during renewal", token);
        }
        return turnIds;
    }

    private List<String> activityKeys(String conversationId, Set<String> turnIds, boolean firstBatch) {
        List<String> keys = new ArrayList<>(3 + turnIds.size() + (firstBatch ? 6 : 0));
        keys.add(metaKey(conversationId));
        keys.add(turnsKey(conversationId));
        keys.add(guardKey(conversationId));
        for (String turnId : turnIds) {
            keys.add(turnKey(conversationId, turnId));
        }
        if (firstBatch) {
            keys.add(summaryKey(conversationId));
            keys.add(feedbackKey(conversationId));
            keys.add(pendingKey(conversationId));
            keys.add(artifactRefsKey(conversationId));
            keys.add(com.example.configmgr.ai.run.RedisConversationEventStore.snapshotKey(conversationId));
            keys.add(com.example.configmgr.ai.run.RedisConversationEventStore.eventTrimKey(conversationId));
        }
        keys.add(runCountKey(conversationId));
        keys.add(runsKey(conversationId));
        return keys;
    }

    private TouchResult activityResult(String conversationId, List<?> raw, String token, int keyCount) {
        if (raw == null || raw.size() < 3) {
            throw activityFailure(conversationId,
                    "activity touch script returned incomplete result", token);
        }
        long code = longValue(raw.get(0));
        long expiresAt = longValue(raw.get(1));
        long advancedValue = longValue(raw.get(2));
        if (advancedValue != 0L && advancedValue != 1L) {
            throw activityFailure(conversationId,
                    "activity touch returned invalid advanced=" + advancedValue, token);
        }
        boolean advanced = advancedValue == 1L;
        if (code == -3L) {
            throw activityFailure(conversationId, "activity touch unsupported schema", token);
        }
        if (code == -8L) {
            throw activityFailure(conversationId, "activity touch turn set changed during renewal", token);
        }
        if (code != 0L) {
            throw activityFailure(conversationId, "activity touch failed code=" + code, token);
        }
        validatePerKeyResults(conversationId, raw, token, keyCount);
        if (expiresAt <= 0L) {
            throw activityFailure(conversationId, "activity touch returned no expiresAt", token);
        }
        return new TouchResult(advanced ? TouchOutcome.RENEWED : TouchOutcome.THROTTLED,
                Instant.ofEpochMilli(expiresAt), advanced, token, true);
    }

    private void validatePerKeyResults(String conversationId, List<?> raw, String token, int keyCount) {
        if (raw.size() != 3 + keyCount) {
            throw activityFailure(conversationId,
                    "activity touch per-key result count mismatch expected=" + keyCount
                            + " actual=" + (raw.size() - 3), token);
        }
        for (int i = 3; i < raw.size(); i++) {
            long value = longValue(raw.get(i));
            if (value != 0L && value != 1L) {
                throw activityFailure(conversationId,
                        "activity touch per-key result invalid index=" + (i - 2) + " value=" + value, token);
            }
        }
    }

    private static long longValue(Object value) {
        if (!(value instanceof Number number)) {
            throw new AiStateUnavailableException("activity touch result is not numeric");
        }
        return number.longValue();
    }

    private AiStateUnavailableException activityFailure(String conversationId, String detail) {
        return activityFailure(conversationId, detail, null);
    }

    private AiStateUnavailableException activityFailure(String conversationId, String detail, String token) {
        log.warn("activity touch failed conversationId={} detail={}", conversationId, detail);
        String message = "activity touch failed conversationId=" + conversationId + " detail=" + detail;
        return token == null ? new AiStateUnavailableException(message)
                : new ActivityTouchException(message, null, token);
    }

    private static Instant expiry(Map<Object, Object> meta) {
        Object raw = meta.get("expiresAt");
        return raw == null ? null : Instant.ofEpochMilli(Long.parseLong(raw.toString()));
    }

    public static String baseKey(String conversationId) {
        return PREFIX + "{c:" + SessionKeyCodec.escapedId(conversationId) + "}";
    }

    /**
     * 会话压缩租约键（与 baseKey 同槽，B4 purge 与 B7 共用）。
     */
    public static String compactionLeaseKey(String conversationId) {
        return baseKey(conversationId) + ":compaction-lease";
    }

    public static String compactionLeaseFenceKey(String conversationId) {
        return compactionLeaseKey(conversationId) + ":fence";
    }

    public static final Duration COMPACTION_LEASE_TTL = Duration.ofSeconds(60);

    public static final Duration COMPACTION_LEASE_RENEW_INTERVAL = Duration.ofSeconds(20);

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

    public static String runsKey(String conversationId) {
        return baseKey(conversationId) + ":runs";
    }

    public static String runCountKey(String conversationId) {
        return baseKey(conversationId) + ":run-count";
    }

    public static String purgeScanCursorKey(String conversationId) {
        return baseKey(conversationId) + ":purge-scan-cursor";
    }

    private SummaryView readSummaryView(String conversationId) {
        Object activeRaw = this.redis.opsForHash().get(summaryKey(conversationId), "activeId");
        if (activeRaw == null) {
            return null;
        }
        String activeId = string(activeRaw);
        if (StringUtils.isBlank(activeId)) {
            return null;
        }
        Object raw = this.redis.opsForHash().get(summaryKey(conversationId), "v:" + activeId);
        if (raw == null) {
            throw new AiStateUnavailableException("active summary content is missing summaryId=" + activeId);
        }
        SummaryView view;
        try {
            view = read(raw.toString(), SummaryView.class);
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("active summary is corrupt summaryId=" + activeId, ex);
        }
        if (view == null || !SummaryView.ACTIVE.equals(view.status())
                || !activeId.equals(view.summaryId()) || view.version() <= 0L
                || view.summaryCoveredSeq() < 0L || !isValidSummaryReason(view.reason())
                || StringUtils.isAnyBlank(view.coveredHash(), view.content(),
                view.model(), view.promptVersion())) {
            throw new AiStateUnavailableException("active summary invariant violated summaryId=" + activeId);
        }
        return view;
    }

    private static boolean isValidSummaryReason(String reason) {
        return Strings.CS.equals("AUTO", reason) || Strings.CS.equals("MANUAL", reason)
                || Strings.CS.equals("OVERFLOW", reason);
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

    private TurnRead readTurnsPagewise(String conversationId, String turnsKey, long count) {
        int batches = (int) ((count + BATCH_SIZE - 1) / BATCH_SIZE);
        List<TurnFact> turns = new ArrayList<>();
        boolean missing = false;
        long indexed = 0L;
        for (int batch = 0; batch < batches; batch++) {
            long start = (long) batch * BATCH_SIZE;
            long expectedPageSize = Math.min(BATCH_SIZE, count - start);
            Set<String> ids = this.redis.opsForZSet().range(turnsKey, start, start + BATCH_SIZE - 1);
            if (ids == null) {
                throw factReadFailure(conversationId,
                        "turn index range returned null offset=" + start);
            }
            if ((long) ids.size() != expectedPageSize) {
                throw factReadFailure(conversationId,
                        "turn index range returned incomplete page offset=" + start
                                + " expected=" + expectedPageSize + " actual=" + ids.size());
            }
            indexed += ids.size();
            TurnRead read = readTurns(conversationId, ids);
            turns.addAll(read.turns());
            missing |= read.missing();
        }
        if (indexed != count) {
            throw factReadFailure(conversationId,
                    "turn index cardinality mismatch expected=" + count + " actual=" + indexed);
        }
        return new TurnRead(turns, missing);
    }

    private TurnRead readTailTurns(String conversationId, int maxTurns, Set<String> requiredTurnIds) {
        Set<String> ids = new LinkedHashSet<>();
        if (maxTurns > 0) {
            Set<String> tail = this.redis.opsForZSet()
                    .reverseRange(turnsKey(conversationId), 0, maxTurns - 1L);
            if (tail == null) {
                throw factReadFailure(conversationId, "turn index reverse range returned null");
            }
            if (tail.size() > maxTurns) {
                throw factReadFailure(conversationId,
                        "turn index reverse range returned malformed page size=" + tail.size());
            }
            ids.addAll(tail);
        }
        if (requiredTurnIds != null) {
            ids.addAll(requiredTurnIds);
        }
        if (ids.isEmpty()) {
            return new TurnRead(new ArrayList<>(), false);
        }
        Set<String> required = requiredTurnIds == null ? Set.of() : requiredTurnIds;
        TurnRead read = readTurns(conversationId, ids, required);
        return new TurnRead(read.turns(), read.missing());
    }

    private TurnRead readTurns(String conversationId, Set<String> ids) {
        return readTurns(conversationId, ids, Set.of());
    }

    private TurnRead readTurns(String conversationId, Set<String> ids, Set<String> requiredIds) {
        List<String> idList = new ArrayList<>(ids);
        List<Object> results = this.redis.executePipelined((RedisCallback<Object>) connection -> {
            for (String turnId : idList) {
                connection.hMGet(turnKey(conversationId, turnId).getBytes(StandardCharsets.UTF_8),
                        new byte[][]{"fact".getBytes(StandardCharsets.UTF_8),
                                "turnSeq".getBytes(StandardCharsets.UTF_8)});
            }
            return null;
        });
        if (results == null || results.size() != idList.size()) {
            throw factReadFailure(conversationId,
                    "turn hash pipeline result mismatch expected=" + idList.size()
                            + " actual=" + (results == null ? "null" : results.size()));
        }
        List<TurnFact> turns = new ArrayList<>(idList.size());
        boolean missing = false;
        for (int i = 0; i < idList.size(); i++) {
            String turnId = idList.get(i);
            TurnRead single = readTurn(conversationId, turnId, results.get(i));
            if (single.missing() && requiredIds.contains(turnId)) {
                throw factReadFailure(conversationId, "required turn fact missing turnId=" + turnId);
            }
            turns.addAll(single.turns());
            missing |= single.missing();
        }
        return new TurnRead(turns, missing);
    }

    private TurnRead readTurn(String conversationId, String turnId, Object raw) {
        if (!(raw instanceof List<?> values) || values.size() != 2) {
            throw factReadFailure(conversationId, "turn hash result malformed turnId=" + turnId);
        }
        if (values.getFirst() == null) {
            return new TurnRead(List.of(), true);
        }
        try {
            TurnFact fact = read(text(values.getFirst()), TurnFact.class);
            long seq = values.get(1) == null
                    ? fact.turnSeq() : Long.parseLong(text(values.get(1)));
            return new TurnRead(List.of(fact.withTurnSeq(seq)), false);
        } catch (RuntimeException ex) {
            throw factReadFailure(conversationId, "turn fact unreadable turnId=" + turnId, ex);
        }
    }

    private AiStateUnavailableException factReadFailure(String conversationId, String detail) {
        log.warn("conversation fact read failed conversationId={} detail={}", conversationId, detail);
        return new AiStateUnavailableException(
                "conversation fact read failed conversationId=" + conversationId + " detail=" + detail);
    }

    private AiStateUnavailableException factReadFailure(String conversationId, String detail,
                                                        Throwable cause) {
        log.warn("conversation fact read failed conversationId={} detail={}", conversationId, detail, cause);
        return new AiStateUnavailableException(
                "conversation fact read failed conversationId=" + conversationId + " detail=" + detail, cause);
    }

    private record TurnRead(List<TurnFact> turns, boolean missing) {
    }

    private int deleteKey(String key) {
        int existing = existingCount(List.of(key));
        Boolean removed = this.redis.delete(key);
        if (removed == null) {
            throw new IllegalStateException("delete did not return a result for " + key);
        }
        int actual = BooleanUtils.isTrue(removed) ? 1 : 0;
        if (actual != existing || existingCount(List.of(key)) != 0) {
            throw new IllegalStateException("delete failed for " + key);
        }
        return actual;
    }

    private int existingCount(List<String> keys) {
        Long count = this.redis.countExistingKeys(keys);
        if (count == null) {
            throw new IllegalStateException("existence count did not return a result");
        }
        return count.intValue();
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
        ConversationPurgeGuard.GuardState state = ConversationPurgeGuard.parse(guard);
        if (state == null || state.corrupt()) {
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
