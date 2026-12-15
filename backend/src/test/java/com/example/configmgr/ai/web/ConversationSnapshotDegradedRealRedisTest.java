package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.ConversationEventCandidate;
import com.example.configmgr.ai.run.ConversationEventStore;
import com.example.configmgr.ai.run.ConversationSnapshotProjector;
import com.example.configmgr.ai.run.ConversationViewSnapshot;
import com.example.configmgr.ai.run.RedisConversationEventStore;
import com.example.configmgr.ai.run.RunIds;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.session.RedisSessionClock;
import com.example.configmgr.ai.session.SessionActivityService;
import com.example.configmgr.ai.session.SessionDueIndex;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import com.example.configmgr.job.service.JobWatchdog;
import com.example.configmgr.testutil.AiJsonMockMvc;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 真实 Redis 链：B1 缺失 turn → Canonical 投影 → 事件库物化 → Snapshot API。
 *
 * <p>GET 保持单物化 JSON 与既有同拍校验：不触发全量 B1 读取、不调用投影器、不追加事件、
 * 不改变 (version, coveredSeq)，并返回物化时点的 degraded。
 */
class ConversationSnapshotDegradedRealRedisTest {

    private static final String PORT_PROPERTY = "ai.test.redis.port";

    private static final String FORBIDDEN_PORT = "6379";

    private static final long TENANT = 1L;

    private static final long USER = 101L;

    private static final long RUN_EPOCH = 1L;

    private static final long CLAIM_FENCE = 11L;

    private static final Instant NOW = Instant.parse("2026-12-14T10:00:00Z");

    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    private LettuceConnectionFactory factory;

    private StringRedisTemplate redis;

    private RequestContextUtils.SafeCloseable identity;

    private ConversationFactStore facts;

    private RedisConversationEventStore events;

    private String cid;

    private String runId;

    private final List<String> cleanupKeys = new ArrayList<>();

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
        this.identity = RequestContextUtils.useContext(TENANT, USER);
        this.facts = new ConversationFactStore(this.redis, new AiProperties(), this.clock);
        this.events = new RedisConversationEventStore(this.redis, this.clock);
        this.cid = Long.toString(900_000_000_000_000_000L
                + Math.floorMod(UUID.randomUUID().getLeastSignificantBits(), 1_000_000_000L));
        this.runId = RunIds.newRunId(this.cid);
        this.facts.create(this.cid, NOW);
        trackConversation(this.cid);
        seedActiveRun(this.cid, this.runId, RUN_EPOCH, CLAIM_FENCE, "RUNNING");
        putMeta(this.cid, "eventSeq", "0");
        putMeta(this.cid, "runVersion", "1");
        putMeta(this.cid, "activeRunId", this.runId);
        putMeta(this.cid, "runStatus", "RUNNING");
    }

    @AfterEach
    void tearDown() {
        if (this.redis != null && !this.cleanupKeys.isEmpty()) {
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
    void materializedSnapshotPropagatesDegradedAndSurvivorsToApiBeforeAnyDelta() throws Exception {
        materializeSnapshotWithMissingTurn();

        ConversationViewSnapshot stored = this.events.snapshot(this.cid);
        assertThat(stored.degraded()).isTrue();
        assertThat(stored.messages()).extracting(ConversationViewSnapshot.ViewMessage::messageId)
                .contains("m-survive")
                .doesNotContain("m-gone");
        MvcResult response = this.mockMvc(this.events)
                .perform(get("/api/ai/conversations/" + this.cid + "/snapshot"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.degraded").value(true))
                .andReturn();
        ConversationViewSnapshot viaApi = AiJsonUtils.OBJECT_MAPPER.readValue(
                response.getResponse().getContentAsString(), ConversationViewSnapshot.class);
        assertThat(viaApi.messages()).extracting(ConversationViewSnapshot.ViewMessage::messageId)
                .contains("m-survive")
                .doesNotContain("m-gone");
    }

    @Test
    void completeFactsMaterializeNonDegradedThroughSameChain() throws Exception {
        materializeSnapshotWithMissingTurn(false);

        ConversationViewSnapshot stored = this.events.snapshot(this.cid);
        assertThat(stored.degraded()).isFalse();
        assertThat(stored.messages()).extracting(ConversationViewSnapshot.ViewMessage::messageId)
                .contains("m-gone", "m-survive");
    }

    @Test
    void snapshotGetUsesSingleMaterializedJsonWithoutFullB1ReadsNewEventsOrPositionChange() throws Exception {
        materializeSnapshotWithMissingTurn();
        long versionBefore = this.events.head(this.cid).version();
        long coveredBefore = this.events.head(this.cid).coveredSeq();
        Long streamBefore = this.redis.opsForStream().size(RedisConversationEventStore.eventsKey(this.cid));

        StringRedisTemplate redisSpy = spy(this.redis);
        ConversationFactStore factsSpy = spy(new ConversationFactStore(redisSpy, new AiProperties(), this.clock));
        RedisConversationEventStore eventsSpy = spy(this.events);
        ConversationSnapshotProjector projector = mock(ConversationSnapshotProjector.class);
        RedisSessionClock sessionClock = mock(RedisSessionClock.class);
        when(sessionClock.now()).thenReturn(NOW);
        when(sessionClock.nowMillis()).thenReturn(NOW.toEpochMilli());
        SessionDueIndex due = mock(SessionDueIndex.class);
        when(due.rescheduleForward(anyString(), any(Instant.class))).thenReturn(true);
        SessionActivityService activity = spy(new SessionActivityService(factsSpy, due, sessionClock));
        MockMvc mockMvc = this.mockMvc(this.controller(eventsSpy, factsSpy, projector, activity));

        MvcResult first = mockMvc.perform(get("/api/ai/conversations/" + this.cid + "/snapshot"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.degraded").value(true))
                .andExpect(jsonPath("$.version").value(versionBefore))
                .andExpect(jsonPath("$.coveredSeq").value(coveredBefore))
                .andReturn();
        MvcResult second = mockMvc.perform(get("/api/ai/conversations/" + this.cid + "/snapshot"))
                .andExpect(status().isOk())
                .andReturn();

        String firstBody = first.getResponse().getContentAsString();
        String secondBody = second.getResponse().getContentAsString();
        assertThat(secondBody).isEqualTo(firstBody);
        ConversationViewSnapshot viaApi = AiJsonUtils.OBJECT_MAPPER.readValue(firstBody,
                ConversationViewSnapshot.class);
        assertThat(viaApi.degraded()).isTrue();
        assertThat(viaApi.messages()).extracting(ConversationViewSnapshot.ViewMessage::messageId)
                .contains("m-survive")
                .doesNotContain("m-gone");

        verify(eventsSpy, times(2)).snapshot(this.cid);
        verify(factsSpy, never()).load(anyString());
        verify(factsSpy, never()).loadTail(anyString(), anyInt());
        verify(factsSpy, never()).loadTail(anyString(), anyInt(), any());
        verify(redisSpy, never()).executePipelined(any(RedisCallback.class));
        verifyNoInteractions(projector);
        verify(eventsSpy, never()).append(any());
        verify(eventsSpy, never()).head(anyString());
        verify(eventsSpy, never()).replay(anyString(), anyLong(), anyInt());
        verify(eventsSpy, never()).replay(anyString(), anyLong(), anyInt(), any(), any());
        verify(activity, times(2)).recordUserActivity(this.cid);
        verify(factsSpy, times(2)).ownerAccess(eq(this.cid), any(Instant.class));
        verify(factsSpy, times(2)).touchActivity(eq(this.cid), any(Instant.class), any(Instant.class));
        assertThat(this.events.head(this.cid).version()).isEqualTo(versionBefore);
        assertThat(this.events.head(this.cid).coveredSeq()).isEqualTo(coveredBefore);
        assertThat(this.redis.opsForStream().size(RedisConversationEventStore.eventsKey(this.cid)))
                .isEqualTo(streamBefore);
    }

    private void materializeSnapshotWithMissingTurn() {
        materializeSnapshotWithMissingTurn(true);
    }

    private void materializeSnapshotWithMissingTurn(boolean removeFirstTurn) {
        trackTurn("turn-0");
        trackTurn("turn-1");
        appendTurn("turn-0", "m-gone", "gone");
        appendTurn("turn-1", "m-survive", "survive");
        if (removeFirstTurn) {
            this.redis.delete(ConversationFactStore.turnKey(this.cid, "turn-0"));
        }
        ConversationSnapshotProjector projector = new ConversationSnapshotProjector(this.facts, this.events);
        ConversationViewSnapshot projected = projector.project(this.cid);
        assertThat(projected.degraded()).isEqualTo(removeFirstTurn);
        if (removeFirstTurn) {
            assertThat(projected.messages()).extracting(ConversationViewSnapshot.ViewMessage::messageId)
                    .contains("m-survive")
                    .doesNotContain("m-gone");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", "live");
        payload.put("role", "ASSISTANT");
        payload.put("partKind", "text");
        this.events.append(new ConversationEventCandidate(this.cid, this.runId, RUN_EPOCH, CLAIM_FENCE,
                "evt-degraded", projected.version(), "part_delta", payload, "delta",
                "m-live", "p-live", true, false, projected.coveredSeq(), projected));
    }

    private void appendTurn(String turnId, String messageId, String text) {
        long epoch = this.facts.currentEpoch(this.cid);
        TurnFact turn = new TurnFact(turnId, 0L, epoch, "req-" + turnId, NOW, "DONE",
                List.of(new MessageFact(messageId, 0L, "assistant", "FINAL",
                        List.of(new PartFact(messageId + ":text", 1, "text", text)), Map.of())));
        this.facts.append(this.cid, turn);
    }

    private MockMvc mockMvc(ConversationEventStore eventStore) {
        return mockMvc(this.controller(eventStore, mock(ConversationFactStore.class),
                mock(ConversationSnapshotProjector.class)));
    }

    private MockMvc mockMvc(AiController controller) {
        return AiJsonMockMvc.build(controller);
    }

    private AiController controller(ConversationEventStore eventStore, ConversationFactStore factStore,
                                    ConversationSnapshotProjector projector) {
        return controller(eventStore, factStore, projector, null);
    }

    @SuppressWarnings("unchecked")
    private AiController controller(ConversationEventStore eventStore, ConversationFactStore factStore,
                                    ConversationSnapshotProjector projector,
                                    SessionActivityService activityService) {
        RedisAvailability redisAvailability = mock(RedisAvailability.class);
        when(redisAvailability.isAvailable()).thenReturn(true);
        when(redisAvailability.describeForResponse()).thenReturn(Map.of());
        AiController built = new AiController(mock(AiAvailability.class), mock(ObjectProvider.class),
                mock(ChatMemory.class), mock(ChatMemoryRepository.class), mock(ConfirmGate.class),
                mock(RunStore.class), mock(RunRegistry.class), mock(CancellationRegistry.class),
                redisAvailability, mock(ThreadPoolTaskExecutor.class), new AiProperties(),
                mock(Environment.class), mock(JobWatchdog.class));
        ReflectionTestUtils.setField(built, "conversationEventStore", eventStore);
        ReflectionTestUtils.setField(built, "conversationFactStore", factStore);
        ReflectionTestUtils.setField(built, "conversationSnapshotProjector", projector);
        if (activityService != null) {
            ReflectionTestUtils.setField(built, "sessionActivityService", activityService);
        }
        return built;
    }

    private void seedActiveRun(String conversationId, String runId, long runEpoch, long claimFence,
                               String status) {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(runId);
        snapshot.setTurnId(runId);
        snapshot.setSessionId(conversationId);
        snapshot.setTenantId(TENANT);
        snapshot.setUserId(USER);
        snapshot.setStatus(status);
        snapshot.setRunEpoch(runEpoch);
        snapshot.setCreatedAtMs(NOW.toEpochMilli());
        snapshot.setUpdatedAtMs(NOW.toEpochMilli());
        try {
            this.redis.opsForValue().set(RedisConversationEventStore.runKey(conversationId, runId),
                    AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot), Duration.ofHours(1));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
        this.redis.opsForValue().set(RedisConversationEventStore.runStateKey(conversationId, runId),
                status, Duration.ofHours(1));
        this.redis.opsForValue().set(RedisConversationEventStore.leaseKey(conversationId, runId),
                runEpoch + "|owner-" + runId, Duration.ofSeconds(60));
        this.redis.opsForValue().set(RedisConversationEventStore.fenceKey(conversationId, runId),
                String.valueOf(runEpoch), Duration.ofHours(1));
        this.redis.opsForValue().set(ClaimCoordinator.claimKey(conversationId),
                claimFence + "|claim-owner", Duration.ofSeconds(60));
        indexRun(conversationId, runId);
        cleanupKeys.addAll(List.of(RedisConversationEventStore.runKey(conversationId, runId),
                RedisConversationEventStore.runStateKey(conversationId, runId),
                RedisConversationEventStore.leaseKey(conversationId, runId),
                RedisConversationEventStore.fenceKey(conversationId, runId),
                RedisConversationEventStore.ackKey(conversationId, runId),
                RedisConversationEventStore.terminalAttemptKey(conversationId, runId),
                RedisConversationEventStore.terminalReceiptKey(conversationId, runId)));
    }

    private void indexRun(String conversationId, String run) {
        String runsKey = ConversationFactStore.runsKey(conversationId);
        Boolean added = this.redis.opsForZSet().add(runsKey, run, NOW.toEpochMilli());
        if (added == null) {
            throw new IllegalStateException("run index add returned no result");
        }
        if (Boolean.TRUE.equals(added)) {
            Long count = this.redis.opsForValue().increment(ConversationFactStore.runCountKey(conversationId));
            if (count == null) {
                throw new IllegalStateException("run count increment returned no result");
            }
        }
        this.redis.expire(runsKey, Duration.ofHours(1));
    }

    private void trackConversation(String conversationId) {
        String base = ConversationFactStore.baseKey(conversationId);
        this.cleanupKeys.addAll(List.of(ConversationFactStore.metaKey(conversationId),
                ConversationFactStore.turnsKey(conversationId),
                ConversationFactStore.summaryKey(conversationId),
                ConversationFactStore.feedbackKey(conversationId),
                ConversationFactStore.pendingKey(conversationId),
                ConversationFactStore.artifactRefsKey(conversationId),
                ConversationFactStore.guardKey(conversationId),
                ConversationFactStore.throttleKey(conversationId),
                ClaimCoordinator.claimKey(conversationId),
                RedisConversationEventStore.eventsKey(conversationId),
                RedisConversationEventStore.snapshotKey(conversationId),
                RedisConversationEventStore.eventTrimKey(conversationId),
                ConversationFactStore.runsKey(conversationId),
                ConversationFactStore.runCountKey(conversationId),
                base + ":claim:fence"));
    }

    private void trackTurn(String turnId) {
        this.cleanupKeys.add(ConversationFactStore.turnKey(this.cid, turnId));
    }

    private void putMeta(String conversationId, String field, String value) {
        this.redis.opsForHash().put(ConversationFactStore.metaKey(conversationId), field, value);
    }
}
