package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * APPEND 脚本对 UI 快照的写入契约。
 *
 * <ul>
 * <li>{@code appendPreservesArraysAndNonPlaceholderBytes}：<b>真实 Redis Lua</b>（Java→Lua 边界的重编码
 * 就是缺陷本身），只在显式给出 {@code -Dai.test.redis.port} 的一次性隔离实例上执行，并明确拒绝 6379；
 * 未给端口时跳过 ⇒ 默认 CI 记为 <b>NOT_RUN</b>，不得算 PASS。</li>
 * <li>{@code appendFailsClosedForMissingOrUnexpectedPlaceholderOccurrences}：失败关闭发生在 Java 侧
 * 校验（XADD 之前），<b>不需要任何 Redis</b>，因此常驻执行（不得被端口门控吞掉）。</li>
 * </ul>
 */
class RedisFrameStoreAppendSnapshotLuaTest {

    private static final long PLACEHOLDER = 987_654_321_098_765_432L;

    private static final long CONFIGURED_VERSION = 7L;

    private static final int SHARED_SERVICE_PORT = 6379;

    private LettuceConnectionFactory connectionFactory;

    private StringRedisTemplate isolatedRedis;

    private RequestContextUtils.SafeCloseable identity;

    private String runId;

    @BeforeEach
    void bindIdentity() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.runId = "snapshot-lua-" + UUID.randomUUID();
    }

    @AfterEach
    void tearDown() {
        if (this.isolatedRedis != null) {
            RedisFrameStore keys = new RedisFrameStore(this.isolatedRedis, new AiProperties());
            this.isolatedRedis.delete(List.of(keys.seqKey(this.runId), keys.streamKey(this.runId),
                    keys.trimKey(this.runId),
                    RunStore.runScopedKey(RedisFrameStore.ACK_PREFIX, this.runId),
                    RunStore.runScopedKey(RunStore.FENCE_RUN_PREFIX, this.runId),
                    RunStore.runScopedKey(RunStore.RUN_STATE_PREFIX, this.runId),
                    RunStore.runScopedKey(RunStore.RUN_PREFIX, this.runId),
                    RunStore.runScopedKey(RunStore.UI_SNAPSHOT_PREFIX, this.runId),
                    RunStore.runScopedKey(RunStore.UI_SNAPSHOT_VERSION_PREFIX, this.runId)));
            this.isolatedRedis = null;
        }
        if (this.connectionFactory != null) {
            this.connectionFactory.stop();
            this.connectionFactory.destroy();
        }
        if (this.identity != null) {
            this.identity.close();
        }
    }

    /**
     * 真实 Lua 必须落在一次性隔离实例上：显式端口，且明确拒绝运行中的服务端口。
     *
     * <p>未给端口即跳过（默认 CI 记为 <b>NOT_RUN</b>，不得计 PASS）。
     */
    private StringRedisTemplate connectIsolatedRedis() {
        String port = System.getProperty("ai.test.redis.port");
        Assumptions.assumeTrue(port != null && !port.isBlank(),
                "真 Lua 用例需 -Dai.test.redis.port=<一次性隔离实例端口>；默认 CI 记为 NOT_RUN（不是 PASS）");
        int value = Integer.parseInt(port);
        assertThat(value).as("禁止对运行中的 6379 服务实例执行真实 Lua 用例").isNotEqualTo(SHARED_SERVICE_PORT);
        this.connectionFactory = new LettuceConnectionFactory("127.0.0.1", value);
        this.connectionFactory.afterPropertiesSet();
        this.connectionFactory.start();
        StringRedisTemplate template = new StringRedisTemplate(this.connectionFactory);
        template.afterPropertiesSet();
        return template;
    }

    @Test
    void appendPreservesArraysAndNonPlaceholderBytes() throws Exception {
        StringRedisTemplate redis = connectIsolatedRedis();
        this.isolatedRedis = redis;
        RedisFrameStore store = new RedisFrameStore(redis, new AiProperties());
        String json = snapshotJson("[]", "[]");

        FrameStore.AppendResult result = store.appendAndAllocateSeq(this.runId, frame("start"),
                payloadFactory(), new FrameStore.SnapshotCandidate(PLACEHOLDER, json, CONFIGURED_VERSION), -1L);

        assertThat(result.seq()).as("边界帧正常归档").isGreaterThan(0L);
        String written = snapshot(redis);
        assertThat(written).as("空集合必须仍是数组，而不是 Lua 重编码后的对象")
                .contains("\"parts\":[]").contains("\"pending\":[]");
        String expected = json.replace(String.valueOf(PLACEHOLDER), String.valueOf(result.seq()));
        assertThat(written).as("除占位号外必须逐字节保持原文").isEqualTo(expected);

        UiRunSnapshot parsed = AiJsonUtils.OBJECT_MAPPER.readValue(written, UiRunSnapshot.class);
        assertThat(parsed.parts()).isEmpty();
        assertThat(parsed.pending()).isEmpty();
        assertThat(parsed.coveredSeq()).isEqualTo(result.seq());
        assertThat(parsed.snapshotVersion()).isEqualTo(CONFIGURED_VERSION);
    }

    @Test
    void appendFailsClosedForMissingOrUnexpectedPlaceholderOccurrences() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        RedisFrameStore store = new RedisFrameStore(redis, new AiProperties());
        String missing = snapshotJson("[]", "[]").replace(String.valueOf(PLACEHOLDER), "0");

        FrameStore.AppendResult missingResult = store.appendAndAllocateSeq(this.runId, frame("start"),
                payloadFactory(), new FrameStore.SnapshotCandidate(PLACEHOLDER, missing, 1L), -1L);

        assertThat(missingResult.seq()).as("占位缺失必须失败关闭").isZero();

        String collision = snapshotJson(
                "[{\"kind\":\"text\",\"text\":\"正文夹带 " + PLACEHOLDER + " 的业务数字\",\"seq\":\""
                        + PLACEHOLDER + "\"}]", "[]");

        FrameStore.AppendResult collisionResult = store.appendAndAllocateSeq(this.runId, frame("start"),
                payloadFactory(), new FrameStore.SnapshotCandidate(PLACEHOLDER, collision, 2L), -1L);

        assertThat(collisionResult.seq()).as("正文额外携带占位必须失败关闭（不得静默改写业务文本）").isZero();
        verifyNoInteractions(redis);
    }

    private String snapshotJson(String partsJson, String pendingJson) {
        return "{\"runId\":\"" + this.runId + "\",\"sessionId\":\"session-1\",\"tenantId\":\"1\","
                + "\"userId\":\"101\",\"runEpoch\":\"1\",\"snapshotVersion\":\"" + CONFIGURED_VERSION + "\","
                + "\"coveredSeq\":\"" + PLACEHOLDER + "\",\"status\":\"RUNNING\","
                + "\"parts\":" + partsJson + ",\"pending\":" + pendingJson + ","
                + "\"terminal\":null,\"materializedAtMs\":\"1700000000000\"}";
    }

    private String snapshot(StringRedisTemplate redis) {
        return redis.opsForValue().get(RunStore.runScopedKey(RunStore.UI_SNAPSHOT_PREFIX, this.runId));
    }

    private static FrameStore.PayloadFactory payloadFactory() {
        return frame -> {
            try {
                return AiJsonUtils.OBJECT_MAPPER.writeValueAsBytes(frame);
            }
            catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
        };
    }

    private static Map<String, Object> frame(String type) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", type);
        frame.put("atMs", 1_000L);
        frame.put("seq", 0L);
        frame.put("sessionId", "session-1");
        return frame;
    }
}
