package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiModelConfig;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.context.RedisContextStateStore;
import com.example.configmgr.ai.history.ConversationTranscriptConfig;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.memory.RedisChatMemoryRepository;
import com.example.configmgr.ai.observe.SettlementObservationStore;
import com.example.configmgr.ai.session.SessionPurgeGuard;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * R1：三处"无独立 TTL 用例"的内容 store 的写时 TTL 必须是内容口径 26h。
 *
 * <p>覆盖：{@link RedisContextStateStore#appendLedger}（Lua ARGV 的 ttl 毫秒）、
 * {@link ClientRequestRegistry#claim}（CLAIM_SCRIPT 的 ttl 毫秒）、
 * {@link SettlementObservationStore#claim}（OBSERVE_SCRIPT 的 ttl 秒 + {@code ensureTtl} 的 PEXPIRE）。
 */
class SessionContentTtlTest {

    private static final long CONTENT_TTL_MILLIS = Duration.ofHours(26).toMillis();

    private final AiProperties properties = new AiProperties();

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void bindIdentity() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
    }

    @AfterEach
    void releaseIdentity() {
        if (this.identity != null) {
            this.identity.close();
            this.identity = null;
        }
    }

    @Test
    void contextLedgerAppendPassesContentTtlToItsLuaScript() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any())).thenReturn(1L);
        RedisContextStateStore store = new RedisContextStateStore(redis, this.properties);

        store.appendLedger("s-1", Map.of("kind", "compact"));

        ArgumentCaptor<Object> ttl = ArgumentCaptor.forClass(Object.class);
        verify(redis).execute(any(RedisScript.class), anyList(), any(), any(), ttl.capture());
        assertThat(ttl.getValue()).as("ctx ledger 写时 TTL = 内容 26h")
                .isEqualTo(String.valueOf(CONTENT_TTL_MILLIS));
    }

    @Test
    void clientRequestClaimPassesContentTtlToItsLuaScript() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any(), any(), any()))
                .thenReturn("CLAIMED");
        ClientRequestRegistry registry = new ClientRequestRegistry(redis, this.properties);

        ClientRequestRegistry.Claim claim = registry.claim("s-1", "req-1", "run-1");

        assertThat(claim.state()).isEqualTo(ClientRequestRegistry.ClaimState.CLAIMED);
        ArgumentCaptor<Object> ttl = ArgumentCaptor.forClass(Object.class);
        verify(redis).execute(any(RedisScript.class), anyList(), any(), any(), ttl.capture(), any(), any());
        assertThat(ttl.getValue()).as("client-request 映射写时 TTL = 内容 26h")
                .isEqualTo(String.valueOf(CONTENT_TTL_MILLIS));
    }

    @Test
    @SuppressWarnings("unchecked")
    void clientRequestBindingParsesRunDoneAndMalformedValuesWithStrictTimestampFallback() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        org.springframework.data.redis.core.HashOperations<String, Object, Object> hash =
                mock(org.springframework.data.redis.core.HashOperations.class);
        when(redis.opsForHash()).thenReturn(hash);
        java.util.concurrent.atomic.AtomicReference<Object> raw = new java.util.concurrent.atomic.AtomicReference<>();
        when(hash.get(any(), any())).thenAnswer(invocation -> raw.get());
        ClientRequestRegistry registry = new ClientRequestRegistry(redis, this.properties);
        long now = System.currentTimeMillis();
        long retentionMs = ClientRequestRegistry.COMPLETED_RETENTION.toMillis();

        raw.set(null);
        assertThat(registry.boundRunId("s-1", "req-1")).isNull();
        raw.set("RUN:run-1");
        assertThat(registry.boundRunId("s-1", "req-1")).isEqualTo("run-1");
        raw.set("RUN:");
        assertThat(registry.boundRunId("s-1", "req-1")).isNull();
        raw.set("RUN:   ");
        assertThat(registry.boundRunId("s-1", "req-1")).isNull();
        raw.set("DONE:run-1:" + now);
        assertThat(registry.boundRunId("s-1", "req-1")).isEqualTo("run-1");
        raw.set("DONE:run:with:colons:" + now);
        assertThat(registry.boundRunId("s-1", "req-1")).isEqualTo("run:with:colons");
        raw.set("DONE:run-1:" + (now - retentionMs - 1_000L));
        assertThat(registry.boundRunId("s-1", "req-1")).as("expired DONE binding").isNull();
        raw.set("DONE:run-1:not-a-number");
        assertThat(registry.boundRunId("s-1", "req-1")).isNull();
        raw.set("DONE:run-1:9223372036854775808");
        assertThat(registry.boundRunId("s-1", "req-1")).isNull();
        raw.set("DONE:run-1");
        assertThat(registry.boundRunId("s-1", "req-1")).isNull();
        raw.set("DONE::" + now);
        assertThat(registry.boundRunId("s-1", "req-1")).isNull();
        raw.set("OTHER:run-1");
        assertThat(registry.boundRunId("s-1", "req-1")).isNull();
        raw.set("done:run-1:" + now);
        assertThat(registry.boundRunId("s-1", "req-1")).isNull();
    }

    @Test
    void settlementObservationClaimUsesContentTtlForScriptAndSelfHeal() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any())).thenReturn(1L);
        when(redis.expire(anyString(), any(Duration.class))).thenReturn(true);
        SettlementObservationStore store = new SettlementObservationStore(redis, this.properties);

        SettlementObservationStore.ClaimHandle handle = store.claim("run-1", "call-1");

        assertThat(handle.claimed()).isTrue();
        ArgumentCaptor<Object> ttlSeconds = ArgumentCaptor.forClass(Object.class);
        verify(redis).execute(any(RedisScript.class), anyList(), any(), any(), ttlSeconds.capture());
        assertThat(ttlSeconds.getValue()).as("observed 写时 TTL = 内容 26h（秒）")
                .isEqualTo(String.valueOf(Duration.ofHours(26).toSeconds()));
        verify(redis).expire(eq(store.observedKey("run-1")), eq(Duration.ofHours(26)));
    }

    /**
     * 装配：{@link AiModelConfig} 只把<b>口子</b>有效 TTL 交给 store，由 store 构造器派生一次内容 TTL。
     */
    @Test
    void modelConfigAssemblesMemoryRepositoryWithContentTtlDerivedOnce() {
        AiModelConfig config = new AiModelConfig();

        assertThat(memoryRepositoryTtl(config, this.properties))
                .as("默认口子 24h ⇒ 内容 26h")
                .isEqualTo(Duration.ofHours(26));
        assertThat(memoryRepositoryTtl(config, configuredGate(Duration.ofHours(6))))
                .as("口子 6h ⇒ 内容 8h（只加一次 2h）")
                .isEqualTo(Duration.ofHours(8));
        assertThat(memoryRepositoryTtl(config, configuredGate(Duration.ofHours(48))))
                .as("口子 48h 先压到 24h ⇒ 内容 26h")
                .isEqualTo(Duration.ofHours(26));
    }

    /**
     * 装配：{@link ConversationTranscriptConfig} 同样只传口子 TTL，store 构造器派生一次。
     */
    @Test
    void transcriptConfigAssemblesStoreWithContentTtlDerivedOnce() {
        ConversationTranscriptConfig config = new ConversationTranscriptConfig();

        assertThat(transcriptTtl(config, this.properties))
                .as("默认口子 24h ⇒ 内容 26h")
                .isEqualTo(Duration.ofHours(26));
        assertThat(transcriptTtl(config, configuredGate(Duration.ofHours(6))))
                .as("口子 6h ⇒ 内容 8h（只加一次 2h）")
                .isEqualTo(Duration.ofHours(8));
        assertThat(transcriptTtl(config, configuredGate(Duration.ofHours(48))))
                .as("口子 48h 先压到 24h ⇒ 内容 26h")
                .isEqualTo(Duration.ofHours(26));
    }

    private static Duration memoryRepositoryTtl(AiModelConfig config, AiProperties properties) {
        RedisChatMemoryRepository repository = (RedisChatMemoryRepository) config.chatMemoryRepository(
                mock(StringRedisTemplate.class), new MessageJsonCodec(), properties,
                mock(SessionPurgeGuard.class), mock(RunStore.class));
        return repository.getTtl();
    }

    private static Duration transcriptTtl(ConversationTranscriptConfig config, AiProperties properties) {
        ConversationTranscriptStore store = config.conversationTranscriptStore(
                mock(StringRedisTemplate.class), properties);
        return (Duration) ReflectionTestUtils.getField(store, "ttl");
    }

    private static AiProperties configuredGate(Duration gate) {
        AiProperties properties = new AiProperties();
        properties.setSessionTtl(gate);
        return properties;
    }
}
