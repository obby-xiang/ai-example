package com.example.configmgr.ai.fact;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.run.RedisConversationEventStore;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConversationFactStorePurgeTest {

    private static final String CID = "s-b4-facts";

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    @SuppressWarnings("unchecked")
    private final HashOperations<String, Object, Object> hashes = mock(HashOperations.class);

    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);

    @SuppressWarnings("unchecked")
    private final ZSetOperations<String, String> zsets = mock(ZSetOperations.class);

    @SuppressWarnings("unchecked")
    private final SetOperations<String, String> sets = mock(SetOperations.class);

    private ConversationFactStore store;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, TenantUser.SYSTEM_USER_ID);
        this.store = new ConversationFactStore(this.redis, new AiProperties(),
                Clock.fixed(Instant.parse("2026-12-14T01:00:00Z"), ZoneOffset.UTC));
        when(this.redis.opsForHash()).thenReturn(this.hashes);
        when(this.redis.opsForValue()).thenReturn(this.values);
        when(this.redis.opsForZSet()).thenReturn(this.zsets);
        when(this.redis.opsForSet()).thenReturn(this.sets);
        when(this.sets.members(anyString())).thenReturn(Set.of());
        when(this.redis.delete(anyString())).thenReturn(false);
        when(this.redis.countExistingKeys(anyCollection())).thenReturn(0L);
        when(this.zsets.range(anyString(), anyLong(), anyLong())).thenReturn(Set.of());
        doReturn(List.of(0L, "0")).when(this.redis).execute(any(), any(), any(Object[].class));
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void samePurgingGuardAfterMetaGoneIsCompletedZero() {
        when(this.hashes.entries(ConversationFactStore.metaKey(CID))).thenReturn(Map.of());
        when(this.values.get(ConversationFactStore.guardKey(CID))).thenReturn("PURGING:7:1");

        PurgeResult result = this.store.delete(CID, 7L);

        assertThat(result.completed()).isTrue();
        assertThat(result.deletedKeys()).isZero();
        assertThat(result.phase()).isNotEqualTo("ABSENT");
        verify(this.redis, never()).getConnectionFactory();
    }

    @Test
    void metaGoneUnderDifferentTenantCallerIsRejected() {
        when(this.hashes.entries(ConversationFactStore.metaKey(CID))).thenReturn(Map.of());
        when(this.values.get(ConversationFactStore.guardKey(CID))).thenReturn("PURGING:7:1");

        try (RequestContextUtils.SafeCloseable other =
                     RequestContextUtils.useContext(2L, TenantUser.SYSTEM_USER_ID)) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> this.store.delete(CID, 7L))
                    .isInstanceOf(FactAccessException.class);
        }
    }

    @Test
    void deleteOnlyRemovesFactsAndNeverTouchesGuardOrDue() {
        Map<Object, Object> meta = new LinkedHashMap<>();
        meta.put("tenantId", "1");
        meta.put("userId", "101");
        meta.put("epoch", "7");
        meta.put("expiresAt", "1765750000000");
        when(this.hashes.entries(ConversationFactStore.metaKey(CID))).thenReturn(meta);
        when(this.redis.delete(anyString())).thenReturn(false);

        PurgeResult result = this.store.delete(CID, 7L);

        assertThat(result.completed()).isTrue();
        verify(this.redis).delete(ConversationFactStore.pendingKey(CID));
        verify(this.redis).delete(ConversationFactStore.metaKey(CID));
        verify(this.redis, never()).getConnectionFactory();
        verify(this.sets, never()).members(anyString());
        verify(this.zsets, never()).remove(anyString(), any(Object[].class));
        assertThat(this.values.get(ConversationFactStore.guardKey(CID))).isNull();
    }

    @Test
    void damagedMetaReturnsNonCompletedAbsent() {
        Map<Object, Object> meta = meta();
        meta.remove("userId");
        when(this.hashes.entries(ConversationFactStore.metaKey(CID))).thenReturn(meta);

        PurgeResult result = this.store.delete(CID, 7L);

        assertThat(result.completed()).isFalse();
        assertThat(result.phase()).isEqualTo("ABSENT");
        verify(this.redis, never()).delete(anyString());
    }

    @Test
    void nullMetaEntriesFailsClosedAtMetaPhase() {
        when(this.hashes.entries(ConversationFactStore.metaKey(CID))).thenReturn(null);
        when(this.values.get(ConversationFactStore.guardKey(CID))).thenReturn("PURGING:7:1");

        PurgeResult result = this.store.delete(CID, 7L);

        assertThat(result.completed()).isFalse();
        assertThat(result.phase()).isEqualTo("meta");
        verify(this.values, never()).get(ConversationFactStore.guardKey(CID));
        verify(this.redis, never()).delete(anyString());
    }

    @Test
    void nullTurnRangeFailsClosedAtTurnPhase() {
        when(this.hashes.entries(ConversationFactStore.metaKey(CID))).thenReturn(meta());
        when(this.zsets.range(ConversationFactStore.turnsKey(CID), 0L, 63L)).thenReturn(null);

        PurgeResult result = this.store.delete(CID, 7L);

        assertThat(result.completed()).isFalse();
        assertThat(result.phase()).isEqualTo("turn");
    }

    @Test
    void nonzeroRunCountFailsClosedAtRunKeys() {
        when(this.hashes.entries(ConversationFactStore.metaKey(CID))).thenReturn(meta());
        doReturn(List.of(0L, "2")).when(this.redis).execute(any(), any(), any(Object[].class));

        PurgeResult result = this.store.delete(CID, 7L);

        assertThat(result.completed()).isFalse();
        assertThat(result.phase()).isEqualTo("runKeys");
        verify(this.redis, never()).delete(ConversationFactStore.metaKey(CID));
        verify(this.sets, never()).members(anyString());
    }

    @Test
    void missingRunCountFailsClosedAtRunKeys() {
        when(this.hashes.entries(ConversationFactStore.metaKey(CID))).thenReturn(meta());
        doReturn(List.of(-1L, "count-missing")).when(this.redis).execute(any(), any(), any(Object[].class));

        PurgeResult result = this.store.delete(CID, 7L);

        assertThat(result.completed()).isFalse();
        assertThat(result.phase()).isEqualTo("runKeys");
        verify(this.redis, never()).delete(ConversationFactStore.metaKey(CID));
    }

    @Test
    void metaActiveRunPointerWithZeroCountFailsClosedAtRunKeys() {
        Map<Object, Object> meta = meta();
        meta.put("activeRunId", CID + ".11111111-1111-1111-1111-111111111111");
        when(this.hashes.entries(ConversationFactStore.metaKey(CID))).thenReturn(meta);

        PurgeResult result = this.store.delete(CID, 7L);

        assertThat(result.completed()).isFalse();
        assertThat(result.phase()).isEqualTo("runKeys");
        verify(this.redis, never()).delete(ConversationFactStore.metaKey(CID));
    }

    @Test
    void factKeyDeleteFailureKeepsMetaForRetry() {
        when(this.hashes.entries(ConversationFactStore.metaKey(CID))).thenReturn(meta());
        when(this.redis.delete(ConversationFactStore.pendingKey(CID)))
                .thenThrow(new IllegalStateException("simulated fact key delete failure"));

        PurgeResult result = this.store.delete(CID, 7L);

        assertThat(result.completed()).isFalse();
        assertThat(result.phase()).isEqualTo("pending");
        verify(this.redis, never()).delete(ConversationFactStore.metaKey(CID));
    }

    @Test
    void purgeTargetReadsMetaIdentityWithoutTouchingTurns() {
        Map<Object, Object> meta = meta();
        when(this.hashes.entries(ConversationFactStore.metaKey(CID))).thenReturn(meta);

        ConversationFactStore.PurgeTarget target =
                this.store.purgeTargetForSystem(CID, Instant.EPOCH);

        assertThat(target.status()).isEqualTo(ConversationFactStore.PurgeTarget.Status.FOUND);
        assertThat(target.tenantId()).isEqualTo(1L);
        assertThat(target.userId()).isEqualTo(101L);
        assertThat(target.epoch()).isEqualTo(7L);
        assertThat(target.expiresAt()).isEqualTo(Instant.ofEpochMilli(1765750000000L));
        assertThat(target.metaPresent()).isTrue();
        verify(this.zsets, never()).range(anyString(), anyLong(), anyLong());
    }

    @Test
    void purgeTargetAbsentWhenMetaAndGuardAreGone() {
        when(this.hashes.entries(ConversationFactStore.metaKey(CID))).thenReturn(Map.of());

        ConversationFactStore.PurgeTarget target =
                this.store.purgeTargetForSystem(CID, Instant.EPOCH);

        assertThat(target.status()).isEqualTo(ConversationFactStore.PurgeTarget.Status.ABSENT);
    }

    @Test
    void purgeTargetUnknownWhenMetaReadIsNull() {
        when(this.hashes.entries(ConversationFactStore.metaKey(CID))).thenReturn(null);

        ConversationFactStore.PurgeTarget target =
                this.store.purgeTargetForSystem(CID, Instant.EPOCH);

        assertThat(target.status()).isEqualTo(ConversationFactStore.PurgeTarget.Status.UNKNOWN);
    }

    @Test
    void purgeTargetUsesMatchingGuardWhenMetaIsGone() {
        when(this.hashes.entries(ConversationFactStore.metaKey(CID))).thenReturn(Map.of());
        when(this.values.get(ConversationFactStore.guardKey(CID))).thenReturn("PURGING:7:1");
        Instant due = Instant.ofEpochMilli(1765750000000L);

        ConversationFactStore.PurgeTarget target = this.store.purgeTargetForSystem(CID, due);

        assertThat(target.status()).isEqualTo(ConversationFactStore.PurgeTarget.Status.FOUND);
        assertThat(target.tenantId()).isEqualTo(1L);
        assertThat(target.userId()).isEqualTo(TenantUser.SYSTEM_USER_ID);
        assertThat(target.epoch()).isEqualTo(7L);
        assertThat(target.expiresAt()).isEqualTo(due);
        assertThat(target.metaPresent()).isFalse();
    }

    @Test
    void purgeTargetUnknownWhenGuardIsCorrupt() {
        when(this.hashes.entries(ConversationFactStore.metaKey(CID))).thenReturn(Map.of());
        when(this.values.get(ConversationFactStore.guardKey(CID))).thenReturn("BROKEN:7:1");

        ConversationFactStore.PurgeTarget target =
                this.store.purgeTargetForSystem(CID, Instant.EPOCH);

        assertThat(target.status()).isEqualTo(ConversationFactStore.PurgeTarget.Status.UNKNOWN);
    }

    @Test
    void purgeTargetUnknownWhenMetaIsIncomplete() {
        Map<Object, Object> meta = meta();
        meta.remove("epoch");
        when(this.hashes.entries(ConversationFactStore.metaKey(CID))).thenReturn(meta);

        ConversationFactStore.PurgeTarget target =
                this.store.purgeTargetForSystem(CID, Instant.EPOCH);

        assertThat(target.status()).isEqualTo(ConversationFactStore.PurgeTarget.Status.UNKNOWN);
    }

    @Test
    void nullExistenceCountFailsClosedWithoutCompletion() {
        when(this.hashes.entries(ConversationFactStore.metaKey(CID))).thenReturn(meta());
        when(this.redis.countExistingKeys(anyCollection())).thenReturn(null);

        PurgeResult result = this.store.delete(CID, 7L);

        assertThat(result.completed()).isFalse();
        assertThat(result.phase()).isEqualTo("pending");
        assertThat(result.deletedKeys()).isZero();
    }

    @Test
    void nullDeleteResultFailsClosedWithoutCompletion() {
        when(this.hashes.entries(ConversationFactStore.metaKey(CID))).thenReturn(meta());
        when(this.redis.delete(anyString())).thenReturn(null);

        PurgeResult result = this.store.delete(CID, 7L);

        assertThat(result.completed()).isFalse();
        assertThat(result.phase()).isEqualTo("pending");
    }

    @Test
    void nullTurnBatchDeleteResultFailsClosedWithoutCompletion() {
        when(this.hashes.entries(ConversationFactStore.metaKey(CID))).thenReturn(meta());
        when(this.zsets.range(ConversationFactStore.turnsKey(CID), 0L, 63L))
                .thenReturn(Set.of("turn-1"), Set.of());
        when(this.redis.delete(anyCollection())).thenReturn(null);

        PurgeResult result = this.store.delete(CID, 7L);

        assertThat(result.completed()).isFalse();
        assertThat(result.phase()).isEqualTo("turn");
    }

    @Test
    void nullTurnIndexResultFailsClosedWithoutCompletion() {
        when(this.hashes.entries(ConversationFactStore.metaKey(CID))).thenReturn(meta());
        when(this.zsets.range(ConversationFactStore.turnsKey(CID), 0L, 63L))
                .thenReturn(Set.of("turn-1"), Set.of());
        when(this.redis.delete(anyCollection())).thenReturn(0L);
        when(this.zsets.remove(anyString(), any(Object[].class))).thenReturn(0L);
        doReturn(List.of(0L, "0")).doReturn(null)
                .when(this.redis).execute(any(), any(), any(Object[].class));

        PurgeResult result = this.store.delete(CID, 7L);

        assertThat(result.completed()).isFalse();
        assertThat(result.phase()).isEqualTo("turn");
    }

    private static Map<Object, Object> meta() {
        Map<Object, Object> meta = new LinkedHashMap<>();
        meta.put("tenantId", "1");
        meta.put("userId", "101");
        meta.put("epoch", "7");
        meta.put("expiresAt", "1765750000000");
        return meta;
    }
}
