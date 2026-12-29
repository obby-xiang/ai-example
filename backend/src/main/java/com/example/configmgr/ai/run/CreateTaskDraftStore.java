package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectReader;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

/**
 * {@code create_task(defCodes=…)} 的会话级配置项候选，以 taskId 为 HASH 字段。
 * 候选只用于后续选择卡预选，不写任务条目；导出筛选值由当前 run 的 ExportFilterDraftStore 独立承载。
 * 每个键都有会话 TTL，会话销毁按键精确删除，Cluster 写入保持单键原子。
 */
@Slf4j
@Component
public class CreateTaskDraftStore {

    /**
     * 键前缀（{@code ai:ctdraft:{<tenantId>:<userId>:session:<escapedSessionId>}}）。
     */
    public static final String KEY_PREFIX = "ai:ctdraft:";

    /**
     * 单键 CAS：只有当前字段仍等于调用方读到的旧原文时才写入合并值并续满 TTL。
     * 冲突由调用方有界重读合并，避免互补字段被并发写覆盖。
     *
     * @param KEYS[1] 会话草案 HASH
     * @param ARGV[1] taskId、ARGV[2] 旧原文（空串 = 期望不存在）、ARGV[3] 合并 JSON、ARGV[4] TTL（毫秒）
     */
    private static final RedisScript<Long> CAS_DRAFT_SCRIPT = new DefaultRedisScript<>("""
            local current = redis.call('HGET', KEYS[1], ARGV[1])
            if (not current and ARGV[2] ~= '') or (current and current ~= ARGV[2]) then
                return 0
            end
            redis.call('HSET', KEYS[1], ARGV[1], ARGV[3])
            redis.call('PEXPIRE', KEYS[1], ARGV[4])
            return 1
            """, Long.class);

    /**
     * 内部草案 JSON 的读取器：未知字段忽略，已知字段按现有规则读取。
     */
    private static final ObjectReader DRAFT_READER = AiJsonUtils.OBJECT_MAPPER
            .readerFor(Draft.class);

    private final ObjectProvider<StringRedisTemplate> redisProvider;

    private final ObjectProvider<RunStore> runStoreProvider;


    @NonNull
    private final Duration ttl;

    @Autowired
    public CreateTaskDraftStore(ObjectProvider<StringRedisTemplate> redisProvider,
                                @NonNull AiProperties properties, ObjectProvider<RunStore> runStoreProvider) {
        this.redisProvider = redisProvider;
        this.runStoreProvider = runStoreProvider;
        this.ttl = Objects.requireNonNull(Objects.requireNonNull(properties, "properties").getEffectiveSessionContentTtl(),
                "session TTL");
    }

    /**
     * 会话草案键：{@code ai:ctdraft:{<tenantId>:<userId>:session:<escapedSessionId>}}。
     *
     * <p>身份段来自当前线程（与 run 级键同一份 {@link TenantKeyScope} 口径）；sessionId 里的
     * {@code %}/{@code {} / {@code }} 按 {@code %25/%7B/%7D} 转义 —— 花括号进 tag 会让 Redis 的
     * tag 边界提前结束（两个不同会话可能落到同一个键上），转义后 tag 非空且无碰撞。
     */
    public static String sessionKey(String sessionId) {
        if (StringUtils.isBlank(sessionId)) {
            throw new IllegalArgumentException("sessionId must not be blank: session draft keys consist of an identity segment and sessionId");
        }
        return KEY_PREFIX + "{" + TenantKeyScope.currentSegment() + "session:" + escapedSessionId(sessionId) + "}";
    }

    /**
     * 无碰撞转义（顺序不能反：先 {@code %} 再花括号，避免二次转义）。
     */
    private static String escapedSessionId(String sessionId) {
        return StringUtils.replaceEach(sessionId,
                new String[]{"%", "{", "}"},
                new String[]{"%25", "%7B", "%7D"});
    }

    /**
     * 写入（或合并）某轮所属会话的任务草案。
     *
     * <p>写入是<b>一条</b>单键原子命令（值 + TTL 同批）：不存在"值已写、TTL 未设"的中间态，
     * 因此写入失败/进程中断不会留下无 TTL 的草案键；命令失败照旧抛 {@link IllegalStateException}。
     *
     * @param runId    本轮 id（经快照解析 sessionId；null/快照缺失 = 不写）
     * @param taskId   任务号（{@code <= 0} = 不写）
     * @param defCodes 本次 create_task 明确给出的配置项（空 = 不覆盖已有）
     * @throws IllegalStateException 会话归属读取失败，或 Redis 写失败
     */
    public void save(String runId, long taskId, List<String> defCodes) {
        StringRedisTemplate redis = redis();
        if (redis == null || taskId <= 0L || CollectionUtils.isEmpty(defCodes)) {
            return;
        }
        String sessionId = sessionIdOf(runId);
        if (sessionId == null) {
            return;
        }
        String key = sessionKey(sessionId);
        String field = Long.toString(taskId);
        for (int attempt = 1; attempt <= 3; attempt++) {
            MergeResult merged = mergeWithExisting(redis, key, field, taskId, defCodes);
            if (merged == null) {
                return;
            }
            try {
                Long applied = redis.execute(CAS_DRAFT_SCRIPT, List.of(key), field, merged.expectedRaw(),
                        write(merged.draft()), Long.toString(this.ttl.toMillis()));
                if (applied != null && Objects.equals(applied, 1L)) {
                    return;
                }
            } catch (RuntimeException ex) {
                throw new IllegalStateException("Failed to write session task draft sessionId=" + sessionId + " taskId=" + taskId, ex);
            }
        }
        throw new IllegalStateException("Concurrent merge conflict for session task draft sessionId=" + sessionId + " taskId=" + taskId);
    }

    /**
     * 严格读取某轮所属会话的某个任务草案：只有确认无草案才返回 {@code null}。
     *
     * @return {@code null} = 没有草案（run 快照不存在/无 sessionId、字段缺失或已过期）
     * @throws IllegalStateException Redis/RunStore 获取或读取失败、会话归属损坏、内容损坏或 JSON
     *                               字面量 null（调用方按<b>内部失败</b>处理，不得回落默认全选）
     */
    public Draft read(String runId, long taskId) {
        if (taskId <= 0L || StringUtils.isBlank(runId)) {
            return null;
        }
        StringRedisTemplate redis = redisForRead();
        String sessionId = sessionIdForRead(runId);
        if (sessionId == null) {
            return null;
        }
        Object raw;
        try {
            raw = redis.opsForHash().get(sessionKey(sessionId), Long.toString(taskId));
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Failed to read session task draft sessionId=" + sessionId + " taskId=" + taskId, ex);
        }
        if (raw == null) {
            return null;
        }
        return parse(String.valueOf(raw), taskId);
    }

    @NonNull
    private StringRedisTemplate redisForRead() {
        StringRedisTemplate redis;
        try {
            redis = this.redisProvider == null ? null : this.redisProvider.getIfAvailable();
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Failed to obtain StringRedisTemplate for session task draft read", ex);
        }
        if (redis == null) {
            throw new IllegalStateException("StringRedisTemplate is unavailable for session task draft read");
        }
        return redis;
    }

    /**
     * 读取路径的会话归属：Redis/RunStore 获取或快照读取失败必须带 cause 抛出，不得当作无草案；
     * 归属为 ATTRIBUTED 但 sessionId 空白同样属于不可确认状态，必须 WARN 并失败关闭。
     */
    private String sessionIdForRead(@NonNull String runId) {
        RunStore runs;
        try {
            runs = this.runStoreProvider == null ? null : this.runStoreProvider.getIfAvailable();
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Failed to obtain RunStore for session task draft read runId=" + runId, ex);
        }
        if (runs == null) {
            throw new IllegalStateException("RunStore is unavailable for session task draft read runId=" + runId);
        }
        RunStore.SnapshotOwner owner;
        try {
            owner = runs.snapshotOwner(runId);
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Failed to read run snapshot ownership for session task draft runId=" + runId, ex);
        }
        if (owner == null) {
            return null;
        }
        return switch (owner.state()) {
            case ATTRIBUTED -> {
                if (StringUtils.isBlank(owner.sessionId())) {
                    log.warn("run snapshot ownership attributed with blank sessionId; failing closed runId={}", runId);
                    throw new IllegalStateException(
                            "Run snapshot ownership is attributed but sessionId is blank runId=" + runId);
                }
                yield owner.sessionId();
            }
            case MISSING, ABSENT -> null;
            case UNREADABLE -> throw new IllegalStateException(
                    "Cannot resolve session ownership from run snapshot (read failed or invalid value) runId=" + runId,
                    owner.cause());
        };
    }

    /**
     * 读取旧原文后合并：未知字段忽略，已知字段按现有规则读取；基础设施读失败直接中止，不得按空草案覆盖。
     */
    private MergeResult mergeWithExisting(StringRedisTemplate redis, String key, String field, long taskId,
                                          List<String> defCodes) {
        Object raw;
        try {
            raw = redis.opsForHash().get(key, field);
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Failed to read session task draft; write aborted", ex);
        }
        Draft existing = raw == null ? null : parse(String.valueOf(raw), taskId);
        LinkedHashSet<String> mergedDefCodes = new LinkedHashSet<>();
        if (existing != null) {
            mergedDefCodes.addAll(existing.defCodes());
        }
        if (defCodes != null) {
            mergedDefCodes.addAll(defCodes);
        }
        if (mergedDefCodes.isEmpty()) {
            return null;
        }
        String expectedRaw = ObjectUtils.toString(raw, "");
        return new MergeResult(expectedRaw,
                new Draft(List.copyOf(mergedDefCodes), System.currentTimeMillis()));
    }

    private record MergeResult(String expectedRaw, Draft draft) {
    }

    /**
     * runId → 会话号（{@link RunStore#snapshotOwner(String)} 的轻量读口）。
     *
     * @return {@code null} = 快照不存在/没有可用 sessionId（无可归属，不建键）
     * @throws IllegalStateException 快照读失败或坏值（归属不可知，调用方按内部失败处理）
     */
    private String sessionIdOf(String runId) {
        if (StringUtils.isBlank(runId)) {
            return null;
        }
        RunStore runs;
        try {
            runs = this.runStoreProvider == null ? null : this.runStoreProvider.getIfAvailable();
        } catch (RuntimeException ex) {
            log.warn("RunStore unavailable, task draft skipped runId={}", runId, ex);
            return null;
        }
        if (runs == null) {
            return null;
        }
        RunStore.SnapshotOwner owner = runs.snapshotOwner(runId);
        if (owner == null) {
            return null;
        }
        return switch (owner.state()) {
            case ATTRIBUTED -> {
                if (StringUtils.isBlank(owner.sessionId())) {
                    log.warn("run snapshot ownership attributed with blank sessionId; task draft skipped runId={}",
                            runId);
                    throw new IllegalStateException(
                            "Run snapshot ownership is attributed but sessionId is blank runId=" + runId);
                }
                yield owner.sessionId();
            }
            case MISSING, ABSENT -> null;
            case UNREADABLE -> throw new IllegalStateException(
                    "Cannot resolve session ownership from run snapshot (read failed or invalid value) runId=" + runId,
                    owner.cause());
        };
    }

    private Draft parse(String raw, long taskId) {
        Draft draft;
        try {
            draft = DRAFT_READER.readValue(raw);
        } catch (Exception ex) {
            throw new IllegalStateException("Cannot parse session task draft content taskId=" + taskId, ex);
        }
        if (draft == null) {
            throw new IllegalStateException("Cannot parse session task draft content: null taskId=" + taskId);
        }
        return draft;
    }

    private String write(Object value) {
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize session task draft", ex);
        }
    }

    private StringRedisTemplate redis() {
        try {
            return this.redisProvider == null ? null : this.redisProvider.getIfAvailable();
        } catch (RuntimeException ex) {
            // 轻装配/单测没有 Redis 模板：草案缺席，不影响调用方既有路径
            log.warn("StringRedisTemplate unavailable, task draft skipped", ex);
            return null;
        }
    }

    /**
     * 某个任务的配置项候选。
     */
    public record Draft(@JsonProperty("defCodes") List<String> defCodes, @JsonProperty("atMs") long atMs) {

        public Draft {
            defCodes = List.copyOf(CollectionUtils.emptyIfNull(defCodes));
        }

    }

}
