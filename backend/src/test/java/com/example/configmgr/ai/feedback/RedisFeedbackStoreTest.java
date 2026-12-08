package com.example.configmgr.ai.feedback;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * R2：每会话反馈 HASH 的单键写/取消/精确删除。
 *
 * <p>只验 store 自身：键形含身份、value 只含 r/q/x、TTL 为内容 TTL（默认 26h / 6h 口子→8h）、
 * Redis 失败抛 503 语义的异常；不做列表/扫描（store 没有读取列表方法）。
 */
class RedisFeedbackStoreTest {

    private static final String SESSION = "1001";

    private static final long TENANT = 1L;

    private static final long USER = 101L;

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    private final AiProperties properties = new AiProperties();

    private final RedisFeedbackStore store = new RedisFeedbackStore(this.redis, this.properties);

    @Test
    void upsertWritesOnlyRqxAndRefreshesTheDefaultContentTtl() {
        when(this.redis.execute(any(RedisScript.class), anyList(), any(), any(), any())).thenReturn(1L);

        boolean saved = this.store.upsert(SESSION, "m-1", 1, "答非所问", null, TENANT, USER);

        assertThat(saved).isTrue();
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(this.redis).execute(any(RedisScript.class), anyList(), args.capture());
        assertThat(args.getValue()[0]).isEqualTo("m-1");
        assertThat(String.valueOf(args.getValue()[1]))
            .contains("\"r\":1", "\"q\":\"答非所问\"")
            .doesNotContain("\"x\"", "createdAt", "updatedAt", "createdBy");
        assertThat(args.getValue()[2]).isEqualTo(String.valueOf(Duration.ofHours(26).toMillis()));
    }

    @Test
    void upsertUsesEightHoursForASixHourGate() {
        this.properties.setSessionTtl(Duration.ofHours(6));
        when(this.redis.execute(any(RedisScript.class), anyList(), any(), any(), any())).thenReturn(1L);

        this.store.upsert(SESSION, "m-1", -1, null, null, TENANT, USER);

        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(this.redis).execute(any(RedisScript.class), anyList(), args.capture());
        assertThat(args.getValue()[2]).isEqualTo(String.valueOf(Duration.ofHours(8).toMillis()));
    }

    @Test
    void cancelReturnsWhetherTheFieldExisted() {
        when(this.redis.execute(any(RedisScript.class), anyList(), any(), any())).thenReturn(1L);

        boolean cancelled = this.store.cancel(SESSION, "m-1", TENANT, USER);

        assertThat(cancelled).isTrue();
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(this.redis).execute(any(RedisScript.class), anyList(), args.capture());
        assertThat(args.getValue()[0]).isEqualTo("m-1");
        assertThat(args.getValue()[1]).isEqualTo(String.valueOf(Duration.ofHours(26).toMillis()));
    }

    @Test
    void keyIsIdentityScopedAndSessionSpecific() {
        assertThat(RedisFeedbackStore.keyFor(SESSION, TENANT, USER)).isEqualTo("ai:fb:1:101:1001");
        assertThat(RedisFeedbackStore.keyFor(SESSION, 2L, 201L)).isEqualTo("ai:fb:2:201:1001");
    }

    @Test
    void deleteUsesTheExactSessionKey() {
        when(this.redis.delete("ai:fb:1:101:1001")).thenReturn(true);

        assertThat(this.store.deleteSession(SESSION, TENANT, USER)).isTrue();
    }

    @Test
    void ratingsByMessageReturnsOnlyStoredOneAndMinusOneWithoutRenewingTtl() {
        HashOperations<String, Object, Object> hash = hashOps();
        when(hash.entries("ai:fb:1:101:1001")).thenReturn(Map.of(
                "m-1", "{\"r\":1,\"q\":\"ok\"}",
                "m-2", "{\"r\":-1}",
                "m-3", "{\"r\":0}",
                "m-4", "{\"q\":\"no rating\"}"));

        assertThat(this.store.ratingsByMessage(SESSION, TENANT, USER))
            .containsExactlyInAnyOrderEntriesOf(Map.of("m-1", 1, "m-2", -1));
        org.mockito.Mockito.verify(this.redis, org.mockito.Mockito.never())
            .expire(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(Duration.class));
    }

    @Test
    void ratingsByMessageThrowsUnavailableWhenRedisFails() {
        HashOperations<String, Object, Object> hash = hashOps();
        when(hash.entries("ai:fb:1:101:1001")).thenThrow(new IllegalStateException("redis down"));

        assertThatThrownBy(() -> this.store.ratingsByMessage(SESSION, TENANT, USER))
            .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void ratingsByMessagePropagatesMalformedJsonForTheCallerToDegrade() {
        HashOperations<String, Object, Object> hash = hashOps();
        when(hash.entries("ai:fb:1:101:1001")).thenReturn(Map.of("m-1", "not-json"));

        assertThatThrownBy(() -> this.store.ratingsByMessage(SESSION, TENANT, USER))
            .isInstanceOf(IllegalStateException.class);
    }

    @SuppressWarnings("unchecked")
    private HashOperations<String, Object, Object> hashOps() {
        HashOperations<String, Object, Object> hash = mock(HashOperations.class);
        when(this.redis.opsForHash()).thenReturn(hash);
        return hash;
    }

    @Test
    void redisFailureIsNotReportedAsASuccessfulWrite() {
        when(this.redis.execute(any(RedisScript.class), anyList(), any(), any(), any()))
            .thenThrow(new IllegalStateException("redis down"));

        assertThatThrownBy(() -> this.store.upsert(SESSION, "m-1", 1, null, null, TENANT, USER))
            .isInstanceOf(AiStateUnavailableException.class);
    }
}
