package com.example.configmgr.export.filter;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import com.example.configmgr.config.AppProperties;
import com.example.configmgr.job.service.JobHeartbeatRegistry;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.lang3.BooleanUtils;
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
                                 @NonNull ExportFilterDraftStore.Draft confirmed) {
        ExportJobInput input = new ExportJobInput(taskId, confirmed.items(), confirmed.revision(),
                fingerprint(taskId, confirmed));
        try {
            Long written = this.redis.execute(FREEZE_SCRIPT, List.of(inputKey(tenantId, userId, jobId)),
                    writeValue(input), Long.toString(this.ttl.toMillis()));
            if (written != null && written.longValue() == 1L) {
                return input;
            }
            ExportJobInput existing = read(tenantId, userId, jobId);
            if (existing != null && Objects.equals(existing.fingerprint(), input.fingerprint())) {
                return existing;
            }
            throw new IllegalStateException("Export job input is already frozen with a different snapshot");
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Failed to freeze export job input", ex);
        }
    }

    public ExportJobInput read(long tenantId, long userId, long jobId) {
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
            ExportJobInput input = AiJsonUtils.OBJECT_MAPPER.readValue(raw, ExportJobInput.class);
            if (input == null) {
                throw new IllegalStateException("Cannot parse export job input: null payload");
            }
            return input;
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

    private String writeValue(Object value) {
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize export job input", ex);
        }
    }

}
