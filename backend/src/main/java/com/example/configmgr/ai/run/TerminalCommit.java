package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.ProtocolJson;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.FactAccessException;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.AiStateUnavailableException;
import com.fasterxml.jackson.core.JsonProcessingException;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 唯一 TerminalCommit：同槽 FINALIZING 标记 + 四件（run 终态/最终消息/B1 turn/本 run 卡收口）
 * 与终帧/eventSeq/Snapshot 同拍提交；Batch1 新内核实现，不接生产。
 */
@Slf4j
public class TerminalCommit {

    static final long META_GRACE_MS = 5L * 60L * 1000L;

    static final long RUN_RECORD_TTL_MS = 60L * 60L * 1000L;

    private static final long MIN_ATTEMPT_TTL_MS = RUN_RECORD_TTL_MS;

    private static final Set<String> TERMINAL_OUTCOMES = Set.of("DONE", "FAILED", "CANCELLED", "EXPIRED");

    private static final Set<String> TERMINAL_CARD_STATUSES = Set.of(
            "APPROVED", "REJECTED", "CANCELLED", "EXPIRED");

    private static final RedisScript<List> ATTEMPT_SCRIPT = new DefaultRedisScript<>(
            RunStore.RUN_INDEX_HELPER_LUA + """
                    -- B6_TERMINAL_ATTEMPT
                    if redis.call('EXISTS', KEYS[2]) == 1 then return {-1, 0} end
                    if redis.call('HGET', KEYS[1], 'tenantId') ~= ARGV[1]
                       or redis.call('HGET', KEYS[1], 'userId') ~= ARGV[2] then
                      return {-2, 0}
                    end
                    if redis.call('HGET', KEYS[1], 'schemaVersion') ~= '1' then return {-3, 0} end
                    local now = tonumber(ARGV[3])
                    local expiresAt = tonumber(redis.call('HGET', KEYS[1], 'expiresAt'))
                    if not expiresAt or now >= expiresAt then return {-11, 0} end
                    local claimVal = redis.call('GET', KEYS[3])
                    if ARGV[14] == '' or not claimVal or claimVal ~= ARGV[9] .. '|' .. ARGV[14] then
                      return {-6, 0}
                    end
                    local metaVersion = tonumber(redis.call('HGET', KEYS[1], 'runVersion')) or 0
                    local metaActive = redis.call('HGET', KEYS[1], 'activeRunId') or ''
                    if metaVersion ~= tonumber(ARGV[12]) or metaActive ~= ARGV[7] then return {-7, 0} end
                    local runRaw = redis.call('GET', KEYS[4])
                    if not runRaw then return {-6, 0} end
                    local okRun, run = pcall(cjson.decode, runRaw)
                    if not okRun or type(run) ~= 'table' then return {-6, 0} end
                    if tostring(run.runId) ~= ARGV[7] or tostring(run.sessionId) ~= ARGV[6]
                       or tostring(run.tenantId) ~= ARGV[1] or tostring(run.userId) ~= ARGV[2] then
                      return {-6, 0}
                    end
                    local st = tostring(run.status or '')
                    if st == 'DONE' or st == 'FAILED' or st == 'CANCELLED' or st == 'EXPIRED' then return {-14, 0} end
                    if st ~= 'RUNNING' and st ~= 'SUSPENDED' then return {-14, 0} end
                    if run.cancelled == true and ARGV[11] ~= 'CANCELLED' then return {-8, 0} end
                    local rs = redis.call('GET', KEYS[5])
                    if rs == 'DONE' or rs == 'FAILED' or rs == 'CANCELLED' or rs == 'EXPIRED' then return {-14, 0} end
                    local fence = tonumber(redis.call('GET', KEYS[7])) or 0
                    if fence > tonumber(ARGV[8]) then return {-6, 0} end
                    local lease = redis.call('GET', KEYS[6])
                    if ARGV[15] == '' or not lease or lease ~= ARGV[8] .. '|' .. ARGV[15] then return {-6, 0} end
                    local runCount, countErr = runIndexValidate(KEYS[10], KEYS[9], true, ARGV[7])
                    if not runCount then return {-15, 0} end
                    local function alignAttempt(ttl)
                      local target = runIndexMaxTtl(ttl, {KEYS[4], KEYS[5], KEYS[8], KEYS[11], KEYS[12]})
                      return runIndexAlignDiscovery(KEYS[10], KEYS[9], runCount, target)
                    end
                    local ttl = tonumber(ARGV[5])
                    if not ttl or ttl <= 0 then return {-9, 0} end
                    local contentTtl = expiresAt + tonumber(ARGV[13]) - now
                    if contentTtl > ttl then ttl = contentTtl end
                    local runPttl = redis.call('PTTL', KEYS[4])
                    if runPttl and runPttl > ttl then ttl = runPttl end
                    local existingEvent = redis.call('HGET', KEYS[8], 'terminalEventId')
                    local existingOutcome = redis.call('HGET', KEYS[8], 'terminalOutcome')
                    local pointer = redis.call('HGET', KEYS[1], 'terminalAttempt')
                    if existingEvent and existingEvent ~= '' then
                      if pointer and pointer ~= '' and pointer ~= ARGV[7] then return {-4, 0} end
                      if existingEvent == ARGV[10] and existingOutcome == ARGV[11]
                         and tostring(redis.call('HGET', KEYS[8], 'runId')) == ARGV[7] then
                        redis.call('HSET', KEYS[8], 'ttl', ttl)
                        redis.call('PEXPIRE', KEYS[8], ttl)
                        redis.call('HSET', KEYS[1], 'terminalAttempt', ARGV[7],
                          'terminalAttemptEventId', ARGV[10], 'terminalAttemptOutcome', ARGV[11])
                        if not alignAttempt(ttl) then return {-15, 0} end
                        return {1, ttl}
                      end
                      return {-8, 0}
                    end
                    if pointer and pointer ~= '' then
                      if pointer ~= ARGV[7] then return {-4, 0} end
                      local pointerEvent = redis.call('HGET', KEYS[1], 'terminalAttemptEventId')
                      local pointerOutcome = redis.call('HGET', KEYS[1], 'terminalAttemptOutcome')
                      if pointerEvent ~= ARGV[10] or pointerOutcome ~= ARGV[11] then return {-8, 0} end
                      redis.call('HSET', KEYS[8], 'runId', ARGV[7], 'runEpoch', ARGV[8],
                        'claimFence', ARGV[9], 'claimOwnerToken', ARGV[14], 'runLeaseOwner', ARGV[15],
                        'terminalEventId', ARGV[10], 'terminalOutcome', ARGV[11],
                        'version', ARGV[12], 'createdAt', ARGV[4], 'ttl', ttl)
                      redis.call('PEXPIRE', KEYS[8], ttl)
                      redis.call('HSET', KEYS[1], 'terminalAttempt', ARGV[7],
                        'terminalAttemptEventId', ARGV[10], 'terminalAttemptOutcome', ARGV[11])
                      if not alignAttempt(ttl) then return {-15, 0} end
                      return {2, ttl}
                    end
                    redis.call('HSET', KEYS[8], 'runId', ARGV[7], 'runEpoch', ARGV[8],
                      'claimFence', ARGV[9], 'claimOwnerToken', ARGV[14], 'runLeaseOwner', ARGV[15],
                      'terminalEventId', ARGV[10], 'terminalOutcome', ARGV[11],
                      'version', ARGV[12], 'createdAt', ARGV[4], 'ttl', ttl)
                    redis.call('PEXPIRE', KEYS[8], ttl)
                    redis.call('HSET', KEYS[1], 'terminalAttempt', ARGV[7],
                      'terminalAttemptEventId', ARGV[10], 'terminalAttemptOutcome', ARGV[11])
                    if not alignAttempt(ttl) then return {-15, 0} end
                    return {0, ttl}
                    """, List.class);

    private static final RedisScript<List> COMMIT_SCRIPT = new DefaultRedisScript<>(
            RunStore.RUN_INDEX_HELPER_LUA + """
                    -- B6_TERMINAL_COMMIT
                    local SENTINEL_EMPTY_MESSAGES = '__TERMINAL_FACT_EMPTY_MESSAGES_SENTINEL_8f3a7c__'
                    local SENTINEL_EMPTY_PARTS = '__TERMINAL_FACT_EMPTY_PARTS_SENTINEL_8f3a7c__'
                    if string.find(ARGV[17], SENTINEL_EMPTY_MESSAGES, 1, true) ~= nil
                       or string.find(ARGV[17], SENTINEL_EMPTY_PARTS, 1, true) ~= nil then
                      return {-9}
                    end
                    local function textOfParts(parts)
                      local text = ''
                      if type(parts) == 'table' then
                        for _, part in ipairs(parts) do
                          if part.kind == 'text' then text = text .. tostring(part.payload or '') end
                        end
                      end
                      return text
                    end
                    local function hasPart(parts, kind, partId)
                      if type(parts) ~= 'table' then return false end
                      for _, part in ipairs(parts) do
                        if part.kind == kind then
                          local pid = tostring(part.partId or '')
                          if pid == partId then return true end
                        end
                      end
                      return false
                    end
                    local function modelToolCallId(message)
                      if type(message) ~= 'table' or type(message.metadata) ~= 'table' then return nil end
                      local value = message.metadata.toolCallId
                      if type(value) ~= 'string' or value == '' then return nil end
                      return value
                    end
                    local function toolCallMatches(parts, partId, expectedId)
                      if type(parts) ~= 'table' or type(expectedId) ~= 'string' or expectedId == '' then
                        return false
                      end
                      for _, part in ipairs(parts) do
                        if part.kind == 'tool_call' and tostring(part.partId or '') == partId then
                          if type(part.payload) ~= 'string' then return false end
                          local ok, decoded = pcall(cjson.decode, part.payload)
                          if not ok or type(decoded) ~= 'table' then return false end
                          if type(decoded.toolCallId) ~= 'string' or decoded.toolCallId ~= expectedId then
                            return false
                          end
                          return type(decoded.id) == 'string' and decoded.id == expectedId
                        end
                      end
                      return false
                    end
                    local function sameValue(a, b)
                      if type(a) ~= type(b) then return false end
                      if type(a) ~= 'table' then return a == b end
                      for k, v in pairs(a) do
                        if b[k] == nil or not sameValue(v, b[k]) then return false end
                      end
                      for k, _ in pairs(b) do
                        if a[k] == nil then return false end
                      end
                      return true
                    end
                    local B1_TURN_PAGE = 64
                    local B1_MAX_TURNS = 10000
                    local EVENT_PAGE = 500
                    local EVENT_MAX_ENTRIES = 10000
                    local function collectB1Messages()
                      local out = {}
                      local total = tonumber(redis.call('ZCARD', KEYS[2])) or 0
                      if total > B1_MAX_TURNS then return nil end
                      if total == 0 then return out end
                      local base = string.sub(KEYS[1], 1, #KEYS[1] - 5)
                      local offset = 0
                      local scanned = 0
                      while offset < total do
                        local ids = redis.call('ZRANGE', KEYS[2], offset, offset + B1_TURN_PAGE - 1)
                        if not ids or #ids < 1 or #ids > B1_TURN_PAGE then return nil end
                        for _, turnId in ipairs(ids) do
                          scanned = scanned + 1
                          if scanned > B1_MAX_TURNS then return nil end
                          local raw = redis.call('HGET', base .. ':turn:' .. tostring(turnId), 'fact')
                          if not raw then return nil end
                          local ok, turn = pcall(cjson.decode, raw)
                          if not ok or type(turn) ~= 'table' or type(turn.messages) ~= 'table' then
                            return nil
                          end
                          for _, message in ipairs(turn.messages) do
                            local mid = tostring(message.messageId or '')
                            if mid ~= '' then
                              out[mid] = string.upper(tostring(message.role or ''))
                            end
                          end
                        end
                        offset = offset + #ids
                      end
                      if scanned ~= total then return nil end
                      return out
                    end
                    local function collectRunEventMessages(runId, metaSeq)
                      local out = {}
                      local len = tonumber(redis.call('XLEN', KEYS[6])) or 0
                      if len == 0 then return out end
                      if len > EVENT_MAX_ENTRIES then return nil end
                      local first = redis.call('XRANGE', KEYS[6], '-', '+', 'COUNT', 1)
                      local last = redis.call('XREVRANGE', KEYS[6], '+', '-', 'COUNT', 1)
                      if not first or #first < 1 or not last or #last < 1 then return nil end
                      local function entrySeq(entry)
                        return tonumber(string.match(tostring(entry[1]), '^(%d+)')) or 0
                      end
                      local firstSeq = entrySeq(first[1])
                      local lastSeq = entrySeq(last[1])
                      if lastSeq ~= metaSeq or firstSeq <= 0 or firstSeq > metaSeq then return nil end
                      local trim = tonumber(redis.call('GET', KEYS[7]))
                      if not trim or trim <= 0 or trim ~= firstSeq then return nil end
                      if len ~= metaSeq - firstSeq + 1 then return nil end
                      local cursor = firstSeq
                      local scanned = 0
                      while cursor <= metaSeq do
                        local entries = redis.call('XRANGE', KEYS[6], tostring(cursor) .. '-0', '+',
                          'COUNT', EVENT_PAGE)
                        if not entries or #entries < 1 then return nil end
                        if scanned + #entries > len then return nil end
                        for i = 1, #entries do
                          local entry = entries[i]
                          local seq = entrySeq(entry)
                          if seq ~= cursor + i - 1 then return nil end
                          local fields = entry[2]
                          if type(fields) ~= 'table' then return nil end
                          local evRun, mid = '', ''
                          for j = 1, #fields, 2 do
                            if fields[j] == 'runId' then evRun = tostring(fields[j + 1] or '') end
                            if fields[j] == 'messageId' then mid = tostring(fields[j + 1] or '') end
                          end
                          if evRun == runId and mid ~= '' then out[mid] = true end
                        end
                        scanned = scanned + #entries
                        cursor = entrySeq(entries[#entries]) + 1
                      end
                      if scanned ~= len or cursor ~= metaSeq + 1 then return nil end
                      return out
                    end
                    local function expectedCreatedAtMs(value)
                      if type(value) ~= 'number' then return nil end
                      if value ~= value or value == math.huge or value == -math.huge then return nil end
                      if value <= 0 or value ~= math.floor(value) then return nil end
                      return tostring(value)
                    end
                    local function optionalString(value)
                      if value == nil or value == cjson.null then return '' end
                      return tostring(value)
                    end
                    local function consistentTerminalSnapshot(oldSnap, finalSnap, fact, settles, runId, pendingById,
                                                               metaSeq)
                      local finalById = {}
                      if type(finalSnap.messages) == 'table' then
                        for _, message in ipairs(finalSnap.messages) do
                          local mid = tostring(message.messageId or '')
                          if mid == '' or finalById[mid] then return false end
                          finalById[mid] = message
                        end
                      else
                        return false
                      end
                      local finalTurnIds = {}
                      if type(fact.messages) == 'table' then
                        for _, message in ipairs(fact.messages) do
                          local mid = tostring(message.messageId or '')
                          if mid ~= '' then finalTurnIds[mid] = true end
                        end
                      end
                      if type(oldSnap.messages) == 'table' then
                        for _, message in ipairs(oldSnap.messages) do
                          local mid = tostring(message.messageId or '')
                          if mid ~= '' then
                            local finalMsg = finalById[mid]
                            if not finalMsg then return false end
                            if not finalTurnIds[mid] and not sameValue(message, finalMsg) then return false end
                          end
                        end
                      end
                      local oldMessageIds = {}
                      if type(oldSnap.messages) == 'table' then
                        for _, message in ipairs(oldSnap.messages) do
                          local mid = tostring(message.messageId or '')
                          if mid ~= '' then oldMessageIds[mid] = true end
                        end
                      end
                      local b1Messages = nil
                      local b1Loaded = false
                      local eventMessages = nil
                      local eventLoaded = false
                      for mid, finalMsg in pairs(finalById) do
                        if not oldMessageIds[mid] and not finalTurnIds[mid] then
                          if not b1Loaded then
                            b1Messages = collectB1Messages()
                            b1Loaded = true
                            if b1Messages == nil then return -1 end
                          end
                          local b1Role = b1Messages[mid]
                          if b1Role then
                            if string.upper(tostring(finalMsg.role or '')) ~= b1Role then return false end
                          else
                            if not eventLoaded then
                              eventMessages = collectRunEventMessages(runId, metaSeq)
                              eventLoaded = true
                              if eventMessages == nil then return -1 end
                            end
                            if not eventMessages[mid] then return false end
                          end
                        end
                      end
                      if type(fact.messages) == 'table' then
                        for _, message in ipairs(fact.messages) do
                          local mid = tostring(message.messageId or '')
                          local view = mid ~= '' and finalById[mid] or nil
                          if not view then return false end
                          if string.upper(tostring(message.role or ''))
                             ~= string.upper(tostring(view.role or '')) then
                            return false
                          end
                          if textOfParts(message.parts) ~= textOfParts(view.parts) then return false end
                          if type(message.parts) == 'table' then
                            for _, part in ipairs(message.parts) do
                              local kind = tostring(part.kind or '')
                              local partId = tostring(part.partId or '')
                              if kind == 'tool_call' then
                                if not toolCallMatches(view.parts, partId, modelToolCallId(message)) then
                                  return false
                                end
                              elseif kind == 'tool_result' then
                                if not hasPart(view.parts, 'tool_result', partId) then
                                  return false
                                end
                              elseif kind == 'artifact_ref' then
                                if not hasPart(view.parts, 'artifact_ref', partId)
                                   and not hasPart(view.parts, 'tool_result', partId) then
                                  return false
                                end
                              end
                            end
                          end
                        end
                      end
                      local finalCards = {}
                      if type(finalSnap.pendingCards) == 'table' then
                        for _, card in ipairs(finalSnap.pendingCards) do
                          local cardId = tostring(card.cardId or '')
                          if cardId == '' or finalCards[cardId] then return false end
                          finalCards[cardId] = card
                        end
                      else
                        return false
                      end
                      local settlementById = {}
                      if type(settles) == 'table' then
                        for _, settlement in ipairs(settles) do
                          local cardId = tostring(settlement.cardId or '')
                          if cardId ~= '' then settlementById[cardId] = settlement end
                        end
                      end
                      if type(oldSnap.pendingCards) == 'table' then
                        for _, card in ipairs(oldSnap.pendingCards) do
                          local cardId = tostring(card.cardId or '')
                          if cardId ~= '' then
                            local finalCard = finalCards[cardId]
                            if not finalCard then return false end
                            local settlement = settlementById[cardId]
                            if settlement then
                              local status = tostring(settlement.status or '')
                              local decision = settlement.decision
                              if decision == nil or tostring(decision) == '' then decision = status end
                              if tostring(finalCard.status or '') ~= status
                                 or tostring(finalCard.decision or '') ~= tostring(decision)
                                 or not sameValue(card.type, finalCard.type)
                                 or not sameValue(card.runId, finalCard.runId)
                                 or not sameValue(card.turnId, finalCard.turnId)
                                 or not sameValue(card.schemaVersion, finalCard.schemaVersion)
                                 or not sameValue(card.version, finalCard.version)
                                 or not sameValue(card.toolCallId, finalCard.toolCallId)
                                 or not sameValue(card.createdAtMs, finalCard.createdAtMs) then
                                return false
                              end
                            elseif not sameValue(card, finalCard) then
                              return false
                            end
                          end
                        end
                      end
                      local oldCardIds = {}
                      if type(oldSnap.pendingCards) == 'table' then
                        for _, card in ipairs(oldSnap.pendingCards) do
                          local cardId = tostring(card.cardId or '')
                          if cardId ~= '' then oldCardIds[cardId] = true end
                        end
                      end
                      for cardId, finalCard in pairs(finalCards) do
                        if not oldCardIds[cardId] then
                          local pending = pendingById and pendingById[cardId] or nil
                          if not pending then return false end
                          local settlement = settlementById[cardId]
                          local expectedStatus = tostring(pending.status or '')
                          local expectedDecision = optionalString(pending.decision)
                          if settlement then
                            expectedStatus = tostring(settlement.status or '')
                            local decision = settlement.decision
                            if decision == nil or tostring(decision) == '' then decision = expectedStatus end
                            expectedDecision = tostring(decision)
                          end
                          if optionalString(finalCard.status) ~= expectedStatus
                             or optionalString(finalCard.decision) ~= expectedDecision
                             or optionalString(finalCard.type) ~= optionalString(pending.type)
                             or optionalString(finalCard.runId) ~= optionalString(pending.runId)
                             or optionalString(finalCard.turnId) ~= optionalString(pending.turnId)
                             or optionalString(finalCard.schemaVersion) ~= optionalString(pending.schemaVersion)
                             or optionalString(finalCard.version) ~= optionalString(pending.version)
                             or optionalString(finalCard.toolCallId) ~= optionalString(pending.toolCallId) then
                            return false
                          end
                          local expectedCreated = expectedCreatedAtMs(pending.createdAtMs)
                          if not expectedCreated
                             or optionalString(finalCard.createdAtMs) ~= expectedCreated then
                            return false
                          end
                        end
                      end
                      if type(settles) == 'table' then
                        for _, settlement in ipairs(settles) do
                          local cardId = tostring(settlement.cardId or '')
                          local card = finalCards[cardId]
                          if not card then return false end
                          local status = tostring(settlement.status or '')
                          local decision = settlement.decision
                          if decision == nil or tostring(decision) == '' then decision = status end
                          if tostring(card.runId or '') ~= runId then return false end
                          if tostring(card.status or '') ~= status then return false end
                          if tostring(card.decision or '') ~= tostring(decision) then return false end
                        end
                      end
                      return true
                    end
                    if redis.call('EXISTS', KEYS[8]) == 1 then return {-1} end
                    if redis.call('HGET', KEYS[1], 'tenantId') ~= ARGV[1]
                       or redis.call('HGET', KEYS[1], 'userId') ~= ARGV[2] then
                      return {-2}
                    end
                    if redis.call('HGET', KEYS[1], 'schemaVersion') ~= '1' then return {-3} end
                    local now = tonumber(ARGV[3])
                    local runTtl = tonumber(ARGV[24])
                    if not runTtl or runTtl <= 0 then return {-9} end
                    local expiresAt = tonumber(redis.call('HGET', KEYS[1], 'expiresAt'))
                    if not expiresAt or now >= expiresAt then return {-11} end
                    local contentTtl = expiresAt + tonumber(ARGV[4]) - now
                    local metaTtl = expiresAt + tonumber(ARGV[5]) - now
                    if contentTtl <= 0 or metaTtl <= 0 then return {-11} end
                    local runCount, countErr = runIndexValidate(KEYS[17], KEYS[16], true, ARGV[7])
                    if not runCount then return {-15} end
                    local receiptEvent = redis.call('HGET', KEYS[15], 'terminalEventId')
                    if receiptEvent and receiptEvent ~= '' then
                      local receiptOutcome = redis.call('HGET', KEYS[15], 'terminalOutcome')
                      local receiptFp = redis.call('HGET', KEYS[15], 'fingerprint')
                      if receiptOutcome ~= ARGV[10] or receiptEvent ~= ARGV[11]
                         or receiptFp ~= ARGV[22] then return {-8} end
                      if redis.call('HGET', KEYS[1], 'terminalAttempt') == ARGV[7] then
                        redis.call('HDEL', KEYS[1], 'terminalAttempt', 'terminalAttemptEventId', 'terminalAttemptOutcome')
                        redis.call('DEL', KEYS[14])
                      end
                      local receiptTerminalAt = tonumber(redis.call('HGET', KEYS[15], 'terminalAt')) or tonumber(ARGV[3])
                      redis.call('ZADD', KEYS[16], 'XX', receiptTerminalAt, ARGV[7])
                      local replayTarget = runIndexMaxTtl(1,
                        {KEYS[10], KEYS[11], KEYS[15], KEYS[18]})
                      if not runIndexAlignDiscovery(KEYS[17], KEYS[16], runCount, replayTarget) then return {-15} end
                      return {1, tonumber(redis.call('HGET', KEYS[15], 'eventSeq')) or 0,
                        tonumber(redis.call('HGET', KEYS[15], 'lowSeq')) or 0,
                        tonumber(redis.call('HGET', KEYS[15], 'version')) or 0,
                        tonumber(redis.call('HGET', KEYS[15], 'factEpoch')) or 0,
                        tonumber(redis.call('HGET', KEYS[15], 'factVersion')) or 0,
                        tonumber(redis.call('HGET', KEYS[15], 'turnSeq')) or 0}
                    end
                    if redis.call('HGET', KEYS[1], 'terminalAttempt') ~= ARGV[7] then return {-4} end
                    if redis.call('HGET', KEYS[14], 'runId') ~= ARGV[7]
                       or redis.call('HGET', KEYS[14], 'runEpoch') ~= ARGV[8]
                       or redis.call('HGET', KEYS[14], 'claimFence') ~= ARGV[9]
                       or redis.call('HGET', KEYS[14], 'claimOwnerToken') ~= ARGV[26]
                       or redis.call('HGET', KEYS[14], 'runLeaseOwner') ~= ARGV[27] then return {-8} end
                    local mOutcome = redis.call('HGET', KEYS[14], 'terminalOutcome')
                    local mEvent = redis.call('HGET', KEYS[14], 'terminalEventId')
                    if mOutcome ~= ARGV[10] or mEvent ~= ARGV[11] then return {-8} end
                    local claimVal = redis.call('GET', KEYS[9])
                    if ARGV[26] == '' or not claimVal or claimVal ~= ARGV[9] .. '|' .. ARGV[26] then
                      return {-6}
                    end
                    local fence = tonumber(redis.call('GET', KEYS[13])) or 0
                    if fence > tonumber(ARGV[8]) then return {-6} end
                    local lease = redis.call('GET', KEYS[12])
                    if ARGV[27] == '' or not lease or lease ~= ARGV[8] .. '|' .. ARGV[27] then return {-6} end
                    local runRaw = redis.call('GET', KEYS[10])
                    if not runRaw then return {-6} end
                    local okRun, run = pcall(cjson.decode, runRaw)
                    if not okRun or type(run) ~= 'table' then return {-6} end
                    if tostring(run.runId) ~= ARGV[7] or tostring(run.sessionId) ~= ARGV[6] then return {-6} end
                    local runStatus = tostring(run.status or '')
                    local runCancelled = (run.cancelled == true) or runStatus == 'CANCELLED'
                    local rs = redis.call('GET', KEYS[11])
                    if rs == 'DONE' or rs == 'FAILED' or rs == 'CANCELLED' or rs == 'EXPIRED'
                       or runStatus == 'DONE' or runStatus == 'FAILED' or runStatus == 'CANCELLED'
                       or runStatus == 'EXPIRED' then
                      return {-8}
                    end
                    if runStatus ~= 'RUNNING' and runStatus ~= 'SUSPENDED' then return {-14} end
                    if runCancelled and ARGV[10] ~= 'CANCELLED' then return {-8} end
                    local metaVersion = tonumber(redis.call('HGET', KEYS[1], 'runVersion')) or 0
                    local metaActive = redis.call('HGET', KEYS[1], 'activeRunId') or ''
                    if metaVersion ~= tonumber(ARGV[12]) or metaActive ~= ARGV[7] then return {-7} end
                    local metaSeq = tonumber(redis.call('HGET', KEYS[1], 'eventSeq')) or 0
                    if tonumber(ARGV[15]) ~= metaSeq then return {-5} end
                    local snapshotRaw = redis.call('GET', KEYS[5])
                    if not snapshotRaw then return {-10} end
                    local okSnap, snap = pcall(cjson.decode, snapshotRaw)
                    if not okSnap or type(snap) ~= 'table' then return {-10} end
                    if tonumber(snap.coveredSeq) ~= metaSeq or tonumber(snap.version) ~= metaVersion
                       or (snap.activeRunId or '') ~= metaActive then return {-10} end
                    local streamLen = redis.call('XLEN', KEYS[6])
                    local low
                    if streamLen > 0 then
                      local last = redis.call('XREVRANGE', KEYS[6], '+', '-', 'COUNT', 1)
                      if not last or #last < 1 then return {-10} end
                      local lastSeq = tonumber(string.match(last[1][1], '^(%d+)')) or 0
                      if lastSeq ~= metaSeq then return {-10} end
                      local first = redis.call('XRANGE', KEYS[6], '-', '+', 'COUNT', 1)
                      if not first or #first < 1 then return {-10} end
                      local firstSeq = tonumber(string.match(first[1][1], '^(%d+)')) or 0
                      local trim = tonumber(redis.call('GET', KEYS[7]))
                      if not trim or trim <= 0 or trim ~= firstSeq then return {-10} end
                      low = trim
                    else
                      low = metaSeq + 1
                    end
                    local nextSeq = metaSeq + 1
                    local curFactEpoch = tonumber(redis.call('HGET', KEYS[1], 'epoch')) or 1
                    local curFactVersion = tonumber(redis.call('HGET', KEYS[1], 'version')) or 0
                    if tonumber(ARGV[13]) ~= curFactEpoch or tonumber(ARGV[14]) ~= curFactVersion then
                      return {-14}
                    end
                    local okTurn, fact = pcall(cjson.decode, ARGV[17])
                    if not okTurn or type(fact) ~= 'table' then return {-9} end
                    if tostring(fact.turnId or ARGV[16]) ~= ARGV[16] then return {-9} end
                    local calls = {}
                    local results = {}
                    local prevKind, prevId = nil, nil
                    if type(fact.messages) == 'table' then
                      for _, message in ipairs(fact.messages) do
                        if type(message.parts) == 'table' then
                          for _, part in ipairs(message.parts) do
                            local kind, partId = part.kind, part.partId
                            if kind == 'tool_call' then
                              if calls[partId] then return {-10} end
                              local prior = redis.call('HGET', KEYS[1], 'tool:' .. partId)
                              if prior and prior ~= ARGV[16] then return {-7} end
                              calls[partId] = true
                            elseif kind == 'tool_result' or kind == 'artifact_ref' then
                              if results[partId] then return {-8} end
                              if not calls[partId] then return {-9} end
                              if prevKind ~= 'tool_call' or prevId ~= partId then return {-12} end
                              results[partId] = true
                            end
                            prevKind, prevId = kind, partId
                          end
                        end
                      end
                    end
                    if fact.status == 'DONE' or fact.status == 'FINAL' then
                      for partId in pairs(calls) do
                        if not results[partId] and not redis.call('HGET', KEYS[1], 'pendingTool:' .. partId) then
                          return {-11}
                        end
                      end
                    end
                    local okSet, settles = pcall(cjson.decode, ARGV[18])
                    if not okSet or type(settles) ~= 'table' then return {-9} end
                    local closes = {}
                    for _, settlement in ipairs(settles) do
                      local cardId = settlement.cardId
                      if not cardId or cardId == '' then return {-9} end
                      local rawCard = redis.call('HGET', KEYS[4], cardId)
                      if not rawCard then return {-3} end
                      local okCard, card = pcall(cjson.decode, rawCard)
                      if not okCard or type(card) ~= 'table' then return {-9} end
                      if tostring(card.runId) ~= ARGV[7] then return {-3} end
                      local expectedVersion = tonumber(settlement.expectedVersion) or 0
                      local status = tostring(settlement.status or '')
                      if status ~= 'APPROVED' and status ~= 'REJECTED' and status ~= 'CANCELLED'
                         and status ~= 'EXPIRED' then
                        return {-9}
                      end
                      if card.status ~= 'PENDING' then
                        if card.status ~= status or (tonumber(card.version) or 0) ~= expectedVersion then
                          return {-6}
                        end
                        closes[cardId] = {card = card, status = status, exact = true}
                      else
                        if (tonumber(card.version) or 0) ~= expectedVersion then return {-5} end
                        closes[cardId] = {card = card, status = status,
                          decision = settlement.decision or status, exact = false}
                      end
                    end
                    local pendingAll = redis.call('HGETALL', KEYS[4])
                    local pendingById = {}
                    for i = 1, #pendingAll, 2 do
                      local cardId, rawCard = pendingAll[i], pendingAll[i + 1]
                      local okCard, card = pcall(cjson.decode, rawCard)
                      if okCard and type(card) == 'table' then
                        pendingById[tostring(cardId)] = card
                        if tostring(card.runId) == ARGV[7]
                           and card.status == 'PENDING' and not closes[cardId] then
                          return {-7}
                        end
                      end
                    end
                    local replaced, count = string.gsub(ARGV[19], ARGV[20], tostring(nextSeq), 1)
                    if count ~= 1 then return {-9} end
                    local snapJson, count2 = string.gsub(replaced, ARGV[21], tostring(metaVersion), 1)
                    if count2 ~= 1 then return {-9} end
                    local okFinalSnap, finalSnap = pcall(cjson.decode, snapJson)
                    if not okFinalSnap or type(finalSnap) ~= 'table' then return {-9} end
                    local consistency = consistentTerminalSnapshot(snap, finalSnap, fact, settles, ARGV[7],
                      pendingById, metaSeq)
                    if consistency == -1 then return {-10} end
                    if not consistency then return {-9} end
                    local existingTurnSeq = redis.call('HGET', KEYS[3], 'turnSeq')
                    local metaTurnSeq = tonumber(redis.call('HGET', KEYS[1], 'turnSeq')) or 0
                    local turnSeq = existingTurnSeq and tonumber(existingTurnSeq) or (metaTurnSeq + 1)
                    local nextFactEpoch = curFactEpoch + 1
                    local nextFactVersion = curFactVersion + 1
                    fact.turnSeq = turnSeq
                    fact.epoch = nextFactEpoch
                    if type(fact.messages) == 'table' then
                      for i, message in ipairs(fact.messages) do
                        message.messageSeq = i
                        if type(message.parts) == 'table' then
                          for j, part in ipairs(message.parts) do part.partSeq = j end
                        end
                      end
                    end
                    local emptyMessages = type(fact.messages) == 'table' and next(fact.messages) == nil
                    local emptyPartsMessages = {}
                    if type(fact.messages) == 'table' then
                      for _, message in ipairs(fact.messages) do
                        if type(message.parts) == 'table' and next(message.parts) == nil then
                          message.parts = SENTINEL_EMPTY_PARTS
                          emptyPartsMessages[#emptyPartsMessages + 1] = message
                        end
                      end
                    end
                    if emptyMessages then
                      fact.messages = SENTINEL_EMPTY_MESSAGES
                    end
                    local encodedFact = cjson.encode(fact)
                    if emptyMessages then
                      fact.messages = {}
                      local restored, count = string.gsub(encodedFact,
                        '"messages":"' .. SENTINEL_EMPTY_MESSAGES .. '"', '"messages":[]', 1)
                      if count ~= 1 then return {-9} end
                      encodedFact = restored
                    end
                    if #emptyPartsMessages > 0 then
                      local restored, count = string.gsub(encodedFact,
                        '"parts":"' .. SENTINEL_EMPTY_PARTS .. '"', '"parts":[]')
                      if count ~= #emptyPartsMessages then return {-9} end
                      encodedFact = restored
                      for _, message in ipairs(emptyPartsMessages) do message.parts = {} end
                    end
                    run.status = ARGV[10]
                    if ARGV[10] == 'CANCELLED' then run.cancelled = true end
                    run.updatedAtMs = now
                    local updatedRunJson = cjson.encode(run)
                    local runRecordTtl = runTtl
                    local added = redis.call('XADD', KEYS[6], tostring(nextSeq) .. '-0',
                      'seq', tostring(nextSeq), 'eventId', ARGV[11], 'runId', ARGV[7],
                      'version', ARGV[12], 'kind', 'terminal', 'payload', ARGV[23],
                      'replay', '', 'messageId', '', 'partId', '', 'open', '', 'closed', '',
                      'fingerprint', ARGV[22])
                    if not added then return {-10} end
                    local streamPttl = redis.call('PTTL', KEYS[6])
                    if streamPttl == -1 then redis.call('PEXPIRE', KEYS[6], runTtl) end
                    redis.call('SET', KEYS[5], snapJson, 'PX', contentTtl)
                    redis.call('SET', KEYS[7], low, 'PX', contentTtl)
                    for cardId, entry in pairs(closes) do
                      local card = entry.card
                      if not entry.exact then
                        card.status = entry.status
                        card.decision = entry.decision
                        redis.call('HSET', KEYS[4], cardId, cjson.encode(card))
                        if card.toolCallId and card.toolCallId ~= '' then
                          redis.call('HDEL', KEYS[1], 'pendingTool:' .. card.toolCallId)
                        end
                      end
                      if not redis.call('HGET', KEYS[1], 'cardClosedEpoch:' .. cardId) then
                        redis.call('HSET', KEYS[1], 'cardClosedEpoch:' .. cardId, nextFactEpoch)
                      end
                    end
                    if redis.call('EXISTS', KEYS[4]) == 1 then redis.call('PEXPIRE', KEYS[4], contentTtl) end
                    redis.call('HSET', KEYS[3], 'fact', encodedFact, 'turnSeq', turnSeq, 'epoch', nextFactEpoch)
                    redis.call('ZADD', KEYS[2], turnSeq, ARGV[16])
                    for partId in pairs(calls) do redis.call('HSET', KEYS[1], 'tool:' .. partId, ARGV[16]) end
                    if fact.clientRequestId and fact.clientRequestId ~= '' then
                      redis.call('HSET', KEYS[1], 'req:' .. fact.clientRequestId, ARGV[16])
                    end
                    if not existingTurnSeq then redis.call('HSET', KEYS[1], 'turnSeq', turnSeq) end
                    redis.call('HSET', KEYS[1], 'epoch', nextFactEpoch)
                    redis.call('HINCRBY', KEYS[1], 'version', 1)
                    redis.call('HSET', KEYS[1], 'eventSeq', nextSeq, 'activeRunId', '', 'runStatus', 'IDLE')
                    redis.call('PEXPIRE', KEYS[1], metaTtl)
                    redis.call('PEXPIRE', KEYS[2], metaTtl)
                    redis.call('PEXPIRE', KEYS[3], metaTtl)
                    redis.call('SET', KEYS[10], updatedRunJson, 'PX', runRecordTtl)
                    redis.call('SET', KEYS[11], ARGV[10], 'PX', runRecordTtl)
                    redis.call('HSET', KEYS[15], 'terminalOutcome', ARGV[10], 'terminalEventId', ARGV[11],
                      'eventSeq', nextSeq, 'coveredSeq', nextSeq, 'version', metaVersion, 'lowSeq', low,
                      'factEpoch', nextFactEpoch, 'factVersion', nextFactVersion, 'turnSeq', turnSeq,
                      'fingerprint', ARGV[22], 'runEpoch', ARGV[8], 'claimFence', ARGV[9],
                      'command', ARGV[25], 'terminalAt', ARGV[3])
                    redis.call('PEXPIRE', KEYS[15], contentTtl)
                    redis.call('HDEL', KEYS[1], 'terminalAttempt', 'terminalAttemptEventId', 'terminalAttemptOutcome')
                    redis.call('DEL', KEYS[14])
                    redis.call('ZADD', KEYS[16], 'XX', tonumber(ARGV[3]), ARGV[7])
                    local discoveryTarget = runIndexMaxTtl(contentTtl,
                      {KEYS[10], KEYS[11], KEYS[15], KEYS[18]})
                    if discoveryTarget < runTtl then discoveryTarget = runTtl end
                    if not runIndexAlignDiscovery(KEYS[17], KEYS[16], runCount, discoveryTarget) then return {-15} end
                    return {0, nextSeq, low, metaVersion, nextFactEpoch, nextFactVersion, turnSeq}
                    """, List.class);

    private static final RedisScript<List> RECEIPT_SCRIPT = new DefaultRedisScript<>("""
            -- B6_TERMINAL_RECEIPT
            if redis.call('EXISTS', KEYS[2]) == 1 then return {'PURGING'} end
            if redis.call('HGET', KEYS[1], 'tenantId') ~= ARGV[1]
               or redis.call('HGET', KEYS[1], 'userId') ~= ARGV[2] then
              return {'NOT_FOUND'}
            end
            if redis.call('HGET', KEYS[1], 'schemaVersion') ~= '1' then return {'SCHEMA'} end
            local now = tonumber(ARGV[3])
            local expiresAt = tonumber(redis.call('HGET', KEYS[1], 'expiresAt'))
            if not expiresAt or now >= expiresAt then return {'EXPIRED'} end
            local event = redis.call('HGET', KEYS[3], 'terminalEventId')
            if not event or event == '' then return {'ABSENT'} end
            return {'OK',
              redis.call('HGET', KEYS[3], 'terminalOutcome') or '',
              event,
              redis.call('HGET', KEYS[3], 'eventSeq') or '0',
              redis.call('HGET', KEYS[3], 'coveredSeq') or '0',
              redis.call('HGET', KEYS[3], 'version') or '0',
              redis.call('HGET', KEYS[3], 'lowSeq') or '0',
              redis.call('HGET', KEYS[3], 'factEpoch') or '0',
              redis.call('HGET', KEYS[3], 'factVersion') or '0',
              redis.call('HGET', KEYS[3], 'turnSeq') or '0',
              redis.call('HGET', KEYS[3], 'fingerprint') or '',
              redis.call('HGET', KEYS[3], 'runEpoch') or '0',
              redis.call('HGET', KEYS[3], 'claimFence') or '0',
              redis.call('HGET', KEYS[3], 'command') or ''}
            """, List.class);

    private final StringRedisTemplate redis;

    private final Clock clock;

    public TerminalCommit(StringRedisTemplate redis, Clock clock) {
        this.redis = redis;
        this.clock = clock;
    }

    /**
     * 终态提交前先持久化同槽 FINALIZING 标记；返回实际标记 TTL（毫秒）。
     */
    public long beginFinalizing(String conversationId, String runId, long runEpoch, long claimFence,
                                String claimOwnerToken, String runLeaseOwner, String terminalEventId,
                                String terminalOutcome, long version) {
        validateAttempt(conversationId, runId, runEpoch, claimFence, claimOwnerToken, runLeaseOwner,
                terminalEventId, terminalOutcome, version);
        TenantUser owner = RequestContextUtils.require();
        long now = this.clock.millis();
        List<?> raw = this.redis.execute(ATTEMPT_SCRIPT,
                List.of(ConversationFactStore.metaKey(conversationId),
                        ConversationFactStore.guardKey(conversationId),
                        ClaimCoordinator.claimKey(conversationId),
                        RedisConversationEventStore.runKey(conversationId, runId),
                        RedisConversationEventStore.runStateKey(conversationId, runId),
                        RedisConversationEventStore.leaseKey(conversationId, runId),
                        RedisConversationEventStore.fenceKey(conversationId, runId),
                        RedisConversationEventStore.terminalAttemptKey(conversationId, runId),
                        ConversationFactStore.runsKey(conversationId),
                        ConversationFactStore.runCountKey(conversationId),
                        RedisConversationEventStore.ackKey(conversationId, runId),
                        RedisConversationEventStore.terminalReceiptKey(conversationId, runId)),
                String.valueOf(owner.tenantId()), String.valueOf(owner.userId()),
                String.valueOf(now), String.valueOf(now), String.valueOf(MIN_ATTEMPT_TTL_MS),
                conversationId, runId, String.valueOf(runEpoch), String.valueOf(claimFence),
                terminalEventId, terminalOutcome, String.valueOf(version),
                String.valueOf(RedisConversationEventStore.CONTENT_GRACE_MS),
                claimOwnerToken, runLeaseOwner);
        if (CollectionUtils.isEmpty(raw) || raw.size() < 2) {
            throw new AiStateUnavailableException("terminal attempt returned no result");
        }
        long code = asLong(raw.getFirst());
        if (code < 0) {
            throw attemptFailure(conversationId, code);
        }
        return asLong(raw.get(1));
    }

    /**
     * 同槽提交终态四件 + 终帧 + Snapshot 并清除 FINALIZING 标记；同终态/eventId 重放返回原结果。
     */
    public TerminalCommitResult commit(TerminalCommitCommand command) {
        validateCommand(command);
        TenantUser owner = RequestContextUtils.require();
        long now = this.clock.millis();
        String finalTurnJson = protocolJson(command.finalTurn());
        String settlementsJson = RedisConversationEventStore.json(command.settlements());
        String template = RedisConversationEventStore.snapshotTemplate(command.snapshotBase());
        String terminalPayloadJson = RedisConversationEventStore.json(command.terminalPayload());
        String fingerprint = fingerprint(command, finalTurnJson, settlementsJson, template, terminalPayloadJson);
        String commandJson = RedisConversationEventStore.json(command);
        List<?> raw = this.redis.execute(COMMIT_SCRIPT,
                commitKeys(command),
                String.valueOf(owner.tenantId()), String.valueOf(owner.userId()),
                String.valueOf(now), String.valueOf(RedisConversationEventStore.CONTENT_GRACE_MS),
                String.valueOf(META_GRACE_MS), command.conversationId(), command.runId(),
                String.valueOf(command.runEpoch()), String.valueOf(command.claimFence()),
                command.terminalOutcome(), command.terminalEventId(), String.valueOf(command.version()),
                String.valueOf(command.expectedFactEpoch()), String.valueOf(command.expectedFactVersion()),
                String.valueOf(command.baseCoveredSeq()), command.finalTurn().turnId(), finalTurnJson,
                settlementsJson, template, String.valueOf(RedisConversationEventStore.COVERED_SENTINEL),
                String.valueOf(RedisConversationEventStore.VERSION_SENTINEL), fingerprint,
                terminalPayloadJson, String.valueOf(RUN_RECORD_TTL_MS), commandJson,
                command.claimOwnerToken(), command.runLeaseOwner());
        return parseCommitResult(command, raw);
    }

    /**
     * kernel 成功重放：直接使用 receipt 保存的原不可变命令对账，不读取当前 run/Snapshot 重建旧命令。
     */
    public TerminalCommitResult replay(Receipt receipt, String terminalOutcome, TurnFact finalTurn) {
        if (receipt == null || StringUtils.isBlank(receipt.command())) {
            throw new AiStateUnavailableException("terminal receipt command missing");
        }
        TerminalCommitCommand original;
        try {
            original = ProtocolJson.READER.forType(TerminalCommitCommand.class).readValue(receipt.command());
        } catch (JsonProcessingException ex) {
            log.warn("failed to parse terminal receipt command conversationId={} runId={}",
                    receipt.conversationId(), receipt.runId(), ex);
            throw new AiStateUnavailableException("terminal receipt command invalid", ex);
        }
        if (original == null
                || !Objects.equals(receipt.conversationId(), original.conversationId())
                || !Objects.equals(receipt.runId(), original.runId())
                || !Objects.equals(receipt.terminalOutcome(), original.terminalOutcome())
                || !Objects.equals(receipt.terminalEventId(), original.terminalEventId())
                || receipt.runEpoch() != original.runEpoch()
                || receipt.claimFence() != original.claimFence()) {
            throw new AiStateUnavailableException("terminal receipt command identity mismatch");
        }
        if (!Objects.equals(terminalOutcome, original.terminalOutcome())
                || !protocolJson(finalTurn).equals(protocolJson(original.finalTurn()))) {
            throw FactAccessException.conflict("terminal replay content conflict conversationId="
                    + receipt.conversationId());
        }
        return commit(original);
    }

    /**
     * 读取已成功提交的终态收据；不存在返回 null，身份/守卫/过期异常失败关闭。
     */
    public Receipt receipt(String conversationId, String runId) {
        if (StringUtils.isBlank(conversationId) || StringUtils.isBlank(runId)) {
            throw new IllegalArgumentException("conversationId and runId are required");
        }
        TenantUser owner = RequestContextUtils.require();
        List<?> raw = this.redis.execute(RECEIPT_SCRIPT,
                List.of(ConversationFactStore.metaKey(conversationId),
                        ConversationFactStore.guardKey(conversationId),
                        RedisConversationEventStore.terminalReceiptKey(conversationId, runId)),
                String.valueOf(owner.tenantId()), String.valueOf(owner.userId()),
                String.valueOf(this.clock.millis()));
        if (CollectionUtils.isEmpty(raw)) {
            throw new AiStateUnavailableException("terminal receipt returned no result conversationId="
                    + conversationId);
        }
        String status = asString(raw.getFirst());
        return switch (status) {
            case "PURGING" -> throw FactAccessException.purging();
            case "NOT_FOUND" -> throw FactAccessException.notFound();
            case "SCHEMA" ->
                    throw new AiStateUnavailableException("unsupported conversation fact schema conversationId="
                            + conversationId);
            case "EXPIRED" -> throw FactAccessException.expired();
            case "ABSENT" -> null;
            case "OK" -> {
                if (raw.size() < 14) {
                    throw new AiStateUnavailableException("terminal receipt result incomplete conversationId="
                            + conversationId);
                }
                yield new Receipt(conversationId, runId, asString(raw.get(1)), asString(raw.get(2)),
                        asLong(raw.get(3)), asLong(raw.get(4)), asLong(raw.get(5)), asLong(raw.get(6)),
                        asLong(raw.get(7)), asLong(raw.get(8)), asLong(raw.get(9)), asString(raw.get(10)),
                        asLong(raw.get(11)), asLong(raw.get(12)), asString(raw.get(13)));
            }
            default -> throw new AiStateUnavailableException("terminal receipt read failed conversationId="
                    + conversationId);
        };
    }

    private List<String> commitKeys(TerminalCommitCommand command) {
        String cid = command.conversationId();
        String runId = command.runId();
        return List.of(
                ConversationFactStore.metaKey(cid),
                ConversationFactStore.turnsKey(cid),
                ConversationFactStore.turnKey(cid, command.finalTurn().turnId()),
                ConversationFactStore.pendingKey(cid),
                RedisConversationEventStore.snapshotKey(cid),
                RedisConversationEventStore.eventsKey(cid),
                RedisConversationEventStore.eventTrimKey(cid),
                ConversationFactStore.guardKey(cid),
                ClaimCoordinator.claimKey(cid),
                RedisConversationEventStore.runKey(cid, runId),
                RedisConversationEventStore.runStateKey(cid, runId),
                RedisConversationEventStore.leaseKey(cid, runId),
                RedisConversationEventStore.fenceKey(cid, runId),
                RedisConversationEventStore.terminalAttemptKey(cid, runId),
                RedisConversationEventStore.terminalReceiptKey(cid, runId),
                ConversationFactStore.runsKey(cid),
                ConversationFactStore.runCountKey(cid),
                RedisConversationEventStore.ackKey(cid, runId));
    }

    private TerminalCommitResult parseCommitResult(TerminalCommitCommand command, List<?> raw) {
        if (CollectionUtils.isEmpty(raw)) {
            throw new AiStateUnavailableException("terminal commit returned no result");
        }
        long code = asLong(raw.getFirst());
        if (code < 0) {
            throw commitFailure(command.conversationId(), code);
        }
        if (raw.size() < 7) {
            throw new AiStateUnavailableException("terminal commit returned incomplete result");
        }
        return new TerminalCommitResult(command.conversationId(), command.runId(),
                command.terminalEventId(), command.terminalOutcome(), asLong(raw.get(1)), asLong(raw.get(1)),
                asLong(raw.get(3)), asLong(raw.get(2)), asLong(raw.get(4)), asLong(raw.get(5)),
                asLong(raw.get(6)), code == 1L);
    }

    private RuntimeException attemptFailure(String conversationId, long code) {
        return switch ((int) code) {
            case -1 -> FactAccessException.purging();
            case -2 -> FactAccessException.notFound();
            case -3 -> new AiStateUnavailableException("unsupported conversation fact schema conversationId="
                    + conversationId);
            case -4 -> new ConversationFinalizingException("FINALIZING conversationId=" + conversationId);
            case -6 -> new AiStateUnavailableException("run authority invalid conversationId=" + conversationId);
            case -7 -> FactAccessException.conflict("stale active run version conversationId=" + conversationId);
            case -8 -> FactAccessException.conflict("terminalAttempt conflict conversationId=" + conversationId);
            case -9 -> new IllegalArgumentException("invalid terminal attempt ttl");
            case -11 -> FactAccessException.expired();
            case -14 -> FactAccessException.conflict("run is already terminal conversationId=" + conversationId);
            default -> new AiStateUnavailableException("terminal attempt failed code=" + code
                    + " conversationId=" + conversationId);
        };
    }

    private RuntimeException commitFailure(String conversationId, long code) {
        return switch ((int) code) {
            case -1 -> FactAccessException.purging();
            case -2 -> FactAccessException.notFound();
            case -3 -> new AiStateUnavailableException("unsupported conversation fact schema conversationId="
                    + conversationId);
            case -4 -> new ConversationFinalizingException("FINALIZING conversationId=" + conversationId);
            case -5 -> FactAccessException.conflict("stale baseCoveredSeq conversationId=" + conversationId);
            case -6 -> FactAccessException.conflict("terminal commit conflict conversationId=" + conversationId);
            case -7 -> FactAccessException.conflict("stale run/fact version conversationId=" + conversationId);
            case -8 -> FactAccessException.conflict("terminal idempotency/first-terminal conflict conversationId="
                    + conversationId);
            case -9 -> new IllegalArgumentException("invalid terminal commit command");
            case -10 -> new AiStateUnavailableException("terminal commit state UNAVAILABLE conversationId="
                    + conversationId);
            case -11 -> FactAccessException.expired();
            case -12 -> FactAccessException.conflict("tool_call/tool_result pairing is invalid conversationId="
                    + conversationId);
            case -14 -> FactAccessException.conflict("stale fact epoch/version conversationId=" + conversationId);
            default -> new AiStateUnavailableException("terminal commit failed code=" + code
                    + " conversationId=" + conversationId);
        };
    }

    private void validateCommand(TerminalCommitCommand command) {
        if (command == null) {
            throw new IllegalArgumentException("terminal commit command is required");
        }
        validateCommandIdentity(command);
        validateCommandNumbers(command);
        if (command.finalTurn() == null || StringUtils.isBlank(command.finalTurn().turnId())) {
            throw new IllegalArgumentException("finalTurn and turnId are required");
        }
        validateTerminalSnapshot(command);
        command.settlements().forEach(this::validateSettlement);
    }

    private void validateCommandIdentity(TerminalCommitCommand command) {
        if (StringUtils.isBlank(command.conversationId()) || StringUtils.isBlank(command.runId())
                || StringUtils.isBlank(command.claimOwnerToken()) || StringUtils.isBlank(command.runLeaseOwner())
                || StringUtils.isBlank(command.terminalEventId())
                || !TERMINAL_OUTCOMES.contains(command.terminalOutcome())) {
            throw new IllegalArgumentException("conversationId/runId/claimOwnerToken/runLeaseOwner/"
                    + "terminalEventId/terminalOutcome required");
        }
    }

    private void validateCommandNumbers(TerminalCommitCommand command) {
        if (command.version() <= 0L || command.runEpoch() <= 0L || command.claimFence() <= 0L
                || command.expectedFactEpoch() <= 0L || command.expectedFactVersion() < 0L
                || command.baseCoveredSeq() < 0L) {
            throw new IllegalArgumentException("version/epoch/fence/coveredSeq invalid");
        }
    }

    private void validateTerminalSnapshot(TerminalCommitCommand command) {
        ConversationViewSnapshot snapshot = command.snapshotBase();
        if (snapshot == null || !Objects.equals(command.conversationId(), snapshot.conversationId())
                || snapshot.version() != command.version()
                || snapshot.coveredSeq() != command.baseCoveredSeq()) {
            throw new IllegalArgumentException("snapshotBase must match conversation/version/baseCoveredSeq");
        }
        if (StringUtils.isNotBlank(snapshot.activeRunId())) {
            throw new IllegalArgumentException("terminal snapshotBase activeRunId must be null");
        }
        if (!"IDLE".equals(snapshot.runStatus())) {
            throw new IllegalArgumentException("terminal snapshotBase runStatus must be IDLE");
        }
        validateFinalTurnAndCards(command);
    }

    private void validateFinalTurnAndCards(TerminalCommitCommand command) {
        ConversationViewSnapshot snapshot = command.snapshotBase();
        Map<String, ConversationViewSnapshot.ViewMessage> byId = new LinkedHashMap<>();
        for (ConversationViewSnapshot.ViewMessage message : snapshot.messages()) {
            if (StringUtils.isBlank(message.messageId())) {
                throw new IllegalArgumentException("terminal snapshot messageId is required");
            }
            if (byId.put(message.messageId(), message) != null) {
                throw new IllegalArgumentException("terminal snapshot duplicate messageId: " + message.messageId());
            }
        }
        for (MessageFact message : command.finalTurn().messages()) {
            if (StringUtils.isBlank(message.messageId())) {
                throw new IllegalArgumentException("finalTurn messageId is required");
            }
            ConversationViewSnapshot.ViewMessage view = byId.get(message.messageId());
            if (view == null) {
                throw new IllegalArgumentException("terminal snapshot missing finalTurn message: "
                        + message.messageId());
            }
            if (!StringUtils.equalsIgnoreCase(StringUtils.defaultString(message.role()),
                    StringUtils.defaultString(view.role()))) {
                throw new IllegalArgumentException("terminal snapshot finalTurn message role mismatch: "
                        + message.messageId());
            }
        }
        validateSettlementCards(command);
    }

    private void validateSettlementCards(TerminalCommitCommand command) {
        Map<String, ConversationViewSnapshot.ViewPendingCard> cards = new LinkedHashMap<>();
        for (ConversationViewSnapshot.ViewPendingCard card : command.snapshotBase().pendingCards()) {
            if (StringUtils.isBlank(card.cardId())) {
                throw new IllegalArgumentException("terminal snapshot cardId is required");
            }
            if (cards.put(card.cardId(), card) != null) {
                throw new IllegalArgumentException("terminal snapshot duplicate cardId: " + card.cardId());
            }
        }
        for (TerminalCommitCommand.CardSettlement settlement : command.settlements()) {
            ConversationViewSnapshot.ViewPendingCard card = cards.get(settlement.cardId());
            if (card == null) {
                throw new IllegalArgumentException("terminal snapshot missing settlement card: "
                        + settlement.cardId());
            }
            String status = StringUtils.upperCase(settlement.status(), Locale.ROOT);
            String decision = StringUtils.defaultIfBlank(settlement.decision(), settlement.status());
            if (!Objects.equals(command.runId(), card.runId())) {
                throw new IllegalArgumentException("terminal snapshot settlement card run mismatch: "
                        + settlement.cardId());
            }
            if (!StringUtils.equalsIgnoreCase(status, card.status())) {
                throw new IllegalArgumentException("terminal snapshot settlement card status mismatch: "
                        + settlement.cardId());
            }
            if (!StringUtils.equalsIgnoreCase(decision, StringUtils.defaultString(card.decision()))) {
                throw new IllegalArgumentException("terminal snapshot settlement card decision mismatch: "
                        + settlement.cardId());
            }
        }
    }

    private void validateAttempt(String conversationId, String runId, long runEpoch, long claimFence,
                                 String claimOwnerToken, String runLeaseOwner, String terminalEventId,
                                 String terminalOutcome, long version) {
        if (StringUtils.isBlank(conversationId) || StringUtils.isBlank(runId)
                || StringUtils.isBlank(claimOwnerToken) || StringUtils.isBlank(runLeaseOwner)
                || StringUtils.isBlank(terminalEventId) || !TERMINAL_OUTCOMES.contains(terminalOutcome)) {
            throw new IllegalArgumentException("conversationId/runId/claimOwnerToken/runLeaseOwner/"
                    + "terminalEventId/terminalOutcome required");
        }
        if (runEpoch <= 0L || claimFence <= 0L || version <= 0L) {
            throw new IllegalArgumentException("runEpoch/claimFence/version must be positive");
        }
    }

    private void validateSettlement(TerminalCommitCommand.CardSettlement settlement) {
        if (settlement == null || StringUtils.isBlank(settlement.cardId()) || settlement.expectedVersion() <= 0
                || !isTerminalStatus(settlement.status())) {
            throw new IllegalArgumentException("settlement requires cardId/expectedVersion/terminal status");
        }
    }

    private boolean isTerminalStatus(String status) {
        return StringUtils.isNotBlank(status)
                && TERMINAL_CARD_STATUSES.contains(StringUtils.upperCase(status, Locale.ROOT));
    }

    private String protocolJson(TurnFact turn) {
        try {
            return ProtocolJson.WRITER.writeValueAsString(turn);
        } catch (JsonProcessingException ex) {
            log.warn("failed to serialize terminal final turn fact type=TurnFact", ex);
            throw new IllegalStateException("failed to serialize final turn fact", ex);
        }
    }

    private String fingerprint(TerminalCommitCommand command, String finalTurnJson, String settlementsJson,
                               String snapshotTemplate, String terminalPayloadJson) {
        Map<String, Object> material = new LinkedHashMap<>();
        material.put("conversationId", command.conversationId());
        material.put("runId", command.runId());
        material.put("runEpoch", command.runEpoch());
        material.put("claimFence", command.claimFence());
        material.put("claimOwnerToken", command.claimOwnerToken());
        material.put("runLeaseOwner", command.runLeaseOwner());
        material.put("terminalOutcome", command.terminalOutcome());
        material.put("terminalEventId", command.terminalEventId());
        material.put("version", command.version());
        material.put("expectedFactEpoch", command.expectedFactEpoch());
        material.put("expectedFactVersion", command.expectedFactVersion());
        material.put("baseCoveredSeq", command.baseCoveredSeq());
        material.put("finalTurn", finalTurnJson);
        material.put("settlements", settlementsJson);
        material.put("snapshotBase", snapshotTemplate);
        material.put("terminalPayload", terminalPayloadJson);
        return DigestUtils.sha256Hex(RedisConversationEventStore.json(material));
    }

    /**
     * 终态收据只读视图：用于成功后的同命令对账与终态吸收。
     */
    public record Receipt(String conversationId, String runId, String terminalOutcome, String terminalEventId,
                          long eventSeq, long coveredSeq, long version, long lowSeq, long factEpoch, long factVersion,
                          long turnSeq, String fingerprint, long runEpoch, long claimFence, String command) {

        public TerminalCommitResult toResult(boolean duplicate) {
            return new TerminalCommitResult(this.conversationId, this.runId, this.terminalEventId,
                    this.terminalOutcome, this.eventSeq, this.coveredSeq, this.version, this.lowSeq,
                    this.factEpoch, this.factVersion, this.turnSeq, duplicate);
        }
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
        if (value instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return String.valueOf(value);
    }
}