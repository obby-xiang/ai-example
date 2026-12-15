package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 真实 Redis 上的压缩尝试计数脚本保真测试；仅连接隔离实例（禁 6379），
 * 未提供 {@code -Dai.test.redis.port} 时明确 NOT_RUN（跳过）。
 */
class RunStoreCompactionFidelityRealRedisTest {

    private static final String PORT_PROPERTY = "ai.test.redis.port";

    private static final String FORBIDDEN_PORT = "6379";

    private LettuceConnectionFactory factory;

    private StringRedisTemplate redis;

    private RequestContextUtils.SafeCloseable identity;

    private RunStore store;

    private String session;

    private String runId;

    private String runKey;

    private List<String> cleanupKeys;

    @BeforeEach
    void setUp() {
        String port = System.getProperty(PORT_PROPERTY);
        Assumptions.assumeTrue(port != null && !port.isBlank(),
                "NOT_RUN: 未提供 -D" + PORT_PROPERTY + "（隔离 Redis 端口）");
        assertThat(port.trim()).as("禁止连接共享 6379").isNotEqualTo(FORBIDDEN_PORT);
        RedisStandaloneConfiguration configuration = new RedisStandaloneConfiguration("127.0.0.1",
                Integer.parseInt(port.trim()));
        this.factory = new LettuceConnectionFactory(configuration);
        this.factory.afterPropertiesSet();
        this.factory.start();
        this.redis = new StringRedisTemplate(this.factory);
        this.redis.afterPropertiesSet();
        this.identity = RequestContextUtils.useContext(1L, 101L);
        LeaseService leases = mock(LeaseService.class);
        when(leases.heldEpoch(anyString())).thenReturn(1L);
        this.store = new RunStore(this.redis, new AiProperties(), leases);
        this.session = "s-compact-real-" + UUID.randomUUID();
        this.runId = TestRunIds.of(this.session, "compact-real");
        this.runKey = this.store.runKey(this.runId);
        this.cleanupKeys = new ArrayList<>(List.of(this.runKey, this.store.fenceKey(this.runId),
                ClaimCoordinator.claimKey(this.session)));
    }

    @AfterEach
    void tearDown() {
        if (this.redis != null && this.cleanupKeys != null && !this.cleanupKeys.isEmpty()) {
            this.redis.delete(this.cleanupKeys);
        }
        if (this.factory != null) {
            this.factory.destroy();
            this.factory = null;
        }
        if (this.identity != null) {
            this.identity.close();
            this.identity = null;
        }
    }

    @Test
    void autoCompactionConsumesExactlyOnceAndPreservesSnapshotJsonAndTtl() throws Exception {
        String before = seedRun();
        long ttlBefore = remainingTtlMillis();
        ClaimToken claim = new ClaimToken("claim-owner", 2L, Instant.now());

        assertThat(this.store.tryConsumeAutoCompactionAttempt(this.runId, claim)).isTrue();

        String expected = before.replace("\"autoCompactionAttempts\":0",
                "\"autoCompactionAttempts\":1");
        assertThat(expected).isNotEqualTo(before);
        String after = this.redis.opsForValue().get(this.runKey);
        assertThat(after).isEqualTo(expected);
        assertThat(after).contains("\"emptyArray\":[]")
                .contains("\"emptyObject\":{}")
                .contains("\"sentinel\":\"__FACT_EMPTY_PARTS_SENTINEL_4e2c9a__\"")
                .contains("\"overflowCompactionAttempts\":0");
        long ttlAfter = remainingTtlMillis();
        assertThat(ttlAfter).isPositive().isLessThanOrEqualTo(ttlBefore)
                .isGreaterThan(ttlBefore - 5_000L);

        assertThat(this.store.tryConsumeAutoCompactionAttempt(this.runId, claim)).isFalse();
        assertThat(this.redis.opsForValue().get(this.runKey)).isEqualTo(expected);
        assertThat(remainingTtlMillis()).isPositive();
    }

    @Test
    void overflowCompactionConsumesExactlyOnceAndPreservesSnapshotJsonAndTtl() throws Exception {
        String before = seedRun();
        long ttlBefore = remainingTtlMillis();
        ClaimToken claim = new ClaimToken("claim-owner", 2L, Instant.now());

        assertThat(this.store.tryConsumeOverflowCompactionAttempt(this.runId, claim)).isTrue();

        String expected = before.replace("\"overflowCompactionAttempts\":0",
                "\"overflowCompactionAttempts\":1");
        assertThat(expected).isNotEqualTo(before);
        String after = this.redis.opsForValue().get(this.runKey);
        assertThat(after).isEqualTo(expected);
        assertThat(after).contains("\"autoCompactionAttempts\":0")
                .contains("\"emptyArray\":[]")
                .contains("\"emptyObject\":{}");
        long ttlAfter = remainingTtlMillis();
        assertThat(ttlAfter).isPositive().isLessThanOrEqualTo(ttlBefore)
                .isGreaterThan(ttlBefore - 5_000L);

        assertThat(this.store.tryConsumeOverflowCompactionAttempt(this.runId, claim)).isFalse();
        assertThat(this.redis.opsForValue().get(this.runKey)).isEqualTo(expected);
        assertThat(remainingTtlMillis()).isPositive();
    }

    @Test
    void autoCompactionInsertsMissingCounterWithoutChangingOtherJsonAndTtl() throws Exception {
        String before = removeCounterField(snapshotJson(), "autoCompactionAttempts");
        assertThat(before).doesNotContain("\"autoCompactionAttempts\"")
                .contains("\"overflowCompactionAttempts\":0")
                .contains("\"emptyArray\":[]")
                .contains("\"emptyObject\":{}")
                .contains("\"sentinel\":\"__FACT_EMPTY_PARTS_SENTINEL_4e2c9a__\"");
        seedRawRun(before);
        long ttlBefore = remainingTtlMillis();
        ClaimToken claim = new ClaimToken("claim-owner", 2L, Instant.now());

        assertThat(this.store.tryConsumeAutoCompactionAttempt(this.runId, claim)).isTrue();

        String expected = before.substring(0, before.length() - 1) + ",\"autoCompactionAttempts\":1}";
        String after = this.redis.opsForValue().get(this.runKey);
        assertThat(after).isEqualTo(expected);
        assertThat(after).contains("\"overflowCompactionAttempts\":0")
                .contains("\"emptyArray\":[]")
                .contains("\"emptyObject\":{}")
                .contains("\"sentinel\":\"__FACT_EMPTY_PARTS_SENTINEL_4e2c9a__\"");
        long ttlAfter = remainingTtlMillis();
        assertThat(ttlAfter).isPositive().isLessThanOrEqualTo(ttlBefore)
                .isGreaterThan(ttlBefore - 5_000L);

        assertThat(this.store.tryConsumeAutoCompactionAttempt(this.runId, claim)).isFalse();
        assertThat(this.redis.opsForValue().get(this.runKey)).isEqualTo(expected);
        assertThat(remainingTtlMillis()).isPositive();
    }

    @Test
    void overflowCompactionInsertsMissingCounterWithoutChangingOtherJsonAndTtl() throws Exception {
        String before = removeCounterField(snapshotJson(), "overflowCompactionAttempts");
        assertThat(before).doesNotContain("\"overflowCompactionAttempts\"")
                .contains("\"autoCompactionAttempts\":0")
                .contains("\"emptyArray\":[]")
                .contains("\"emptyObject\":{}");
        seedRawRun(before);
        long ttlBefore = remainingTtlMillis();
        ClaimToken claim = new ClaimToken("claim-owner", 2L, Instant.now());

        assertThat(this.store.tryConsumeOverflowCompactionAttempt(this.runId, claim)).isTrue();

        String expected = before.substring(0, before.length() - 1) + ",\"overflowCompactionAttempts\":1}";
        String after = this.redis.opsForValue().get(this.runKey);
        assertThat(after).isEqualTo(expected);
        assertThat(after).contains("\"autoCompactionAttempts\":0")
                .contains("\"emptyArray\":[]")
                .contains("\"emptyObject\":{}");
        long ttlAfter = remainingTtlMillis();
        assertThat(ttlAfter).isPositive().isLessThanOrEqualTo(ttlBefore)
                .isGreaterThan(ttlBefore - 5_000L);

        assertThat(this.store.tryConsumeOverflowCompactionAttempt(this.runId, claim)).isFalse();
        assertThat(this.redis.opsForValue().get(this.runKey)).isEqualTo(expected);
        assertThat(remainingTtlMillis()).isPositive();
    }

    @Test
    void malformedSnapshotFailsClosedWithoutMutatingJson() {
        String malformed = "{\"autoCompactionAttempts\":0";
        this.redis.opsForValue().set(this.runKey, malformed, Duration.ofMinutes(10));
        this.redis.opsForValue().set(this.store.fenceKey(this.runId), "1");
        this.redis.opsForValue().set(ClaimCoordinator.claimKey(this.session), "2|claim-owner");
        ClaimToken claim = new ClaimToken("claim-owner", 2L, Instant.now());

        assertThat(this.store.tryConsumeAutoCompactionAttempt(this.runId, claim)).isFalse();

        assertThat(this.redis.opsForValue().get(this.runKey)).isEqualTo(malformed);
        assertThat(remainingTtlMillis()).isPositive();
    }

    private String seedRun() throws Exception {
        String json = snapshotJson();
        assertThat(json).contains("\"autoCompactionAttempts\":0")
                .contains("\"overflowCompactionAttempts\":0");
        return seedRawRun(json);
    }

    private String snapshotJson() throws Exception {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(this.runId);
        snapshot.setSessionId(this.session);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setStatus(RunSnapshot.RUNNING);
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("emptyArray", new ArrayList<>());
        context.put("emptyObject", new LinkedHashMap<>());
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("parts", new ArrayList<>());
        nested.put("protocol", "上下文 \"quoted\"\n");
        context.put("nested", nested);
        snapshot.setContext(context);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("reasoning", "推理 \"text\" 😀");
        metadata.put("emptyArray", new ArrayList<>());
        metadata.put("boolValue", true);
        metadata.put("intValue", 3);
        metadata.put("sentinel", "__FACT_EMPTY_PARTS_SENTINEL_4e2c9a__");
        snapshot.setAssistantMetadata(metadata);
        return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot);
    }

    private String seedRawRun(String json) {
        this.redis.opsForValue().set(this.runKey, json, Duration.ofMinutes(10));
        this.redis.opsForValue().set(this.store.fenceKey(this.runId), "1");
        this.redis.opsForValue().set(ClaimCoordinator.claimKey(this.session), "2|claim-owner");
        return json;
    }

    private static String removeCounterField(String json, String field) {
        String token = "\"" + field + "\":0,";
        assertThat(json).contains(token);
        return json.replace(token, "");
    }

    private long remainingTtlMillis() {
        Long ttl = this.redis.getExpire(this.runKey, TimeUnit.MILLISECONDS);
        return ttl == null ? -1L : ttl;
    }
}
