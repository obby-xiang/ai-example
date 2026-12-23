package com.example.configmgr.export.filter;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import com.example.configmgr.config.AppProperties;
import com.example.configmgr.job.service.JobHeartbeatRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;

import java.lang.reflect.Array;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Component
public class ExportJobInputStore {

    private static final String INPUT_PREFIX = "job:export:input:";

    private static final RedisScript<Long> FREEZE_SCRIPT = new DefaultRedisScript<>("""
            -- EXPORT_JOB_FREEZE
            if redis.call('EXISTS', KEYS[1]) == 1 then
              return 0
            end
            redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;

    private final ObjectWriter canonicalWriter;

    private final Duration ttl;

    @Autowired
    public ExportJobInputStore(@NonNull StringRedisTemplate redis, @NonNull AppProperties properties) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.canonicalWriter = AiJsonUtils.OBJECT_MAPPER.writer()
                .with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
        this.ttl = JobHeartbeatRegistry.runnerActiveTtlFor(
                Objects.requireNonNull(properties, "properties").getJob().getMaxExecutionTime());
    }

    public ExportJobInput freeze(long tenantId, long userId, long jobId, long taskId,
                                 @NonNull ExportFilterDraftStore.Draft confirmed, boolean conditionsDropped) {
        ExportJobInput input = new ExportJobInput(taskId, confirmed.items(), confirmed.revision(),
                fingerprint(taskId, confirmed));
        try {
            Long written = this.redis.execute(FREEZE_SCRIPT, List.of(inputKey(tenantId, userId, jobId)),
                    writeValue(input, conditionsDropped), Long.toString(this.ttl.toMillis()));
            if (written != null && written.longValue() == 1L) {
                return input;
            }
            Frozen existing = readFrozen(tenantId, userId, jobId);
            if (existing != null && Objects.equals(existing.input().fingerprint(), input.fingerprint())
                    && existing.conditionsDropped() == conditionsDropped) {
                return existing.input();
            }
            throw new IllegalStateException("Export job input is already frozen with a different snapshot");
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Failed to freeze export job input", ex);
        }
    }

    public ExportJobInput read(long tenantId, long userId, long jobId) {
        Frozen frozen = readFrozen(tenantId, userId, jobId);
        return frozen == null ? null : frozen.input();
    }

    public Frozen readFrozen(long tenantId, long userId, long jobId) {
        String raw;
        try {
            raw = this.redis.opsForValue().get(inputKey(tenantId, userId, jobId));
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Failed to read export job input", ex);
        }
        if (raw == null) {
            return null;
        }
        try {
            JsonNode tree = AiJsonUtils.OBJECT_MAPPER.readTree(raw);
            if (tree == null || !tree.isObject()) {
                throw new IllegalStateException("Cannot parse export job input: payload is not an object");
            }
            JsonNode dropped = tree.get("conditionsDropped");
            if (dropped == null || !dropped.isBoolean()) {
                throw new IllegalStateException(
                        "Cannot parse export job input: conditionsDropped is missing or not boolean");
            }
            ExportJobInput input = AiJsonUtils.OBJECT_MAPPER.treeToValue(tree, ExportJobInput.class);
            if (input == null) {
                throw new IllegalStateException("Cannot parse export job input: null payload");
            }
            return new Frozen(input, dropped.booleanValue());
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("Cannot parse export job input", ex);
        }
    }

    public void renew(long tenantId, long userId, long jobId) {
        try {
            Boolean renewed = this.redis.expire(inputKey(tenantId, userId, jobId), this.ttl);
            if (!BooleanUtils.isTrue(renewed)) {
                throw new IllegalStateException("Cannot renew missing export job input");
            }
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Failed to renew export job input", ex);
        }
    }

    public void delete(long tenantId, long userId, long jobId) {
        try {
            this.redis.delete(inputKey(tenantId, userId, jobId));
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Failed to delete export job input", ex);
        }
    }

    private static String inputKey(long tenantId, long userId, long jobId) {
        if (jobId <= 0L) {
            throw new IllegalArgumentException("jobId must be positive");
        }
        return INPUT_PREFIX + "{" + TenantKeyScope.segmentOf(tenantId, userId) + "job:" + jobId + "}";
    }

    private String fingerprint(long taskId, ExportFilterDraftStore.Draft confirmed) {
        try {
            String source = taskId + "\n" + this.canonicalWriter.writeValueAsString(confirmed.items());
            return "sha256:" + DigestUtils.sha256Hex(source);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to fingerprint export job input", ex);
        }
    }

    private String writeValue(ExportJobInput input, boolean conditionsDropped) {
        try {
            ObjectNode root = AiJsonUtils.OBJECT_MAPPER.createObjectNode();
            root.put("taskId", Long.toString(input.taskId()));
            ArrayNode items = root.putArray("items");
            for (ExportJobInput.Item item : input.items()) {
                ObjectNode node = items.addObject();
                node.put("defCode", item.defCode());
                node.set("conditions", valueNode(item.conditions()));
            }
            root.put("revision", Long.toString(input.revision()));
            root.put("fingerprint", input.fingerprint());
            root.put("conditionsDropped", conditionsDropped);
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(root);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize export job input", ex);
        }
    }

    private static JsonNode valueNode(Object value) {
        if (value == null) {
            return AiJsonUtils.OBJECT_MAPPER.getNodeFactory().nullNode();
        }
        if (value instanceof Map<?, ?> map) {
            return mapNode(map);
        }
        if (value instanceof Iterable<?> iterable) {
            return arrayNode(iterable);
        }
        if (value.getClass().isArray()) {
            return arrayNodeOfArray(value);
        }
        return AiJsonUtils.OBJECT_MAPPER.valueToTree(value);
    }

    private static ObjectNode mapNode(Map<?, ?> map) {
        ObjectNode node = AiJsonUtils.OBJECT_MAPPER.createObjectNode();
        List<Map.Entry<?, ?>> entries = new ArrayList<>(map.entrySet());
        entries.sort(Comparator.comparing(entry -> mapKey(entry.getKey())));
        for (Map.Entry<?, ?> entry : entries) {
            node.set(mapKey(entry.getKey()), valueNode(entry.getValue()));
        }
        return node;
    }

    private static String mapKey(Object key) {
        if (key == null) {
            throw new IllegalArgumentException("Export condition map key must not be null");
        }
        return key instanceof String text ? text : String.valueOf(key);
    }

    private static ArrayNode arrayNode(Iterable<?> values) {
        ArrayNode node = AiJsonUtils.OBJECT_MAPPER.createArrayNode();
        for (Object value : values) {
            node.add(valueNode(value));
        }
        return node;
    }

    private static ArrayNode arrayNodeOfArray(Object array) {
        ArrayNode node = AiJsonUtils.OBJECT_MAPPER.createArrayNode();
        int length = Array.getLength(array);
        for (int index = 0; index < length; index++) {
            node.add(valueNode(Array.get(array, index)));
        }
        return node;
    }

    public record Frozen(@NonNull ExportJobInput input, boolean conditionsDropped) {

        public Frozen {
            Objects.requireNonNull(input, "input");
        }
    }

}
