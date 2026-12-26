package com.example.configmgr.export.filter;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

@Component
public class ExportFilterDraftStore {

    private static final String DRAFT_PREFIX = "ai:export:draft:";

    private static final String CONFIRMED_PREFIX = "ai:export:confirmed:";

    private static final String LATEST_PREFIX = "ai:export:latest:";

    private static final RedisScript<Long> WRITE_SCRIPT = new DefaultRedisScript<>("""
            -- EXPORT_DRAFT_WRITE
            local current = redis.call('GET', KEYS[1])
            local revision = 1
            if current then
              local ok, draft = pcall(cjson.decode, current)
              if not ok or type(draft) ~= 'table' or not draft.revision then
                return -1
              end
              revision = tonumber(draft.revision)
              if not revision then
                return -1
              end
              revision = revision + 1
            end
            local ok, items = pcall(cjson.decode, ARGV[1])
            if not ok or type(items) ~= 'table' then
              return -1
            end
            local value
            if #items == 0 then
              value = '{"items":[],"revision":"' .. revision .. '"}'
            else
              value = cjson.encode({items = items, revision = tostring(revision)})
            end
            redis.call('SET', KEYS[1], value, 'PX', ARGV[2])
            return revision
            """, Long.class);

    private static final RedisScript<String> CONFIRM_SCRIPT = new DefaultRedisScript<>("""
            -- EXPORT_DRAFT_CONFIRM
            local source = redis.call('GET', KEYS[1])
            if not source then
              return nil
            end
            local ok, draft = pcall(cjson.decode, source)
            if not ok or type(draft) ~= 'table' or draft.items == nil or draft.revision == nil then
              return nil
            end
            redis.call('SET', KEYS[2], source, 'PX', ARGV[1])
            redis.call('PEXPIRE', KEYS[1], ARGV[1])
            return source
            """, String.class);

    private static final RedisScript<Long> DELETE_CONFIRMED_SCRIPT = new DefaultRedisScript<>("""
            -- EXPORT_DRAFT_DELETE_CONFIRMED
            local removed = 0
            local latest = redis.call('GET', KEYS[2])
            if latest then
              local ok, indexed = pcall(cjson.decode, latest)
              if ok and type(indexed) == 'table' and indexed.ownerRunId == ARGV[1] and indexed.ownerToolCallId == ARGV[2] then
                removed = redis.call('DEL', KEYS[2])
              end
            end
            redis.call('DEL', KEYS[1])
            return removed
            """, Long.class);

    private final StringRedisTemplate redis;

    private final Duration ttl;

    @Autowired
    public ExportFilterDraftStore(@NonNull StringRedisTemplate redis, @NonNull AiProperties properties) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.ttl = Objects.requireNonNull(properties, "properties").getEffectiveSessionContentTtl();
    }

    public Draft write(String sessionId, String runId, @NonNull List<ExportJobInput.Item> items) {
        Objects.requireNonNull(items, "items");
        String key = draftKey(sessionId, runId);
        try {
            Long revision = this.redis.execute(WRITE_SCRIPT, List.of(key), writeValue(items),
                    Long.toString(this.ttl.toMillis()));
            if (revision == null || revision <= 0L) {
                throw new IllegalStateException("Export filter draft write was rejected");
            }
            return new Draft(items, revision);
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Failed to write export filter draft", ex);
        }
    }

    public Draft read(String sessionId, String runId) {
        String key = draftKey(sessionId, runId);
        String raw;
        try {
            raw = this.redis.opsForValue().get(key);
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Failed to read export filter draft", ex);
        }
        return raw == null ? null : readValue(raw, Draft.class, "export filter draft");
    }

    public Draft confirm(String sessionId, String runId, String toolCallId) {
        List<String> keys = List.of(draftKey(sessionId, runId), confirmedKey(runId, toolCallId));
        String raw;
        try {
            raw = this.redis.execute(CONFIRM_SCRIPT, keys, Long.toString(this.ttl.toMillis()));
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Failed to confirm export filter draft", ex);
        }
        return raw == null ? null : readValue(raw, Draft.class, "export filter draft");
    }

    public Draft readConfirmed(String runId, String toolCallId) {
        String raw;
        try {
            raw = this.redis.opsForValue().get(confirmedKey(runId, toolCallId));
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Failed to read confirmed export filter draft", ex);
        }
        return raw == null ? null : readValue(raw, Draft.class, "confirmed export filter draft");
    }

    public List<ExportJobInput.Item> readLatestConfirmed(long taskId) {
        String raw;
        try {
            raw = this.redis.opsForValue().get(latestKey(taskId));
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Failed to read latest confirmed export filter draft", ex);
        }
        return raw == null ? null
                : readValue(raw, Latest.class, "latest confirmed export filter draft").items();
    }

    public void delete(String sessionId, String runId) {
        try {
            this.redis.delete(draftKey(sessionId, runId));
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Failed to delete export filter draft", ex);
        }
    }

    public void deleteConfirmed(String runId, String toolCallId) {
        try {
            this.redis.delete(confirmedKey(runId, toolCallId));
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Failed to delete confirmed export filter draft", ex);
        }
    }

    public void deleteConfirmed(String runId, String toolCallId, long taskId) {
        List<String> keys = List.of(confirmedKey(runId, toolCallId), latestKey(taskId));
        try {
            this.redis.execute(DELETE_CONFIRMED_SCRIPT, keys, runId, toolCallId);
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Failed to delete confirmed export filter draft", ex);
        }
    }

    public static String draftKey(String sessionId, String runId) {
        if (StringUtils.isBlank(sessionId) || StringUtils.isBlank(runId)) {
            throw new IllegalArgumentException("sessionId and runId must not be blank");
        }
        return DRAFT_PREFIX + tenantUserTag() + ":run:" + escape(runId) + ":session:" + escape(sessionId);
    }

    public static String confirmedKey(String runId, String toolCallId) {
        if (StringUtils.isBlank(runId) || StringUtils.isBlank(toolCallId)) {
            throw new IllegalArgumentException("runId and toolCallId must not be blank");
        }
        return CONFIRMED_PREFIX + tenantUserTag() + ":run:" + escape(runId) + ":toolCall:" + escape(toolCallId);
    }

    public static String latestKey(long taskId) {
        if (taskId <= 0L) {
            throw new IllegalArgumentException("taskId must be positive");
        }
        return LATEST_PREFIX + tenantUserTag() + ":task:" + taskId;
    }

    private static String tenantUserTag() {
        String segment = TenantKeyScope.currentSegment();
        if (!Strings.CS.endsWith(segment, ":") || segment.length() < 4) {
            throw new IllegalStateException("Tenant/user identity segment is malformed");
        }
        return "{" + Strings.CS.removeEnd(segment, ":") + "}";
    }

    private static String escape(String value) {
        return StringUtils.replaceEach(value,
                new String[]{"%", "{", "}", ":"},
                new String[]{"%25", "%7B", "%7D", "%3A"});
    }

    private String writeValue(Object value) {
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize export filter state", ex);
        }
    }

    private <T> T readValue(String raw, Class<T> type, String description) {
        try {
            T value = AiJsonUtils.OBJECT_MAPPER.readValue(raw, type);
            if (value == null) {
                throw new IllegalStateException("Cannot parse " + description + ": null payload");
            }
            return value;
        } catch (Exception ex) {
            throw new IllegalStateException("Cannot parse " + description, ex);
        }
    }

    public record Draft(@JsonProperty("items") @NonNull List<ExportJobInput.Item> items,
                        @JsonProperty("revision") @JsonFormat(shape = JsonFormat.Shape.STRING) long revision) {

        public Draft {
            Objects.requireNonNull(items, "items");
            items = List.copyOf(items);
        }

    }

    private record Latest(@JsonProperty("items") @NonNull List<ExportJobInput.Item> items,
                          @JsonProperty("revision") @JsonFormat(shape = JsonFormat.Shape.STRING) long revision,
                          @JsonProperty("sequence") long sequence,
                          @JsonProperty("ownerRunId") @NonNull String ownerRunId,
                          @JsonProperty("ownerToolCallId") @NonNull String ownerToolCallId) {

        private Latest {
            Objects.requireNonNull(items, "items");
            if (sequence <= 0L) {
                throw new IllegalArgumentException("sequence must be positive");
            }
            Objects.requireNonNull(ownerRunId, "ownerRunId");
            Objects.requireNonNull(ownerToolCallId, "ownerToolCallId");
            items = List.copyOf(items);
        }

    }

}
