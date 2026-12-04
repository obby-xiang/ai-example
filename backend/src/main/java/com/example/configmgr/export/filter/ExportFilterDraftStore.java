package com.example.configmgr.export.filter;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.NonNull;
import org.apache.commons.lang3.StringUtils;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

@Component
public class ExportFilterDraftStore {

    private static final String DRAFT_PREFIX = "ai:export:draft:";

    private static final String CONFIRMED_PREFIX = "ai:export:confirmed:";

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

    private final StringRedisTemplate redis;

    private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

    private final Duration ttl;

    @org.springframework.beans.factory.annotation.Autowired
    public ExportFilterDraftStore(@NonNull StringRedisTemplate redis, @NonNull AiProperties properties) {
        this.redis = redis;
        this.ttl = properties.getEffectiveSessionTtl();
    }

    public Draft write(String sessionId, String runId, @NonNull List<ExportJobInput.Item> items) {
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

    public void renew(String sessionId, String runId) {
        try {
            Boolean renewed = this.redis.expire(draftKey(sessionId, runId), this.ttl);
            if (!Boolean.TRUE.equals(renewed)) {
                throw new IllegalStateException("Cannot renew a missing export filter draft");
            }
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Failed to renew export filter draft", ex);
        }
    }

    public Draft confirm(String sessionId, String runId, String toolCallId) {
        Draft confirmed = read(sessionId, runId);
        if (confirmed == null) {
            return null;
        }
        String sourceKey = draftKey(sessionId, runId);
        try {
            this.redis.opsForValue().set(confirmedKey(runId, toolCallId), writeValue(confirmed), this.ttl);
            this.redis.expire(sourceKey, this.ttl);
            return confirmed;
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Failed to confirm export filter draft", ex);
        }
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

    public static String draftKey(String sessionId, String runId) {
        if (StringUtils.isBlank(sessionId) || StringUtils.isBlank(runId)) {
            throw new IllegalArgumentException("sessionId and runId must not be blank");
        }
        return DRAFT_PREFIX + "{" + TenantKeyScope.currentSegment() + "session:" + escape(sessionId)
                + ":run:" + escape(runId) + "}";
    }

    public static String confirmedKey(String runId, String toolCallId) {
        if (StringUtils.isBlank(runId) || StringUtils.isBlank(toolCallId)) {
            throw new IllegalArgumentException("runId and toolCallId must not be blank");
        }
        return CONFIRMED_PREFIX + "{" + TenantKeyScope.currentSegment() + "run:" + escape(runId)
                + ":toolCall:" + escape(toolCallId) + "}";
    }

    private static String escape(String value) {
        return value.replace("%", "%25").replace("{", "%7B").replace("}", "%7D").replace(":", "%3A");
    }

    private String writeValue(Object value) {
        try {
            return this.mapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize export filter state", ex);
        }
    }

    private <T> T readValue(String raw, Class<T> type, String description) {
        try {
            T value = this.mapper.readValue(raw, type);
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
            items = List.copyOf(items);
        }

    }

}
