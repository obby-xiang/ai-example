package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.ProtocolJson;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.FactAccessException;
import com.example.configmgr.ai.memory.SessionKeyCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.AiStateUnavailableException;
import com.fasterxml.jackson.core.JsonProcessingException;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.math.NumberUtils;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 会话事件存储的真实 Redis 同槽入口（B6 Batch1，不接生产）。
 *
 * <p>所有键与 B1/B3d 同 {@code {c:<cid>}} 槽：{@code :events}、{@code :snapshot}、
 * {@code :eventTrim}、{@code :ack:<runId>}、{@code :terminalAttempt:<runId>} 等。
 * 发号只用 {@code max(meta.eventSeq, Stream 幸存末号)+1}，先 XADD 再写高水位/Snapshot，
 * 禁止 INCR 后 XDEL 补偿，也不使用进程内降级计数。
 */
@Slf4j
public class RedisConversationEventStore implements ConversationEventStore {

    /**
     * Snapshot 模板中 version/coveredSeq 的占位数值；Lua 用字符串替换保持 JSON 数组/字节形态。
     */
    static final long VERSION_SENTINEL = 876_543_210_987_654_321L;

    static final long COVERED_SENTINEL = 987_654_321_098_765_432L;

    static final long CONTENT_GRACE_MS = 30L * 60L * 1000L;

    static final long DEFAULT_TTL_MS = 60L * 60L * 1000L;

    static final int MAX_REPLAY_LIMIT = 500;

    static final int MAX_ACTIVE_EVENTS = 500;

    private static final String DELTA_FIELDS_LUA = """
            local function field(fields, name)
              for i = 1, #fields, 2 do
                if fields[i] == name then return fields[i + 1] end
              end
              return ''
            end
            local function seqOf(entry)
              return tonumber(string.match(entry[1], '^(%d+)')) or 0
            end
            local function pushEvent(out, entry)
              local fields = entry[2]
              local seq = seqOf(entry)
              out[#out + 1] = seq
              out[#out + 1] = field(fields, 'runId')
              out[#out + 1] = field(fields, 'version')
              out[#out + 1] = field(fields, 'kind')
              out[#out + 1] = field(fields, 'payload')
              out[#out + 1] = field(fields, 'replay')
              out[#out + 1] = field(fields, 'messageId')
              out[#out + 1] = field(fields, 'partId')
              out[#out + 1] = field(fields, 'open')
              out[#out + 1] = field(fields, 'closed')
            end
            """;

    /**
     * 原子归档：owner/schema/guard/run/claim/活动代次/基础游标/幂等 -> 本 run terminal 门 ->
     * max(meta,Stream)+1 -> XADD -> meta/Snapshot/低水位/ack 同拍。返回
     * {@code {code, seq, lowSeq, version, duplicate}}。
     */
    private static final RedisScript<List> APPEND_SCRIPT = new DefaultRedisScript<>(
            RunStore.RUN_INDEX_HELPER_LUA + """
                    -- B6_CONV_APPEND
                    if redis.call('EXISTS', KEYS[2]) == 1 then return {-1, 0, 0, 0, 0} end
                    if redis.call('HGET', KEYS[1], 'tenantId') ~= ARGV[1]
                       or redis.call('HGET', KEYS[1], 'userId') ~= ARGV[2] then
                      return {-2, 0, 0, 0, 0}
                    end
                    if redis.call('HGET', KEYS[1], 'schemaVersion') ~= '1' then return {-3, 0, 0, 0, 0} end
                    local now = tonumber(ARGV[3])
                    local expiresAt = tonumber(redis.call('HGET', KEYS[1], 'expiresAt'))
                    if not expiresAt or now >= expiresAt then return {-11, 0, 0, 0, 0} end
                    local ttl = expiresAt + tonumber(ARGV[4]) - now
                    if ttl <= 0 then return {-11, 0, 0, 0, 0} end
                    local claimVal = redis.call('GET', KEYS[7])
                    local claimFence = 0
                    if claimVal then claimFence = tonumber(string.match(claimVal, '^(%d+)|')) or 0 end
                    if tonumber(ARGV[8]) <= 0 or claimFence ~= tonumber(ARGV[8]) then return {-6, 0, 0, 0, 0} end
                    local runVersion = tonumber(redis.call('HGET', KEYS[1], 'runVersion')) or 0
                    local activeRun = redis.call('HGET', KEYS[1], 'activeRunId') or ''
                    if runVersion ~= tonumber(ARGV[9]) or activeRun ~= ARGV[6] then return {-7, 0, 0, 0, 0} end
                    if redis.call('HGET', KEYS[1], 'terminalAttempt') then return {-4, 0, 0, 0, 0} end
                    if redis.call('EXISTS', KEYS[12]) == 1 then return {-4, 0, 0, 0, 0} end
                    local runRaw = redis.call('GET', KEYS[8])
                    if not runRaw then return {-6, 0, 0, 0, 0} end
                    local okRun, run = pcall(cjson.decode, runRaw)
                    if not okRun or type(run) ~= 'table' then return {-6, 0, 0, 0, 0} end
                    if tostring(run.runId) ~= ARGV[6] or tostring(run.sessionId) ~= ARGV[5]
                       or tostring(run.tenantId) ~= ARGV[1] or tostring(run.userId) ~= ARGV[2] then
                      return {-6, 0, 0, 0, 0}
                    end
                    local runStatus = tostring(run.status or '')
                    if runStatus == 'DONE' or runStatus == 'FAILED' or runStatus == 'CANCELLED'
                       or runStatus == 'EXPIRED' then
                      return {-14, 0, 0, 0, 0}
                    end
                    if runStatus ~= 'RUNNING' and runStatus ~= 'SUSPENDED' then
                      return {-14, 0, 0, 0, 0}
                    end
                    if run.cancelled == true then return {-14, 0, 0, 0, 0} end
                    local rs = redis.call('GET', KEYS[9])
                    if rs == 'DONE' or rs == 'FAILED' or rs == 'CANCELLED' or rs == 'EXPIRED' then
                      return {-14, 0, 0, 0, 0}
                    end
                    local fence = tonumber(redis.call('GET', KEYS[11])) or 0
                    if fence > tonumber(ARGV[7]) then return {-6, 0, 0, 0, 0} end
                    local lease = redis.call('GET', KEYS[10])
                    local leaseEpoch = 0
                    if lease then leaseEpoch = tonumber(string.match(lease, '^(%d+)|')) or 0 end
                    if leaseEpoch ~= tonumber(ARGV[7]) then return {-6, 0, 0, 0, 0} end
                    local runCount, countErr = runIndexValidate(KEYS[14], KEYS[13], true, ARGV[6])
                    if not runCount then return {-15, 0, 0, 0, 0} end
                    local ackVal = redis.call('HGET', KEYS[6], ARGV[10])
                    if ackVal then
                      local ackSeq, ackFp, ackVer, ackLow = string.match(ackVal, '^([^|]+)|([^|]+)|([^|]+)|([^|]+)$')
                      if not ackSeq or ackFp ~= ARGV[22] then return {-8, 0, 0, 0, 0} end
                      local replayTarget = runIndexMaxTtl(ttl,
                        {KEYS[8], KEYS[9], KEYS[6], KEYS[12], KEYS[15]})
                      if not runIndexAlignDiscovery(KEYS[14], KEYS[13], runCount, replayTarget) then
                        return {-15, 0, 0, 0, 0}
                      end
                      return {1, tonumber(ackSeq), tonumber(ackLow), tonumber(ackVer), 1}
                    end
                    local metaSeq = tonumber(redis.call('HGET', KEYS[1], 'eventSeq')) or 0
                    local streamLen = redis.call('XLEN', KEYS[3])
                    local lastSeq = 0
                    local lastEventId = ''
                    local lastFp = ''
                    if streamLen > 0 then
                      local last = redis.call('XREVRANGE', KEYS[3], '+', '-', 'COUNT', 1)
                      if not last or #last < 1 then return {-10, 0, 0, 0, 0} end
                      lastSeq = tonumber(string.match(last[1][1], '^(%d+)')) or 0
                      local fields = last[1][2]
                      for i = 1, #fields, 2 do
                        if fields[i] == 'eventId' then lastEventId = fields[i + 1] end
                        if fields[i] == 'fingerprint' then lastFp = fields[i + 1] end
                      end
                    end
                    local nextSeq
                    local newLow
                    local appendNew = true
                    local repair = false
                    if lastEventId ~= '' and lastEventId == ARGV[10] then
                      if lastFp ~= ARGV[22] then return {-8, 0, 0, 0, 0} end
                      if lastSeq ~= metaSeq and lastSeq ~= metaSeq + 1 then return {-10, 0, 0, 0, 0} end
                      if tonumber(ARGV[18]) ~= lastSeq - 1 then return {-5, 0, 0, 0, 0} end
                      nextSeq = lastSeq
                      repair = true
                    else
                      if streamLen > 0 and lastSeq ~= metaSeq then return {-10, 0, 0, 0, 0} end
                      if tonumber(ARGV[18]) ~= metaSeq then return {-5, 0, 0, 0, 0} end
                      nextSeq = math.max(metaSeq, lastSeq) + 1
                    end
                    if streamLen > 0 then
                      local first = redis.call('XRANGE', KEYS[3], '-', '+', 'COUNT', 1)
                      local firstSeq = 0
                      if first and #first > 0 then firstSeq = tonumber(string.match(first[1][1], '^(%d+)')) or 0 end
                      local trim = tonumber(redis.call('GET', KEYS[5]))
                      if not trim or trim <= 0 or trim < firstSeq then
                        if not repair then return {-10, 0, 0, 0, 0} end
                        trim = firstSeq
                      elseif trim > firstSeq then
                        return {-10, 0, 0, 0, 0}
                      end
                      newLow = trim
                    else
                      newLow = nextSeq
                    end
                    local replaced, count = string.gsub(ARGV[19], ARGV[20], tostring(nextSeq), 1)
                    if count ~= 1 then return {-9, 0, 0, 0, 0} end
                    local snapJson, count2 = string.gsub(replaced, ARGV[21], tostring(ARGV[9]), 1)
                    if count2 ~= 1 then return {-9, 0, 0, 0, 0} end
                    if repair then appendNew = false end
                    if appendNew then
                      local added = redis.call('XADD', KEYS[3], tostring(nextSeq) .. '-0',
                        'seq', tostring(nextSeq), 'eventId', ARGV[10], 'runId', ARGV[6],
                        'version', ARGV[9], 'kind', ARGV[11], 'payload', ARGV[12],
                        'replay', ARGV[13], 'messageId', ARGV[14], 'partId', ARGV[15],
                        'open', ARGV[16], 'closed', ARGV[17], 'fingerprint', ARGV[22])
                      if not added then return {-10, 0, 0, 0, 0} end
                      if streamLen == 0 then redis.call('PEXPIRE', KEYS[3], tonumber(ARGV[23])) end
                    end
                    if streamLen > 0 and redis.call('PTTL', KEYS[3]) == -1 then
                      redis.call('PEXPIRE', KEYS[3], tonumber(ARGV[23]))
                    end
                    redis.call('HSET', KEYS[1], 'eventSeq', nextSeq)
                    redis.call('SET', KEYS[4], snapJson, 'PX', ttl)
                    redis.call('SET', KEYS[5], newLow, 'PX', ttl)
                    redis.call('HSET', KEYS[6], ARGV[10],
                      tostring(nextSeq) .. '|' .. ARGV[22] .. '|' .. tostring(ARGV[9]) .. '|' .. tostring(newLow))
                    redis.call('PEXPIRE', KEYS[6], ttl)
                    local discoveryTarget = runIndexMaxTtl(ttl,
                      {KEYS[8], KEYS[9], KEYS[6], KEYS[12], KEYS[15]})
                    if not runIndexAlignDiscovery(KEYS[14], KEYS[13], runCount, discoveryTarget) then
                      return {-15, 0, 0, 0, 0}
                    end
                    return {repair and 2 or 0, nextSeq, newLow, tonumber(ARGV[9]), repair and 1 or 0}
                    """, List.class);

    /**
     * 单次只读回放判定：同拍读取 meta.eventSeq、eventTrim、Snapshot、Stream 尾/首与事件页，
     * 不推进游标、不写 TTL。返回扁平数组，首个元素是状态串。
     */
    private static final RedisScript<List> REPLAY_SCRIPT = new DefaultRedisScript<>(DELTA_FIELDS_LUA + """
            -- B6_CONV_REPLAY
            if redis.call('EXISTS', KEYS[2]) == 1 then return {'PURGING', 0, 0, 0, 0, 0} end
            if redis.call('HGET', KEYS[1], 'tenantId') ~= ARGV[1]
               or redis.call('HGET', KEYS[1], 'userId') ~= ARGV[2] then
              return {'NOT_FOUND', 0, 0, 0, 0, 0}
            end
            if redis.call('HGET', KEYS[1], 'schemaVersion') ~= '1' then return {'SCHEMA', 0, 0, 0, 0, 0} end
            local now = tonumber(ARGV[3])
            local expiresAt = tonumber(redis.call('HGET', KEYS[1], 'expiresAt'))
            if not expiresAt or now >= expiresAt then return {'EXPIRED', 0, 0, 0, 0, 0} end
            local metaActive = redis.call('HGET', KEYS[1], 'activeRunId') or ''
            if redis.call('HGET', KEYS[1], 'terminalAttempt')
               or (metaActive ~= '' and redis.call('EXISTS',
                 string.sub(KEYS[1], 1, #KEYS[1] - 5) .. ':terminalAttempt:' .. metaActive) == 1) then
              return {'FINALIZING', 0, 0, 0, 0, 0}
            end
            local cursor = tonumber(ARGV[4])
            local limit = tonumber(ARGV[5])
            if not cursor or cursor < 0 or not limit or limit < 1 or limit > 500 then
              return {'UNAVAILABLE', 0, 0, 0, 0, 0}
            end
            local snapshotRaw = redis.call('GET', KEYS[3])
            if not snapshotRaw then return {'UNAVAILABLE', 0, 0, 0, 0, 0} end
            local okS, snap = pcall(cjson.decode, snapshotRaw)
            if not okS or type(snap) ~= 'table' then return {'UNAVAILABLE', 0, 0, 0, 0, 0} end
            local snapVersion = tonumber(snap.version)
            local snapCovered = tonumber(snap.coveredSeq)
            local metaSeq = tonumber(redis.call('HGET', KEYS[1], 'eventSeq')) or 0
            local metaVersion = tonumber(redis.call('HGET', KEYS[1], 'runVersion')) or 0
            local metaStatus = redis.call('HGET', KEYS[1], 'runStatus') or 'IDLE'
            local snapActive = snap.activeRunId
            if snapActive == nil or snapActive == cjson.null then snapActive = '' end
            local snapStatus = snap.runStatus
            if snapStatus == nil or snapStatus == cjson.null then snapStatus = 'IDLE' end
            if not snapVersion or not snapCovered then return {'UNAVAILABLE', 0, 0, 0, 0, 0} end
            if snapCovered ~= metaSeq or snapVersion ~= metaVersion
               or snapActive ~= metaActive or snapStatus ~= metaStatus then
              return {'UNAVAILABLE', 0, 0, 0, 0, 0}
            end
            local streamLen = redis.call('XLEN', KEYS[4])
            local low
            if streamLen > 0 then
              local last = redis.call('XREVRANGE', KEYS[4], '+', '-', 'COUNT', 1)
              if not last or #last < 1 then return {'UNAVAILABLE', 0, 0, 0, 0, 0} end
              local lastSeq = tonumber(string.match(last[1][1], '^(%d+)')) or 0
              if lastSeq ~= metaSeq then return {'UNAVAILABLE', 0, 0, 0, 0, 0} end
              local first = redis.call('XRANGE', KEYS[4], '-', '+', 'COUNT', 1)
              if not first or #first < 1 then return {'UNAVAILABLE', 0, 0, 0, 0, 0} end
              local firstSeq = tonumber(string.match(first[1][1], '^(%d+)')) or 0
              local trim = tonumber(redis.call('GET', KEYS[5]))
              if not trim or trim <= 0 or trim ~= firstSeq then
                return {'UNAVAILABLE', 0, 0, 0, 0, 0}
              end
              low = trim
            else
              low = metaSeq + 1
            end
            local expectedVersion = ARGV[6]
            local expectedRun = ARGV[7]
            if expectedVersion ~= '-' and tonumber(expectedVersion) ~= snapVersion then
              return {'VERSION_MISMATCH', metaSeq, low, snapVersion, metaVersion, 0}
            end
            if expectedRun ~= '' and expectedRun ~= metaActive then
              return {'RUN_SWITCH', metaSeq, low, snapVersion, metaVersion, 0}
            end
            if cursor > metaSeq then
              return {'CURSOR_AHEAD', metaSeq, low, snapVersion, metaVersion, 0}
            end
            if cursor + 1 < low then
              return {'ARCHIVE_GAP', metaSeq, low, snapVersion, metaVersion, 0}
            end
            if cursor == metaSeq then
              return {'OK', metaSeq, low, snapVersion, metaVersion, 0}
            end
            local range = redis.call('XRANGE', KEYS[4], tostring(cursor + 1) .. '-0', '+', 'COUNT', limit)
            local expected = math.min(limit, metaSeq - cursor)
            if not range or #range ~= expected then
              return {'UNAVAILABLE', metaSeq, low, snapVersion, metaVersion, 0}
            end
            local out = {'OK', metaSeq, low, snapVersion, metaVersion, #range}
            for i = 1, #range do
              local seq = seqOf(range[i])
              if seq ~= cursor + i then return {'UNAVAILABLE', metaSeq, low, snapVersion, metaVersion, 0} end
              pushEvent(out, range[i])
            end
            return out
            """, List.class);

    /**
     * 为仅登记会话 anchor 的初始会话物化空 Snapshot：只写 :snapshot（version=0/coveredSeq=0/
     * activeRunId=null/IDLE，空 messages/pendingCards），不写 meta.runVersion/eventSeq、不建 run。
     */
    private static final RedisScript<List> MATERIALIZE_EMPTY_SNAPSHOT_SCRIPT = new DefaultRedisScript<>("""
            -- B6_CONV_MATERIALIZE_EMPTY_SNAPSHOT
            if redis.call('EXISTS', KEYS[2]) == 1 then return {'PURGING'} end
            if redis.call('HGET', KEYS[1], 'tenantId') ~= ARGV[1]
               or redis.call('HGET', KEYS[1], 'userId') ~= ARGV[2] then
              return {'NOT_FOUND'}
            end
            if redis.call('HGET', KEYS[1], 'schemaVersion') ~= '1' then return {'SCHEMA'} end
            local now = tonumber(ARGV[3])
            local expiresAt = tonumber(redis.call('HGET', KEYS[1], 'expiresAt'))
            if not expiresAt or now >= expiresAt then return {'EXPIRED'} end
            local runVersion = tonumber(redis.call('HGET', KEYS[1], 'runVersion')) or 0
            local eventSeq = tonumber(redis.call('HGET', KEYS[1], 'eventSeq')) or 0
            local active = redis.call('HGET', KEYS[1], 'activeRunId') or ''
            local status = redis.call('HGET', KEYS[1], 'runStatus') or 'IDLE'
            if runVersion ~= 0 or eventSeq ~= 0 or active ~= '' or status ~= 'IDLE' then
              return {'SKIPPED'}
            end
            if redis.call('EXISTS', KEYS[3]) == 1 then return {'EXISTS'} end
            local ttl = expiresAt + tonumber(ARGV[4]) - now
            if ttl <= 0 then return {'EXPIRED'} end
            redis.call('SET', KEYS[3], ARGV[5], 'PX', ttl)
            return {'OK'}
            """, List.class);

    /**
     * 单 JSON Snapshot 读取 + 稳态不变量校验（含 terminalAttempt FINALIZING 栅栏）。
     */
    private static final RedisScript<List> SNAPSHOT_SCRIPT = new DefaultRedisScript<>("""
            -- B6_CONV_SNAPSHOT
            if redis.call('EXISTS', KEYS[2]) == 1 then return {'PURGING', ''} end
            if redis.call('EXISTS', KEYS[1]) == 0 then return {'NO_META', ''} end
            if redis.call('HGET', KEYS[1], 'tenantId') ~= ARGV[1]
               or redis.call('HGET', KEYS[1], 'userId') ~= ARGV[2] then
              return {'NOT_FOUND', ''}
            end
            if redis.call('HGET', KEYS[1], 'schemaVersion') ~= '1' then return {'SCHEMA', ''} end
            local now = tonumber(ARGV[3])
            local expiresAt = tonumber(redis.call('HGET', KEYS[1], 'expiresAt'))
            if not expiresAt or now >= expiresAt then return {'EXPIRED', ''} end
            local metaActive = redis.call('HGET', KEYS[1], 'activeRunId') or ''
            if redis.call('HGET', KEYS[1], 'terminalAttempt')
               or (metaActive ~= '' and redis.call('EXISTS',
                 string.sub(KEYS[1], 1, #KEYS[1] - 5) .. ':terminalAttempt:' .. metaActive) == 1) then
              return {'FINALIZING', ''}
            end
            local raw = redis.call('GET', KEYS[3])
            if not raw then return {'UNAVAILABLE', ''} end
            local okS, snap = pcall(cjson.decode, raw)
            if not okS or type(snap) ~= 'table' then return {'UNAVAILABLE', ''} end
            local snapVersion = tonumber(snap.version)
            local snapCovered = tonumber(snap.coveredSeq)
            local metaSeq = tonumber(redis.call('HGET', KEYS[1], 'eventSeq')) or 0
            local metaVersion = tonumber(redis.call('HGET', KEYS[1], 'runVersion')) or 0
            local metaStatus = redis.call('HGET', KEYS[1], 'runStatus') or 'IDLE'
            local snapActive = snap.activeRunId
            if snapActive == nil or snapActive == cjson.null then snapActive = '' end
            local snapStatus = snap.runStatus
            if snapStatus == nil or snapStatus == cjson.null then snapStatus = 'IDLE' end
            if not snapVersion or not snapCovered or snapCovered ~= metaSeq
               or snapVersion ~= metaVersion or snapActive ~= metaActive
               or snapStatus ~= metaStatus then
              return {'UNAVAILABLE', ''}
            end
            local streamLen = redis.call('XLEN', KEYS[4])
            if streamLen > 0 then
              local last = redis.call('XREVRANGE', KEYS[4], '+', '-', 'COUNT', 1)
              if not last or #last < 1 then return {'UNAVAILABLE', ''} end
              local lastSeq = tonumber(string.match(last[1][1], '^(%d+)')) or 0
              if lastSeq ~= metaSeq then return {'UNAVAILABLE', ''} end
              local first = redis.call('XRANGE', KEYS[4], '-', '+', 'COUNT', 1)
              if not first or #first < 1 then return {'UNAVAILABLE', ''} end
              local firstSeq = tonumber(string.match(first[1][1], '^(%d+)')) or 0
              local trim = tonumber(redis.call('GET', KEYS[5]))
              if not trim or trim <= 0 or trim ~= firstSeq then return {'UNAVAILABLE', ''} end
            end
            return {'OK', raw}
            """, List.class);

    /**
     * 读取事件头（供投影器）；只读 owner/schema/guard/expiry，不写 TTL。
     */
    private static final RedisScript<List> HEAD_SCRIPT = new DefaultRedisScript<>("""
            -- B6_CONV_HEAD
            if redis.call('EXISTS', KEYS[2]) == 1 then return {'PURGING', 0, 0, '', '', 0, 0} end
            if redis.call('HGET', KEYS[1], 'tenantId') ~= ARGV[1]
               or redis.call('HGET', KEYS[1], 'userId') ~= ARGV[2] then
              return {'NOT_FOUND', 0, 0, '', '', 0, 0}
            end
            if redis.call('HGET', KEYS[1], 'schemaVersion') ~= '1' then return {'SCHEMA', 0, 0, '', '', 0, 0} end
            local now = tonumber(ARGV[3])
            local expiresAt = tonumber(redis.call('HGET', KEYS[1], 'expiresAt'))
            if not expiresAt or now >= expiresAt then return {'EXPIRED', 0, 0, '', '', 0, 0} end
            local active = redis.call('HGET', KEYS[1], 'activeRunId') or ''
            if redis.call('HGET', KEYS[1], 'terminalAttempt')
               or (active ~= '' and redis.call('EXISTS',
                 string.sub(KEYS[1], 1, #KEYS[1] - 5) .. ':terminalAttempt:' .. active) == 1) then
              return {'FINALIZING', 0, 0, '', '', 0, 0}
            end
            return {'OK', tonumber(redis.call('HGET', KEYS[1], 'runVersion')) or 0,
              tonumber(redis.call('HGET', KEYS[1], 'eventSeq')) or 0,
              active,
              redis.call('HGET', KEYS[1], 'runStatus') or 'IDLE',
              tonumber(redis.call('HGET', KEYS[1], 'epoch')) or 1,
              tonumber(redis.call('HGET', KEYS[1], 'version')) or 0}
            """, List.class);

    /**
     * 有界分页读取指定 run 的完整归档事件；每一页校验 Stream 连续性与稳态，
     * 无法证明覆盖完整或超出扫描上限时返回 UNAVAILABLE（不静默截断）。
     */
    private static final RedisScript<List> RUN_EVENTS_SCRIPT = new DefaultRedisScript<>(DELTA_FIELDS_LUA + """
            -- B6_CONV_RUN_EVENTS
            if redis.call('EXISTS', KEYS[2]) == 1 then return {'PURGING', 0} end
            if redis.call('HGET', KEYS[1], 'tenantId') ~= ARGV[1]
               or redis.call('HGET', KEYS[1], 'userId') ~= ARGV[2] then
              return {'NOT_FOUND', 0}
            end
            if redis.call('HGET', KEYS[1], 'schemaVersion') ~= '1' then return {'SCHEMA', 0} end
            local now = tonumber(ARGV[3])
            local expiresAt = tonumber(redis.call('HGET', KEYS[1], 'expiresAt'))
            if not expiresAt or now >= expiresAt then return {'EXPIRED', 0} end
            local metaActive = redis.call('HGET', KEYS[1], 'activeRunId') or ''
            if redis.call('HGET', KEYS[1], 'terminalAttempt') or redis.call('EXISTS', KEYS[5]) == 1
               or (metaActive ~= '' and metaActive ~= ARGV[4] and redis.call('EXISTS',
                 string.sub(KEYS[1], 1, #KEYS[1] - 5) .. ':terminalAttempt:' .. metaActive) == 1) then
              return {'FINALIZING', 0}
            end
            local limit = tonumber(ARGV[5])
            if not limit or limit < 1 or limit > 500 then return {'UNAVAILABLE', 0} end
            local metaSeq = tonumber(redis.call('HGET', KEYS[1], 'eventSeq')) or 0
            local len = redis.call('XLEN', KEYS[3])
            if len == 0 then return {'OK', 0} end
            if len > 10000 then return {'UNAVAILABLE', 0} end
            local first = redis.call('XRANGE', KEYS[3], '-', '+', 'COUNT', 1)
            local last = redis.call('XREVRANGE', KEYS[3], '+', '-', 'COUNT', 1)
            if not first or #first < 1 or not last or #last < 1 then return {'UNAVAILABLE', 0} end
            local firstSeq = tonumber(string.match(first[1][1], '^(%d+)')) or 0
            local lastSeq = tonumber(string.match(last[1][1], '^(%d+)')) or 0
            if lastSeq ~= metaSeq or firstSeq <= 0 or firstSeq > metaSeq then return {'UNAVAILABLE', 0} end
            local trim = tonumber(redis.call('GET', KEYS[4]))
            if not trim or trim <= 0 or trim ~= firstSeq then return {'UNAVAILABLE', 0} end
            if len ~= metaSeq - firstSeq + 1 then return {'UNAVAILABLE', 0} end
            local collected = {}
            local cursor = firstSeq
            local scanned = 0
            while cursor <= metaSeq do
              local entries = redis.call('XRANGE', KEYS[3], tostring(cursor) .. '-0', '+', 'COUNT', limit)
              if not entries or #entries < 1 then return {'UNAVAILABLE', 0} end
              if scanned + #entries > len then return {'UNAVAILABLE', 0} end
              for i = 1, #entries do
                local seq = seqOf(entries[i])
                if seq ~= cursor + i - 1 then return {'UNAVAILABLE', 0} end
                local fields = entries[i][2]
                if field(fields, 'runId') == ARGV[4] then collected[#collected + 1] = entries[i] end
              end
              scanned = scanned + #entries
              cursor = seqOf(entries[#entries]) + 1
            end
            if scanned ~= len or cursor ~= metaSeq + 1 then return {'UNAVAILABLE', 0} end
            local out = {'OK', #collected}
            for i = 1, #collected do pushEvent(out, collected[i]) end
            return out
            """, List.class);

    /**
     * 裁剪最旧事件：任何 XTRIM 前先校验完整稳态（Snapshot/meta/Stream 末号/eventTrim），
     * 失配零删除并返回 UNAVAILABLE；仅在幸存首条真实前移时推进 eventTrim。
     */
    private static final RedisScript<List> TRIM_SCRIPT = new DefaultRedisScript<>("""
            -- B6_CONV_TRIM
            if redis.call('EXISTS', KEYS[2]) == 1 then return {'PURGING', 0, 0, 0} end
            if redis.call('HGET', KEYS[1], 'tenantId') ~= ARGV[1]
               or redis.call('HGET', KEYS[1], 'userId') ~= ARGV[2] then
              return {'NOT_FOUND', 0, 0, 0}
            end
            if redis.call('HGET', KEYS[1], 'schemaVersion') ~= '1' then return {'SCHEMA', 0, 0, 0} end
            local now = tonumber(ARGV[3])
            local expiresAt = tonumber(redis.call('HGET', KEYS[1], 'expiresAt'))
            if not expiresAt or now >= expiresAt then return {'EXPIRED', 0, 0, 0} end
            local active = redis.call('HGET', KEYS[1], 'activeRunId') or ''
            if redis.call('HGET', KEYS[1], 'terminalAttempt')
               or (active ~= '' and redis.call('EXISTS',
                 string.sub(KEYS[1], 1, #KEYS[1] - 5) .. ':terminalAttempt:' .. active) == 1) then
              return {'FINALIZING', 0, 0, 0}
            end
            local keep = tonumber(ARGV[4])
            if not keep or keep < 1 then return {'INVALID', 0, 0, 0} end
            local high = tonumber(redis.call('HGET', KEYS[1], 'eventSeq')) or 0
            local metaVersion = tonumber(redis.call('HGET', KEYS[1], 'runVersion')) or 0
            local metaStatus = redis.call('HGET', KEYS[1], 'runStatus') or 'IDLE'
            local snapRaw = redis.call('GET', KEYS[5])
            if not snapRaw then return {'UNAVAILABLE', high, 0, 0} end
            local okS, snap = pcall(cjson.decode, snapRaw)
            if not okS or type(snap) ~= 'table' then return {'UNAVAILABLE', high, 0, 0} end
            local snapActive = snap.activeRunId
            if snapActive == nil or snapActive == cjson.null then snapActive = '' end
            local snapStatus = snap.runStatus
            if snapStatus == nil or snapStatus == cjson.null then snapStatus = 'IDLE' end
            if tonumber(snap.coveredSeq) ~= high or tonumber(snap.version) ~= metaVersion
               or snapActive ~= active or snapStatus ~= metaStatus then
              return {'UNAVAILABLE', high, 0, 0}
            end
            local len = redis.call('XLEN', KEYS[3])
            if len == 0 then return {'OK', high, high + 1, 0} end
            local first = redis.call('XRANGE', KEYS[3], '-', '+', 'COUNT', 1)
            local last = redis.call('XREVRANGE', KEYS[3], '+', '-', 'COUNT', 1)
            if not first or #first < 1 or not last or #last < 1 then return {'UNAVAILABLE', high, 0, 0} end
            local firstSeq = tonumber(string.match(first[1][1], '^(%d+)')) or 0
            local lastSeq = tonumber(string.match(last[1][1], '^(%d+)')) or 0
            local trim = tonumber(redis.call('GET', KEYS[4]))
            if lastSeq ~= high or firstSeq <= 0 or firstSeq > high then return {'UNAVAILABLE', high, 0, 0} end
            if not trim or trim <= 0 or trim ~= firstSeq then return {'UNAVAILABLE', high, 0, 0} end
            if len ~= high - firstSeq + 1 then return {'UNAVAILABLE', high, 0, 0} end
            if len <= keep then
              return {'OK', high, firstSeq, 0}
            end
            redis.call('XTRIM', KEYS[3], 'MAXLEN', keep)
            local after = redis.call('XRANGE', KEYS[3], '-', '+', 'COUNT', 1)
            local newLow = 0
            if after and #after > 0 then newLow = tonumber(string.match(after[1][1], '^(%d+)')) or 0 end
            if newLow <= trim then return {'UNAVAILABLE', high, trim, 0} end
            local ttl = expiresAt + 1800000 - now
            redis.call('SET', KEYS[4], newLow, 'PX', ttl)
            return {'OK', high, newLow, 1}
            """, List.class);

    /**
     * 原子切换活动 run 代次：切换前校验完整稳态（Snapshot/meta/Stream/eventTrim），
     * 旧 run 必须持有合法 TerminalCommit 收据及对应终态证据；推进 meta.runVersion、
     * activeRunId、runStatus 与新 Snapshot；旧 run 后续写将被 append 的活动代次闸拒绝。
     */
    private static final RedisScript<List> SWITCH_SCRIPT = new DefaultRedisScript<>("""
            -- B6_CONV_SWITCH
            local function evField(fields, name)
              for i = 1, #fields, 2 do
                if fields[i] == name then return fields[i + 1] end
              end
              return ''
            end
            if redis.call('EXISTS', KEYS[2]) == 1 then return {-1, 0, 0} end
            if redis.call('HGET', KEYS[1], 'tenantId') ~= ARGV[1]
               or redis.call('HGET', KEYS[1], 'userId') ~= ARGV[2] then
              return {-2, 0, 0}
            end
            if redis.call('HGET', KEYS[1], 'schemaVersion') ~= '1' then return {-3, 0, 0} end
            local now = tonumber(ARGV[3])
            local expiresAt = tonumber(redis.call('HGET', KEYS[1], 'expiresAt'))
            if not expiresAt or now >= expiresAt then return {-11, 0, 0} end
            local ttl = expiresAt + tonumber(ARGV[4]) - now
            if ttl <= 0 then return {-11, 0, 0} end
            local claimVal = redis.call('GET', KEYS[4])
            local claimFence = 0
            if claimVal then claimFence = tonumber(string.match(claimVal, '^(%d+)|')) or 0 end
            if tonumber(ARGV[8]) <= 0 or claimFence ~= tonumber(ARGV[8]) then return {-6, 0, 0} end
            local curVersion = tonumber(redis.call('HGET', KEYS[1], 'runVersion')) or 0
            local curActive = redis.call('HGET', KEYS[1], 'activeRunId') or ''
            if curVersion ~= tonumber(ARGV[9]) or curActive ~= ARGV[15] then return {-7, 0, 0} end
            if redis.call('HGET', KEYS[1], 'terminalAttempt') then return {-4, 0, 0} end
            if curActive ~= '' and redis.call('EXISTS',
               string.sub(KEYS[1], 1, #KEYS[1] - 5) .. ':terminalAttempt:' .. curActive) == 1 then
              return {-4, 0, 0}
            end
            local previousRun = ARGV[10]
            if previousRun == '' then return {-14, 0, 0} end
            if redis.call('EXISTS', KEYS[12]) == 1 then return {-4, 0, 0} end
            local quickState = redis.call('GET', KEYS[11])
            local quickEvent = redis.call('HGET', KEYS[13], 'terminalEventId')
            local quickOutcome = redis.call('HGET', KEYS[13], 'terminalOutcome')
            if not quickEvent or quickEvent == '' or not quickOutcome
               or (quickOutcome ~= 'DONE' and quickOutcome ~= 'FAILED'
                   and quickOutcome ~= 'CANCELLED') then
              return {-14, 0, 0}
            end
            if quickState ~= quickOutcome then
              local quickOldRaw = redis.call('GET', KEYS[10])
              if not quickOldRaw then return {-14, 0, 0} end
              local okQuick, quickOld = pcall(cjson.decode, quickOldRaw)
              if not okQuick or type(quickOld) ~= 'table'
                 or tostring(quickOld.status or '') ~= quickOutcome then
                return {-14, 0, 0}
              end
            end
            local metaSeq = tonumber(redis.call('HGET', KEYS[1], 'eventSeq')) or 0
            local metaStatus = redis.call('HGET', KEYS[1], 'runStatus') or 'IDLE'
            local snapRaw = redis.call('GET', KEYS[3])
            if not snapRaw then return {-10, 0, 0} end
            local okSnap, snap = pcall(cjson.decode, snapRaw)
            if not okSnap or type(snap) ~= 'table' then return {-10, 0, 0} end
            local snapActive = snap.activeRunId
            if snapActive == nil or snapActive == cjson.null then snapActive = '' end
            local snapStatus = snap.runStatus
            if snapStatus == nil or snapStatus == cjson.null then snapStatus = 'IDLE' end
            if tonumber(snap.coveredSeq) ~= metaSeq or tonumber(snap.version) ~= curVersion
               or snapActive ~= curActive or snapStatus ~= metaStatus then
              return {-10, 0, 0}
            end
            local streamLen = redis.call('XLEN', KEYS[14])
            local low
            local lastFields = nil
            if streamLen > 0 then
              local first = redis.call('XRANGE', KEYS[14], '-', '+', 'COUNT', 1)
              local last = redis.call('XREVRANGE', KEYS[14], '+', '-', 'COUNT', 1)
              if not first or #first < 1 or not last or #last < 1 then return {-10, 0, 0} end
              local firstSeq = tonumber(string.match(first[1][1], '^(%d+)')) or 0
              local lastSeq = tonumber(string.match(last[1][1], '^(%d+)')) or 0
              local trim = tonumber(redis.call('GET', KEYS[15]))
              if lastSeq ~= metaSeq or firstSeq <= 0 or firstSeq > metaSeq then return {-10, 0, 0} end
              if not trim or trim <= 0 or trim ~= firstSeq then return {-10, 0, 0} end
              if streamLen ~= metaSeq - firstSeq + 1 then return {-10, 0, 0} end
              low = trim
              lastFields = last[1][2]
            else
              low = metaSeq + 1
            end
            local oldState = redis.call('GET', KEYS[11])
            local receiptEvent = redis.call('HGET', KEYS[13], 'terminalEventId')
            local receiptOutcome = redis.call('HGET', KEYS[13], 'terminalOutcome')
            if not receiptEvent or receiptEvent == '' or not receiptOutcome
               or (receiptOutcome ~= 'DONE' and receiptOutcome ~= 'FAILED'
                   and receiptOutcome ~= 'CANCELLED') then
              return {-14, 0, 0}
            end
            if oldState ~= receiptOutcome then
              local oldRaw = redis.call('GET', KEYS[10])
              if not oldRaw then return {-14, 0, 0} end
              local okOld, oldRun = pcall(cjson.decode, oldRaw)
              if not okOld or type(oldRun) ~= 'table'
                 or tostring(oldRun.status or '') ~= receiptOutcome then
                return {-14, 0, 0}
              end
            end
            local receiptEventSeq = tonumber(redis.call('HGET', KEYS[13], 'eventSeq'))
            local receiptCoveredSeq = tonumber(redis.call('HGET', KEYS[13], 'coveredSeq'))
            local receiptVersion = tonumber(redis.call('HGET', KEYS[13], 'version'))
            local receiptFactEpoch = tonumber(redis.call('HGET', KEYS[13], 'factEpoch'))
            local receiptFactVersion = tonumber(redis.call('HGET', KEYS[13], 'factVersion'))
            local currentFactEpoch = tonumber(redis.call('HGET', KEYS[1], 'epoch'))
            local currentFactVersion = tonumber(redis.call('HGET', KEYS[1], 'version'))
            if not receiptEventSeq or receiptEventSeq <= 0 or receiptEventSeq ~= metaSeq
               or not receiptCoveredSeq or receiptCoveredSeq ~= metaSeq
               or receiptCoveredSeq ~= receiptEventSeq
               or not receiptVersion or receiptVersion <= 0 or receiptVersion ~= curVersion
               or not receiptFactEpoch or receiptFactEpoch <= 0
               or not currentFactEpoch or receiptFactEpoch > currentFactEpoch
               or not receiptFactVersion or receiptFactVersion < 0
               or not currentFactVersion or receiptFactVersion > currentFactVersion then
              return {-14, 0, 0}
            end
            if streamLen > 0 and tonumber(redis.call('HGET', KEYS[13], 'lowSeq')) ~= low then
              return {-14, 0, 0}
            end
            local receiptTurnSeq = tonumber(redis.call('HGET', KEYS[13], 'turnSeq'))
            if not receiptTurnSeq or receiptTurnSeq <= 0 then return {-14, 0, 0} end
            local turnFound = redis.call('ZRANGEBYSCORE', KEYS[16],
              receiptTurnSeq, receiptTurnSeq, 'LIMIT', 0, 1)
            if not turnFound or #turnFound < 1 then return {-14, 0, 0} end
            if streamLen > 0 then
              if not lastFields then return {-14, 0, 0} end
              if evField(lastFields, 'kind') ~= 'terminal'
                 or evField(lastFields, 'eventId') ~= receiptEvent
                 or evField(lastFields, 'runId') ~= previousRun then
                return {-14, 0, 0}
              end
            end
            if redis.call('EXISTS', KEYS[9]) == 1 then return {-4, 0, 0} end
            local newRaw = redis.call('GET', KEYS[5])
            if not newRaw then return {-6, 0, 0} end
            local okNew, newRun = pcall(cjson.decode, newRaw)
            if not okNew or type(newRun) ~= 'table' then return {-6, 0, 0} end
            if tostring(newRun.runId) ~= ARGV[6] or tostring(newRun.sessionId) ~= ARGV[5] then
              return {-6, 0, 0}
            end
            if tostring(newRun.tenantId) ~= ARGV[1] or tostring(newRun.userId) ~= ARGV[2] then
              return {-6, 0, 0}
            end
            local newStatus = tostring(newRun.status or '')
            if newStatus == 'DONE' or newStatus == 'FAILED' or newStatus == 'CANCELLED'
               or newStatus == 'EXPIRED' then
              return {-14, 0, 0}
            end
            if newStatus ~= 'RUNNING' and newStatus ~= 'SUSPENDED' then return {-14, 0, 0} end
            if newRun.cancelled == true then return {-14, 0, 0} end
            local rs = redis.call('GET', KEYS[6])
            if rs == 'DONE' or rs == 'FAILED' or rs == 'CANCELLED' or rs == 'EXPIRED' then
              return {-14, 0, 0}
            end
            local fence = tonumber(redis.call('GET', KEYS[8])) or 0
            if fence > tonumber(ARGV[7]) then return {-6, 0, 0} end
            local lease = redis.call('GET', KEYS[7])
            local leaseEpoch = 0
            if lease then leaseEpoch = tonumber(string.match(lease, '^(%d+)|')) or 0 end
            if leaseEpoch ~= tonumber(ARGV[7]) then return {-6, 0, 0} end
            local newVersion = curVersion + 1
            local replaced, count = string.gsub(ARGV[12], ARGV[13], tostring(metaSeq), 1)
            if count ~= 1 then return {-9, 0, 0} end
            local snapJson, count2 = string.gsub(replaced, ARGV[14], tostring(newVersion), 1)
            if count2 ~= 1 then return {-9, 0, 0} end
            redis.call('HSET', KEYS[1], 'runVersion', newVersion, 'activeRunId', ARGV[6], 'runStatus', ARGV[11])
            redis.call('SET', KEYS[3], snapJson, 'PX', ttl)
            return {0, newVersion, metaSeq}
            """, List.class);

    /**
     * 首次活动 run 激活（会话尚无活动代次/事件/Snapshot）：原子写 runVersion=1、activeRunId、
     * runStatus 与初始 Snapshot；仅允许事件历史为空的初始会话使用。
     */
    private static final RedisScript<List> INITIAL_SWITCH_SCRIPT = new DefaultRedisScript<>("""
            -- B6_CONV_INIT_SWITCH
            if redis.call('EXISTS', KEYS[2]) == 1 then return {-1, 0, 0} end
            if redis.call('HGET', KEYS[1], 'tenantId') ~= ARGV[1]
               or redis.call('HGET', KEYS[1], 'userId') ~= ARGV[2] then
              return {-2, 0, 0}
            end
            if redis.call('HGET', KEYS[1], 'schemaVersion') ~= '1' then return {-3, 0, 0} end
            local now = tonumber(ARGV[3])
            local expiresAt = tonumber(redis.call('HGET', KEYS[1], 'expiresAt'))
            if not expiresAt or now >= expiresAt then return {-11, 0, 0} end
            local ttl = expiresAt + tonumber(ARGV[4]) - now
            if ttl <= 0 then return {-11, 0, 0} end
            local claimVal = redis.call('GET', KEYS[4])
            local claimFence = 0
            if claimVal then claimFence = tonumber(string.match(claimVal, '^(%d+)|')) or 0 end
            if tonumber(ARGV[8]) <= 0 or claimFence ~= tonumber(ARGV[8]) then return {-6, 0, 0} end
            local curVersion = tonumber(redis.call('HGET', KEYS[1], 'runVersion')) or 0
            local curActive = redis.call('HGET', KEYS[1], 'activeRunId') or ''
            local curEvents = tonumber(redis.call('HGET', KEYS[1], 'eventSeq')) or 0
            if curVersion ~= 0 or curActive ~= '' or curEvents ~= 0 then return {-7, 0, 0} end
            if redis.call('EXISTS', KEYS[3]) == 1 then
              local initRaw = redis.call('GET', KEYS[3])
              if not initRaw then return {-10, 0, 0} end
              local okInit, initSnap = pcall(cjson.decode, initRaw)
              if not okInit or type(initSnap) ~= 'table' then return {-10, 0, 0} end
              local initVersion = tonumber(initSnap.version)
              local initCovered = tonumber(initSnap.coveredSeq)
              local initActive = initSnap.activeRunId
              if initActive == nil or initActive == cjson.null then initActive = '' end
              local initStatus = initSnap.runStatus
              if initStatus == nil or initStatus == cjson.null then initStatus = 'IDLE' end
              local initMessages = initSnap.messages
              local initCards = initSnap.pendingCards
              if initVersion ~= 0 or initCovered ~= 0 or initActive ~= '' or initStatus ~= 'IDLE'
                 or type(initMessages) ~= 'table' or #initMessages ~= 0
                 or type(initCards) ~= 'table' or #initCards ~= 0 then
                return {-7, 0, 0}
              end
            end
            if redis.call('HGET', KEYS[1], 'terminalAttempt') then return {-4, 0, 0} end
            local newRaw = redis.call('GET', KEYS[5])
            if not newRaw then return {-6, 0, 0} end
            local okNew, newRun = pcall(cjson.decode, newRaw)
            if not okNew or type(newRun) ~= 'table' then return {-6, 0, 0} end
            if tostring(newRun.runId) ~= ARGV[6] or tostring(newRun.sessionId) ~= ARGV[5] then
              return {-6, 0, 0}
            end
            if tostring(newRun.tenantId) ~= ARGV[1] or tostring(newRun.userId) ~= ARGV[2] then
              return {-6, 0, 0}
            end
            local newStatus = tostring(newRun.status or '')
            if newStatus ~= 'RUNNING' and newStatus ~= 'SUSPENDED' then return {-14, 0, 0} end
            if newRun.cancelled == true then return {-14, 0, 0} end
            local rs = redis.call('GET', KEYS[6])
            if rs == 'DONE' or rs == 'FAILED' or rs == 'CANCELLED' or rs == 'EXPIRED' then
              return {-14, 0, 0}
            end
            local fence = tonumber(redis.call('GET', KEYS[8])) or 0
            if fence > tonumber(ARGV[7]) then return {-6, 0, 0} end
            local lease = redis.call('GET', KEYS[7])
            local leaseEpoch = 0
            if lease then leaseEpoch = tonumber(string.match(lease, '^(%d+)|')) or 0 end
            if leaseEpoch ~= tonumber(ARGV[7]) then return {-6, 0, 0} end
            local replaced, count = string.gsub(ARGV[10], ARGV[11], '0', 1)
            if count ~= 1 then return {-9, 0, 0} end
            local snapJson, count2 = string.gsub(replaced, ARGV[12], '1', 1)
            if count2 ~= 1 then return {-9, 0, 0} end
            redis.call('HSET', KEYS[1], 'runVersion', 1, 'activeRunId', ARGV[6], 'runStatus', ARGV[9])
            redis.call('SET', KEYS[3], snapJson, 'PX', ttl)
            return {0, 1, 0}
            """, List.class);

    private final StringRedisTemplate redis;

    private final Clock clock;

    public RedisConversationEventStore(StringRedisTemplate redis, Clock clock) {
        this.redis = redis;
        this.clock = clock;
    }

    public static String eventsKey(String conversationId) {
        return ConversationFactStore.baseKey(conversationId) + ":events";
    }

    public static String snapshotKey(String conversationId) {
        return ConversationFactStore.baseKey(conversationId) + ":snapshot";
    }

    public static String eventTrimKey(String conversationId) {
        return ConversationFactStore.baseKey(conversationId) + ":eventTrim";
    }

    public static String ackKey(String conversationId, String runId) {
        return ConversationFactStore.baseKey(conversationId) + ":ack:" + runId;
    }

    public static String terminalAttemptKey(String conversationId, String runId) {
        return ConversationFactStore.baseKey(conversationId) + ":terminalAttempt:" + runId;
    }

    public static String terminalReceiptKey(String conversationId, String runId) {
        return ConversationFactStore.baseKey(conversationId) + ":terminalReceipt:" + runId;
    }

    public static String runKey(String conversationId, String runId) {
        return "ai:run:{c:" + escapedConversationId(conversationId) + "}:" + runId;
    }

    public static String runStateKey(String conversationId, String runId) {
        return "ai:runstate:{c:" + escapedConversationId(conversationId) + "}:" + runId;
    }

    public static String leaseKey(String conversationId, String runId) {
        return "ai:lease:run:{c:" + escapedConversationId(conversationId) + "}:" + runId;
    }

    public static String fenceKey(String conversationId, String runId) {
        return "ai:fence:run:{c:" + escapedConversationId(conversationId) + "}:" + runId;
    }

    private static String escapedConversationId(String conversationId) {
        return SessionKeyCodec.escapedId(conversationId);
    }

    @Override
    public AppendResult append(ConversationEventCandidate candidate) {
        validateCandidate(candidate);
        TenantUser owner = RequestContextUtils.require();
        long now = this.clock.millis();
        String payloadJson = json(candidate.payload());
        String snapshotTemplate = snapshotTemplate(candidate.snapshotBase());
        String fingerprint = fingerprint(candidate, payloadJson);
        String open = encodeBoolean(candidate.open());
        String closed = encodeBoolean(candidate.closed());
        List<?> raw = this.redis.execute(APPEND_SCRIPT,
                List.of(ConversationFactStore.metaKey(candidate.conversationId()),
                        ConversationFactStore.guardKey(candidate.conversationId()),
                        eventsKey(candidate.conversationId()),
                        snapshotKey(candidate.conversationId()),
                        eventTrimKey(candidate.conversationId()),
                        ackKey(candidate.conversationId(), candidate.runId()),
                        ClaimCoordinator.claimKey(candidate.conversationId()),
                        runKey(candidate.conversationId(), candidate.runId()),
                        runStateKey(candidate.conversationId(), candidate.runId()),
                        leaseKey(candidate.conversationId(), candidate.runId()),
                        fenceKey(candidate.conversationId(), candidate.runId()),
                        terminalAttemptKey(candidate.conversationId(), candidate.runId()),
                        ConversationFactStore.runsKey(candidate.conversationId()),
                        ConversationFactStore.runCountKey(candidate.conversationId()),
                        terminalReceiptKey(candidate.conversationId(), candidate.runId())),
                String.valueOf(owner.tenantId()), String.valueOf(owner.userId()),
                String.valueOf(now), String.valueOf(CONTENT_GRACE_MS),
                candidate.conversationId(), candidate.runId(),
                String.valueOf(candidate.runEpoch()), String.valueOf(candidate.claimFence()),
                String.valueOf(candidate.version()), candidate.eventId(), candidate.kind(), payloadJson,
                StringUtils.defaultString(candidate.replay()), StringUtils.defaultString(candidate.messageId()),
                StringUtils.defaultString(candidate.partId()), open, closed,
                String.valueOf(candidate.baseCoveredSeq()), snapshotTemplate,
                String.valueOf(COVERED_SENTINEL), String.valueOf(VERSION_SENTINEL), fingerprint,
                String.valueOf(DEFAULT_TTL_MS));
        return appendResult(candidate, raw, payloadJson);
    }

    private AppendResult appendResult(ConversationEventCandidate candidate, List<?> raw, String payloadJson) {
        if (CollectionUtils.isEmpty(raw) || raw.size() < 5) {
            throw new AiStateUnavailableException("conversation event append returned no result");
        }
        long code = asLong(raw.getFirst());
        if (code < 0) {
            throw appendFailure(candidate.conversationId(), code);
        }
        long seq = asLong(raw.get(1));
        long low = asLong(raw.get(2));
        long version = asLong(raw.get(3));
        boolean duplicate = asLong(raw.get(4)) == 1L || code == 1L || code == 2L;
        ConversationDelta delta = new ConversationDelta(candidate.conversationId(), version, seq,
                candidate.runId(), candidate.kind(), candidate.payload(), blankToNull(candidate.messageId()),
                blankToNull(candidate.partId()), candidate.open(), candidate.closed(),
                blankToNull(candidate.replay()));
        String deltaJson = uiJson(delta);
        return new AppendResult(candidate.conversationId(), candidate.runId(), candidate.eventId(),
                seq, version, seq, low, duplicate, deltaJson);
    }

    private RuntimeException appendFailure(String conversationId, long code) {
        return switch ((int) code) {
            case -1 -> FactAccessException.purging();
            case -2 -> FactAccessException.notFound();
            case -3 -> new AiStateUnavailableException("unsupported conversation fact schema conversationId="
                    + conversationId);
            case -4 -> new ConversationFinalizingException("FINALIZING conversationId=" + conversationId);
            case -5 -> FactAccessException.conflict("stale baseCoveredSeq conversationId=" + conversationId);
            case -6 -> new AiStateUnavailableException("run authority invalid conversationId=" + conversationId);
            case -7 -> FactAccessException.conflict("stale active run version conversationId=" + conversationId);
            case -8 -> FactAccessException.conflict("eventId idempotency conflict conversationId=" + conversationId);
            case -9 -> new IllegalStateException("invalid snapshot template conversationId=" + conversationId);
            case -10 -> new AiStateUnavailableException("conversation event state UNAVAILABLE conversationId="
                    + conversationId);
            case -11 -> FactAccessException.expired();
            case -14 -> FactAccessException.conflict("run is already terminal conversationId=" + conversationId);
            default -> new AiStateUnavailableException("conversation event append failed code=" + code
                    + " conversationId=" + conversationId);
        };
    }

    @Override
    public ReplayPage replay(String conversationId, long cursor, int limit) {
        return replay(conversationId, cursor, limit, null, null);
    }

    @Override
    public ReplayPage replay(String conversationId, long cursor, int limit, Long expectedVersion,
                             String expectedRunId) {
        validateReadArgs(conversationId, cursor, limit);
        TenantUser owner = RequestContextUtils.require();
        List<?> raw = this.redis.execute(REPLAY_SCRIPT,
                List.of(ConversationFactStore.metaKey(conversationId),
                        ConversationFactStore.guardKey(conversationId),
                        snapshotKey(conversationId), eventsKey(conversationId),
                        eventTrimKey(conversationId)),
                String.valueOf(owner.tenantId()), String.valueOf(owner.userId()),
                String.valueOf(this.clock.millis()), String.valueOf(cursor), String.valueOf(limit),
                expectedVersion == null ? "-" : String.valueOf(expectedVersion),
                StringUtils.defaultString(expectedRunId));
        return parseReplayPage(conversationId, raw);
    }

    private void validateReadArgs(String conversationId, long cursor, int limit) {
        if (StringUtils.isBlank(conversationId)) {
            throw new IllegalArgumentException("conversationId is required");
        }
        if (cursor < 0L) {
            throw new IllegalArgumentException("cursor must be >= 0");
        }
        if (limit < 1 || limit > MAX_REPLAY_LIMIT) {
            throw new IllegalArgumentException("limit must be between 1 and " + MAX_REPLAY_LIMIT);
        }
    }

    private ReplayPage parseReplayPage(String conversationId, List<?> raw) {
        if (CollectionUtils.isEmpty(raw) || raw.size() < 6) {
            throw new AiStateUnavailableException("conversation replay returned no result");
        }
        String status = asString(raw.getFirst());
        long high = asLong(raw.get(1));
        long low = asLong(raw.get(2));
        switch (status) {
            case "NOT_FOUND" -> throw FactAccessException.notFound();
            case "EXPIRED" -> throw FactAccessException.expired();
            case "PURGING" -> throw FactAccessException.purging();
            case "FINALIZING" -> throw new ConversationFinalizingException("FINALIZING conversationId="
                    + conversationId);
            case "UNAVAILABLE" -> {
                return ReplayPage.unavailable(high, low);
            }
            case "SCHEMA" ->
                    throw new AiStateUnavailableException("unsupported conversation fact schema conversationId="
                            + conversationId);
            default -> {
                // 继续解析 OK/ARCHIVE_GAP/CURSOR_AHEAD/VERSION_MISMATCH/RUN_SWITCH。
            }
        }
        List<ConversationDelta> events = parseEvents(conversationId, raw, high, low);
        return new ReplayPage(ReplayPage.ReplayStatus.valueOf(status), events, high, low);
    }

    private List<ConversationDelta> parseEvents(String conversationId, List<?> raw, long high, long low) {
        int count = (int) asLong(raw.get(5));
        int expectedSize = 6 + count * 10;
        if (count < 0 || raw.size() != expectedSize) {
            return List.of();
        }
        List<ConversationDelta> events = new ArrayList<>(count);
        int index = 6;
        for (int item = 0; item < count; item++) {
            long seq = asLong(raw.get(index));
            String runId = asString(raw.get(index + 1));
            long version = asLong(raw.get(index + 2));
            String kind = asString(raw.get(index + 3));
            String payload = asString(raw.get(index + 4));
            String replay = blankToNull(asString(raw.get(index + 5)));
            String messageId = blankToNull(asString(raw.get(index + 6)));
            String partId = blankToNull(asString(raw.get(index + 7)));
            Boolean open = decodeBoolean(asString(raw.get(index + 8)));
            Boolean closed = decodeBoolean(asString(raw.get(index + 9)));
            events.add(new ConversationDelta(conversationId, version, seq, runId, kind,
                    readPayload(payload), messageId, partId, open, closed, replay));
            index += 10;
        }
        return events;
    }

    ConversationHead terminalHead(String conversationId) {
        TenantUser owner = RequestContextUtils.require();
        if (BooleanUtils.isTrue(this.redis.hasKey(ConversationFactStore.guardKey(conversationId)))) {
            throw FactAccessException.purging();
        }
        Map<Object, Object> meta = this.redis.opsForHash().entries(ConversationFactStore.metaKey(conversationId));
        if (MapUtils.isEmpty(meta) || !String.valueOf(owner.tenantId()).equals(String.valueOf(meta.get("tenantId")))
                || !String.valueOf(owner.userId()).equals(String.valueOf(meta.get("userId")))) {
            throw FactAccessException.notFound();
        }
        if (!"1".equals(String.valueOf(meta.get("schemaVersion")))) {
            throw new AiStateUnavailableException("unsupported conversation fact schema conversationId="
                    + conversationId);
        }
        long expiresAt = NumberUtils.toLong(String.valueOf(meta.get("expiresAt")), 0L);
        if (expiresAt <= 0L || this.clock.millis() >= expiresAt) {
            throw FactAccessException.expired();
        }
        return new ConversationHead(NumberUtils.toLong(String.valueOf(meta.get("runVersion")), 0L),
                NumberUtils.toLong(String.valueOf(meta.get("eventSeq")), 0L),
                blankToNull(String.valueOf(meta.get("activeRunId"))),
                StringUtils.defaultIfBlank(String.valueOf(meta.get("runStatus")), "IDLE"),
                NumberUtils.toLong(String.valueOf(meta.get("epoch")), 1L),
                NumberUtils.toLong(String.valueOf(meta.get("version")), 0L));
    }

    ConversationViewSnapshot terminalCurrentSnapshot(String conversationId) {
        String raw = this.redis.opsForValue().get(snapshotKey(conversationId));
        return StringUtils.isBlank(raw) ? null : readSnapshotJson(raw);
    }

    @Override
    public void materializeEmptySnapshot(String conversationId) {
        if (StringUtils.isBlank(conversationId)) {
            throw new IllegalArgumentException("conversationId is required");
        }
        TenantUser owner = RequestContextUtils.require();
        ConversationViewSnapshot initial = new ConversationViewSnapshot(conversationId, 0L, 0L, null, "IDLE",
                List.of(), List.of(), false);
        List<?> raw = this.redis.execute(MATERIALIZE_EMPTY_SNAPSHOT_SCRIPT,
                List.of(ConversationFactStore.metaKey(conversationId),
                        ConversationFactStore.guardKey(conversationId),
                        snapshotKey(conversationId)),
                String.valueOf(owner.tenantId()), String.valueOf(owner.userId()),
                String.valueOf(this.clock.millis()), String.valueOf(CONTENT_GRACE_MS), uiJson(initial));
        if (CollectionUtils.isEmpty(raw)) {
            throw new AiStateUnavailableException("conversation empty snapshot materialize returned no result");
        }
        String status = asString(raw.getFirst());
        switch (status) {
            case "OK", "EXISTS", "SKIPPED" -> {
                return;
            }
            case "NOT_FOUND" -> throw FactAccessException.notFound();
            case "EXPIRED" -> throw FactAccessException.expired();
            case "PURGING" -> throw FactAccessException.purging();
            case "SCHEMA" ->
                    throw new AiStateUnavailableException("unsupported conversation fact schema conversationId="
                            + conversationId);
            default -> throw new AiStateUnavailableException(
                    "conversation empty snapshot materialize failed status=" + status
                            + " conversationId=" + conversationId);
        }
    }

    @Override
    public ConversationViewSnapshot snapshot(String conversationId) {
        if (StringUtils.isBlank(conversationId)) {
            throw new IllegalArgumentException("conversationId is required");
        }
        TenantUser owner = RequestContextUtils.require();
        List<?> raw = this.redis.execute(SNAPSHOT_SCRIPT,
                List.of(ConversationFactStore.metaKey(conversationId),
                        ConversationFactStore.guardKey(conversationId),
                        snapshotKey(conversationId), eventsKey(conversationId),
                        eventTrimKey(conversationId)),
                String.valueOf(owner.tenantId()), String.valueOf(owner.userId()),
                String.valueOf(this.clock.millis()));
        if (CollectionUtils.isEmpty(raw) || raw.size() < 2) {
            throw new AiStateUnavailableException("conversation snapshot returned no result");
        }
        String status = asString(raw.getFirst());
        return switch (status) {
            case "NOT_FOUND" -> throw FactAccessException.notFound();
            case "EXPIRED" -> throw FactAccessException.expired();
            case "PURGING" -> throw FactAccessException.purging();
            case "FINALIZING" -> throw new ConversationFinalizingException("FINALIZING conversationId="
                    + conversationId);
            case "SCHEMA" ->
                    throw new AiStateUnavailableException("unsupported conversation fact schema conversationId="
                            + conversationId);
            case "NO_META" -> snapshotWithAnchorFallback(conversationId, owner);
            case "OK" -> readSnapshotJson(asString(raw.get(1)));
            default -> throw new AiStateUnavailableException("conversation snapshot UNAVAILABLE conversationId="
                    + conversationId);
        };
    }

    private ConversationViewSnapshot snapshotWithAnchorFallback(String conversationId, TenantUser owner) {
        Boolean anchorExists;
        try {
            anchorExists = this.redis.hasKey(AiSessionService.keyFor(conversationId, owner));
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("session anchor read failed conversationId=" + conversationId, ex);
        }
        if (anchorExists == null) {
            throw new AiStateUnavailableException("session anchor read returned no result conversationId="
                    + conversationId);
        }
        if (!BooleanUtils.isTrue(anchorExists)) {
            throw FactAccessException.notFound();
        }
        return new ConversationViewSnapshot(conversationId, 0L, 0L, null, "IDLE", List.of(), List.of(), false);
    }

    @Override
    public ConversationViewSnapshot switchActiveRun(String conversationId, String runId, long runEpoch,
                                                    long claimFence, long expectedVersion, String runStatus,
                                                    ConversationViewSnapshot snapshotBase) {
        validateSwitch(conversationId, runId, runEpoch, claimFence, expectedVersion, runStatus, snapshotBase);
        TenantUser owner = RequestContextUtils.require();
        ConversationHead head = head(conversationId);
        if (head.version() != expectedVersion || StringUtils.defaultString(head.activeRunId())
                .equals(runId)) {
            throw FactAccessException.conflict("stale active run switch conversationId=" + conversationId);
        }
        String activeRun = StringUtils.defaultString(head.activeRunId());
        List<?> raw;
        if (head.version() == 0L && activeRun.isEmpty() && head.coveredSeq() == 0L) {
            raw = this.redis.execute(INITIAL_SWITCH_SCRIPT,
                    switchKeys(conversationId, runId, ""),
                    String.valueOf(owner.tenantId()), String.valueOf(owner.userId()),
                    String.valueOf(this.clock.millis()), String.valueOf(CONTENT_GRACE_MS),
                    conversationId, runId, String.valueOf(runEpoch), String.valueOf(claimFence),
                    runStatus, snapshotTemplate(snapshotBase),
                    String.valueOf(COVERED_SENTINEL), String.valueOf(VERSION_SENTINEL));
        } else {
            String oldRun = activeRun.isEmpty() ? previousTerminalRun(conversationId, head) : activeRun;
            oldRun = StringUtils.defaultString(oldRun);
            raw = this.redis.execute(SWITCH_SCRIPT,
                    switchKeys(conversationId, runId, oldRun),
                    String.valueOf(owner.tenantId()), String.valueOf(owner.userId()),
                    String.valueOf(this.clock.millis()), String.valueOf(CONTENT_GRACE_MS),
                    conversationId, runId, String.valueOf(runEpoch), String.valueOf(claimFence),
                    String.valueOf(expectedVersion), oldRun, runStatus,
                    snapshotTemplate(snapshotBase),
                    String.valueOf(COVERED_SENTINEL), String.valueOf(VERSION_SENTINEL),
                    activeRun);
        }
        if (CollectionUtils.isEmpty(raw) || raw.size() < 3) {
            throw new AiStateUnavailableException("active run switch returned no result");
        }
        long code = asLong(raw.getFirst());
        if (code < 0) {
            throw switchFailure(conversationId, code);
        }
        long newVersion = asLong(raw.get(1));
        long covered = asLong(raw.get(2));
        return snapshotBase.withPosition(newVersion, covered);
    }

    private String previousTerminalRun(String conversationId, ConversationHead head) {
        RunStore.SessionRunPage page = RunStore.readRunIndexPage(this.redis, conversationId,
                "previous-terminal-run", head.factVersion(), 100);
        List<String> matches = new ArrayList<>();
        for (RunStore.IndexedRun entry : page.entries()) {
            String candidateRun = entry.runId();
            String key = terminalReceiptKey(conversationId, candidateRun);
            Map<Object, Object> receipt = this.redis.opsForHash().entries(key);
            if (receipt == null) {
                throw new AiStateUnavailableException("terminal receipt read returned no result key=" + key);
            }
            String outcome = receiptString(receipt, "terminalOutcome");
            if (!"DONE".equals(outcome) && !"FAILED".equals(outcome)
                    && !"CANCELLED".equals(outcome) && !"EXPIRED".equals(outcome)) {
                continue;
            }
            long receiptEventSeq = receiptLong(receipt, "eventSeq");
            long receiptCoveredSeq = receiptLong(receipt, "coveredSeq");
            long receiptVersion = receiptLong(receipt, "version");
            long receiptFactEpoch = receiptLong(receipt, "factEpoch");
            long receiptFactVersion = receiptLong(receipt, "factVersion");
            if (receiptEventSeq > 0L
                    && receiptEventSeq == receiptCoveredSeq
                    && receiptEventSeq == head.coveredSeq()
                    && receiptVersion > 0L
                    && receiptVersion == head.version()
                    && receiptFactEpoch > 0L
                    && receiptFactEpoch <= head.factEpoch()
                    && receiptFactVersion >= 0L
                    && receiptFactVersion <= head.factVersion()) {
                matches.add(candidateRun);
            }
        }
        if (!matches.isEmpty()) {
            this.redis.delete(ConversationFactStore.purgeScanCursorKey(conversationId));
            return matches.size() == 1 ? matches.getFirst() : null;
        }
        if (!page.exhausted()) {
            throw new AiStateUnavailableException("previous terminal run scan incomplete conversationId="
                    + conversationId + " count=" + page.count());
        }
        return null;
    }

    private static String receiptString(Map<?, ?> receipt, String field) {
        Object value = receipt.get(field);
        return value == null ? null : String.valueOf(value);
    }

    private static long receiptLong(Map<?, ?> receipt, String field) {
        String value = receiptString(receipt, field);
        if (value == null) {
            return Long.MIN_VALUE;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ex) {
            return Long.MIN_VALUE;
        }
    }

    private List<String> switchKeys(String conversationId, String runId, String oldRun) {
        String placeholder = ConversationFactStore.guardKey(conversationId);
        return List.of(
                ConversationFactStore.metaKey(conversationId),
                placeholder,
                snapshotKey(conversationId),
                ClaimCoordinator.claimKey(conversationId),
                runKey(conversationId, runId),
                runStateKey(conversationId, runId),
                leaseKey(conversationId, runId),
                fenceKey(conversationId, runId),
                terminalAttemptKey(conversationId, runId),
                StringUtils.isBlank(oldRun) ? placeholder : runKey(conversationId, oldRun),
                StringUtils.isBlank(oldRun) ? placeholder : runStateKey(conversationId, oldRun),
                StringUtils.isBlank(oldRun) ? placeholder : terminalAttemptKey(conversationId, oldRun),
                StringUtils.isBlank(oldRun) ? placeholder : terminalReceiptKey(conversationId, oldRun),
                eventsKey(conversationId),
                eventTrimKey(conversationId),
                ConversationFactStore.turnsKey(conversationId));
    }

    private RuntimeException switchFailure(String conversationId, long code) {
        return switch ((int) code) {
            case -1 -> FactAccessException.purging();
            case -2 -> FactAccessException.notFound();
            case -3 -> new AiStateUnavailableException("unsupported conversation fact schema conversationId="
                    + conversationId);
            case -4 -> new ConversationFinalizingException("FINALIZING conversationId=" + conversationId);
            case -6 -> new AiStateUnavailableException("run authority invalid conversationId=" + conversationId);
            case -7 -> FactAccessException.conflict("stale active run switch conversationId=" + conversationId);
            case -9 -> new IllegalStateException("invalid snapshot template conversationId=" + conversationId);
            case -10 -> new AiStateUnavailableException("conversation state UNAVAILABLE conversationId="
                    + conversationId);
            case -11 -> FactAccessException.expired();
            case -14 -> FactAccessException.conflict("run switch requires terminal old run conversationId="
                    + conversationId);
            default -> new AiStateUnavailableException("active run switch failed code=" + code
                    + " conversationId=" + conversationId);
        };
    }

    @Override
    public ConversationHead head(String conversationId) {
        TenantUser owner = RequestContextUtils.require();
        List<?> raw = this.redis.execute(HEAD_SCRIPT,
                List.of(ConversationFactStore.metaKey(conversationId),
                        ConversationFactStore.guardKey(conversationId)),
                String.valueOf(owner.tenantId()), String.valueOf(owner.userId()),
                String.valueOf(this.clock.millis()));
        if (CollectionUtils.isEmpty(raw) || raw.size() < 7) {
            throw new AiStateUnavailableException("conversation head returned no result");
        }
        String status = asString(raw.getFirst());
        if (!"OK".equals(status)) {
            throw accessFailure(conversationId, status);
        }
        return new ConversationHead(asLong(raw.get(1)), asLong(raw.get(2)),
                blankToNull(asString(raw.get(3))), StringUtils.defaultIfBlank(asString(raw.get(4)), "IDLE"),
                asLong(raw.get(5)), asLong(raw.get(6)));
    }

    private RuntimeException accessFailure(String conversationId, String status) {
        return switch (status) {
            case "NOT_FOUND" -> FactAccessException.notFound();
            case "EXPIRED" -> FactAccessException.expired();
            case "PURGING" -> FactAccessException.purging();
            case "FINALIZING" -> new ConversationFinalizingException("FINALIZING conversationId=" + conversationId);
            default -> new AiStateUnavailableException("conversation access failed status=" + status
                    + " conversationId=" + conversationId);
        };
    }

    @Override
    public List<ConversationDelta> activeRunEvents(String conversationId, String runId, int limit) {
        if (StringUtils.isBlank(runId)) {
            return List.of();
        }
        int bounded = Math.max(1, Math.min(limit, MAX_ACTIVE_EVENTS));
        TenantUser owner = RequestContextUtils.require();
        List<?> raw = this.redis.execute(RUN_EVENTS_SCRIPT,
                List.of(ConversationFactStore.metaKey(conversationId),
                        ConversationFactStore.guardKey(conversationId), eventsKey(conversationId),
                        eventTrimKey(conversationId), terminalAttemptKey(conversationId, runId)),
                String.valueOf(owner.tenantId()), String.valueOf(owner.userId()),
                String.valueOf(this.clock.millis()), runId, String.valueOf(bounded));
        if (CollectionUtils.isEmpty(raw) || raw.size() < 2) {
            throw new AiStateUnavailableException("active run events returned no result");
        }
        String status = asString(raw.getFirst());
        if (!"OK".equals(status)) {
            throw accessFailure(conversationId, status);
        }
        int count = (int) asLong(raw.get(1));
        if (raw.size() != 2 + count * 10) {
            throw new AiStateUnavailableException("active run events result malformed conversationId="
                    + conversationId);
        }
        List<ConversationDelta> events = new ArrayList<>(count);
        int index = 2;
        for (int item = 0; item < count; item++) {
            long seq = asLong(raw.get(index));
            String eventRun = asString(raw.get(index + 1));
            long version = asLong(raw.get(index + 2));
            String kind = asString(raw.get(index + 3));
            String payload = asString(raw.get(index + 4));
            String replay = blankToNull(asString(raw.get(index + 5)));
            String messageId = blankToNull(asString(raw.get(index + 6)));
            String partId = blankToNull(asString(raw.get(index + 7)));
            Boolean open = decodeBoolean(asString(raw.get(index + 8)));
            Boolean closed = decodeBoolean(asString(raw.get(index + 9)));
            events.add(new ConversationDelta(conversationId, version, seq, eventRun, kind,
                    readPayload(payload), messageId, partId, open, closed, replay));
            index += 10;
        }
        return List.copyOf(events);
    }

    @Override
    public long trim(String conversationId, int keepEntries) {
        if (StringUtils.isBlank(conversationId)) {
            throw new IllegalArgumentException("conversationId is required");
        }
        if (keepEntries < 1) {
            throw new IllegalArgumentException("keepEntries must be >= 1");
        }
        TenantUser owner = RequestContextUtils.require();
        List<?> raw = this.redis.execute(TRIM_SCRIPT,
                List.of(ConversationFactStore.metaKey(conversationId),
                        ConversationFactStore.guardKey(conversationId),
                        eventsKey(conversationId), eventTrimKey(conversationId),
                        snapshotKey(conversationId)),
                String.valueOf(owner.tenantId()), String.valueOf(owner.userId()),
                String.valueOf(this.clock.millis()), String.valueOf(keepEntries));
        if (CollectionUtils.isEmpty(raw) || raw.size() < 4) {
            throw new AiStateUnavailableException("conversation trim returned no result");
        }
        String status = asString(raw.getFirst());
        if (!"OK".equals(status)) {
            if ("FINALIZING".equals(status)) {
                throw new ConversationFinalizingException("FINALIZING conversationId=" + conversationId);
            }
            if ("INVALID".equals(status)) {
                throw new IllegalArgumentException("invalid trim keepEntries");
            }
            throw accessFailure(conversationId, status);
        }
        return asLong(raw.get(2));
    }

    static String snapshotTemplate(ConversationViewSnapshot snapshot) {
        ConversationViewSnapshot template = new ConversationViewSnapshot(snapshot.conversationId(),
                VERSION_SENTINEL, COVERED_SENTINEL, snapshot.activeRunId(), snapshot.runStatus(),
                snapshot.messages(), snapshot.pendingCards(), snapshot.degraded());
        return uiJson(template);
    }

    ConversationViewSnapshot readSnapshotJson(String raw) {
        try {
            return AiJsonUtils.OBJECT_MAPPER.readValue(raw, ConversationViewSnapshot.class);
        } catch (JsonProcessingException ex) {
            log.warn("failed to parse conversation snapshot", ex);
            throw new AiStateUnavailableException("conversation snapshot JSON invalid", ex);
        }
    }

    static String json(Object value) {
        try {
            return ProtocolJson.WRITER.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            log.warn("failed to serialize conversation kernel JSON type={}",
                    value == null ? "null" : value.getClass().getSimpleName(), ex);
            throw new AiStateUnavailableException("failed to serialize conversation kernel JSON", ex);
        }
    }

    static String uiJson(Object value) {
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            log.warn("failed to serialize conversation UI JSON type={}",
                    value == null ? "null" : value.getClass().getSimpleName(), ex);
            throw new AiStateUnavailableException("failed to serialize conversation UI JSON", ex);
        }
    }

    /**
     * 从会话 meta 已知 runId 与会话槽 runs ZSET 首页（≤100）推导 per-run 内核键
     * （ack/terminalAttempt/terminalReceipt）；count/index 判定失败或超过首页上限 fail-closed。
     */
    public static List<String> perRunKernelKeys(StringRedisTemplate redis, String conversationId) {
        Objects.requireNonNull(redis, "redis");
        String metaKey = ConversationFactStore.metaKey(conversationId);
        LinkedHashSet<String> runIds = new LinkedHashSet<>();
        addKnownRunId(runIds, redis.opsForHash().get(metaKey, "activeRunId"));
        addKnownRunId(runIds, redis.opsForHash().get(metaKey, "terminalAttempt"));
        RunStore.SessionRunPage page = RunStore.readRunIndexHeadPage(redis, conversationId, 100);
        if (page.count() > page.entries().size()) {
            throw new AiStateUnavailableException("session run index exceeds bounded kernel expansion conversationId="
                    + conversationId + " count=" + page.count());
        }
        for (RunStore.IndexedRun entry : page.entries()) {
            addKnownRunId(runIds, entry.runId());
        }
        List<String> keys = new ArrayList<>(runIds.size() * 3);
        for (String runId : runIds) {
            keys.add(ackKey(conversationId, runId));
            keys.add(terminalAttemptKey(conversationId, runId));
            keys.add(terminalReceiptKey(conversationId, runId));
        }
        return keys.stream().distinct().sorted().toList();
    }

    public static List<String> perRunKernelKeys(StringRedisTemplate redis, String conversationId,
                                                long tenantId, long userId) {
        return perRunKernelKeys(redis, conversationId);
    }

    private static void addKnownRunId(Set<String> runIds, Object value) {
        if (value == null) {
            return;
        }
        String runId = String.valueOf(value);
        if (StringUtils.isNotBlank(runId)) {
            runIds.add(runId);
        }
    }

    private String fingerprint(ConversationEventCandidate candidate, String payloadJson) {
        Map<String, Object> material = new LinkedHashMap<>();
        material.put("conversationId", candidate.conversationId());
        material.put("runId", candidate.runId());
        material.put("eventId", candidate.eventId());
        material.put("version", candidate.version());
        material.put("kind", candidate.kind());
        material.put("payload", payloadJson);
        material.put("replay", StringUtils.defaultString(candidate.replay()));
        material.put("messageId", StringUtils.defaultString(candidate.messageId()));
        material.put("partId", StringUtils.defaultString(candidate.partId()));
        material.put("open", candidate.open());
        material.put("closed", candidate.closed());
        material.put("baseCoveredSeq", candidate.baseCoveredSeq());
        return DigestUtils.sha256Hex(json(material));
    }

    private void validateCandidate(ConversationEventCandidate candidate) {
        if (candidate == null) {
            throw new IllegalArgumentException("candidate is required");
        }
        if (StringUtils.isBlank(candidate.conversationId()) || StringUtils.isBlank(candidate.runId())
                || StringUtils.isBlank(candidate.eventId()) || StringUtils.isBlank(candidate.kind())) {
            throw new IllegalArgumentException("conversationId/runId/eventId/kind are required");
        }
        if (candidate.version() <= 0L || candidate.runEpoch() <= 0L || candidate.claimFence() <= 0L) {
            throw new IllegalArgumentException("version/runEpoch/claimFence must be positive");
        }
        if (candidate.baseCoveredSeq() < 0L || candidate.snapshotBase() == null) {
            throw new IllegalArgumentException("baseCoveredSeq and snapshotBase are required");
        }
        if (!Objects.equals(candidate.conversationId(), candidate.snapshotBase().conversationId())) {
            throw new IllegalArgumentException("snapshotBase conversationId mismatch");
        }
        if (candidate.snapshotBase().version() != candidate.version()
                || candidate.snapshotBase().coveredSeq() != candidate.baseCoveredSeq()) {
            throw new IllegalArgumentException("snapshotBase version/coveredSeq mismatch");
        }
        validateMessagePartFields(candidate);
    }

    private void validateMessagePartFields(ConversationEventCandidate candidate) {
        boolean messageScoped = MESSAGE_SCOPED_KINDS.contains(candidate.kind());
        boolean any = candidate.messageId() != null || candidate.partId() != null
                || candidate.open() != null || candidate.closed() != null || candidate.replay() != null;
        if (!messageScoped) {
            if (any) {
                throw new IllegalArgumentException("non-message event must not carry message/part fields");
            }
            return;
        }
        if (StringUtils.isBlank(candidate.messageId()) || StringUtils.isBlank(candidate.partId())
                || candidate.open() == null || candidate.closed() == null
                || !REPLAY_MODES.contains(candidate.replay())) {
            throw new IllegalArgumentException("message/part event requires messageId/partId/open/closed/replay");
        }
    }

    private static final Set<String> MESSAGE_SCOPED_KINDS = Set.of(
            "message_start", "message_delta", "message_end", "part_start", "part_delta", "part_end",
            "text_delta", "reasoning_delta", "tool_call", "tool_result", "replay", "delta", "tool_start");

    private static final Set<String> REPLAY_MODES = Set.of("full", "delta");

    private void validateSwitch(String conversationId, String runId, long runEpoch, long claimFence,
                                long expectedVersion, String runStatus, ConversationViewSnapshot snapshotBase) {
        if (StringUtils.isBlank(conversationId) || StringUtils.isBlank(runId)
                || StringUtils.isBlank(runStatus)) {
            throw new IllegalArgumentException("conversationId/runId/runStatus are required");
        }
        if (runEpoch <= 0L || claimFence <= 0L || expectedVersion < 0L) {
            throw new IllegalArgumentException("runEpoch/claimFence must be positive and expectedVersion >= 0");
        }
        if (!RunIds.isValid(runId) || !Objects.equals(conversationId, RunIds.conversationIdOf(runId))) {
            throw new IllegalArgumentException("runId does not belong to conversationId");
        }
        if (snapshotBase == null || !Objects.equals(conversationId, snapshotBase.conversationId())
                || !Objects.equals(runId, snapshotBase.activeRunId())
                || !Objects.equals(runStatus, snapshotBase.runStatus())
                || snapshotBase.version() != expectedVersion) {
            throw new IllegalArgumentException("snapshotBase must match target active run/runStatus/version");
        }
    }

    private Map<String, Object> readPayload(String raw) {
        if (StringUtils.isBlank(raw)) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = ProtocolJson.MAP_READER.readValue(raw);
            return parsed == null ? Map.of() : parsed;
        } catch (JsonProcessingException ex) {
            log.warn("failed to parse conversation delta payload", ex);
            throw new AiStateUnavailableException("conversation delta payload invalid", ex);
        }
    }

    private static String encodeBoolean(Boolean value) {
        if (value == null) {
            return "";
        }
        return BooleanUtils.isTrue(value) ? "1" : "0";
    }

    private static Boolean decodeBoolean(String value) {
        if (StringUtils.isBlank(value)) {
            return null;
        }
        return "1".equals(value) || "true".equalsIgnoreCase(value);
    }

    private static String blankToNull(String value) {
        return StringUtils.trimToNull(value);
    }

    private static long asLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof byte[] bytes) {
            return Long.parseLong(new String(bytes, StandardCharsets.UTF_8));
        }
        return Long.parseLong(String.valueOf(value));
    }

    private static String asString(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return String.valueOf(value);
    }
}
