package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationFactStore.OwnerAccess;
import com.example.configmgr.ai.fact.ConversationFactStore.PurgeTarget;
import com.example.configmgr.ai.session.ConversationPurgeService;
import com.example.configmgr.ai.session.ConversationPurgeService.PurgeOutcome;
import com.example.configmgr.ai.session.RedisSessionClock;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code DELETE /api/ai/session/{sessionId}}：先用户 owner 校验，再走唯一 ConversationPurgeService。
 */
class AiSessionPurgeControllerTest {

    private static final String SID = "1001";

    private static final long TENANT = 1L;

    private static final long USER = 101L;

    private static final Instant EXPIRES = Instant.parse("2026-12-14T00:00:00Z");

    private static final Instant NOW = Instant.parse("2026-12-13T23:00:00Z");

    private final ConversationPurgeService service = mock(ConversationPurgeService.class);

    private final ConversationFactStore facts = mock(ConversationFactStore.class);

    private final RedisAvailability redisAvailability = mock(RedisAvailability.class);

    private final RedisSessionClock clock = mock(RedisSessionClock.class);

    private final AiSessionPurgeController controller =
            new AiSessionPurgeController(this.service, this.facts, this.redisAvailability, this.clock);

    @Test
    void ownedSessionRunsPurgeAndReturnsComplete() {
        available();
        when(this.facts.ownerAccess(SID, NOW)).thenReturn(OwnerAccess.OWNED);
        when(this.facts.purgeTargetForSystem(eq(SID), isNull())).thenReturn(found(TENANT, USER));
        when(this.service.purge(eq(SID), any(TenantUser.class), eq(7L), eq(EXPIRES), eq(true)))
                .thenReturn(PurgeOutcome.completed(3));

        ResponseEntity<Map<String, Object>> response = purgeAs(TENANT, USER);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsEntry("complete", true);
        assertThat(response.getBody()).containsEntry("deletedKeys", 3);
        assertThat(response.getBody()).containsEntry("inProgress", false);
        assertThat(response.getBody().get("clientCleanup").toString())
                .contains("ai-mirror:1:101:" + SID);
    }

    @Test
    void missingSessionIsIdempotentOkWithoutPurge() {
        available();
        when(this.facts.ownerAccess(SID, NOW)).thenReturn(OwnerAccess.NOT_FOUND);

        ResponseEntity<Map<String, Object>> response = purgeAs(TENANT, USER);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsEntry("complete", true);
        assertThat(response.getBody()).containsEntry("found", false);
        verify(this.service, never()).purge(anyString(), any(TenantUser.class), anyLong(),
                any(Instant.class), anyBoolean());
    }

    @Test
    void targetOwnedByAnotherIdentityIsNotPurged() {
        available();
        when(this.facts.ownerAccess(SID, NOW)).thenReturn(OwnerAccess.OWNED);
        when(this.facts.purgeTargetForSystem(eq(SID), isNull())).thenReturn(found(2L, 202L));

        ResponseEntity<Map<String, Object>> response = purgeAs(TENANT, USER);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsEntry("complete", true);
        verify(this.service, never()).purge(anyString(), any(TenantUser.class), anyLong(),
                any(Instant.class), anyBoolean());
    }

    @Test
    void unknownTargetFailsClosedWith503() {
        available();
        when(this.facts.ownerAccess(SID, NOW)).thenReturn(OwnerAccess.EXPIRED);
        when(this.facts.purgeTargetForSystem(eq(SID), isNull())).thenReturn(PurgeTarget.unknown());

        ResponseEntity<Map<String, Object>> response = purgeAs(TENANT, USER);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test
    void retryOutcomeIs200ButNotComplete() {
        available();
        when(this.facts.ownerAccess(SID, NOW)).thenReturn(OwnerAccess.OWNED);
        when(this.facts.purgeTargetForSystem(eq(SID), isNull())).thenReturn(found(TENANT, USER));
        when(this.service.purge(eq(SID), any(TenantUser.class), eq(7L), eq(EXPIRES), eq(true)))
                .thenReturn(PurgeOutcome.retry("RUN", List.of(SID)));

        ResponseEntity<Map<String, Object>> response = purgeAs(TENANT, USER);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsEntry("complete", false);
        assertThat(response.getBody()).containsEntry("phase", "RUN");
    }

    @Test
    void invalidSessionIdIsBadRequestBeforeFactsRead() {
        available();

        ResponseEntity<Map<String, Object>> response = this.controller.purge("{}");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        verify(this.facts, never()).ownerAccess(anyString());
        verify(this.facts, never()).ownerAccess(anyString(), any(Instant.class));
    }

    @Test
    void missingIdentityIsBadRequest() {
        available();

        ResponseEntity<Map<String, Object>> response = this.controller.purge(SID);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        verify(this.facts, never()).ownerAccess(anyString());
        verify(this.facts, never()).ownerAccess(anyString(), any(Instant.class));
    }

    @Test
    void redisUnavailableIs503WithoutFactsRead() {
        when(this.redisAvailability.isAvailable()).thenReturn(false);

        ResponseEntity<Map<String, Object>> response = this.controller.purge(SID);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        verify(this.facts, never()).ownerAccess(anyString());
        verify(this.facts, never()).ownerAccess(anyString(), any(Instant.class));
    }

    @Test
    void ownerAccessUsesSharedRedisTimeSnapshot() {
        available();
        when(this.facts.ownerAccess(SID, NOW)).thenReturn(OwnerAccess.OWNED);
        when(this.facts.purgeTargetForSystem(eq(SID), isNull())).thenReturn(found(TENANT, USER));
        when(this.service.purge(anyString(), any(TenantUser.class), anyLong(), any(Instant.class),
                anyBoolean())).thenReturn(PurgeOutcome.completed(1));

        ResponseEntity<Map<String, Object>> response = purgeAs(TENANT, USER);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(this.facts).ownerAccess(SID, NOW);
        verify(this.facts, never()).ownerAccess(SID);
    }

    @Test
    void redisTimeSnapshotWinsWhenInstanceClockIsSkewed() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        HashOperations<String, Object, Object> hashes = mock(HashOperations.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        Map<Object, Object> meta = new LinkedHashMap<>();
        meta.put("tenantId", "1");
        meta.put("userId", "101");
        meta.put("schemaVersion", "1");
        meta.put("epoch", "7");
        meta.put("expiresAt", String.valueOf(Instant.parse("2027-01-01T00:00:00Z").toEpochMilli()));
        when(redis.opsForHash()).thenReturn(hashes);
        when(redis.opsForValue()).thenReturn(values);
        when(hashes.entries(ConversationFactStore.metaKey(SID))).thenReturn(meta);
        when(values.get(ConversationFactStore.guardKey(SID))).thenReturn(null);
        ConversationFactStore skewedStore = new ConversationFactStore(redis, new AiProperties(),
                Clock.fixed(Instant.parse("2030-01-01T00:00:00Z"), ZoneOffset.UTC));
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT, USER)) {
            assertThat(skewedStore.ownerAccess(SID)).isEqualTo(OwnerAccess.EXPIRED);
            assertThat(skewedStore.ownerAccess(SID, NOW)).isEqualTo(OwnerAccess.OWNED);
        }
        ConversationFactStore spyStore = spy(skewedStore);
        available();
        when(this.service.purge(anyString(), any(TenantUser.class), anyLong(), any(Instant.class),
                anyBoolean())).thenReturn(PurgeOutcome.completed(1));
        AiSessionPurgeController skewedController = new AiSessionPurgeController(this.service, spyStore,
                this.redisAvailability, this.clock);

        ResponseEntity<Map<String, Object>> response;
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT, USER)) {
            response = skewedController.purge(SID);
        }

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsEntry("complete", true);
        verify(spyStore).ownerAccess(SID, NOW);
        verify(spyStore, never()).ownerAccess(SID);
    }

    @Test
    void redisClockFailureIs503WithoutOwnerRead() {
        available();
        when(this.clock.now()).thenThrow(new AiStateUnavailableException("Redis TIME failed"));

        ResponseEntity<Map<String, Object>> response = purgeAs(TENANT, USER);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        verify(this.facts, never()).ownerAccess(anyString());
        verify(this.facts, never()).ownerAccess(anyString(), any(Instant.class));
        verify(this.service, never()).purge(anyString(), any(TenantUser.class), anyLong(),
                any(Instant.class), anyBoolean());
    }

    @Test
    void legacyHistoryDeletePathIsGoneAndNeverCallsPurge() throws Exception {
        available();
        MockMvc mvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(this.controller).build();

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT, USER)) {
            mvc.perform(delete("/api/ai/history/" + SID))
                    .andExpect(status().isNotFound());
        }

        verifyNoInteractions(this.service, this.facts);
    }

    private void available() {
        when(this.clock.now()).thenReturn(NOW);
        when(this.redisAvailability.isAvailable()).thenReturn(true);
        when(this.redisAvailability.reason()).thenReturn("redis down");
        when(this.redisAvailability.describeForResponse()).thenReturn(Map.of("available", false));
    }

    private ResponseEntity<Map<String, Object>> purgeAs(long tenantId, long userId) {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(tenantId, userId)) {
            return this.controller.purge(SID);
        }
    }

    private static PurgeTarget found(long tenantId, long userId) {
        return PurgeTarget.found(tenantId, userId, 7L, EXPIRES, true);
    }
}
