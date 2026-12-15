package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.ProtocolJson;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.fact.ArtifactRef;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.ConversationPurgeGuard;
import com.example.configmgr.ai.fact.FactAccessException;
import com.example.configmgr.ai.fact.FeedbackFact;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.PendingCardFact;
import com.example.configmgr.ai.fact.PendingStatus;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.session.ConversationPurgeService;
import com.example.configmgr.ai.session.RedisSessionClock;
import com.example.configmgr.ai.session.SessionActivityService;
import com.example.configmgr.ai.session.SessionDueIndex;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.web.AiController;
import com.example.configmgr.testutil.AiJsonMockMvc;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class B6Batch2ARealRedisTest {

    private static final String PORT_PROPERTY = "ai.test.redis.port";

    private static final String CID = "1001";

    private static final String RUN = TestRunIds.of(CID, "b6-2a");

    private static final long TENANT = 1L;

    private static final long USER = 101L;

    private static final long RUN_EPOCH = 1L;

    private static final long CLAIM_FENCE = 11L;

    private static final String CLAIM_OWNER = "claim-owner";

    private static final String LEASE_OWNER = "owner";

    private static final Instant NOW = Instant.parse("2026-12-14T10:00:00Z");

    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    private LettuceConnectionFactory factory;

    private StringRedisTemplate redis;

    private RequestContextUtils.SafeCloseable identity;

    private ConversationFactStore facts;

    private RedisConversationEventStore events;

    private TerminalCommit terminalCommit;

    @BeforeEach
    void setUp() {
        String port = System.getProperty(PORT_PROPERTY);
        Assumptions.assumeTrue(port != null && !port.isBlank(),
                "NOT_RUN: 未提供 -D" + PORT_PROPERTY + "（隔离 Redis 端口）");
        assertThat(port.trim()).isNotEqualTo("6379");
        RedisStandaloneConfiguration configuration = new RedisStandaloneConfiguration("127.0.0.1", Integer.parseInt(port.trim()));
        this.factory = new LettuceConnectionFactory(configuration);
        this.factory.afterPropertiesSet();
        this.factory.start();
        this.redis = new StringRedisTemplate(this.factory);
        this.redis.afterPropertiesSet();
        this.identity = RequestContextUtils.useContext(TENANT, USER);
        this.facts = new ConversationFactStore(this.redis, new AiProperties(), this.clock);
        this.events = new RedisConversationEventStore(this.redis, this.clock);
        this.terminalCommit = new TerminalCommit(this.redis, this.clock);
        this.facts.create(CID, NOW);
        seedKernel();
        this.events.append(new ConversationEventCandidate(CID, RUN, RUN_EPOCH, CLAIM_FENCE, "evt-1", 1L,
                "part_delta", Map.of("content", "hello", "role", "ASSISTANT", "partKind", "text"),
                "delta", "m1", "p1", true, false, 0L,
                new ConversationViewSnapshot(CID, 1L, 0L, RUN, "RUNNING", List.of(), List.of(), false)));
    }

    @AfterEach
    void tearDown() {
        if (this.redis != null) {
            this.redis.delete(List.of(ConversationFactStore.metaKey(CID),
                    ConversationFactStore.turnsKey(CID), ConversationFactStore.turnKey(CID, RUN),
                    ConversationFactStore.pendingKey(CID), ConversationFactStore.summaryKey(CID),
                    ConversationFactStore.feedbackKey(CID), ConversationFactStore.artifactRefsKey(CID),
                    ConversationFactStore.guardKey(CID), ConversationFactStore.throttleKey(CID),
                    ClaimCoordinator.claimKey(CID), ClaimCoordinator.claimFenceKey(CID),
                    RedisConversationEventStore.eventsKey(CID), RedisConversationEventStore.snapshotKey(CID),
                    RedisConversationEventStore.eventTrimKey(CID),
                    RedisConversationEventStore.runKey(CID, RUN), RedisConversationEventStore.runStateKey(CID, RUN),
                    RedisConversationEventStore.leaseKey(CID, RUN), RedisConversationEventStore.fenceKey(CID, RUN),
                    RedisConversationEventStore.ackKey(CID, RUN),
                    RedisConversationEventStore.terminalAttemptKey(CID, RUN),
                    RedisConversationEventStore.terminalReceiptKey(CID, RUN),
                    ConversationFactStore.runsKey(CID),
                    ConversationFactStore.runCountKey(CID)));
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
    void controllerSnapshotEventsFeedbackReadOnlyAndFinalizing503() {
        SessionActivityService activity = mock(SessionActivityService.class);
        AiController controller = controller(activity);
        ResponseEntity<?> snapshot = controller.conversationSnapshot(CID);
        assertThat(snapshot.getStatusCode().value()).isEqualTo(200);
        assertThat(snapshot.getBody()).isInstanceOf(ConversationViewSnapshot.class);
        verify(activity).recordUserActivity(CID);

        clearInvocations(activity);
        ResponseEntity<?> page = controller.conversationEvents(CID, 0L, 10, null, null);
        assertThat(page.getStatusCode().value()).isEqualTo(200);
        assertThat(page.getHeaders().getFirst("X-High-Seq"))
                .isEqualTo(Long.toString(((ReplayPage) page.getBody()).highSeq()));
        assertThat(((ReplayPage) page.getBody()).events()).hasSize(1);
        verify(activity, never()).recordUserActivity(anyString());

        this.facts.putFeedback(CID, new FeedbackFact("fb-1", "m1", 1, "OK", NOW),
                this.facts.currentEpoch(CID));
        ResponseEntity<?> feedback = controller.conversationFeedback(CID);
        assertThat(feedback.getStatusCode().value()).isEqualTo(200);
        assertThat(feedback.getBody()).isEqualTo(Map.of("m1", 1));
        verify(activity).recordUserActivity(CID);

        clearInvocations(activity);
        this.terminalCommit.beginFinalizing(CID, RUN, RUN_EPOCH, CLAIM_FENCE, CLAIM_OWNER, LEASE_OWNER,
                "terminal-1", "DONE", 1L);
        ResponseEntity<?> finalizingSnapshot = controller.conversationSnapshot(CID);
        assertThat(finalizingSnapshot.getStatusCode().value()).isEqualTo(503);
        assertThat(finalizingSnapshot.getHeaders().getFirst("Retry-After")).isEqualTo("1");
        ResponseEntity<?> finalizingEvents = controller.conversationEvents(CID, 0L, 10, null, null);
        assertThat(finalizingEvents.getStatusCode().value()).isEqualTo(503);
        assertThat(finalizingEvents.getHeaders().getFirst("X-High-Seq")).isNull();
        assertThat(finalizingEvents.getHeaders().getFirst("Retry-After")).isEqualTo("1");
        verify(activity, never()).recordUserActivity(anyString());
    }

    @Test
    void userActivityRenewsSnapshotAndTrimButNotStream() {
        TurnFact turn = new TurnFact("turn-touch", 0L, this.facts.currentEpoch(CID), "req-touch", NOW, "DONE",
                List.of());
        this.facts.append(CID, turn);
        String snapshotKey = RedisConversationEventStore.snapshotKey(CID);
        String trimKey = RedisConversationEventStore.eventTrimKey(CID);
        String streamKey = RedisConversationEventStore.eventsKey(CID);
        this.redis.opsForHash().put(ConversationFactStore.metaKey(CID), "expiresAt",
                String.valueOf(NOW.plusSeconds(100).toEpochMilli()));
        this.redis.expire(snapshotKey, Duration.ofSeconds(1));
        this.redis.expire(trimKey, Duration.ofSeconds(1));
        this.redis.expire(streamKey, Duration.ofSeconds(1));
        Long beforeSnapshot = this.redis.getExpire(snapshotKey);
        Long beforeTrim = this.redis.getExpire(trimKey);
        Long beforeStream = this.redis.getExpire(streamKey);
        assertThat(beforeSnapshot).isNotNull().isPositive();
        ConversationFactStore.TouchResult result = this.facts.touchActivity(CID, NOW, NOW);
        assertThat(result.outcome()).isEqualTo(ConversationFactStore.TouchOutcome.RENEWED);
        Long afterSnapshot = this.redis.getExpire(snapshotKey);
        Long afterTrim = this.redis.getExpire(trimKey);
        Long afterStream = this.redis.getExpire(streamKey);
        assertThat(afterSnapshot).isGreaterThan(beforeSnapshot + 60);
        assertThat(afterTrim).isGreaterThan(beforeTrim + 60);
        assertThat(afterStream).isLessThanOrEqualTo(beforeStream + 1);
    }

    @Test
    void emptyTurnsActivityRenewsMetaWithoutCreatingTurnIndex() {
        String turnsKey = ConversationFactStore.turnsKey(CID);
        assertThat(this.redis.hasKey(turnsKey)).isFalse();
        Instant currentExpiry = NOW.plusSeconds(100);
        Instant activityAt = NOW.plusSeconds(10);
        Instant expectedExpiry = activityAt.plus(Duration.ofHours(24));
        this.redis.opsForHash().put(ConversationFactStore.metaKey(CID), "expiresAt",
                String.valueOf(currentExpiry.toEpochMilli()));
        this.redis.expire(ConversationFactStore.metaKey(CID), Duration.ofSeconds(100));
        Long beforeMeta = this.redis.getExpire(ConversationFactStore.metaKey(CID));

        ConversationFactStore.TouchResult result = this.facts.touchActivity(CID, activityAt, activityAt);

        assertThat(result.outcome()).isEqualTo(ConversationFactStore.TouchOutcome.RENEWED);
        assertThat(result.expiresAt()).isEqualTo(expectedExpiry);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(CID), "expiresAt"))
                .isEqualTo(String.valueOf(expectedExpiry.toEpochMilli()));
        assertThat(this.redis.getExpire(ConversationFactStore.metaKey(CID)))
                .isGreaterThan(beforeMeta + 60L);
        assertThat(this.redis.hasKey(turnsKey)).isFalse();
        assertThat(this.facts.releaseActivityThrottle(CID, result.throttleToken())).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void nonEmptyActivityBatchRejectsMissingTurnIndex() {
        TurnFact turn = new TurnFact("turn-missing-index", 0L, this.facts.currentEpoch(CID),
                "req-missing-index", NOW, "DONE", List.of());
        this.facts.append(CID, turn);
        this.redis.delete(ConversationFactStore.turnsKey(CID));
        RedisScript<List> script = (RedisScript<List>) ReflectionTestUtils.getField(
                ConversationFactStore.class, "ACTIVITY_TOUCH_SCRIPT");
        List<String> keys = List.of(ConversationFactStore.metaKey(CID), ConversationFactStore.turnsKey(CID),
                ConversationFactStore.guardKey(CID), ConversationFactStore.turnKey(CID, turn.turnId()),
                ConversationFactStore.summaryKey(CID), ConversationFactStore.feedbackKey(CID),
                ConversationFactStore.pendingKey(CID), ConversationFactStore.artifactRefsKey(CID),
                RedisConversationEventStore.snapshotKey(CID), RedisConversationEventStore.eventTrimKey(CID));

        List<?> raw = this.redis.execute(script, keys, String.valueOf(NOW.toEpochMilli()),
                String.valueOf(NOW.toEpochMilli()), String.valueOf(Duration.ofHours(24).toMillis()),
                String.valueOf(Duration.ofMinutes(5).toMillis()), String.valueOf(Duration.ofMinutes(30).toMillis()),
                "1");

        assertThat(raw).isNotNull();
        assertThat(raw.getFirst())
                .as("turn 索引丢失导致 ZCARD 与 turnCount 不一致，原子续期应失败关闭并返回 -8")
                .isEqualTo(-8L);
    }

    @Test
    void nonEmptyActivityBatchRejectsMissingIndexedTurn() {
        TurnFact turn = new TurnFact("turn-missing-fact", 0L, this.facts.currentEpoch(CID),
                "req-missing-fact", NOW, "DONE", List.of());
        this.facts.append(CID, turn);
        this.redis.delete(ConversationFactStore.turnKey(CID, turn.turnId()));

        assertThatThrownBy(() -> this.facts.touchActivity(CID, NOW, NOW))
                .isInstanceOf(com.example.configmgr.common.AiStateUnavailableException.class)
                .hasMessageContaining("code=-4");
    }

    @Test
    void factPurgeDeletesNewKeysWithoutHighWaterRevival() {
        this.redis.opsForValue().set(RedisConversationEventStore.terminalAttemptKey(CID, RUN), "x", Duration.ofMinutes(1));
        this.redis.opsForValue().set(RedisConversationEventStore.terminalReceiptKey(CID, RUN), "x", Duration.ofMinutes(1));
        this.redis.opsForHash().put(RedisConversationEventStore.ackKey(CID, RUN), "evt-1", "1|fp|1|1");
        new RunStore(this.redis, new AiProperties()).deleteRun(RUN, TENANT, USER);
        this.redis.opsForHash().delete(ConversationFactStore.metaKey(CID), "activeRunId", "terminalAttempt");
        long epoch = this.facts.currentEpoch(CID);
        try (RequestContextUtils.SafeCloseable system = RequestContextUtils.useContext(TENANT, TenantUser.SYSTEM_USER_ID)) {
            boolean completed = this.facts.delete(CID, epoch).completed();
            assertThat(completed).isTrue();
        }
        assertThat(this.redis.hasKey(RedisConversationEventStore.eventsKey(CID))).isFalse();
        assertThat(this.redis.hasKey(RedisConversationEventStore.snapshotKey(CID))).isFalse();
        assertThat(this.redis.hasKey(RedisConversationEventStore.eventTrimKey(CID))).isFalse();
        assertThatThrownBy(() -> this.events.head(CID)).isInstanceOf(FactAccessException.class);
    }

    @Test
    void purgeServiceDeletesRuntimeAndPerRunKernelKeys() {
        StringRedisTemplate real = this.redis;
        RunStore runs = spy(new RunStore(real, new AiProperties()));
        doAnswer(invocation -> null).when(runs).alignRunDiscoveryTtlToGuard(CID);
        when(runs.readRunIndexPage(CID, "close-active-runs", null, 100))
                .thenReturn(new RunStore.SessionRunPage(0L, true, List.of()));
        ConversationPurgeGuard guard = mock(ConversationPurgeGuard.class);
        when(guard.acquire(anyString(), anyLong(), anyLong(), any(Duration.class)))
                .thenReturn(new ConversationPurgeGuard.AcquireResult(1,
                        new ConversationPurgeGuard.GuardState("PURGING", 1L, 1L)));
        when(guard.finish(anyString(), anyLong(), anyLong())).thenReturn(true);
        SessionDueIndex due = mock(SessionDueIndex.class);
        when(due.remove(CID)).thenReturn(true);
        RedisSessionClock clock = mock(RedisSessionClock.class);
        when(clock.now()).thenReturn(NOW.plusSeconds(10));
        when(clock.nowMillis()).thenReturn(NOW.plusSeconds(10).toEpochMilli());
        ConversationPurgeService service = new ConversationPurgeService(real, this.facts, guard, runs,
                mock(RecoveryCoordinator.class), due, clock);
        this.redis.opsForValue().set(RedisConversationEventStore.terminalAttemptKey(CID, RUN), "x", Duration.ofMinutes(1));
        this.redis.opsForValue().set(RedisConversationEventStore.terminalReceiptKey(CID, RUN), "x", Duration.ofMinutes(1));
        this.redis.opsForHash().put(RedisConversationEventStore.ackKey(CID, RUN), "evt-1", "1|fp|1|1");
        this.redis.opsForHash().delete(ConversationFactStore.metaKey(CID), "activeRunId", "terminalAttempt");
        this.redis.opsForZSet().remove(SessionDueIndex.DUE_KEY, CID);
        long epoch = 1L;
        ConversationPurgeService.PurgeOutcome outcome = service.purge(CID, new TenantUser(TENANT, USER), epoch,
                NOW.minusSeconds(1), true);
        assertThat(outcome.status()).as(outcome.toString())
                .isEqualTo(ConversationPurgeService.PurgeOutcome.Status.COMPLETED);
        assertThat(this.redis.hasKey(RedisConversationEventStore.eventsKey(CID))).isFalse();
        assertThat(this.redis.hasKey(RedisConversationEventStore.snapshotKey(CID))).isFalse();
        assertThat(this.redis.hasKey(RedisConversationEventStore.eventTrimKey(CID))).isFalse();
        assertThat(this.redis.hasKey(RedisConversationEventStore.ackKey(CID, RUN))).isFalse();
        assertThat(this.redis.hasKey(RedisConversationEventStore.terminalAttemptKey(CID, RUN))).isFalse();
        assertThat(this.redis.hasKey(RedisConversationEventStore.terminalReceiptKey(CID, RUN))).isFalse();
    }

    @Test
    void terminalKernelCommitsThroughNewTerminalCommit() throws Exception {
        ClaimToken claim = new ClaimToken("claim-owner", CLAIM_FENCE, NOW.plusSeconds(60));
        RunSnapshot run = new RunSnapshot();
        run.setRunId(RUN);
        run.setTurnId(RUN);
        run.setSessionId(CID);
        run.setTenantId(TENANT);
        run.setUserId(USER);
        run.setStatus(RunSnapshot.RUNNING);
        run.setRunEpoch(RUN_EPOCH);
        run.setCreatedAtMs(NOW.toEpochMilli());
        ConversationSnapshotProjector projector = new ConversationSnapshotProjector(this.facts, this.events);
        ConversationTerminalKernel kernel = new ConversationTerminalKernel(this.terminalCommit, this.facts,
                this.events, projector, new RecoveryViewMapper());
        TurnFact finalTurn = new TurnFact("turn-" + UUID.randomUUID(), 0L, this.facts.currentEpoch(CID),
                "req-final", NOW, "FINAL", List.of());
        ConversationTerminalKernel.Result result = kernel.tryCommit(run, claim, RunSnapshot.DONE, finalTurn,
                LEASE_OWNER);
        assertThat(result.attempted()).isTrue();
        assertThat(result.committed()).isTrue();
        ConversationViewSnapshot terminal = this.events.snapshot(CID);
        assertThat(terminal.activeRunId()).isNull();
        assertThat(terminal.runStatus()).isEqualTo("IDLE");
        assertThat(terminal.coveredSeq()).isEqualTo(2L);
    }

    @Test
    void terminalKernelUnreadableIsUnavailableWithoutOldChainSideEffects() {
        this.redis.delete(RedisConversationEventStore.snapshotKey(CID));
        RunSnapshot run = runSnapshot();
        ClaimToken claim = new ClaimToken("claim-owner", CLAIM_FENCE, NOW.plusSeconds(60));
        ConversationTerminalKernel kernel = kernel();
        ConversationTerminalKernel.Result result = kernel.tryCommit(run, claim, RunSnapshot.DONE,
                new TurnFact("turn-unreadable", 0L, 1L, "req", NOW, "FINAL", List.of()), LEASE_OWNER);
        assertThat(result.attempted()).isTrue();
        assertThat(result.committed()).isFalse();
        assertThat(result.reason()).isEqualTo("UNAVAILABLE");
        assertThat(this.redis.opsForValue().get(RedisConversationEventStore.runStateKey(CID, RUN)))
                .isEqualTo("RUNNING");
        assertThat(this.redis.hasKey(RedisConversationEventStore.terminalAttemptKey(CID, RUN))).isFalse();
    }

    @Test
    void terminalKernelFailurePreservesFinalizingAndRetryProducesNoSecondTerminal() {
        RunSnapshot run = runSnapshot();
        ClaimToken claim = new ClaimToken("claim-owner", CLAIM_FENCE, NOW.plusSeconds(60));
        ConversationTerminalKernel kernel = kernel();
        TurnFact badTurn = new TurnFact("turn-bad", 0L, 1L, "req-bad", NOW, "DONE",
                List.of(new com.example.configmgr.ai.fact.MessageFact("m-bad", 0L, "assistant", "FINAL",
                        List.of(new com.example.configmgr.ai.fact.PartFact("call-bad", 1, "tool_call",
                                "list\u0000{}")))));
        ConversationTerminalKernel.Result failed = kernel.tryCommit(run, claim, RunSnapshot.DONE, badTurn,
                LEASE_OWNER);
        assertThat(failed.attempted()).isTrue();
        assertThat(failed.committed()).isFalse();
        assertThat(failed.reason()).isEqualTo("UNAVAILABLE");
        assertThat(this.redis.hasKey(RedisConversationEventStore.terminalAttemptKey(CID, RUN))).isFalse();
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(CID), "terminalAttempt")).isNull();
        assertThat(this.events.snapshot(CID).coveredSeq()).isEqualTo(1L);

        TurnFact goodTurn = new TurnFact("turn-bad", 0L, 1L, "req-bad", NOW, "FINAL", List.of());
        ConversationTerminalKernel.Result retried = kernel.tryCommit(run, claim, RunSnapshot.DONE, goodTurn,
                LEASE_OWNER);
        assertThat(retried.committed()).isTrue();
        assertThat(this.redis.hasKey(RedisConversationEventStore.terminalAttemptKey(CID, RUN))).isFalse();
        assertThat(this.events.snapshot(CID).coveredSeq()).isEqualTo(2L);
        Long streamLength = this.redis.opsForStream().size(RedisConversationEventStore.eventsKey(CID));
        assertThat(streamLength).isEqualTo(2L);
    }

    @Test
    void recoveryCoordinatorDoesNotFallBackToOldTerminalChain() {
        ConversationFactStore mockFacts = mock(ConversationFactStore.class);
        RunStore mockRuns = mock(RunStore.class);
        when(mockFacts.currentEpoch(anyString())).thenReturn(1L);
        when(mockFacts.load(anyString())).thenThrow(new RuntimeException("facts read failure"));
        ConversationTerminalKernel kernel = mock(ConversationTerminalKernel.class);
        when(kernel.tryCommit(any(), any(), anyString(), any(), any())).thenReturn(
                ConversationTerminalKernel.Result.unavailable());
        RecoveryCoordinator coordinator = new RecoveryCoordinator(mockFacts, mockRuns,
                new RecoveryViewMapper(), RecoveryViewMapper.NO_RESULT_VIEW);
        ReflectionTestUtils.setField(coordinator, "terminalKernel", kernel);
        RunSnapshot run = runSnapshot();
        ClaimToken claim = new ClaimToken("claim-owner", CLAIM_FENCE, NOW.plusSeconds(60));
        TurnFact finalTurn = new TurnFact("turn-recovery", 0L, 1L, "req-recovery", NOW,
                RunSnapshot.CANCELLED, List.of());
        Object result = ReflectionTestUtils.invokeMethod(coordinator, "persistTerminal", run, claim, CID, RUN,
                RunSnapshot.CANCELLED, finalTurn, LEASE_OWNER, Map.of());
        assertThat(result).isInstanceOf(RecoveryExecutionResult.class);
        assertThat(((RecoveryExecutionResult) result).outcome()).isEqualTo("UNAVAILABLE");
        org.mockito.Mockito.verifyNoInteractions(mockRuns);
    }

    @Test
    void terminalKernelBuildsCanonicalSnapshotAndSyncsRunSnapshotStatus() throws Exception {
        this.facts.append(CID, new TurnFact("turn-h1", 0L, this.facts.currentEpoch(CID), "req-h1", NOW, "DONE",
                List.of(new MessageFact("m-h1", 0L, "assistant", "FINAL",
                        List.of(new PartFact("p-h1", 1, "text", "first"))))));
        this.facts.append(CID, new TurnFact("turn-h2", 0L, this.facts.currentEpoch(CID), "req-h2", NOW, "DONE",
                List.of(new MessageFact("m-h2", 0L, "assistant", "FINAL",
                        List.of(new PartFact("p-h2", 1, "text", "second"))))));
        this.facts.putPending(CID, new PendingCardFact("card-other-run", "select", "other-run", "turn-x",
                1, 1, PendingStatus.PENDING, null, "call-other", NOW.toEpochMilli()), this.facts.currentEpoch(CID));
        RunSnapshot run = runSnapshot();
        ClaimToken claim = new ClaimToken("claim-owner", CLAIM_FENCE, NOW.plusSeconds(60));
        TurnFact finalTurn = new TurnFact("turn-final", 0L, this.facts.currentEpoch(CID), "req-final", NOW,
                "FINAL", List.of(new MessageFact("m-final", 0L, "assistant", "FINAL",
                List.of(new PartFact("p-final", 1, "text", "final")))));
        ConversationTerminalKernel kernel = kernel();
        ConversationTerminalKernel.Result result = kernel.tryCommit(run, claim, RunSnapshot.DONE, finalTurn,
                LEASE_OWNER);
        assertThat(result.committed()).isTrue();
        ConversationViewSnapshot terminal = this.events.snapshot(CID);
        assertThat(terminal.messages()).extracting(ConversationViewSnapshot.ViewMessage::messageId)
                .contains("m-h1", "m-h2", "m1", "m-final");
        assertThat(partPayload(terminal, "m-h1", "p-h1")).isEqualTo("first");
        assertThat(partPayload(terminal, "m-h2", "p-h2")).isEqualTo("second");
        assertThat(partPayload(terminal, "m1", "p1")).isEqualTo("hello");
        assertThat(partPayload(terminal, "m-final", "p-final")).isEqualTo("final");
        assertThat(terminal.pendingCards()).anySatisfy(card -> {
            if ("card-other-run".equals(card.cardId())) {
                assertThat(card.runId()).isEqualTo("other-run");
                assertThat(card.status()).isEqualTo("PENDING");
                assertThat(card.toolCallId()).isEqualTo("call-other");
            }
        });
        assertThat(terminal.pendingCards()).extracting(ConversationViewSnapshot.ViewPendingCard::cardId)
                .contains("card-other-run");
        String runRaw = this.redis.opsForValue().get(RedisConversationEventStore.runKey(CID, RUN));
        RunSnapshot persisted = AiJsonUtils.OBJECT_MAPPER.readValue(runRaw, RunSnapshot.class);
        assertThat(persisted.getStatus()).isEqualTo(RunSnapshot.DONE);
        assertThat(this.redis.opsForValue().get(RedisConversationEventStore.runStateKey(CID, RUN)))
                .isEqualTo(RunSnapshot.DONE);
    }

    @Test
    void cancelledRunRejectsExpiredAndFailedButAllowsCancelled() throws Exception {
        String runRaw = this.redis.opsForValue().get(RedisConversationEventStore.runKey(CID, RUN));
        RunSnapshot current = AiJsonUtils.OBJECT_MAPPER.readValue(runRaw, RunSnapshot.class);
        current.setCancelled(true);
        this.redis.opsForValue().set(RedisConversationEventStore.runKey(CID, RUN),
                AiJsonUtils.OBJECT_MAPPER.writeValueAsString(current), Duration.ofHours(1));
        ConversationTerminalKernel kernel = kernel();
        ClaimToken claim = new ClaimToken("claim-owner", CLAIM_FENCE, NOW.plusSeconds(60));
        TurnFact turn = new TurnFact("turn-c", 0L, 1L, "req-c", NOW, "FINAL", List.of());
        ConversationTerminalKernel.Result expired = kernel.tryCommit(runSnapshot(), claim, "EXPIRED", turn,
                LEASE_OWNER);
        assertThat(expired.committed()).isFalse();
        assertThat(this.redis.hasKey(RedisConversationEventStore.terminalAttemptKey(CID, RUN))).isFalse();
        ConversationTerminalKernel.Result rejected = kernel.tryCommit(runSnapshot(), claim, RunSnapshot.FAILED,
                turn, LEASE_OWNER);
        assertThat(rejected.committed()).isFalse();
        assertThat(this.redis.hasKey(RedisConversationEventStore.terminalAttemptKey(CID, RUN))).isFalse();
        ConversationTerminalKernel.Result cancelled = kernel.tryCommit(runSnapshot(), claim,
                RunSnapshot.CANCELLED, turn, LEASE_OWNER);
        assertThat(cancelled.committed()).isTrue();
        RunSnapshot persisted = AiJsonUtils.OBJECT_MAPPER.readValue(
                this.redis.opsForValue().get(RedisConversationEventStore.runKey(CID, RUN)), RunSnapshot.class);
        assertThat(persisted.getStatus()).isEqualTo(RunSnapshot.CANCELLED);
        assertThat(persisted.isCancelled()).isTrue();
        assertThat(this.redis.opsForValue().get(RedisConversationEventStore.runStateKey(CID, RUN)))
                .isEqualTo(RunSnapshot.CANCELLED);
    }

    @Test
    void expiredOutcomeCommitsExpiredRunAndExpiredCard() throws Exception {
        TurnFact finalTurn = finalTurn("turn-expired", "m-expired", "expired-body", this.facts.currentEpoch(CID));
        this.facts.putPending(CID, new PendingCardFact("card-expired", "TOOL", RUN, finalTurn.turnId(), 1, 1,
                PendingStatus.PENDING, null, "call-expired", NOW.toEpochMilli()), this.facts.currentEpoch(CID));
        ClaimToken claim = new ClaimToken("claim-owner", CLAIM_FENCE, NOW.plusSeconds(60));

        ConversationTerminalKernel.Result result = kernel().tryCommit(runSnapshot(), claim, "EXPIRED", finalTurn,
                LEASE_OWNER);

        assertThat(result.committed()).isTrue();
        RunSnapshot persisted = AiJsonUtils.OBJECT_MAPPER.readValue(
                this.redis.opsForValue().get(RedisConversationEventStore.runKey(CID, RUN)), RunSnapshot.class);
        assertThat(persisted.getStatus()).isEqualTo("EXPIRED");
        assertThat(this.redis.opsForValue().get(RedisConversationEventStore.runStateKey(CID, RUN)))
                .isEqualTo("EXPIRED");
        assertThat(this.facts.listPendingFacts(CID))
                .filteredOn(card -> "card-expired".equals(card.cardId()))
                .extracting(PendingCardFact::status)
                .containsExactly(PendingStatus.EXPIRED);
        assertThat(this.redis.opsForHash().get(RedisConversationEventStore.terminalReceiptKey(CID, RUN),
                "terminalOutcome")).isEqualTo("EXPIRED");
        ConversationViewSnapshot snapshot = this.events.snapshot(CID);
        assertThat(snapshot.runStatus()).isEqualTo("IDLE");
        assertThat(snapshot.activeRunId()).isNull();
        assertThat(snapshot.pendingCards())
                .filteredOn(card -> "card-expired".equals(card.cardId()))
                .extracting(ConversationViewSnapshot.ViewPendingCard::status)
                .containsExactly("EXPIRED");
        List<org.springframework.data.redis.connection.stream.MapRecord<String, Object, Object>> terminalEvents =
                this.redis.opsForStream().range(RedisConversationEventStore.eventsKey(CID),
                        org.springframework.data.domain.Range.unbounded());
        assertThat(terminalEvents).isNotEmpty();
        Map<?, ?> lastEvent = terminalEvents.getLast().getValue();
        assertThat(String.valueOf(lastEvent.get("kind"))).isEqualTo("terminal");
        assertThat(String.valueOf(lastEvent.get("payload"))).contains("EXPIRED");
    }

    @Test
    void terminalKernelCommitsPendingCardsWithApproveDefaultAndRejectOverride() throws Exception {
        TurnFact finalTurn = finalTurn("turn-cards", "m-cards", "cards-body", this.facts.currentEpoch(CID));
        this.facts.putPending(CID, new PendingCardFact("card-approve", "TOOL", RUN, finalTurn.turnId(), 1, 1,
                PendingStatus.PENDING, null, "call-approve", NOW.toEpochMilli()), this.facts.currentEpoch(CID));
        this.facts.putPending(CID, new PendingCardFact("card-reject", "TOOL", RUN, finalTurn.turnId(), 1, 1,
                PendingStatus.PENDING, null, "call-reject", NOW.toEpochMilli()), this.facts.currentEpoch(CID));
        ClaimToken claim = new ClaimToken("claim-owner", CLAIM_FENCE, NOW.plusSeconds(60));

        ConversationTerminalKernel.Result result = kernel().tryCommit(runSnapshot(), claim, RunSnapshot.DONE,
                finalTurn, LEASE_OWNER, Map.of("card-reject", PendingStatus.REJECTED));

        assertThat(result.committed()).isTrue();
        assertThat(this.facts.listPendingFacts(CID))
                .filteredOn(card -> "card-approve".equals(card.cardId()))
                .extracting(PendingCardFact::status)
                .containsExactly(PendingStatus.APPROVED);
        assertThat(this.facts.listPendingFacts(CID))
                .filteredOn(card -> "card-reject".equals(card.cardId()))
                .extracting(PendingCardFact::status, PendingCardFact::decision)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(PendingStatus.REJECTED, "REJECTED"));
        ConversationViewSnapshot snapshot = this.events.snapshot(CID);
        assertThat(snapshot.pendingCards())
                .filteredOn(card -> "card-approve".equals(card.cardId()))
                .extracting(ConversationViewSnapshot.ViewPendingCard::status)
                .containsExactly("APPROVED");
        assertThat(snapshot.pendingCards())
                .filteredOn(card -> "card-reject".equals(card.cardId()))
                .extracting(ConversationViewSnapshot.ViewPendingCard::status)
                .containsExactly("REJECTED");
    }

    @Test
    void terminalAttemptRejectsSameFenceDifferentOwners() {
        ClaimToken claim = new ClaimToken(CLAIM_OWNER, CLAIM_FENCE, NOW.plusSeconds(60));
        assertThatThrownBy(() -> this.terminalCommit.beginFinalizing(CID, RUN, RUN_EPOCH, CLAIM_FENCE,
                "other-claim-owner", LEASE_OWNER, "terminal-owner-1", "DONE", 1L))
                .isInstanceOf(com.example.configmgr.common.AiStateUnavailableException.class);
        assertThat(this.redis.hasKey(RedisConversationEventStore.terminalAttemptKey(CID, RUN))).isFalse();
        assertThatThrownBy(() -> this.terminalCommit.beginFinalizing(CID, RUN, RUN_EPOCH, CLAIM_FENCE,
                CLAIM_OWNER, "other-lease-owner", "terminal-owner-2", "DONE", 1L))
                .isInstanceOf(com.example.configmgr.common.AiStateUnavailableException.class);
        assertThat(this.redis.hasKey(RedisConversationEventStore.terminalAttemptKey(CID, RUN))).isFalse();
        long ttl = this.terminalCommit.beginFinalizing(CID, RUN, RUN_EPOCH, CLAIM_FENCE, claim.ownerToken(),
                LEASE_OWNER, "terminal-owner-ok", "DONE", 1L);
        assertThat(ttl).isPositive();
        assertThat(this.redis.hasKey(RedisConversationEventStore.terminalAttemptKey(CID, RUN))).isTrue();
    }

    @Test
    void terminalCommitRejectsSameFenceDifferentOwnerValuesInRedis() throws Exception {
        long epoch = this.facts.currentEpoch(CID);
        long version = this.facts.currentFactVersion(CID);
        String eventId = "terminal-owner-commit";
        TurnFact finalTurn = finalTurn("turn-owner-commit", "m-owner", "body", epoch);
        ConversationViewSnapshot terminal = new ConversationViewSnapshot(CID, 1L, 1L, null, "IDLE",
                List.of(textView("m-owner", "body")), List.of(), false);
        TerminalCommitCommand command = new TerminalCommitCommand(CID, RUN, RUN_EPOCH, CLAIM_FENCE,
                CLAIM_OWNER, LEASE_OWNER, "DONE", eventId, 1L, epoch, version, 1L, finalTurn, List.of(),
                terminal, Map.of("outcome", "DONE"));
        this.terminalCommit.beginFinalizing(CID, RUN, RUN_EPOCH, CLAIM_FENCE, CLAIM_OWNER, LEASE_OWNER,
                eventId, "DONE", 1L);
        this.redis.opsForValue().set(ClaimCoordinator.claimKey(CID), CLAIM_FENCE + "|other-claim-owner",
                Duration.ofSeconds(60));
        assertThatThrownBy(() -> this.terminalCommit.commit(command))
                .isInstanceOf(FactAccessException.class);
        this.redis.opsForValue().set(ClaimCoordinator.claimKey(CID), CLAIM_FENCE + "|" + CLAIM_OWNER,
                Duration.ofSeconds(60));
        this.redis.opsForValue().set(RedisConversationEventStore.leaseKey(CID, RUN),
                RUN_EPOCH + "|other-lease-owner", Duration.ofSeconds(60));
        assertThatThrownBy(() -> this.terminalCommit.commit(command))
                .isInstanceOf(FactAccessException.class);
        assertThat(this.redis.hasKey(RedisConversationEventStore.terminalReceiptKey(CID, RUN))).isFalse();
    }

    @Test
    void runStoreActivityRenewalSkipsTerminalRaceAndRejectsActiveRunMismatch() throws Exception {
        RunStore store = new RunStore(this.redis, new AiProperties());
        String runKey = RedisConversationEventStore.runKey(CID, RUN);
        String runStateKey = RedisConversationEventStore.runStateKey(CID, RUN);
        RunSnapshot terminalRun = AiJsonUtils.OBJECT_MAPPER.readValue(
                this.redis.opsForValue().get(runKey), RunSnapshot.class);
        terminalRun.setStatus(RunSnapshot.DONE);
        terminalRun.setCreatedAtMs(NOW.minusSeconds(600).toEpochMilli());
        this.redis.opsForValue().set(runKey, AiJsonUtils.OBJECT_MAPPER.writeValueAsString(terminalRun),
                Duration.ofSeconds(300));
        this.redis.opsForValue().set(runStateKey, RunSnapshot.DONE, Duration.ofSeconds(300));

        store.renewActiveRunRecordForActivity(CID, NOW);

        assertThat(this.redis.getExpire(runKey)).isNotNull().isBetween(290L, 300L);
        assertThat(this.redis.getExpire(runStateKey)).isNotNull().isBetween(290L, 300L);

        RunSnapshot running = AiJsonUtils.OBJECT_MAPPER.readValue(
                this.redis.opsForValue().get(runKey), RunSnapshot.class);
        running.setStatus(RunSnapshot.RUNNING);
        running.setCreatedAtMs(NOW.minusSeconds(600).toEpochMilli());
        this.redis.opsForValue().set(runKey, AiJsonUtils.OBJECT_MAPPER.writeValueAsString(running),
                Duration.ofSeconds(600));
        this.redis.opsForValue().set(runStateKey, RunSnapshot.RUNNING, Duration.ofSeconds(600));
        this.redis.opsForHash().put(ConversationFactStore.metaKey(CID), "activeRunId",
                TestRunIds.of(CID, "other-active-run"));
        assertThatThrownBy(() -> store.renewActiveRunRecordForActivity(CID, NOW))
                .isInstanceOf(com.example.configmgr.common.AiStateUnavailableException.class);
        assertThat(this.redis.getExpire(runKey)).isNotNull().isBetween(590L, 600L);
    }

    @Test
    void terminalCommitFreezesRunJsonAndRunStateToOneHour() throws Exception {
        String runKey = RedisConversationEventStore.runKey(CID, RUN);
        String runStateKey = RedisConversationEventStore.runStateKey(CID, RUN);
        this.redis.expire(runKey, Duration.ofHours(5));
        this.redis.expire(runStateKey, Duration.ofHours(1));
        ClaimToken claim = new ClaimToken("claim-owner", CLAIM_FENCE, NOW.plusSeconds(60));
        TurnFact finalTurn = new TurnFact("turn-long-ttl", 0L, this.facts.currentEpoch(CID), "req-long-ttl",
                NOW, "FINAL", List.of());
        ConversationTerminalKernel.Result result = kernel().tryCommit(runSnapshot(), claim, RunSnapshot.DONE,
                finalTurn, LEASE_OWNER);
        assertThat(result.committed()).isTrue();
        Long runExpire = this.redis.getExpire(runKey);
        Long stateExpire = this.redis.getExpire(runStateKey);
        assertThat(runExpire).isNotNull().isBetween(3500L, 3600L);
        assertThat(stateExpire).isNotNull().isBetween(3500L, 3600L);
        assertThat(Math.abs(runExpire - stateExpire)).isLessThanOrEqualTo(1L);
        RunSnapshot persisted = AiJsonUtils.OBJECT_MAPPER.readValue(
                this.redis.opsForValue().get(runKey), RunSnapshot.class);
        assertThat(persisted.getStatus()).isEqualTo(RunSnapshot.DONE);
        assertThat(this.redis.opsForValue().get(runStateKey)).isEqualTo(RunSnapshot.DONE);
    }

    @Test
    void runStoreWriteUsesRunDeadlinePlusFiveMinutesAndFreezesTerminalToOneHour() throws Exception {
        long nowMs = System.currentTimeMillis();
        RunStore store = new RunStore(this.redis, new AiProperties());
        RunSnapshot snapshot = runSnapshot();
        snapshot.setCreatedAtMs(nowMs - Duration.ofMinutes(10).toMillis());
        snapshot.setUpdatedAtMs(nowMs);
        String runKey = RedisConversationEventStore.runKey(CID, RUN);
        String runStateKey = RedisConversationEventStore.runStateKey(CID, RUN);

        store.save(snapshot);

        Long runningExpire = this.redis.getExpire(runKey);
        Long runningStateExpire = this.redis.getExpire(runStateKey);
        assertThat(runningExpire).isNotNull().isBetween(3200L, 3300L);
        assertThat(runningStateExpire).isNotNull().isBetween(3200L, 3300L);

        snapshot.setStatus(RunSnapshot.DONE);
        store.save(snapshot);

        Long terminalExpire = this.redis.getExpire(runKey);
        Long terminalStateExpire = this.redis.getExpire(runStateKey);
        assertThat(terminalExpire).isNotNull().isBetween(3500L, 3600L);
        assertThat(terminalStateExpire).isNotNull().isBetween(3500L, 3600L);
    }

    @Test
    void userActivityRenewsActiveRunRecordButNotStreamLeaseOrCompactionLease() throws Exception {
        long nowMs = System.currentTimeMillis();
        Instant realNow = Instant.ofEpochMilli(nowMs);
        String runKey = RedisConversationEventStore.runKey(CID, RUN);
        String runStateKey = RedisConversationEventStore.runStateKey(CID, RUN);
        RunSnapshot current = AiJsonUtils.OBJECT_MAPPER.readValue(
                this.redis.opsForValue().get(runKey), RunSnapshot.class);
        current.setCreatedAtMs(nowMs - Duration.ofMinutes(10).toMillis());
        this.redis.opsForValue().set(runKey, AiJsonUtils.OBJECT_MAPPER.writeValueAsString(current),
                Duration.ofMinutes(10));
        this.redis.expire(runStateKey, Duration.ofMinutes(10));
        String streamKey = RedisConversationEventStore.eventsKey(CID);
        String leaseKey = RedisConversationEventStore.leaseKey(CID, RUN);
        String compactionLeaseKey = ConversationFactStore.compactionLeaseKey(CID);
        this.redis.expire(streamKey, Duration.ofSeconds(120));
        this.redis.expire(leaseKey, Duration.ofSeconds(30));
        this.redis.opsForValue().set(compactionLeaseKey, "owner:token:1", Duration.ofSeconds(30));
        this.redis.opsForHash().put(ConversationFactStore.metaKey(CID), "expiresAt",
                String.valueOf(nowMs + 100_000L));
        Long streamBefore = this.redis.getExpire(streamKey);
        Long runBefore = this.redis.getExpire(runKey);
        assertThat(runBefore).isNotNull().isBetween(590L, 600L);
        SessionActivityService activity = new SessionActivityService(this.facts,
                new SessionDueIndex(this.redis, new RedisSessionClock(this.redis)),
                new RedisSessionClock(this.redis), new RunStore(this.redis, new AiProperties()));

        SessionActivityService.ActivityOutcome outcome = activity.recordUserActivity(CID, realNow);

        assertThat(outcome).isEqualTo(SessionActivityService.ActivityOutcome.RENEWED);
        Long runAfter = this.redis.getExpire(runKey);
        Long stateAfter = this.redis.getExpire(runStateKey);
        assertThat(runAfter).isNotNull().isBetween(3200L, 3300L);
        assertThat(stateAfter).isNotNull().isBetween(3200L, 3300L);
        assertThat(this.redis.getExpire(streamKey)).isNotNull().isLessThanOrEqualTo(streamBefore + 1L);
        assertThat(this.redis.getExpire(leaseKey)).isNotNull().isLessThanOrEqualTo(31L);
        assertThat(this.redis.getExpire(compactionLeaseKey)).isNotNull().isLessThanOrEqualTo(31L);
    }

    @Test
    void userActivityDoesNotRenewTerminalRunRecord() throws Exception {
        long nowMs = System.currentTimeMillis();
        Instant realNow = Instant.ofEpochMilli(nowMs);
        String runKey = RedisConversationEventStore.runKey(CID, RUN);
        RunSnapshot current = AiJsonUtils.OBJECT_MAPPER.readValue(
                this.redis.opsForValue().get(runKey), RunSnapshot.class);
        current.setStatus(RunSnapshot.DONE);
        this.redis.opsForValue().set(runKey, AiJsonUtils.OBJECT_MAPPER.writeValueAsString(current),
                Duration.ofSeconds(300));
        this.redis.expire(RedisConversationEventStore.runStateKey(CID, RUN), Duration.ofSeconds(300));
        this.redis.opsForHash().put(ConversationFactStore.metaKey(CID), "expiresAt",
                String.valueOf(nowMs + 100_000L));
        Long before = this.redis.getExpire(runKey);
        SessionActivityService activity = new SessionActivityService(this.facts,
                new SessionDueIndex(this.redis, new RedisSessionClock(this.redis)),
                new RedisSessionClock(this.redis), new RunStore(this.redis, new AiProperties()));

        SessionActivityService.ActivityOutcome outcome = activity.recordUserActivity(CID, realNow);

        assertThat(outcome).isEqualTo(SessionActivityService.ActivityOutcome.RENEWED);
        assertThat(this.redis.getExpire(runKey)).isNotNull().isLessThanOrEqualTo(before + 1L);
    }

    @Test
    void terminalCommitCreatesStreamWithOneHourTtl() {
        String streamKey = RedisConversationEventStore.eventsKey(CID);
        String snapshotKey = RedisConversationEventStore.snapshotKey(CID);
        String trimKey = RedisConversationEventStore.eventTrimKey(CID);
        this.redis.delete(streamKey);
        assertThat(this.redis.hasKey(streamKey)).isFalse();
        ClaimToken claim = new ClaimToken("claim-owner", CLAIM_FENCE, NOW.plusSeconds(60));
        TurnFact finalTurn = new TurnFact("turn-create", 0L, this.facts.currentEpoch(CID), "req-create",
                NOW, "FINAL", List.of());
        ConversationTerminalKernel.Result result = kernel().tryCommit(runSnapshot(), claim, RunSnapshot.DONE,
                finalTurn, LEASE_OWNER);
        assertThat(result.committed()).isTrue();
        assertThat(this.redis.opsForStream().size(streamKey)).isEqualTo(1L);
        Long streamTtl = this.redis.getExpire(streamKey);
        assertThat(streamTtl).isNotNull().isBetween(3500L, 3600L);
        assertThat(this.redis.getExpire(snapshotKey)).isNotNull().isGreaterThan(80000L);
        assertThat(this.redis.getExpire(trimKey)).isNotNull().isGreaterThan(80000L);
    }

    @Test
    void terminalCommitRepairsNakedStreamRunAndRunStateToOneHour() {
        String streamKey = RedisConversationEventStore.eventsKey(CID);
        String runKey = RedisConversationEventStore.runKey(CID, RUN);
        String runStateKey = RedisConversationEventStore.runStateKey(CID, RUN);
        this.redis.persist(streamKey);
        this.redis.persist(runKey);
        this.redis.persist(runStateKey);
        assertThat(this.redis.getExpire(streamKey)).isEqualTo(-1L);
        assertThat(this.redis.getExpire(runKey)).isEqualTo(-1L);
        assertThat(this.redis.getExpire(runStateKey)).isEqualTo(-1L);
        ClaimToken claim = new ClaimToken("claim-owner", CLAIM_FENCE, NOW.plusSeconds(60));
        TurnFact finalTurn = new TurnFact("turn-naked", 0L, this.facts.currentEpoch(CID), "req-naked",
                NOW, "FINAL", List.of());
        ConversationTerminalKernel.Result result = kernel().tryCommit(runSnapshot(), claim, RunSnapshot.DONE,
                finalTurn, LEASE_OWNER);
        assertThat(result.committed()).isTrue();
        assertThat(this.redis.getExpire(streamKey)).isNotNull().isBetween(3500L, 3600L);
        assertThat(this.redis.getExpire(runKey)).isNotNull().isBetween(3500L, 3600L);
        assertThat(this.redis.getExpire(runStateKey)).isNotNull().isBetween(3500L, 3600L);
        assertThat(this.redis.getExpire(RedisConversationEventStore.snapshotKey(CID)))
                .isNotNull().isGreaterThan(80000L);
    }

    @Test
    void terminalCommitDoesNotExtendExistingStreamTtl() {
        String streamKey = RedisConversationEventStore.eventsKey(CID);
        this.redis.expire(streamKey, Duration.ofSeconds(120));
        Long beforeStream = this.redis.getExpire(streamKey);
        assertThat(beforeStream).isNotNull().isBetween(1L, 120L);
        ClaimToken claim = new ClaimToken("claim-owner", CLAIM_FENCE, NOW.plusSeconds(60));
        TurnFact finalTurn = new TurnFact("turn-keep", 0L, this.facts.currentEpoch(CID), "req-keep",
                NOW, "FINAL", List.of());
        ConversationTerminalKernel.Result result = kernel().tryCommit(runSnapshot(), claim, RunSnapshot.DONE,
                finalTurn, LEASE_OWNER);
        assertThat(result.committed()).isTrue();
        Long afterStream = this.redis.getExpire(streamKey);
        assertThat(afterStream).isNotNull().isBetween(1L, beforeStream);
        assertThat(this.redis.getExpire(RedisConversationEventStore.snapshotKey(CID)))
                .isNotNull().isGreaterThan(80000L);
    }

    @Test
    void terminalAttemptTtlIsNotShorterThanRunRecordTtl() {
        this.redis.opsForHash().put(ConversationFactStore.metaKey(CID), "expiresAt",
                String.valueOf(NOW.plusSeconds(600).toEpochMilli()));
        String runKey = RedisConversationEventStore.runKey(CID, RUN);
        String runStateKey = RedisConversationEventStore.runStateKey(CID, RUN);
        this.redis.expire(runKey, Duration.ofHours(2));
        this.redis.expire(runStateKey, Duration.ofHours(2));
        long attemptTtl = this.terminalCommit.beginFinalizing(CID, RUN, RUN_EPOCH, CLAIM_FENCE,
                CLAIM_OWNER, LEASE_OWNER, "terminal-attempt-ttl", "DONE", 1L);
        Long attemptExpire = this.redis.getExpire(RedisConversationEventStore.terminalAttemptKey(CID, RUN));
        Long runExpire = this.redis.getExpire(runKey);
        Long runStateExpire = this.redis.getExpire(runStateKey);
        assertThat(attemptTtl).isGreaterThanOrEqualTo(3600_000L);
        assertThat(runExpire).isNotNull().isBetween(7000L, 7200L);
        assertThat(runStateExpire).isNotNull().isBetween(7000L, 7200L);
        assertThat(attemptExpire).isNotNull().isGreaterThanOrEqualTo(3600L);
        assertThat(attemptExpire).isGreaterThanOrEqualTo(runExpire - 1L);
        assertThat(attemptExpire).isGreaterThanOrEqualTo(runStateExpire - 1L);
    }

    @Test
    void terminalCommitRejectsMissingFinalTurnMessageAndCardMismatch() {
        long factEpoch = this.facts.currentEpoch(CID);
        long factVersion = this.facts.currentFactVersion(CID);
        TurnFact finalTurn = new TurnFact("turn-validate", 0L, factEpoch, "req-validate", NOW, "FINAL",
                List.of(new MessageFact("m-user", 0L, "user", "FINAL",
                                List.of(new PartFact("p-user", 1, "text", "hi"))),
                        new MessageFact("m-assistant", 0L, "assistant", "FINAL",
                                List.of(new PartFact("p-assistant", 1, "text", "done")))));
        ConversationViewSnapshot missingMessage = new ConversationViewSnapshot(CID, 1L, 1L, null, "IDLE",
                List.of(new ConversationViewSnapshot.ViewMessage("m-assistant", "ASSISTANT", "CLOSED",
                        List.of(new ConversationViewSnapshot.ViewPart("p-assistant", "text", "done",
                                false, true)), Map.of())), List.of(), false);
        TerminalCommitCommand missingMessageCommand = new TerminalCommitCommand(CID, RUN, RUN_EPOCH, CLAIM_FENCE,
                CLAIM_OWNER, LEASE_OWNER, "DONE", "terminal-validate-1", 1L, factEpoch, factVersion, 1L,
                finalTurn, List.of(),
                missingMessage, Map.of("outcome", "DONE"));
        assertThatThrownBy(() -> this.terminalCommit.commit(missingMessageCommand))
                .isInstanceOf(IllegalArgumentException.class);

        ConversationViewSnapshot mismatchedCard = new ConversationViewSnapshot(CID, 1L, 1L, null, "IDLE",
                List.of(new ConversationViewSnapshot.ViewMessage("m-user", "USER", "CLOSED",
                                List.of(new ConversationViewSnapshot.ViewPart("p-user", "text", "hi",
                                        false, true)), Map.of()),
                        new ConversationViewSnapshot.ViewMessage("m-assistant", "ASSISTANT", "CLOSED",
                                List.of(new ConversationViewSnapshot.ViewPart("p-assistant", "text", "done",
                                        false, true)), Map.of())),
                List.of(new ConversationViewSnapshot.ViewPendingCard("card-v", "select", RUN, "turn-validate",
                        1, 1, "PENDING", null, "call-v", NOW.toEpochMilli())), false);
        TerminalCommitCommand cardCommand = new TerminalCommitCommand(CID, RUN, RUN_EPOCH, CLAIM_FENCE,
                CLAIM_OWNER, LEASE_OWNER, "DONE", "terminal-validate-2", 1L, factEpoch, factVersion, 1L,
                finalTurn,
                List.of(new TerminalCommitCommand.CardSettlement("card-v", 1, "APPROVED", "APPROVED")),
                mismatchedCard, Map.of("outcome", "DONE"));
        assertThatThrownBy(() -> this.terminalCommit.commit(cardCommand))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(CID), "eventSeq")).isEqualTo("1");
    }

    @Test
    void terminalCommitRejectsSnapshotThatDropsExistingMessage() {
        ConversationViewSnapshot withOld = new ConversationViewSnapshot(CID, 1L, 1L, RUN, "RUNNING",
                List.of(new ConversationViewSnapshot.ViewMessage("old-1", "ASSISTANT", "CLOSED",
                        List.of(new ConversationViewSnapshot.ViewPart("old-1:text", "text", "old", false, true)),
                        Map.of())), List.of(), false);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", "old");
        payload.put("role", "ASSISTANT");
        payload.put("partKind", "text");
        AppendResult appended = this.events.append(new ConversationEventCandidate(CID, RUN, RUN_EPOCH,
                CLAIM_FENCE, "old-msg-event", 1L, "part_delta", payload, "delta", "old-1", "p-old",
                true, false, 1L, withOld));
        assertThat(appended.eventSeq()).isEqualTo(2L);
        long factEpoch = this.facts.currentEpoch(CID);
        long factVersion = this.facts.currentFactVersion(CID);
        TurnFact finalTurn = new TurnFact("turn-drop", 0L, factEpoch, "req-drop", NOW, "FINAL",
                List.of(new MessageFact("m-final-drop", 0L, "assistant", "FINAL",
                        List.of(new PartFact("p-final-drop", 1, "text", "fresh")))));
        ConversationViewSnapshot withoutOld = new ConversationViewSnapshot(CID, 1L, 2L, null, "IDLE",
                List.of(new ConversationViewSnapshot.ViewMessage("m-final-drop", "ASSISTANT", "CLOSED",
                        List.of(new ConversationViewSnapshot.ViewPart("m-final-drop:text", "text", "fresh",
                                false, true)), Map.of())), List.of(), false);
        TerminalCommitCommand command = new TerminalCommitCommand(CID, RUN, RUN_EPOCH, CLAIM_FENCE,
                CLAIM_OWNER, LEASE_OWNER, "DONE", "terminal-drop", 1L, factEpoch, factVersion, 2L,
                finalTurn, List.of(), withoutOld, Map.of("outcome", "DONE"));
        this.terminalCommit.beginFinalizing(CID, RUN, RUN_EPOCH, CLAIM_FENCE, CLAIM_OWNER, LEASE_OWNER,
                "terminal-drop", "DONE", 1L);
        assertThatThrownBy(() -> this.terminalCommit.commit(command))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(CID), "eventSeq")).isEqualTo("2");
        assertThat(this.redis.opsForStream().size(RedisConversationEventStore.eventsKey(CID))).isEqualTo(2L);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(CID), "terminalAttempt"))
                .isEqualTo(RUN);
    }

    @Test
    void terminalKernelReplayAfterSuccessMatchesReceiptRejectsChangedContentAndAbsorbsOtherOutcome()
            throws Exception {
        this.facts.putPending(CID, new PendingCardFact("card-replay", "select", RUN, "turn-replay",
                1, 1, PendingStatus.PENDING, null, "call-replay", NOW.toEpochMilli()), this.facts.currentEpoch(CID));
        RunSnapshot run = runSnapshot();
        ClaimToken claim = new ClaimToken("claim-owner", CLAIM_FENCE, NOW.plusSeconds(60));
        TurnFact finalTurn = new TurnFact("turn-replay", 0L, this.facts.currentEpoch(CID), "req-replay", NOW,
                "FINAL", List.of(new MessageFact("m-replay", 0L, "assistant", "FINAL",
                List.of(new PartFact("p-replay", 1, "text", "final-replay")))));
        ConversationTerminalKernel kernel = kernel();
        ConversationTerminalKernel.Result first = kernel.tryCommit(run, claim, RunSnapshot.DONE, finalTurn,
                LEASE_OWNER);
        assertThat(first.attempted()).isTrue();
        assertThat(first.committed()).isTrue();
        assertThat(first.reason()).isEqualTo("COMMITTED");
        assertThat(first.commitResult()).isNotNull();
        assertThat(first.commitResult().duplicate()).isFalse();
        assertThat(first.commitResult().eventSeq()).isEqualTo(2L);
        String streamKey = RedisConversationEventStore.eventsKey(CID);
        assertThat(this.redis.opsForStream().size(streamKey)).isEqualTo(2L);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(CID), "eventSeq")).isEqualTo("2");

        this.redis.delete(ClaimCoordinator.claimKey(CID));
        this.redis.delete(RedisConversationEventStore.leaseKey(CID, RUN));
        ConversationTerminalKernel.Result replay = kernel.tryCommit(run, claim, RunSnapshot.DONE, finalTurn,
                LEASE_OWNER);
        assertThat(replay.attempted()).isTrue();
        assertThat(replay.committed()).isTrue();
        assertThat(replay.reason()).isEqualTo("COMMITTED");
        assertThat(replay.commitResult()).isNotNull();
        assertThat(replay.commitResult().duplicate()).isTrue();
        assertThat(replay.commitResult().eventSeq()).isEqualTo(2L);
        assertThat(this.redis.opsForStream().size(streamKey)).isEqualTo(2L);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(CID), "eventSeq")).isEqualTo("2");

        TerminalCommit.Receipt receipt = this.terminalCommit.receipt(CID, RUN);
        assertThat(receipt).isNotNull();
        assertThat(receipt.runEpoch()).isEqualTo(RUN_EPOCH);
        assertThat(receipt.claimFence()).isEqualTo(CLAIM_FENCE);
        ClaimToken renewedClaim = new ClaimToken("renewed-owner", CLAIM_FENCE + 7L, NOW.plusSeconds(120));
        RunSnapshot renewedRun = runSnapshot();
        renewedRun.setRunEpoch(RUN_EPOCH + 5L);
        ConversationTerminalKernel.Result newFenceReplay = kernel.tryCommit(renewedRun, renewedClaim,
                RunSnapshot.DONE, finalTurn, LEASE_OWNER);
        assertThat(newFenceReplay.committed()).isTrue();
        assertThat(newFenceReplay.commitResult()).isNotNull();
        assertThat(newFenceReplay.commitResult().duplicate()).isTrue();
        assertThat(newFenceReplay.commitResult().eventSeq()).isEqualTo(2L);
        assertThat(this.redis.opsForStream().size(streamKey)).isEqualTo(2L);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(CID), "eventSeq")).isEqualTo("2");
        ConversationTerminalKernel.Result nullClaimReplay = kernel.tryCommit(run, null, RunSnapshot.DONE,
                finalTurn, LEASE_OWNER);
        assertThat(nullClaimReplay.committed()).isTrue();
        assertThat(nullClaimReplay.commitResult()).isNotNull();
        assertThat(nullClaimReplay.commitResult().duplicate()).isTrue();
        assertThat(nullClaimReplay.commitResult().eventSeq()).isEqualTo(2L);
        assertThat(this.redis.opsForStream().size(streamKey)).isEqualTo(2L);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(CID), "eventSeq")).isEqualTo("2");

        TurnFact changedTurn = new TurnFact("turn-replay", 0L, finalTurn.epoch(), "req-replay", NOW, "FINAL",
                List.of(new MessageFact("m-replay", 0L, "assistant", "FINAL",
                        List.of(new PartFact("p-replay", 1, "text", "changed-replay")))));
        ConversationTerminalKernel.Result conflict = kernel.tryCommit(run, claim, RunSnapshot.DONE,
                changedTurn, LEASE_OWNER);
        assertThat(conflict.attempted()).isTrue();
        assertThat(conflict.committed()).isFalse();
        assertThat(conflict.reason()).isEqualTo("CONFLICT");
        assertThat(this.redis.opsForStream().size(streamKey)).isEqualTo(2L);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(CID), "eventSeq")).isEqualTo("2");
        ConversationTerminalKernel.Result nullClaimConflict = kernel.tryCommit(run, null, RunSnapshot.DONE,
                changedTurn, LEASE_OWNER);
        assertThat(nullClaimConflict.attempted()).isTrue();
        assertThat(nullClaimConflict.committed()).isFalse();
        assertThat(nullClaimConflict.reason()).isEqualTo("CONFLICT");
        assertThat(this.redis.opsForStream().size(streamKey)).isEqualTo(2L);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(CID), "eventSeq")).isEqualTo("2");
        ConversationViewSnapshot unchanged = this.events.snapshot(CID);
        assertThat(unchanged.messages()).extracting(ConversationViewSnapshot.ViewMessage::messageId)
                .contains("m-replay");
        assertThat(partPayload(unchanged, "m-replay", "p-replay")).isEqualTo("final-replay");

        ConversationTerminalKernel.Result absorbed = kernel.tryCommit(run, claim, RunSnapshot.FAILED, finalTurn,
                LEASE_OWNER);
        assertThat(absorbed.attempted()).isTrue();
        assertThat(absorbed.committed()).isFalse();
        assertThat(absorbed.reason()).isEqualTo("ALREADY_TERMINAL");
        assertThat(absorbed.commitResult()).isNotNull();
        assertThat(absorbed.commitResult().terminalOutcome()).isEqualTo("DONE");
        ConversationTerminalKernel.Result nullAbsorbed = kernel.tryCommit(run, null, RunSnapshot.FAILED,
                finalTurn, LEASE_OWNER);
        assertThat(nullAbsorbed.attempted()).isTrue();
        assertThat(nullAbsorbed.committed()).isFalse();
        assertThat(nullAbsorbed.reason()).isEqualTo("ALREADY_TERMINAL");
        assertThat(this.redis.opsForStream().size(streamKey)).isEqualTo(2L);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(CID), "eventSeq")).isEqualTo("2");
        assertThat(this.redis.opsForValue().get(RedisConversationEventStore.runStateKey(CID, RUN)))
                .isEqualTo(RunSnapshot.DONE);
        RunSnapshot persisted = AiJsonUtils.OBJECT_MAPPER.readValue(
                this.redis.opsForValue().get(RedisConversationEventStore.runKey(CID, RUN)), RunSnapshot.class);
        assertThat(persisted.getStatus()).isEqualTo(RunSnapshot.DONE);
    }

    @Test
    void terminalKernelCommitsAfterPendingCardPreClosedApprovedAndReplaysSameEventId() throws Exception {
        assertPreClosedCardCommitAndReplay(PendingStatus.APPROVED, false);
    }

    @Test
    void terminalKernelCommitsAfterPendingCardPreClosedRejectedAndReplaysSameEventId() throws Exception {
        assertPreClosedCardCommitAndReplay(PendingStatus.REJECTED, false);
    }

    @Test
    void terminalKernelCommitsAfterPendingCardPreClosedCancelledAndReplaysSameEventId() throws Exception {
        assertPreClosedCardCommitAndReplay(PendingStatus.CANCELLED, false);
    }

    @Test
    void terminalKernelFallsBackToPreClosedCardStatusWhenDecisionBlank() throws Exception {
        assertPreClosedCardCommitAndReplay(PendingStatus.REJECTED, true);
    }

    private void assertPreClosedCardCommitAndReplay(PendingStatus closedStatus, boolean blankDecision)
            throws Exception {
        String suffix = closedStatus.name().toLowerCase();
        String cardId = "tool:card-preclosed-" + suffix;
        String toolCallId = "call-preclosed-" + suffix;
        seedOldSnapshotWithPendingCard(cardId, toolCallId, suffix);
        long closeEpoch = this.facts.closeCard(CID, cardId, closedStatus, this.facts.currentEpoch(CID), 1);
        assertThat(closeEpoch).isPositive();
        if (blankDecision) {
            PendingCardFact closed = this.facts.listPendingFacts(CID).stream()
                    .filter(card -> cardId.equals(card.cardId()))
                    .findFirst().orElseThrow();
            PendingCardFact withoutDecision = new PendingCardFact(closed.cardId(), closed.type(), closed.runId(),
                    closed.turnId(), closed.schemaVersion(), closed.version(), closed.status(), null,
                    closed.toolCallId(), closed.createdAtMs());
            this.redis.opsForHash().put(ConversationFactStore.pendingKey(CID), cardId,
                    AiJsonUtils.OBJECT_MAPPER.writeValueAsString(withoutDecision));
        }

        RunSnapshot run = runSnapshot();
        ClaimToken claim = new ClaimToken("claim-owner", CLAIM_FENCE, NOW.plusSeconds(60));
        long factEpoch = this.facts.currentEpoch(CID);
        TurnFact finalTurn = new TurnFact("turn-preclosed-" + suffix, 0L, factEpoch,
                "req-preclosed-" + suffix, NOW, "FINAL", List.of());
        ConversationTerminalKernel kernel = kernel();

        ConversationTerminalKernel.Result first = kernel.tryCommit(run, claim, RunSnapshot.DONE, finalTurn,
                LEASE_OWNER);

        assertThat(first.attempted()).isTrue();
        assertThat(first.committed()).as("pre-closed card settlement rejected: " + first.reason()).isTrue();
        assertThat(first.commitResult()).isNotNull();
        assertThat(first.commitResult().duplicate()).isFalse();
        ConversationViewSnapshot committed = this.events.snapshot(CID);
        assertThat(committed.activeRunId()).isNull();
        assertThat(committed.runStatus()).isEqualTo("IDLE");
        ConversationViewSnapshot.ViewPendingCard storedCard = committed.pendingCards().stream()
                .filter(card -> cardId.equals(card.cardId())).findFirst().orElseThrow();
        assertThat(storedCard.status()).isEqualTo(closedStatus.name());
        assertThat(storedCard.decision()).isEqualTo(closedStatus.name());
        long eventSeq = first.commitResult().eventSeq();
        String streamKey = RedisConversationEventStore.eventsKey(CID);
        Long streamSize = this.redis.opsForStream().size(streamKey);
        String snapshotJson = this.redis.opsForValue().get(RedisConversationEventStore.snapshotKey(CID));

        ConversationTerminalKernel.Result replay = kernel.tryCommit(run, claim, RunSnapshot.DONE, finalTurn,
                LEASE_OWNER);

        assertThat(replay.attempted()).isTrue();
        assertThat(replay.committed()).isTrue();
        assertThat(replay.reason()).isEqualTo("COMMITTED");
        assertThat(replay.commitResult()).isNotNull();
        assertThat(replay.commitResult().duplicate()).isTrue();
        assertThat(replay.commitResult().eventSeq()).isEqualTo(eventSeq);
        assertThat(this.redis.opsForStream().size(streamKey)).isEqualTo(streamSize);
        assertThat(this.redis.opsForValue().get(RedisConversationEventStore.snapshotKey(CID)))
                .isEqualTo(snapshotJson);
    }

    private void seedOldSnapshotWithPendingCard(String cardId, String toolCallId, String suffix) {
        ConversationViewSnapshot current = this.events.snapshot(CID);
        PendingCardFact card = new PendingCardFact(cardId, "TOOL", RUN, RUN, 1, 1,
                PendingStatus.PENDING, null, toolCallId, NOW.toEpochMilli());
        this.facts.putPending(CID, card, this.facts.currentEpoch(CID));
        List<ConversationViewSnapshot.ViewPendingCard> cards = new ArrayList<>(current.pendingCards());
        cards.add(new ConversationViewSnapshot.ViewPendingCard(card.cardId(), card.type(), card.runId(),
                card.turnId(), card.schemaVersion(), card.version(), card.status().name(), card.decision(),
                card.toolCallId(), NOW.toEpochMilli()));
        ConversationViewSnapshot snapshotBase = new ConversationViewSnapshot(CID, current.version(),
                current.coveredSeq(), RUN, "RUNNING", current.messages(), cards, current.degraded());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", "pending-card-" + suffix);
        payload.put("role", "ASSISTANT");
        payload.put("partKind", "text");
        AppendResult result = this.events.append(new ConversationEventCandidate(CID, RUN, RUN_EPOCH, CLAIM_FENCE,
                "evt-old-pending-" + suffix, current.version(), "part_delta", payload, "delta", "m1", "p1",
                true, false, current.coveredSeq(), snapshotBase));
        assertThat(result.eventSeq()).isEqualTo(2L);
        ConversationViewSnapshot oldSnapshot = this.events.snapshot(CID);
        assertThat(oldSnapshot.pendingCards()).anySatisfy(viewCard -> {
            assertThat(viewCard.cardId()).isEqualTo(cardId);
            assertThat(viewCard.status()).isEqualTo("PENDING");
        });
    }

    @Test
    void terminalKernelCommitsWhenActiveClosedMessageIsReprojectedAndReplaysSameEventId() throws Exception {
        String activeMessageId = "assistant-" + RUN;
        String partId = "host-start-export-" + RUN + "-1";
        ConversationViewSnapshot current = this.events.snapshot(CID);
        ConversationViewSnapshot.ViewMessage m1 = new ConversationViewSnapshot.ViewMessage("m1", "ASSISTANT",
                "STREAMING",
                List.of(new ConversationViewSnapshot.ViewPart("p1", "text", "hello", true, false)), Map.of());
        ConversationViewSnapshot.ViewMessage openAssistant = new ConversationViewSnapshot.ViewMessage(
                activeMessageId, "ASSISTANT", "STREAMING",
                List.of(new ConversationViewSnapshot.ViewPart(partId, "tool", "", true, false)), Map.of());
        List<ConversationViewSnapshot.ViewMessage> openMessages = new ArrayList<>(List.of(m1, openAssistant));
        ConversationViewSnapshot openSnapshot = new ConversationViewSnapshot(CID, current.version(),
                current.coveredSeq(), RUN, "RUNNING", openMessages, current.pendingCards(), current.degraded());
        Map<String, Object> openPayload = new LinkedHashMap<>();
        openPayload.put("role", "ASSISTANT");
        openPayload.put("partKind", "tool");
        openPayload.put("kind", "tool_start");
        AppendResult openAppend = this.events.append(new ConversationEventCandidate(CID, RUN, RUN_EPOCH, CLAIM_FENCE,
                "evt-h10-active-open", current.version(), "tool_start", openPayload, "delta", activeMessageId,
                partId, true, false, current.coveredSeq(), openSnapshot));
        assertThat(openAppend.eventSeq()).isEqualTo(2L);

        ConversationViewSnapshot opened = this.events.snapshot(CID);
        assertThat(messageById(opened, activeMessageId).status()).isEqualTo("STREAMING");
        ConversationViewSnapshot.ViewMessage closedAssistant = new ConversationViewSnapshot.ViewMessage(
                activeMessageId, "ASSISTANT", "CLOSED",
                List.of(new ConversationViewSnapshot.ViewPart(partId, "tool", "", false, true)), Map.of());
        List<ConversationViewSnapshot.ViewMessage> closedMessages = new ArrayList<>();
        for (ConversationViewSnapshot.ViewMessage message : opened.messages()) {
            closedMessages.add(activeMessageId.equals(message.messageId()) ? closedAssistant : message);
        }
        ConversationViewSnapshot closedSnapshot = new ConversationViewSnapshot(CID, opened.version(),
                opened.coveredSeq(), RUN, "RUNNING", closedMessages, opened.pendingCards(), opened.degraded());
        Map<String, Object> closePayload = new LinkedHashMap<>();
        closePayload.put("role", "ASSISTANT");
        closePayload.put("partKind", "tool");
        closePayload.put("kind", "tool_result");
        AppendResult closeAppend = this.events.append(new ConversationEventCandidate(CID, RUN, RUN_EPOCH, CLAIM_FENCE,
                "evt-h10-active-closed", opened.version(), "tool_result", closePayload, "delta", activeMessageId,
                partId, false, true, opened.coveredSeq(), closedSnapshot));
        assertThat(closeAppend.eventSeq()).isEqualTo(3L);

        ConversationViewSnapshot oldSnapshot = this.events.snapshot(CID);
        assertThat(messageById(oldSnapshot, activeMessageId).status()).isEqualTo("CLOSED");

        String turnId = "turn-h10-closed";
        TurnFact finalTurn = new TurnFact(turnId, 0L, this.facts.currentEpoch(CID), "req-h10-closed", NOW,
                "DONE", List.of(new MessageFact(turnId + ":m1", 0L, "assistant", "FINAL",
                        List.of(new PartFact(turnId + ":p1", 1, "text", "final after closed tool result")))));
        RunSnapshot run = runSnapshot();
        ClaimToken claim = new ClaimToken("claim-owner", CLAIM_FENCE, NOW.plusSeconds(60));
        ConversationTerminalKernel kernel = kernel();

        ConversationTerminalKernel.Result first = kernel.tryCommit(run, claim, RunSnapshot.DONE, finalTurn,
                LEASE_OWNER);

        assertThat(first.attempted()).isTrue();
        assertThat(first.committed()).as("closed active message must not be reprojected as STREAMING: "
                + first.reason()).isTrue();
        assertThat(first.commitResult()).isNotNull();
        assertThat(first.commitResult().duplicate()).isFalse();
        ConversationViewSnapshot committed = this.events.snapshot(CID);
        assertThat(messageById(committed, activeMessageId).status()).isEqualTo("CLOSED");
        assertThat(committed.messages()).extracting(ConversationViewSnapshot.ViewMessage::messageId)
                .contains(activeMessageId, turnId + ":m1");
        long eventSeq = first.commitResult().eventSeq();
        String streamKey = RedisConversationEventStore.eventsKey(CID);
        Long streamSize = this.redis.opsForStream().size(streamKey);
        String snapshotJson = this.redis.opsForValue().get(RedisConversationEventStore.snapshotKey(CID));

        ConversationTerminalKernel.Result replay = kernel.tryCommit(run, claim, RunSnapshot.DONE, finalTurn,
                LEASE_OWNER);

        assertThat(replay.attempted()).isTrue();
        assertThat(replay.committed()).isTrue();
        assertThat(replay.reason()).isEqualTo("COMMITTED");
        assertThat(replay.commitResult()).isNotNull();
        assertThat(replay.commitResult().duplicate()).isTrue();
        assertThat(replay.commitResult().eventSeq()).isEqualTo(eventSeq);
        assertThat(this.redis.opsForStream().size(streamKey)).isEqualTo(streamSize);
        assertThat(this.redis.opsForValue().get(RedisConversationEventStore.snapshotKey(CID)))
                .isEqualTo(snapshotJson);
    }

    @Test
    void applyCandidateAndActiveEventMergePreserveSameClosedSequenceStatus() {
        ConversationSnapshotProjector projector = new ConversationSnapshotProjector(this.facts, this.events);
        String messageId = "assistant-closed-sequence";
        String partId = "part-closed-sequence";

        ConversationSnapshotProjectionStep opened = appendProjectionEvent(projector, this.events.snapshot(CID),
                messageId, partId, "tool_start", Map.of("role", "ASSISTANT", "partKind", "tool"), true, false,
                "evt-status-open");
        assertProjectionStatusEquivalent(projector, opened, messageId, "STREAMING");

        ConversationSnapshotProjectionStep closed = appendProjectionEvent(projector, opened.stored(), messageId,
                partId, "tool_result", Map.of("role", "ASSISTANT", "partKind", "tool"), false, true,
                "evt-status-closed");
        assertProjectionStatusEquivalent(projector, closed, messageId, "CLOSED");

        ConversationSnapshotProjectionStep reopened = appendProjectionEvent(projector, closed.stored(), messageId,
                partId, "part_delta", Map.of("role", "ASSISTANT", "partKind", "tool", "content", "again"),
                true, false, "evt-status-reopened");
        assertProjectionStatusEquivalent(projector, reopened, messageId, "STREAMING");
    }

    private ConversationSnapshotProjectionStep appendProjectionEvent(ConversationSnapshotProjector projector,
                                                                     ConversationViewSnapshot current, String messageId,
                                                                     String partId, String kind,
                                                                     Map<String, Object> payload, boolean open,
                                                                     boolean closed, String eventId) {
        ConversationDelta delta = new ConversationDelta(CID, current.version(), 0L, RUN, kind, payload, messageId,
                partId, open, closed, "delta");
        ConversationViewSnapshot incremental = projector.applyCandidate(current, delta);
        AppendResult appended = this.events.append(new ConversationEventCandidate(CID, RUN, RUN_EPOCH, CLAIM_FENCE,
                eventId, current.version(), kind, payload, "delta", messageId, partId, open, closed,
                current.coveredSeq(), incremental));
        assertThat(appended.eventSeq()).isPositive();
        return new ConversationSnapshotProjectionStep(incremental, this.events.snapshot(CID));
    }

    private void assertProjectionStatusEquivalent(ConversationSnapshotProjector projector,
                                                  ConversationSnapshotProjectionStep step, String messageId,
                                                  String expectedStatus) {
        assertThat(messageById(step.incremental(), messageId).status()).isEqualTo(expectedStatus);
        assertThat(messageById(step.stored(), messageId).status()).isEqualTo(expectedStatus);
        assertThat(messageById(projector.project(CID), messageId).status())
                .as("mergeActiveEvents 重投影状态须与逐事件 applyCandidate 一致")
                .isEqualTo(expectedStatus);
    }

    private record ConversationSnapshotProjectionStep(ConversationViewSnapshot incremental,
                                                      ConversationViewSnapshot stored) {
    }

    @Test
    void terminalCommitPreservesEmptyMessagePartsThroughLuaEncodingAndReplay() throws Exception {
        String turnId = "turn-empty-parts";
        TurnFact finalTurn = new TurnFact(turnId, 0L, this.facts.currentEpoch(CID), "req-empty-parts", NOW,
                "FINAL", List.of(
                new MessageFact(turnId + ":m1", 0L, "assistant", "FINAL", List.of(),
                        Map.of("stopped", true)),
                new MessageFact(turnId + ":m2", 0L, "assistant", "FINAL", List.of(
                        new PartFact(turnId + ":m2:tool:1", 1, "tool_call", "start_export\u0000{}")),
                        Map.of("toolCallId", "call-empty-parts")),
                new MessageFact(turnId + ":m2:r", 0L, "tool", "FINAL", List.of(
                        new PartFact(turnId + ":m2:tool:1", 1, "tool_result",
                                "{\"ok\":true,\"outcome\":\"ok\",\"message\":\"done\"}")),
                        Map.of("toolCallId", "call-empty-parts"))));
        RunSnapshot run = runSnapshot();
        ClaimToken claim = new ClaimToken("claim-owner", CLAIM_FENCE, NOW.plusSeconds(60));
        ConversationTerminalKernel kernel = kernel();

        ConversationTerminalKernel.Result first = kernel.tryCommit(run, claim, RunSnapshot.DONE, finalTurn,
                LEASE_OWNER);

        assertThat(first.attempted()).isTrue();
        assertThat(first.committed()).isTrue();
        assertThat(first.commitResult()).isNotNull();
        assertThat(first.commitResult().duplicate()).isFalse();

        String rawFact = this.redis.opsForHash().get(ConversationFactStore.turnKey(CID, turnId), "fact").toString();
        RuntimeException loadFailure = null;
        ConversationSnapshot loaded = null;
        try {
            loaded = this.facts.load(CID);
        } catch (RuntimeException ex) {
            loadFailure = ex;
        }
        String diagnostic = "raw stored fact=" + rawFact + "; facts.load failure=" + loadFailure;
        JsonNode factJson = AiJsonUtils.OBJECT_MAPPER.readTree(rawFact);
        assertThat(factJson.path("messages").isArray()).as("messages must stay array; %s", diagnostic).isTrue();
        assertThat(factJson.path("messages").size()).isEqualTo(3);
        assertThat(factJson.path("messages").get(0).path("parts").isArray())
                .as("empty parts must stay array; %s", diagnostic).isTrue();
        assertThat(factJson.path("messages").get(0).path("parts").size()).as("empty parts; %s", diagnostic).isZero();
        assertThat(factJson.path("messages").get(1).path("parts").isArray())
                .as("non-empty parts must stay array; %s", diagnostic).isTrue();
        assertThat(factJson.path("messages").get(1).path("parts").size()).as("non-empty parts; %s", diagnostic)
                .isEqualTo(1);
        assertThat(factJson.path("messages").get(2).path("parts").size()).as("tool result parts; %s", diagnostic)
                .isEqualTo(1);
        assertThat(rawFact).as("raw JSON empty parts; %s", diagnostic).contains("\"parts\":[]");
        assertThat(loadFailure).as("facts.load must read stored turn; %s", diagnostic).isNull();
        assertThat(loaded).isNotNull();
        TurnFact storedTurn = loaded.turns().stream().filter(turn -> turnId.equals(turn.turnId()))
                .findFirst().orElseThrow();
        assertThat(storedTurn.messages()).hasSize(3);
        assertThat(storedTurn.messages().get(0).parts()).isEmpty();
        assertThat(storedTurn.messages().get(1).parts()).hasSize(1);
        assertThat(storedTurn.messages().get(2).parts()).hasSize(1);

        ConversationViewSnapshot committed = this.events.snapshot(CID);
        assertThat(committed.activeRunId()).isNull();
        assertThat(committed.runStatus()).isEqualTo("IDLE");
        assertThat(this.redis.opsForValue().get(RedisConversationEventStore.runStateKey(CID, RUN)))
                .isEqualTo(RunSnapshot.DONE);
        long eventSeq = first.commitResult().eventSeq();
        String streamKey = RedisConversationEventStore.eventsKey(CID);
        Long streamSize = this.redis.opsForStream().size(streamKey);
        String snapshotJson = this.redis.opsForValue().get(RedisConversationEventStore.snapshotKey(CID));
        String runRaw = this.redis.opsForValue().get(RedisConversationEventStore.runKey(CID, RUN));

        ConversationTerminalKernel.Result replay = kernel.tryCommit(run, claim, RunSnapshot.DONE, finalTurn,
                LEASE_OWNER);

        assertThat(replay.attempted()).isTrue();
        assertThat(replay.committed()).isTrue();
        assertThat(replay.reason()).isEqualTo("COMMITTED");
        assertThat(replay.commitResult()).isNotNull();
        assertThat(replay.commitResult().duplicate()).isTrue();
        assertThat(replay.commitResult().eventSeq()).isEqualTo(eventSeq);
        assertThat(this.redis.opsForStream().size(streamKey)).isEqualTo(streamSize);
        assertThat(this.redis.opsForValue().get(RedisConversationEventStore.snapshotKey(CID))).isEqualTo(snapshotJson);
        assertThat(this.redis.opsForValue().get(RedisConversationEventStore.runKey(CID, RUN))).isEqualTo(runRaw);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.turnKey(CID, turnId), "fact"))
                .isEqualTo(rawFact);
    }

    @Test
    void terminalCommitPreservesEmptyMessagesThroughLuaEncoding() throws Exception {
        String turnId = "turn-empty-messages";
        TurnFact finalTurn = new TurnFact(turnId, 0L, this.facts.currentEpoch(CID), "req-empty-messages", NOW,
                "FINAL", List.of());
        RunSnapshot run = runSnapshot();
        ClaimToken claim = new ClaimToken("claim-owner", CLAIM_FENCE, NOW.plusSeconds(60));

        ConversationTerminalKernel.Result result = kernel().tryCommit(run, claim, RunSnapshot.DONE, finalTurn,
                LEASE_OWNER);

        assertThat(result.attempted()).isTrue();
        assertThat(result.committed()).isTrue();
        String rawFact = this.redis.opsForHash().get(ConversationFactStore.turnKey(CID, turnId), "fact").toString();
        RuntimeException loadFailure = null;
        ConversationSnapshot loaded = null;
        try {
            loaded = this.facts.load(CID);
        } catch (RuntimeException ex) {
            loadFailure = ex;
        }
        String diagnostic = "raw stored fact=" + rawFact + "; facts.load failure=" + loadFailure;
        JsonNode factJson = AiJsonUtils.OBJECT_MAPPER.readTree(rawFact);
        assertThat(factJson.path("messages").isArray())
                .as("empty messages must stay array; %s", diagnostic).isTrue();
        assertThat(factJson.path("messages").size()).as("empty messages; %s", diagnostic).isZero();
        assertThat(rawFact).as("raw JSON empty messages; %s", diagnostic).contains("\"messages\":[]");
        assertThat(loadFailure).as("facts.load must read stored turn; %s", diagnostic).isNull();
        assertThat(loaded).isNotNull();
        TurnFact storedTurn = loaded.turns().stream().filter(turn -> turnId.equals(turn.turnId()))
                .findFirst().orElseThrow();
        assertThat(storedTurn.messages()).isEmpty();
        ConversationViewSnapshot committed = this.events.snapshot(CID);
        assertThat(committed.activeRunId()).isNull();
        assertThat(committed.runStatus()).isEqualTo("IDLE");
    }

    @Test
    void terminalCommitRejectsSentinelCollisionInFinalTurnBeforeWritingFact() throws Exception {
        String turnId = "turn-sentinel-conflict";
        String messagesSentinel = "__TERMINAL_FACT_EMPTY_MESSAGES_SENTINEL_8f3a7c__";
        String partsSentinel = "__TERMINAL_FACT_EMPTY_PARTS_SENTINEL_8f3a7c__";
        TurnFact originalTurn = new TurnFact(turnId, 1L, this.facts.currentEpoch(CID), "req-original", NOW,
                "DONE", List.of(new MessageFact("m-original", 0L, "assistant", "FINAL",
                        List.of(new PartFact("p-original", 1, "text", "original")))));
        String originalFactJson = ProtocolJson.WRITER.writeValueAsString(originalTurn);
        this.redis.opsForHash().put(ConversationFactStore.turnKey(CID, turnId), "fact", originalFactJson);
        long eventSeqBefore = Long.parseLong(String.valueOf(
                this.redis.opsForHash().get(ConversationFactStore.metaKey(CID), "eventSeq")));
        Long streamSizeBefore = this.redis.opsForStream().size(RedisConversationEventStore.eventsKey(CID));
        String snapshotBefore = this.redis.opsForValue().get(RedisConversationEventStore.snapshotKey(CID));
        String runStateBefore = this.redis.opsForValue().get(RedisConversationEventStore.runStateKey(CID, RUN));
        long factEpoch = this.facts.currentEpoch(CID);
        long factVersion = this.facts.currentFactVersion(CID);
        String eventId = "terminal-sentinel-conflict";
        this.terminalCommit.beginFinalizing(CID, RUN, RUN_EPOCH, CLAIM_FENCE, CLAIM_OWNER, LEASE_OWNER,
                eventId, "DONE", 1L);

        for (String sentinel : List.of(messagesSentinel, partsSentinel)) {
            TurnFact finalTurn = new TurnFact(turnId, 0L, factEpoch, "req-sentinel", NOW, "FINAL",
                    List.of(new MessageFact("m-sentinel", 0L, "assistant", "FINAL",
                            List.of(new PartFact("p-sentinel", 1, "text", "body")),
                            Map.of("note", sentinel))));
            ConversationViewSnapshot snapshotBase = new ConversationViewSnapshot(CID, 1L, eventSeqBefore, null,
                    "IDLE", List.of(new ConversationViewSnapshot.ViewMessage("m-sentinel", "ASSISTANT", "CLOSED",
                            List.of(new ConversationViewSnapshot.ViewPart("m-sentinel:text", "text", "body",
                                    false, true)), Map.of())), List.of(), false);
            TerminalCommitCommand command = new TerminalCommitCommand(CID, RUN, RUN_EPOCH, CLAIM_FENCE,
                    CLAIM_OWNER, LEASE_OWNER, "DONE", eventId, 1L, factEpoch, factVersion, eventSeqBefore,
                    finalTurn, List.of(), snapshotBase, Map.of("outcome", "DONE"));

            assertThatThrownBy(() -> this.terminalCommit.commit(command))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("invalid terminal commit command");
            assertThat(this.redis.opsForHash().get(ConversationFactStore.turnKey(CID, turnId), "fact"))
                    .as("original turn fact must remain unchanged for sentinel=%s", sentinel)
                    .isEqualTo(originalFactJson);
            assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(CID), "eventSeq"))
                    .isEqualTo(String.valueOf(eventSeqBefore));
            assertThat(this.redis.opsForStream().size(RedisConversationEventStore.eventsKey(CID)))
                    .isEqualTo(streamSizeBefore);
            assertThat(this.redis.opsForValue().get(RedisConversationEventStore.snapshotKey(CID)))
                    .isEqualTo(snapshotBefore);
            assertThat(this.redis.opsForValue().get(RedisConversationEventStore.runStateKey(CID, RUN)))
                    .isEqualTo(runStateBefore);
        }
    }

    @Test
    void terminalAttemptRetryRenewsMarkerTtlAndRecoversExpiredMarker() {
        String attemptKey = RedisConversationEventStore.terminalAttemptKey(CID, RUN);
        long firstTtl = this.terminalCommit.beginFinalizing(CID, RUN, RUN_EPOCH, CLAIM_FENCE,
                CLAIM_OWNER, LEASE_OWNER, "terminal-retry", "DONE", 1L);
        assertThat(firstTtl).isGreaterThanOrEqualTo(3600_000L);
        this.redis.expire(attemptKey, Duration.ofSeconds(5));
        Long shortened = this.redis.getExpire(attemptKey);
        assertThat(shortened).isNotNull().isBetween(1L, 5L);
        long retriedTtl = this.terminalCommit.beginFinalizing(CID, RUN, RUN_EPOCH, CLAIM_FENCE,
                CLAIM_OWNER, LEASE_OWNER, "terminal-retry", "DONE", 1L);
        assertThat(retriedTtl).isGreaterThanOrEqualTo(3600_000L);
        Long retriedExpire = this.redis.getExpire(attemptKey);
        assertThat(retriedExpire).isNotNull().isGreaterThanOrEqualTo(3500L);
        assertThat(this.redis.opsForHash().get(attemptKey, "ttl")).isEqualTo(String.valueOf(retriedTtl));
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(CID), "terminalAttempt"))
                .isEqualTo(RUN);

        this.redis.delete(attemptKey);
        assertThat(this.redis.hasKey(attemptKey)).isFalse();
        long recoveredTtl = this.terminalCommit.beginFinalizing(CID, RUN, RUN_EPOCH, CLAIM_FENCE,
                CLAIM_OWNER, LEASE_OWNER, "terminal-retry", "DONE", 1L);
        assertThat(recoveredTtl).isGreaterThanOrEqualTo(3600_000L);
        Long recoveredExpire = this.redis.getExpire(attemptKey);
        assertThat(recoveredExpire).isNotNull().isGreaterThanOrEqualTo(3500L);
        assertThat(this.redis.opsForHash().get(attemptKey, "terminalEventId")).isEqualTo("terminal-retry");
        assertThat(this.redis.opsForHash().get(attemptKey, "terminalOutcome")).isEqualTo("DONE");
        assertThat(this.redis.opsForHash().get(attemptKey, "ttl")).isEqualTo(String.valueOf(recoveredTtl));

        this.redis.delete(attemptKey);
        assertThatThrownBy(() -> this.terminalCommit.beginFinalizing(CID, RUN, RUN_EPOCH, CLAIM_FENCE,
                CLAIM_OWNER, LEASE_OWNER, "terminal-retry-other", "DONE", 1L))
                .isInstanceOf(FactAccessException.class);
        assertThat(this.redis.hasKey(attemptKey)).isFalse();
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(CID), "terminalAttempt"))
                .isEqualTo(RUN);
    }

    @Test
    void terminalKernelMapsToolResultAndArtifactRefThroughMapperAndResolver() throws Exception {
        TurnFact toolTurn = new TurnFact("turn-tool-history", 0L, this.facts.currentEpoch(CID), "req-tool",
                NOW, "DONE", List.of(
                new MessageFact("turn-tool-history:m2", 2L, "assistant", "FINAL",
                        List.of(new PartFact("turn-tool-history:m2:tool:1", 1, "tool_call",
                                "list_tasks\u0000{\"page\":1}")),
                        Map.of("toolCallId", "call-list")),
                new MessageFact("turn-tool-history:m2:r", 2L, "tool", "FINAL",
                        List.of(new PartFact("turn-tool-history:m2:tool:1", 1, "tool_result",
                                "{\"ok\":true,\"outcome\":\"ok\",\"retryable\":false,\"message\":\"RESULT-BODY\"}")),
                        Map.of("toolCallId", "call-list"))));
        this.facts.append(CID, toolTurn);
        ArtifactRef ref = new ArtifactRef("file-1", 3L, null, "报告.xlsx",
                "application/vnd.ms-excel", 4096L, "导出完成", null);
        this.facts.putArtifactRef(CID, ref, this.facts.currentEpoch(CID));
        TurnFact artifactTurn = new TurnFact("turn-artifact-history", 0L, this.facts.currentEpoch(CID),
                "req-artifact", NOW, "DONE", List.of(
                new MessageFact("turn-artifact-history:m2", 2L, "assistant", "FINAL",
                        List.of(new PartFact("turn-artifact-history:m2:tool:1", 1, "tool_call", "read_file\u0000{}")),
                        Map.of("toolCallId", "call-art")),
                new MessageFact("turn-artifact-history:m2:r", 2L, "tool", "FINAL",
                        List.of(new PartFact("turn-artifact-history:m2:tool:1", 1, "artifact_ref",
                                "{\"artifactId\":\"file-1\",\"version\":3}")),
                        Map.of("toolCallId", "call-art"))));
        this.facts.append(CID, artifactTurn);
        RecoveryViewMapper.ResultViewResolver resolver = (toolCallId, toolName, resultText) ->
                "call-list".equals(toolCallId)
                        ? Map.of("kind", "LIST_TASKS", "id", "rv-" + toolCallId) : Map.of();
        ClaimToken claim = new ClaimToken("claim-owner", CLAIM_FENCE, NOW.plusSeconds(60));
        TurnFact finalTurn = new TurnFact("turn-map-final", 0L, this.facts.currentEpoch(CID), "req-map-final",
                NOW, "FINAL", List.of(new MessageFact("m-map-final", 0L, "assistant", "FINAL",
                List.of(new PartFact("p-map-final", 1, "text", "final mapped")))));
        ConversationTerminalKernel.Result result = kernel(resolver).tryCommit(runSnapshot(), claim,
                RunSnapshot.DONE, finalTurn, LEASE_OWNER);
        assertThat(result.committed()).isTrue();
        ConversationViewSnapshot terminal = this.events.snapshot(CID);

        ConversationViewSnapshot.ViewMessage callMessage = messageById(terminal, "turn-tool-history:m2");
        assertThat(callMessage.role()).isEqualTo("ASSISTANT");
        ConversationViewSnapshot.ViewPart callPart = callMessage.parts().getFirst();
        assertThat(callPart.kind()).isEqualTo("tool_call");
        assertThat(callPart.partId()).isEqualTo("turn-tool-history:m2:tool:1");
        Map<String, Object> callPayload = ProtocolJson.MAP_READER.readValue(callPart.payload());
        assertThat(callPayload).containsEntry("id", "call-list")
                .containsEntry("toolCallId", "call-list")
                .containsEntry("name", "list_tasks")
                .containsEntry("arguments", "{\"page\":1}");

        ConversationViewSnapshot.ViewMessage resultMessage = messageById(terminal, "turn-tool-history:m2:r");
        assertThat(resultMessage.role()).isEqualTo("TOOL");
        assertThat(resultMessage.parts()).hasSize(1);
        ConversationViewSnapshot.ViewPart resultPart = resultMessage.parts().getFirst();
        assertThat(resultPart.kind()).isEqualTo("tool_result");
        assertThat(resultPart.partId()).isEqualTo("turn-tool-history:m2:tool:1");
        Map<String, Object> resultPayload = ProtocolJson.MAP_READER.readValue(resultPart.payload());
        assertThat(resultPayload).containsEntry("id", "call-list")
                .containsEntry("toolCallId", "call-list")
                .containsEntry("responseData", "RESULT-BODY");
        assertThat(resultPayload.get("resultView")).isEqualTo(
                Map.of("kind", "LIST_TASKS", "id", "rv-call-list"));

        ConversationViewSnapshot.ViewMessage artifactMessage = messageById(terminal, "turn-artifact-history:m2:r");
        assertThat(artifactMessage.role()).isEqualTo("TOOL");
        assertThat(artifactMessage.parts()).hasSize(1);
        ConversationViewSnapshot.ViewPart artifactPart = artifactMessage.parts().getFirst();
        assertThat(artifactPart.kind()).isEqualTo("tool_result");
        assertThat(artifactPart.partId()).isEqualTo("turn-artifact-history:m2:tool:1");
        Map<String, Object> artifactPayload = ProtocolJson.MAP_READER.readValue(artifactPart.payload());
        assertThat(artifactPayload).containsEntry("id", "call-art")
                .containsEntry("toolCallId", "call-art")
                .containsEntry("name", "read_file")
                .containsEntry("responseData", "导出完成");
        @SuppressWarnings("unchecked")
        Map<String, Object> artifactRef = (Map<String, Object>) artifactPayload.get("artifactRef");
        assertThat(artifactRef).containsEntry("artifactId", "file-1")
                .containsEntry("version", "3")
                .containsEntry("size", "4096")
                .containsEntry("name", "报告.xlsx")
                .containsEntry("mime", "application/vnd.ms-excel")
                .containsEntry("summary", "导出完成")
                .containsEntry("verifiable", false)
                .doesNotContainKeys("sha256", "preview");
        assertThat(artifactPart.payload()).doesNotContain("\"sha256\":null", "\"preview\":null");

        ConversationSnapshotProjector projector = new ConversationSnapshotProjector(this.facts, this.events,
                new RecoveryViewMapper(), resolver);
        ConversationViewSnapshot projected = projector.project(CID);
        for (String messageId : List.of("turn-tool-history:m2", "turn-tool-history:m2:r",
                "turn-artifact-history:m2", "turn-artifact-history:m2:r", "m-map-final")) {
            assertThat(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(messageById(terminal, messageId)))
                    .as("terminal vs projector canonical JSON message=%s", messageId)
                    .isEqualTo(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(
                            messageById(projected, messageId)));
        }
        assertThat(messageById(projected, "turn-tool-history:m2:r").parts().getFirst().payload())
                .isEqualTo(messageById(terminal, "turn-tool-history:m2:r").parts().getFirst().payload());
        assertThat(messageById(projected, "turn-artifact-history:m2:r").parts().getFirst().payload())
                .isEqualTo(messageById(terminal, "turn-artifact-history:m2:r").parts().getFirst().payload());
    }

    @Test
    void terminalCommitRejectsOldMessageAndOtherRunCardContentChanges() throws Exception {
        ConversationViewSnapshot.ViewMessage oldMessage = new ConversationViewSnapshot.ViewMessage("old-1",
                "ASSISTANT", "CLOSED", List.of(
                new ConversationViewSnapshot.ViewPart("call-old", "tool_call",
                        "list_tasks\u0000{}", false, true),
                new ConversationViewSnapshot.ViewPart("old-1:text", "text", "old-body", false, true)),
                Map.of("reasoningContent", "old-reasoning"));
        ConversationViewSnapshot.ViewPendingCard otherCard = new ConversationViewSnapshot.ViewPendingCard(
                "card-other", "select", "other-run", "turn-other", 1, 2, "PENDING", null, "call-other",
                NOW.toEpochMilli());
        ConversationViewSnapshot withOld = new ConversationViewSnapshot(CID, 1L, 1L, RUN, "RUNNING",
                List.of(oldMessage), List.of(otherCard), false);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", "old");
        payload.put("role", "ASSISTANT");
        payload.put("partKind", "text");
        AppendResult appended = this.events.append(new ConversationEventCandidate(CID, RUN, RUN_EPOCH,
                CLAIM_FENCE, "old-content-event", 1L, "part_delta", payload, "delta", "old-1", "p-old",
                true, false, 1L, withOld));
        assertThat(appended.eventSeq()).isEqualTo(2L);
        long factEpoch = this.facts.currentEpoch(CID);
        long factVersion = this.facts.currentFactVersion(CID);
        TurnFact finalTurn = new TurnFact("turn-old-content", 0L, factEpoch, "req-old-content", NOW, "FINAL",
                List.of(new MessageFact("m-final-content", 0L, "assistant", "FINAL",
                        List.of(new PartFact("p-final-content", 1, "text", "fresh")))));
        ConversationViewSnapshot.ViewMessage finalMessage = new ConversationViewSnapshot.ViewMessage(
                "m-final-content", "ASSISTANT", "CLOSED", List.of(new ConversationViewSnapshot.ViewPart(
                "m-final-content:text", "text", "fresh", false, true)), Map.of());
        this.terminalCommit.beginFinalizing(CID, RUN, RUN_EPOCH, CLAIM_FENCE, CLAIM_OWNER, LEASE_OWNER,
                "terminal-old-content", "DONE", 1L);
        assertOldContentRejected(finalTurn, factEpoch, factVersion, finalMessage,
                changedViewMessage(oldMessage, "ASSISTANT", "old-body-changed", "old-reasoning"));
        assertOldContentRejected(finalTurn, factEpoch, factVersion, finalMessage,
                changedViewMessage(oldMessage, "USER", "old-body", "old-reasoning"));
        assertOldContentRejected(finalTurn, factEpoch, factVersion, finalMessage,
                changedToolPayload(oldMessage, "{\"page\":2}"));
        assertOldContentRejected(finalTurn, factEpoch, factVersion, finalMessage,
                changedViewMessage(oldMessage, "ASSISTANT", "old-body", "new-reasoning"));
        assertOldContentRejected(finalTurn, factEpoch, factVersion, finalMessage, oldMessage,
                changedCard(otherCard, "other-run-2", "PENDING", null, 2, "call-other"));
        assertOldContentRejected(finalTurn, factEpoch, factVersion, finalMessage, oldMessage,
                changedCard(otherCard, "other-run", "REJECTED", null, 2, "call-other"));
        assertOldContentRejected(finalTurn, factEpoch, factVersion, finalMessage, oldMessage,
                changedCard(otherCard, "other-run", "PENDING", "APPROVED", 2, "call-other"));
        assertOldContentRejected(finalTurn, factEpoch, factVersion, finalMessage, oldMessage,
                changedCard(otherCard, "other-run", "PENDING", null, 3, "call-other"));
        assertOldContentRejected(finalTurn, factEpoch, factVersion, finalMessage, oldMessage,
                changedCard(otherCard, "other-run", "PENDING", null, 2, "call-other-2"));
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(CID), "eventSeq")).isEqualTo("2");
        assertThat(this.redis.opsForStream().size(RedisConversationEventStore.eventsKey(CID))).isEqualTo(2L);

        ConversationViewSnapshot canonical = new ConversationViewSnapshot(CID, 1L, 2L, null, "IDLE",
                List.of(oldMessage, finalMessage), List.of(otherCard), false);
        TerminalCommitCommand command = new TerminalCommitCommand(CID, RUN, RUN_EPOCH, CLAIM_FENCE,
                CLAIM_OWNER, LEASE_OWNER, "DONE", "terminal-old-content", 1L, factEpoch, factVersion, 2L,
                finalTurn, List.of(), canonical, Map.of("outcome", "DONE"));
        TerminalCommitResult committed = this.terminalCommit.commit(command);
        assertThat(committed.eventSeq()).isEqualTo(3L);
        ConversationViewSnapshot stored = this.events.snapshot(CID);
        assertThat(messageById(stored, "old-1")).isEqualTo(oldMessage);
        assertThat(stored.pendingCards()).contains(otherCard);
    }

    private void assertOldContentRejected(TurnFact finalTurn, long factEpoch, long factVersion,
                                          ConversationViewSnapshot.ViewMessage finalMessage,
                                          ConversationViewSnapshot.ViewMessage oldMessage) {
        assertOldContentRejected(finalTurn, factEpoch, factVersion, finalMessage, oldMessage, null);
    }

    private void assertOldContentRejected(TurnFact finalTurn, long factEpoch, long factVersion,
                                          ConversationViewSnapshot.ViewMessage finalMessage,
                                          ConversationViewSnapshot.ViewMessage oldMessage,
                                          ConversationViewSnapshot.ViewPendingCard card) {
        ConversationViewSnapshot.ViewPendingCard otherCard = card == null
                ? new ConversationViewSnapshot.ViewPendingCard("card-other", "select", "other-run",
                "turn-other", 1, 2, "PENDING", null, "call-other", NOW.toEpochMilli()) : card;
        ConversationViewSnapshot tampered = new ConversationViewSnapshot(CID, 1L, 2L, null, "IDLE",
                List.of(oldMessage, finalMessage), List.of(otherCard), false);
        TerminalCommitCommand command = new TerminalCommitCommand(CID, RUN, RUN_EPOCH, CLAIM_FENCE,
                CLAIM_OWNER, LEASE_OWNER, "DONE", "terminal-old-content", 1L, factEpoch, factVersion, 2L,
                finalTurn, List.of(), tampered, Map.of("outcome", "DONE"));
        assertThatThrownBy(() -> this.terminalCommit.commit(command))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(CID), "eventSeq")).isEqualTo("2");
        assertThat(this.redis.opsForStream().size(RedisConversationEventStore.eventsKey(CID))).isEqualTo(2L);
    }

    private ConversationViewSnapshot.ViewMessage changedViewMessage(
            ConversationViewSnapshot.ViewMessage source, String role, String text, String reasoning) {
        return new ConversationViewSnapshot.ViewMessage(source.messageId(), role, source.status(),
                List.of(source.parts().get(0), new ConversationViewSnapshot.ViewPart("old-1:text", "text", text,
                        false, true)), Map.of("reasoningContent", reasoning));
    }

    private ConversationViewSnapshot.ViewMessage changedToolPayload(
            ConversationViewSnapshot.ViewMessage source, String arguments) {
        return new ConversationViewSnapshot.ViewMessage(source.messageId(), source.role(), source.status(),
                List.of(new ConversationViewSnapshot.ViewPart("call-old", "tool_call",
                        "list_tasks\u0000" + arguments, false, true),
                        source.parts().get(1)), source.metadata());
    }

    private ConversationViewSnapshot.ViewPendingCard changedCard(
            ConversationViewSnapshot.ViewPendingCard source, String runId, String status, String decision,
            int version, String toolCallId) {
        return new ConversationViewSnapshot.ViewPendingCard(source.cardId(), source.type(), runId,
                source.turnId(), source.schemaVersion(), version, status, decision, toolCallId,
                source.createdAtMs());
    }

    @Test
    void terminalKernelReplayUsesStoredOriginalCommandAfterRunSwitchAndAppend() throws Exception {
        RunSnapshot run1 = runSnapshot();
        ClaimToken claim = new ClaimToken("claim-owner", CLAIM_FENCE, NOW.plusSeconds(60));
        TurnFact finalTurn = new TurnFact("turn-r4", 0L, this.facts.currentEpoch(CID), "req-r4", NOW, "FINAL",
                List.of(new MessageFact("m-r4", 0L, "assistant", "FINAL",
                        List.of(new PartFact("p-r4", 1, "text", "run1-done")))));
        ConversationTerminalKernel kernel = kernel();
        ConversationTerminalKernel.Result first = kernel.tryCommit(run1, claim, RunSnapshot.DONE, finalTurn,
                LEASE_OWNER);
        assertThat(first.committed()).isTrue();
        assertThat(first.commitResult()).isNotNull();
        assertThat(first.commitResult().duplicate()).isFalse();
        assertThat(first.commitResult().eventSeq()).isEqualTo(2L);
        String streamKey = RedisConversationEventStore.eventsKey(CID);
        assertThat(this.redis.opsForStream().size(streamKey)).isEqualTo(2L);

        String run2 = TestRunIds.of(CID, "r4-run2");
        RunSnapshot snapshot2 = runSnapshot();
        snapshot2.setRunId(run2);
        snapshot2.setTurnId(run2);
        snapshot2.setRunEpoch(RUN_EPOCH + 1L);
        snapshot2.setStatus(RunSnapshot.RUNNING);
        this.redis.opsForValue().set(RedisConversationEventStore.runKey(CID, run2),
                AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot2), Duration.ofHours(1));
        this.redis.opsForValue().set(RedisConversationEventStore.runStateKey(CID, run2), RunSnapshot.RUNNING,
                Duration.ofHours(1));
        this.redis.opsForValue().set(RedisConversationEventStore.leaseKey(CID, run2),
                (RUN_EPOCH + 1L) + "|owner-2", Duration.ofSeconds(60));
        this.redis.opsForValue().set(RedisConversationEventStore.fenceKey(CID, run2),
                String.valueOf(RUN_EPOCH + 1L), Duration.ofHours(1));
        this.redis.opsForValue().set(ClaimCoordinator.claimKey(CID), CLAIM_FENCE + "|claim-owner",
                Duration.ofSeconds(60));
        indexRun(CID, run2);
        ConversationViewSnapshot template = new ConversationViewSnapshot(CID, 1L, 2L, run2, "RUNNING",
                List.of(), List.of(), false);
        ConversationViewSnapshot switched = this.events.switchActiveRun(CID, run2, RUN_EPOCH + 1L, CLAIM_FENCE,
                1L, "RUNNING", template);
        assertThat(switched.version()).isEqualTo(2L);
        ConversationViewSnapshot run2Snapshot = this.events.snapshot(CID);
        ConversationViewSnapshot run2Next = new ConversationViewSnapshot(CID, 2L, run2Snapshot.coveredSeq(),
                run2, "RUNNING", List.of(new ConversationViewSnapshot.ViewMessage("m-run2", "ASSISTANT",
                "CLOSED", List.of(new ConversationViewSnapshot.ViewPart("m-run2:text", "text", "run2-new",
                false, true)), Map.of())), List.of(), false);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", "run2-new");
        payload.put("role", "ASSISTANT");
        payload.put("partKind", "text");
        AppendResult appended = this.events.append(new ConversationEventCandidate(CID, run2, RUN_EPOCH + 1L,
                CLAIM_FENCE, "run2-event-1", 2L, "part_delta", payload, "delta", "m-run2", "p-run2",
                true, false, run2Snapshot.coveredSeq(), run2Next));
        assertThat(appended.eventSeq()).isEqualTo(3L);
        this.facts.putPending(CID, new PendingCardFact("card-run2", "select", run2, "turn-run2",
                1, 1, PendingStatus.PENDING, null, "call-run2", NOW.toEpochMilli()), this.facts.currentEpoch(CID));
        assertThat(this.redis.opsForStream().size(streamKey)).isEqualTo(3L);

        ConversationTerminalKernel.Result replay = kernel.tryCommit(run1, null, RunSnapshot.DONE, finalTurn,
                LEASE_OWNER);
        assertThat(replay.attempted()).isTrue();
        assertThat(replay.committed()).isTrue();
        assertThat(replay.reason()).isEqualTo("COMMITTED");
        assertThat(replay.commitResult()).isNotNull();
        assertThat(replay.commitResult().duplicate()).isTrue();
        assertThat(replay.commitResult().eventSeq()).isEqualTo(2L);
        assertThat(this.redis.opsForStream().size(streamKey)).isEqualTo(3L);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(CID), "eventSeq")).isEqualTo("3");

        TurnFact changedTurn = new TurnFact("turn-r4", 0L, finalTurn.epoch(), "req-r4", NOW, "FINAL",
                List.of(new MessageFact("m-r4", 0L, "assistant", "FINAL",
                        List.of(new PartFact("p-r4", 1, "text", "changed-r4")))));
        ConversationTerminalKernel.Result conflict = kernel.tryCommit(run1, null, RunSnapshot.DONE,
                changedTurn, LEASE_OWNER);
        assertThat(conflict.attempted()).isTrue();
        assertThat(conflict.committed()).isFalse();
        assertThat(conflict.reason()).isEqualTo("CONFLICT");
        assertThat(this.redis.opsForStream().size(streamKey)).isEqualTo(3L);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(CID), "eventSeq")).isEqualTo("3");
        ConversationViewSnapshot current = this.events.snapshot(CID);
        assertThat(current.activeRunId()).isEqualTo(run2);
        assertThat(current.messages()).extracting(ConversationViewSnapshot.ViewMessage::messageId)
                .contains("m-run2");
        this.redis.delete(List.of(RedisConversationEventStore.runKey(CID, run2),
                RedisConversationEventStore.runStateKey(CID, run2),
                RedisConversationEventStore.leaseKey(CID, run2),
                RedisConversationEventStore.fenceKey(CID, run2),
                RedisConversationEventStore.ackKey(CID, run2),
                RedisConversationEventStore.terminalAttemptKey(CID, run2),
                RedisConversationEventStore.terminalReceiptKey(CID, run2)));
    }

    @Test
    void terminalCommitRejectsUnAuthorizedExtraMessagesAndCards() throws Exception {
        long factEpoch = this.facts.currentEpoch(CID);
        long factVersion = this.facts.currentFactVersion(CID);
        TurnFact finalTurn = new TurnFact("turn-extra", 0L, factEpoch, "req-extra", NOW, "FINAL",
                List.of(new MessageFact("m-final-extra", 0L, "assistant", "FINAL",
                        List.of(new PartFact("p-final-extra", 1, "text", "fresh")))));
        ConversationViewSnapshot.ViewMessage finalMessage = new ConversationViewSnapshot.ViewMessage(
                "m-final-extra", "ASSISTANT", "CLOSED", List.of(new ConversationViewSnapshot.ViewPart(
                "m-final-extra:text", "text", "fresh", false, true)), Map.of());
        this.terminalCommit.beginFinalizing(CID, RUN, RUN_EPOCH, CLAIM_FENCE, CLAIM_OWNER, LEASE_OWNER,
                "terminal-extra", "DONE", 1L);

        ConversationViewSnapshot extraMessage = new ConversationViewSnapshot(CID, 1L, 1L, null, "IDLE",
                List.of(finalMessage, new ConversationViewSnapshot.ViewMessage("m-fake", "ASSISTANT", "CLOSED",
                        List.of(new ConversationViewSnapshot.ViewPart("m-fake:text", "text", "fake", false, true)),
                        Map.of())), List.of(), false);
        assertThatThrownBy(() -> this.terminalCommit.commit(new TerminalCommitCommand(CID, RUN, RUN_EPOCH,
                CLAIM_FENCE, CLAIM_OWNER, LEASE_OWNER, "DONE", "terminal-extra", 1L, factEpoch, factVersion,
                1L, finalTurn, List.of(), extraMessage, Map.of("outcome", "DONE"))))
                .isInstanceOf(IllegalArgumentException.class);

        ConversationViewSnapshot extraThisRunCard = new ConversationViewSnapshot(CID, 1L, 1L, null, "IDLE",
                List.of(finalMessage), List.of(new ConversationViewSnapshot.ViewPendingCard("card-extra-run",
                "select", RUN, "turn-extra", 1, 1, "APPROVED", "APPROVED", "call-extra", NOW.toEpochMilli())), false);
        assertThatThrownBy(() -> this.terminalCommit.commit(new TerminalCommitCommand(CID, RUN, RUN_EPOCH,
                CLAIM_FENCE, CLAIM_OWNER, LEASE_OWNER, "DONE", "terminal-extra", 1L, factEpoch, factVersion,
                1L, finalTurn, List.of(), extraThisRunCard, Map.of("outcome", "DONE"))))
                .isInstanceOf(IllegalArgumentException.class);

        ConversationViewSnapshot extraOtherRunCard = new ConversationViewSnapshot(CID, 1L, 1L, null, "IDLE",
                List.of(finalMessage), List.of(new ConversationViewSnapshot.ViewPendingCard("card-extra-other",
                "select", "other-run", "turn-extra", 1, 1, "PENDING", null, "call-extra", NOW.toEpochMilli())), false);
        assertThatThrownBy(() -> this.terminalCommit.commit(new TerminalCommitCommand(CID, RUN, RUN_EPOCH,
                CLAIM_FENCE, CLAIM_OWNER, LEASE_OWNER, "DONE", "terminal-extra", 1L, factEpoch, factVersion,
                1L, finalTurn, List.of(), extraOtherRunCard, Map.of("outcome", "DONE"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(CID), "eventSeq")).isEqualTo("1");
        assertThat(this.redis.opsForStream().size(RedisConversationEventStore.eventsKey(CID))).isEqualTo(1L);

        this.facts.putPending(CID, new PendingCardFact("card-real", "select", "other-run", "turn-other",
                1, 1, PendingStatus.PENDING, null, "call-real", NOW.toEpochMilli()), this.facts.currentEpoch(CID));
        long epochAfterPut = this.facts.currentEpoch(CID);
        long versionAfterPut = this.facts.currentFactVersion(CID);
        ConversationViewSnapshot authorizedExtraCard = new ConversationViewSnapshot(CID, 1L, 1L, null, "IDLE",
                List.of(finalMessage), List.of(new ConversationViewSnapshot.ViewPendingCard("card-real",
                "select", "other-run", "turn-other", 1, 1, "PENDING", null, "call-real", NOW.toEpochMilli())), false);
        TerminalCommitResult committed = this.terminalCommit.commit(new TerminalCommitCommand(CID, RUN,
                RUN_EPOCH, CLAIM_FENCE, CLAIM_OWNER, LEASE_OWNER, "DONE", "terminal-extra", 1L,
                epochAfterPut, versionAfterPut, 1L, finalTurn, List.of(), authorizedExtraCard,
                Map.of("outcome", "DONE")));
        assertThat(committed.eventSeq()).isEqualTo(2L);
        ConversationViewSnapshot stored = this.events.snapshot(CID);
        assertThat(stored.pendingCards()).containsExactly(
                new ConversationViewSnapshot.ViewPendingCard("card-real", "select", "other-run", "turn-other",
                        1, 1, "PENDING", null, "call-real", NOW.toEpochMilli()));
    }

    @Test
    void terminalCommitAuthorizesExtraMessageAcrossB1TurnPages() throws Exception {
        seedRawTurns(65, 65, "m-page-65");
        try {
            long epoch = this.facts.currentEpoch(CID);
            long version = this.facts.currentFactVersion(CID);
            TurnFact finalTurn = finalTurn("turn-b1-page", "m-final-b1-page", "final-b1-page", epoch);
            ConversationViewSnapshot terminal = new ConversationViewSnapshot(CID, 1L, 1L, null, "IDLE",
                    List.of(textView("m-final-b1-page", "final-b1-page"),
                            textView("m-page-65", "page65")), List.of(), false);
            this.terminalCommit.beginFinalizing(CID, RUN, RUN_EPOCH, CLAIM_FENCE, CLAIM_OWNER, LEASE_OWNER,
                    "terminal-b1-page", "DONE", 1L);
            TerminalCommitResult result = this.terminalCommit.commit(new TerminalCommitCommand(CID, RUN,
                    RUN_EPOCH, CLAIM_FENCE, CLAIM_OWNER, LEASE_OWNER, "DONE", "terminal-b1-page", 1L,
                    epoch, version, 1L, finalTurn, List.of(), terminal, Map.of("outcome", "DONE")));
            assertThat(result.eventSeq()).isEqualTo(2L);
            assertThat(this.events.snapshot(CID).messages())
                    .extracting(ConversationViewSnapshot.ViewMessage::messageId)
                    .contains("m-page-65", "m-final-b1-page");
        } finally {
            deleteRawTurns(65);
        }
    }

    @Test
    void terminalCommitReturnsUnavailableWhenB1TurnsExceedHardCap() throws Exception {
        seedRawTurns(10001, 0, null);
        try {
            long epoch = this.facts.currentEpoch(CID);
            long version = this.facts.currentFactVersion(CID);
            TurnFact finalTurn = finalTurn("turn-b1-cap", "m-final-b1-cap", "final-b1-cap", epoch);
            ConversationViewSnapshot terminal = new ConversationViewSnapshot(CID, 1L, 1L, null, "IDLE",
                    List.of(textView("m-final-b1-cap", "final-b1-cap"),
                            textView("m-b1-cap-extra", "cap")), List.of(), false);
            this.terminalCommit.beginFinalizing(CID, RUN, RUN_EPOCH, CLAIM_FENCE, CLAIM_OWNER, LEASE_OWNER,
                    "terminal-b1-cap", "DONE", 1L);
            String snapshotBefore = this.redis.opsForValue().get(RedisConversationEventStore.snapshotKey(CID));
            String runBefore = this.redis.opsForValue().get(RedisConversationEventStore.runKey(CID, RUN));
            String runStateBefore = this.redis.opsForValue()
                    .get(RedisConversationEventStore.runStateKey(CID, RUN));
            assertThatThrownBy(() -> this.terminalCommit.commit(new TerminalCommitCommand(CID, RUN, RUN_EPOCH,
                    CLAIM_FENCE, CLAIM_OWNER, LEASE_OWNER, "DONE", "terminal-b1-cap", 1L, epoch, version, 1L,
                    finalTurn, List.of(), terminal, Map.of("outcome", "DONE"))))
                    .isInstanceOf(com.example.configmgr.common.AiStateUnavailableException.class);
            assertTerminalWritesAbsent(snapshotBefore, runBefore, runStateBefore, "1", 1L);
        } finally {
            deleteRawTurns(10001);
        }
    }

    @Test
    void terminalCommitAuthorizesExtraMessageAcrossStreamPages() throws Exception {
        seedRawStream(501, 501, "m-stream-page");
        long epoch = this.facts.currentEpoch(CID);
        long version = this.facts.currentFactVersion(CID);
        TurnFact finalTurn = finalTurn("turn-stream-page", "m-final-stream-page", "final-stream-page", epoch);
        ConversationViewSnapshot terminal = new ConversationViewSnapshot(CID, 1L, 501L, null, "IDLE",
                List.of(textView("m-final-stream-page", "final-stream-page"),
                        textView("m-stream-page", "stream-page")), List.of(), false);
        this.terminalCommit.beginFinalizing(CID, RUN, RUN_EPOCH, CLAIM_FENCE, CLAIM_OWNER, LEASE_OWNER,
                "terminal-stream-page", "DONE", 1L);
        TerminalCommitResult result = this.terminalCommit.commit(new TerminalCommitCommand(CID, RUN, RUN_EPOCH,
                CLAIM_FENCE, CLAIM_OWNER, LEASE_OWNER, "DONE", "terminal-stream-page", 1L, epoch, version, 501L,
                finalTurn, List.of(), terminal, Map.of("outcome", "DONE")));
        assertThat(result.eventSeq()).isEqualTo(502L);
        assertThat(this.redis.opsForStream().size(RedisConversationEventStore.eventsKey(CID))).isEqualTo(502L);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(CID), "eventSeq")).isEqualTo("502");
    }

    @Test
    void terminalCommitReturnsUnavailableWhenStreamExceedsHardCap() throws Exception {
        seedRawStream(10001, 10001, "m-stream-cap-extra");
        long epoch = this.facts.currentEpoch(CID);
        long version = this.facts.currentFactVersion(CID);
        TurnFact finalTurn = finalTurn("turn-stream-cap", "m-final-stream-cap", "final-stream-cap", epoch);
        ConversationViewSnapshot terminal = new ConversationViewSnapshot(CID, 1L, 10001L, null, "IDLE",
                List.of(textView("m-final-stream-cap", "final-stream-cap"),
                        textView("m-stream-cap-extra", "cap")), List.of(), false);
        this.terminalCommit.beginFinalizing(CID, RUN, RUN_EPOCH, CLAIM_FENCE, CLAIM_OWNER, LEASE_OWNER,
                "terminal-stream-cap", "DONE", 1L);
        String snapshotBefore = this.redis.opsForValue().get(RedisConversationEventStore.snapshotKey(CID));
        String runBefore = this.redis.opsForValue().get(RedisConversationEventStore.runKey(CID, RUN));
        String runStateBefore = this.redis.opsForValue()
                .get(RedisConversationEventStore.runStateKey(CID, RUN));
        assertThatThrownBy(() -> this.terminalCommit.commit(new TerminalCommitCommand(CID, RUN, RUN_EPOCH,
                CLAIM_FENCE, CLAIM_OWNER, LEASE_OWNER, "DONE", "terminal-stream-cap", 1L, epoch, version,
                10001L, finalTurn, List.of(), terminal, Map.of("outcome", "DONE"))))
                .isInstanceOf(com.example.configmgr.common.AiStateUnavailableException.class);
        assertTerminalWritesAbsent(snapshotBefore, runBefore, runStateBefore, "10001", 10001L);
    }

    @Test
    void terminalCommitRejectsLegacyPendingCreatedAtForms() throws Exception {
        String cardId = "card-legacy-created";
        long ms = NOW.toEpochMilli();
        TurnFact finalTurn = finalTurn("turn-legacy-created", "m-legacy-created", "body",
                this.facts.currentEpoch(CID));
        this.facts.putPending(CID, new PendingCardFact(cardId, "TOOL", RUN, finalTurn.turnId(), 1, 1,
                PendingStatus.PENDING, null, "call-legacy", ms), this.facts.currentEpoch(CID));
        String pendingKey = ConversationFactStore.pendingKey(CID);
        String canonical = String.valueOf(this.redis.opsForHash().get(pendingKey, cardId));
        assertThat(canonical).contains("\"createdAtMs\":" + ms);
        long epoch = this.facts.currentEpoch(CID);
        long version = this.facts.currentFactVersion(CID);
        ConversationViewSnapshot.ViewPendingCard card = new ConversationViewSnapshot.ViewPendingCard(cardId,
                "TOOL", RUN, finalTurn.turnId(), 1, 1, "APPROVED", "APPROVED", "call-legacy", ms);
        ConversationViewSnapshot terminal = new ConversationViewSnapshot(CID, 1L, 1L, null, "IDLE",
                List.of(textView("m-legacy-created", "body")), List.of(card), false);
        String eventId = "terminal-legacy-created";
        this.terminalCommit.beginFinalizing(CID, RUN, RUN_EPOCH, CLAIM_FENCE, CLAIM_OWNER, LEASE_OWNER,
                eventId, "DONE", 1L);
        List<String> badValues = List.of("\"1700000000000\"",
                "\"2026-12-14T10:00:00Z\"", "0", "-1", "1e400");
        for (String badValue : badValues) {
            this.redis.opsForHash().put(pendingKey, cardId,
                    canonical.replace("\"createdAtMs\":" + ms, "\"createdAtMs\":" + badValue));
            TerminalCommitCommand command = new TerminalCommitCommand(CID, RUN, RUN_EPOCH, CLAIM_FENCE,
                    CLAIM_OWNER, LEASE_OWNER, "DONE", eventId, 1L, epoch, version, 1L, finalTurn,
                    List.of(new TerminalCommitCommand.CardSettlement(cardId, 1, "APPROVED", "APPROVED")),
                    terminal, Map.of("outcome", "DONE"));
            assertThatThrownBy(() -> this.terminalCommit.commit(command))
                    .as("legacy createdAtMs=%s must be rejected", badValue)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        this.redis.opsForHash().put(pendingKey, cardId, canonical);
    }

    @Test
    void terminalCommitAcceptsSmallPositiveCreatedAtMs() throws Exception {
        String cardId = "card-small-positive-created";
        long ms = 1L;
        TurnFact finalTurn = finalTurn("turn-small-created", "m-small-created", "body",
                this.facts.currentEpoch(CID));
        this.facts.putPending(CID, new PendingCardFact(cardId, "TOOL", RUN, finalTurn.turnId(), 1, 1,
                PendingStatus.PENDING, null, "call-small", ms), this.facts.currentEpoch(CID));
        long epoch = this.facts.currentEpoch(CID);
        long version = this.facts.currentFactVersion(CID);
        ConversationViewSnapshot terminal = new ConversationViewSnapshot(CID, 1L, 1L, null, "IDLE",
                List.of(textView("m-small-created", "body")),
                List.of(new ConversationViewSnapshot.ViewPendingCard(cardId, "TOOL", RUN, finalTurn.turnId(),
                        1, 1, "APPROVED", "APPROVED", "call-small", ms)), false);
        String eventId = "terminal-small-created";
        this.terminalCommit.beginFinalizing(CID, RUN, RUN_EPOCH, CLAIM_FENCE, CLAIM_OWNER, LEASE_OWNER,
                eventId, "DONE", 1L);

        TerminalCommitResult committed = this.terminalCommit.commit(new TerminalCommitCommand(CID, RUN,
                RUN_EPOCH, CLAIM_FENCE, CLAIM_OWNER, LEASE_OWNER, "DONE", eventId, 1L, epoch, version, 1L,
                finalTurn, List.of(new TerminalCommitCommand.CardSettlement(cardId, 1, "APPROVED", "APPROVED")),
                terminal, Map.of("outcome", "DONE")));

        assertThat(committed.eventSeq()).isEqualTo(2L);
    }

    private void assertTerminalWritesAbsent(String snapshotBefore, String runBefore, String runStateBefore,
                                            String expectedEventSeq, long expectedStreamSize) {
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(CID), "eventSeq"))
                .isEqualTo(expectedEventSeq);
        assertThat(this.redis.opsForStream().size(RedisConversationEventStore.eventsKey(CID)))
                .isEqualTo(expectedStreamSize);
        assertThat(this.redis.opsForValue().get(RedisConversationEventStore.snapshotKey(CID)))
                .isEqualTo(snapshotBefore);
        assertThat(this.redis.opsForValue().get(RedisConversationEventStore.runKey(CID, RUN)))
                .isEqualTo(runBefore);
        assertThat(this.redis.opsForValue().get(RedisConversationEventStore.runStateKey(CID, RUN)))
                .isEqualTo(runStateBefore);
        assertThat(this.redis.hasKey(RedisConversationEventStore.terminalReceiptKey(CID, RUN))).isFalse();
    }

    private TurnFact finalTurn(String turnId, String messageId, String text, long epoch) {
        return new TurnFact(turnId, 0L, epoch, "req-" + turnId, NOW, "FINAL",
                List.of(new MessageFact(messageId, 0L, "assistant", "FINAL",
                        List.of(new PartFact(messageId + ":part", 1, "text", text)))));
    }

    private ConversationViewSnapshot.ViewMessage textView(String messageId, String text) {
        return new ConversationViewSnapshot.ViewMessage(messageId, "ASSISTANT", "CLOSED",
                List.of(new ConversationViewSnapshot.ViewPart(messageId + ":text", "text", text, false, true)),
                Map.of());
    }

    private void seedRawTurns(int count, int messageTurn, String messageId) {
        this.redis.executePipelined((RedisCallback<Object>) connection -> {
            byte[] turnsKey = utf8(ConversationFactStore.turnsKey(CID));
            for (int i = 1; i <= count; i++) {
                String turnId = "turn-raw-" + i;
                connection.execute("ZADD", turnsKey, utf8(String.valueOf(i)), utf8(turnId));
                String fact = i == messageTurn
                        ? "{\"turnId\":\"" + turnId + "\",\"messages\":[{\"messageId\":\""
                        + messageId + "\",\"role\":\"assistant\"}]}"
                        : "{\"turnId\":\"" + turnId + "\",\"messages\":[]}";
                connection.execute("HSET", utf8(ConversationFactStore.turnKey(CID, turnId)),
                        utf8("fact"), utf8(fact));
            }
            return null;
        });
    }

    private void deleteRawTurns(int count) {
        this.redis.executePipelined((RedisCallback<Object>) connection -> {
            for (int i = 1; i <= count; i++) {
                connection.execute("DEL", utf8(ConversationFactStore.turnKey(CID, "turn-raw-" + i)));
            }
            return null;
        });
    }

    private void seedRawStream(int count, int messageSeq, String messageId) {
        String streamKey = RedisConversationEventStore.eventsKey(CID);
        this.redis.delete(streamKey);
        this.redis.executePipelined((RedisCallback<Object>) connection -> {
            byte[] key = utf8(streamKey);
            for (int i = 1; i <= count; i++) {
                long seq = i;
                String mid = seq == messageSeq ? messageId : "";
                connection.execute("XADD", key, utf8(seq + "-0"),
                        utf8("seq"), utf8(String.valueOf(seq)),
                        utf8("eventId"), utf8("evt-raw-" + seq),
                        utf8("runId"), utf8(RUN),
                        utf8("version"), utf8("1"),
                        utf8("kind"), utf8("part_delta"),
                        utf8("payload"), utf8("{}"),
                        utf8("replay"), utf8("delta"),
                        utf8("messageId"), utf8(mid),
                        utf8("partId"), utf8(""),
                        utf8("open"), utf8(""),
                        utf8("closed"), utf8(""),
                        utf8("fingerprint"), utf8("fp-raw-" + seq));
            }
            return null;
        });
        this.redis.opsForHash().put(ConversationFactStore.metaKey(CID), "eventSeq", String.valueOf(count));
        this.redis.opsForValue().set(RedisConversationEventStore.snapshotKey(CID),
                RedisConversationEventStore.uiJson(new ConversationViewSnapshot(CID, 1L, count, RUN, "RUNNING",
                        List.of(), List.of(), false)), Duration.ofHours(1));
        this.redis.opsForValue().set(RedisConversationEventStore.eventTrimKey(CID), "1", Duration.ofHours(1));
    }

    @Test
    void ensureSessionMaterializesEmptySnapshotWithoutRunOrActivityRenewal() throws Exception {
        String sid = String.valueOf(900_000_000_000_000_000L
                + (Math.abs(UUID.randomUUID().getMostSignificantBits()) % 1_000_000_000_000L));
        String run = RunIds.newRunId(sid);
        List<String> cleanup = sessionKeys(sid, run);
        try {
            AiSessionService sessions = new AiSessionService(this.redis, new AiProperties());
            injectIfPresent(sessions, "conversationFactStore", this.facts);
            injectIfPresent(sessions, "conversationEventStore", this.events);
            injectIfPresent(sessions, "purgeGuard", new ConversationPurgeGuard(this.redis));

            assertThat(sessions.ensure(sid, TENANT, USER)).isFalse();
            assertThat(this.redis.hasKey(AiSessionService.keyFor(sid, TENANT, USER))).isTrue();
            assertThat(this.redis.hasKey(RedisConversationEventStore.snapshotKey(sid))).isTrue();
            assertThat(this.redis.hasKey(RedisConversationEventStore.eventsKey(sid))).isFalse();

            Map<Object, Object> meta = this.redis.opsForHash().entries(ConversationFactStore.metaKey(sid));
            assertThat(meta).isNotEmpty();
            assertThat(String.valueOf(meta.get("version"))).isEqualTo("0");
            assertThat(meta.get("eventSeq")).isNull();
            assertThat(meta.get("runVersion")).isNull();
            assertThat(meta.get("activeRunId")).isNull();
            Object activityBefore = meta.get("lastUserActivityAt");
            assertThat(activityBefore).isNotNull().isEqualTo(meta.get("createdAt"));
            assertThat(this.redis.hasKey(ConversationFactStore.throttleKey(sid))).isFalse();

            ConversationViewSnapshot snapshot = this.events.snapshot(sid);
            assertThat(snapshot.conversationId()).isEqualTo(sid);
            assertThat(snapshot.version()).isZero();
            assertThat(snapshot.coveredSeq()).isZero();
            assertThat(snapshot.activeRunId()).isNull();
            assertThat(snapshot.runStatus()).isEqualTo("IDLE");
            assertThat(snapshot.messages()).isEmpty();
            assertThat(snapshot.pendingCards()).isEmpty();
            String raw = this.redis.opsForValue().get(RedisConversationEventStore.snapshotKey(sid));
            assertThat(raw).contains("\"activeRunId\":null");
            assertThat(meta.get("eventSeq")).isNull();
            assertThat(meta.get("runVersion")).isNull();

            assertThat(sessions.ensure(sid, TENANT, USER)).isTrue();
            Map<Object, Object> metaAfter = this.redis.opsForHash().entries(ConversationFactStore.metaKey(sid));
            assertThat(metaAfter.get("lastUserActivityAt")).isEqualTo(activityBefore);
            assertThat(metaAfter.get("version")).isEqualTo("0");

            SessionActivityService activity = mock(SessionActivityService.class);
            AiController controller = controller(activity);
            ResponseEntity<?> response = controller.conversationSnapshot(sid);
            assertThat(response.getStatusCode().value()).isEqualTo(200);
            assertThat(response.getBody()).isEqualTo(snapshot);
            verify(activity).recordUserActivity(sid);

            seedCustomRun(sid, run, RUN_EPOCH, CLAIM_FENCE, "RUNNING");
            ConversationViewSnapshot switched = this.events.switchActiveRun(sid, run, RUN_EPOCH, CLAIM_FENCE,
                    0L, "RUNNING", new ConversationViewSnapshot(sid, 0L, 0L, run, "RUNNING",
                            List.of(), List.of(), false));
            assertThat(switched.version()).isEqualTo(1L);
            assertThat(switched.coveredSeq()).isZero();
            ConversationViewSnapshot active = this.events.snapshot(sid);
            assertThat(active.version()).isEqualTo(1L);
            assertThat(active.activeRunId()).isEqualTo(run);
            assertThat(active.runStatus()).isEqualTo("RUNNING");
        } finally {
            deleteKeys(cleanup);
            this.redis.opsForZSet().remove(SessionDueIndex.DUE_KEY, sid);
        }
    }

    @Test
    void snapshotReadReturnsEmptyForAnchorOnlyButRejectsPurgedOrBrokenState() {
        String sid = String.valueOf(900_000_000_000_000_000L
                + (Math.abs(UUID.randomUUID().getMostSignificantBits()) % 1_000_000_000_000L));
        List<String> cleanup = sessionKeys(sid, null);
        try {
            this.redis.opsForValue().set(AiSessionService.keyFor(sid, TENANT, USER),
                    "{\"sessionId\":\"" + sid + "\"}", Duration.ofHours(1));

            ConversationViewSnapshot empty = this.events.snapshot(sid);
            assertThat(empty.version()).isZero();
            assertThat(empty.coveredSeq()).isZero();
            assertThat(empty.activeRunId()).isNull();
            assertThat(empty.runStatus()).isEqualTo("IDLE");
            assertThat(empty.messages()).isEmpty();
            assertThat(empty.pendingCards()).isEmpty();
            assertThat(this.redis.hasKey(ConversationFactStore.metaKey(sid))).isFalse();
            assertThat(this.redis.hasKey(RedisConversationEventStore.snapshotKey(sid))).isFalse();

            SessionActivityService activity = mock(SessionActivityService.class);
            AiController controller = controller(activity);
            ResponseEntity<?> response = controller.conversationSnapshot(sid);
            assertThat(response.getStatusCode().value()).isEqualTo(200);
            assertThat(response.getBody()).isEqualTo(empty);

            this.redis.opsForValue().set(ConversationFactStore.guardKey(sid), "PURGED:1:1",
                    Duration.ofMinutes(10));
            assertThatThrownBy(() -> this.events.snapshot(sid))
                    .isInstanceOfSatisfying(FactAccessException.class,
                            ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.PURGING));
            this.redis.delete(ConversationFactStore.guardKey(sid));

            this.facts.create(sid, NOW);
            assertThatThrownBy(() -> this.events.snapshot(sid))
                    .isInstanceOf(com.example.configmgr.common.AiStateUnavailableException.class);
            this.redis.delete(List.of(ConversationFactStore.metaKey(sid),
                    ConversationFactStore.turnsKey(sid), ConversationFactStore.turnKey(sid, "__none__")));

            this.redis.delete(AiSessionService.keyFor(sid, TENANT, USER));
            assertThatThrownBy(() -> this.events.snapshot(sid))
                    .isInstanceOfSatisfying(FactAccessException.class,
                            ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.NOT_FOUND));
        } finally {
            deleteKeys(cleanup);
            this.redis.opsForZSet().remove(SessionDueIndex.DUE_KEY, sid);
        }
    }

    @Test
    void ensureSessionRepairsHalfInitializedSnapshotAfterMaterializeFailureAndKeepsPurgedRejected() {
        String sid = String.valueOf(900_000_000_000_000_000L
                + (Math.abs(UUID.randomUUID().getMostSignificantBits()) % 1_000_000_000_000L));
        String purgedSid = String.valueOf(900_000_000_000_000_000L
                + (Math.abs(UUID.randomUUID().getMostSignificantBits()) % 1_000_000_000_000L));
        List<String> cleanup = new ArrayList<>(sessionKeys(sid, null));
        cleanup.addAll(sessionKeys(purgedSid, null));
        try {
            RedisConversationEventStore spyEvents = spy(this.events);
            doThrow(new com.example.configmgr.common.AiStateUnavailableException(
                    "simulated empty snapshot failure"))
                    .doCallRealMethod()
                    .when(spyEvents).materializeEmptySnapshot(sid);
            AiSessionService sessions = new AiSessionService(this.redis, new AiProperties());
            injectIfPresent(sessions, "conversationFactStore", this.facts);
            injectIfPresent(sessions, "conversationEventStore", spyEvents);
            injectIfPresent(sessions, "purgeGuard", new ConversationPurgeGuard(this.redis));

            AiSessionService.Registration first = sessions.register(sid, TENANT, USER);
            assertThat(first).isEqualTo(AiSessionService.Registration.UNAVAILABLE);
            assertThat(this.redis.hasKey(AiSessionService.keyFor(sid, TENANT, USER))).isTrue();
            assertThat(this.redis.hasKey(ConversationFactStore.metaKey(sid))).isTrue();
            assertThat(this.redis.hasKey(RedisConversationEventStore.snapshotKey(sid))).isFalse();
            assertThat(this.redis.hasKey(RedisConversationEventStore.eventsKey(sid))).isFalse();

            SessionActivityService activity = mock(SessionActivityService.class);
            AiController controller = controller(activity);
            ResponseEntity<?> beforeRepair = controller.conversationSnapshot(sid);
            assertThat(beforeRepair.getStatusCode().value()).isEqualTo(503);

            Map<Object, Object> metaBefore = this.redis.opsForHash()
                    .entries(ConversationFactStore.metaKey(sid));
            assertThat(sessions.ensure(sid, TENANT, USER)).isTrue();
            assertThat(this.redis.hasKey(RedisConversationEventStore.snapshotKey(sid))).isTrue();
            assertThat(this.redis.hasKey(RedisConversationEventStore.eventsKey(sid))).isFalse();
            assertThat(this.redis.opsForHash().entries(ConversationFactStore.metaKey(sid)))
                    .as("重试修复 Snapshot 不得重写已存在 meta 事实").isEqualTo(metaBefore);

            ConversationViewSnapshot repaired = this.events.snapshot(sid);
            assertThat(repaired.conversationId()).isEqualTo(sid);
            assertThat(repaired.version()).isZero();
            assertThat(repaired.coveredSeq()).isZero();
            assertThat(repaired.activeRunId()).isNull();
            assertThat(repaired.runStatus()).isEqualTo("IDLE");
            assertThat(repaired.messages()).isEmpty();
            assertThat(repaired.pendingCards()).isEmpty();
            ResponseEntity<?> afterRepair = controller.conversationSnapshot(sid);
            assertThat(afterRepair.getStatusCode().value()).isEqualTo(200);
            assertThat(afterRepair.getBody()).isEqualTo(repaired);

            this.redis.opsForValue().set(AiSessionService.keyFor(purgedSid, TENANT, USER), "{}",
                    Duration.ofHours(1));
            this.redis.opsForValue().set(ConversationFactStore.guardKey(purgedSid), "PURGED:1:1",
                    Duration.ofMinutes(10));
            assertThat(sessions.ensure(purgedSid, TENANT, USER)).isTrue();
            assertThat(this.redis.hasKey(RedisConversationEventStore.snapshotKey(purgedSid))).isFalse();
            assertThat(this.redis.hasKey(ConversationFactStore.metaKey(purgedSid))).isFalse();
            assertThatThrownBy(() -> this.events.snapshot(purgedSid))
                    .isInstanceOfSatisfying(FactAccessException.class,
                            ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.PURGING));
            ResponseEntity<?> purgedResponse = controller.conversationSnapshot(purgedSid);
            assertThat(purgedResponse.getStatusCode().value()).isEqualTo(410);
        } finally {
            deleteKeys(cleanup);
            this.redis.opsForZSet().remove(SessionDueIndex.DUE_KEY, sid);
            this.redis.opsForZSet().remove(SessionDueIndex.DUE_KEY, purgedSid);
        }
    }

    @Test
    void crossRunStreamReplaysOldTerminalAndDeliversNewRunEvent() throws Exception {
        ClaimToken claim = new ClaimToken("claim-owner", CLAIM_FENCE, NOW.plusSeconds(60));
        RunSnapshot run1 = runSnapshot();
        String finalTurnId = "turn-final-r1-" + UUID.randomUUID();
        TurnFact finalTurn = new TurnFact(finalTurnId, 0L, this.facts.currentEpoch(CID), "req-final-r1", NOW,
                "FINAL", List.of(new MessageFact("m-r1-final", 0L, "assistant", "FINAL",
                        List.of(new PartFact("p-r1-final", 1, "text", "r1-final")))));
        ConversationTerminalKernel.Result terminal = kernel().tryCommit(run1, claim, RunSnapshot.DONE, finalTurn,
                LEASE_OWNER);
        assertThat(terminal.committed()).isTrue();
        assertThat(this.events.head(CID).coveredSeq()).isEqualTo(2L);

        String run2 = RunIds.newRunId(CID);
        List<String> cleanupRun = new ArrayList<>(List.of(
                RedisConversationEventStore.runKey(CID, run2),
                RedisConversationEventStore.runStateKey(CID, run2),
                RedisConversationEventStore.leaseKey(CID, run2),
                RedisConversationEventStore.fenceKey(CID, run2),
                RedisConversationEventStore.ackKey(CID, run2),
                RedisConversationEventStore.terminalAttemptKey(CID, run2),
                RedisConversationEventStore.terminalReceiptKey(CID, run2),
                ConversationFactStore.turnKey(CID, finalTurnId)));
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);
        scheduler.setRemoveOnCancelPolicy(true);
        try {
            seedCustomRun(CID, run2, RUN_EPOCH + 1L, CLAIM_FENCE, "RUNNING");
            ConversationViewSnapshot terminalSnapshot = this.events.snapshot(CID);
            ConversationViewSnapshot template = new ConversationViewSnapshot(CID, terminalSnapshot.version(),
                    terminalSnapshot.coveredSeq(), run2, "RUNNING", terminalSnapshot.messages(),
                    terminalSnapshot.pendingCards(), terminalSnapshot.degraded());
            ConversationViewSnapshot switched = this.events.switchActiveRun(CID, run2, RUN_EPOCH + 1L,
                    CLAIM_FENCE, terminalSnapshot.version(), "RUNNING", template);
            assertThat(switched.version()).isEqualTo(2L);
            assertThat(switched.coveredSeq()).isEqualTo(2L);

            ConversationEventStreamService streams = new ConversationEventStreamService(
                    this.events, scheduler, 20L, 200L);
            SessionActivityService activity = mock(SessionActivityService.class);
            AiController controller = controller(activity);
            ReflectionTestUtils.setField(controller, "conversationEventStreamService", streams);
            MockMvc mvc = AiJsonMockMvc.standaloneSetup(controller).build();

            MvcResult result = mvc.perform(get("/api/ai/conversations/{conversationId}/stream", CID)
                            .param("cursor", "1")
                            .accept(MediaType.TEXT_EVENT_STREAM))
                    .andExpect(status().isOk())
                    .andReturn();
            awaitCondition(() -> rawFrames(result).size() >= 1);
            assertThat(rawFrames(result).getFirst().path("eventSeq").asText()).isEqualTo("2");
            assertThat(rawFrames(result).getFirst().path("kind").asText()).isEqualTo("terminal");
            assertThat(streams.activeSessionCount())
                    .as("旧 run terminal 不得关闭当前新 run 代次的事件流").isEqualTo(1);

            ConversationViewSnapshot run2Snapshot = this.events.snapshot(CID);
            List<ConversationViewSnapshot.ViewMessage> messages = new ArrayList<>(run2Snapshot.messages());
            messages.add(new ConversationViewSnapshot.ViewMessage("m-run2", "ASSISTANT", "CLOSED",
                    List.of(new ConversationViewSnapshot.ViewPart("p-run2", "text", "run2-new", false, true)),
                    Map.of()));
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("content", "run2-new");
            payload.put("role", "ASSISTANT");
            payload.put("partKind", "text");
            AppendResult appended = this.events.append(new ConversationEventCandidate(CID, run2,
                    RUN_EPOCH + 1L, CLAIM_FENCE, "run2-evt-1", 2L, "part_delta", payload, "delta",
                    "m-run2", "p-run2", true, false, run2Snapshot.coveredSeq(),
                    new ConversationViewSnapshot(CID, 2L, run2Snapshot.coveredSeq(), run2, "RUNNING",
                            messages, List.of(), false)));
            assertThat(appended.eventSeq()).isEqualTo(3L);

            awaitCondition(() -> rawFrames(result).size() >= 2);
            List<JsonNode> frames = rawFrames(result);
            assertThat(frames.get(1).path("eventSeq").asText()).isEqualTo("3");
            assertThat(frames.get(1).path("runId").asText()).isEqualTo(run2);
            assertThat(frames.get(1).path("version").asText()).isEqualTo("2");
            assertThat(frames.get(1).path("kind").asText()).isEqualTo("part_delta");
            assertThat(streams.activeSessionCount()).isEqualTo(1);

            ResponseEntity<?> runSwitch = controller.conversationStream(CID, 1L, 100, null, RUN);
            assertThat(runSwitch.getStatusCode().value()).isEqualTo(503);
            assertThat(runSwitch.getHeaders().getFirst("Retry-After")).isEqualTo("1");
            assertThat(runSwitch.getHeaders().getFirst("X-High-Seq")).isNull();
            assertThat(runSwitch.getBody()).isInstanceOf(ReplayPage.class);
            assertThat(((ReplayPage) runSwitch.getBody()).status())
                    .isEqualTo(ReplayPage.ReplayStatus.RUN_SWITCH);

            ResponseEntity<?> versionMismatch = controller.conversationStream(CID, 1L, 100, 1L, null);
            assertThat(versionMismatch.getStatusCode().value()).isEqualTo(503);
            assertThat(((ReplayPage) versionMismatch.getBody()).status())
                    .isEqualTo(ReplayPage.ReplayStatus.VERSION_MISMATCH);

            result.getRequest().getAsyncContext().complete();
            awaitCondition(() -> streams.activeSessionCount() == 0);
        } finally {
            scheduler.shutdownNow();
            deleteKeys(cleanupRun);
        }
    }

    private void seedCustomRun(String conversationId, String run, long runEpoch, long claimFence,
                               String status) {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(run);
        snapshot.setTurnId(run);
        snapshot.setSessionId(conversationId);
        snapshot.setTenantId(TENANT);
        snapshot.setUserId(USER);
        snapshot.setStatus(status);
        snapshot.setRunEpoch(runEpoch);
        snapshot.setCreatedAtMs(NOW.toEpochMilli());
        snapshot.setUpdatedAtMs(NOW.toEpochMilli());
        try {
            this.redis.opsForValue().set(RedisConversationEventStore.runKey(conversationId, run),
                    AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot), Duration.ofHours(1));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
        this.redis.opsForValue().set(RedisConversationEventStore.runStateKey(conversationId, run),
                status, Duration.ofHours(1));
        this.redis.opsForValue().set(RedisConversationEventStore.leaseKey(conversationId, run),
                runEpoch + "|owner-" + run, Duration.ofSeconds(60));
        this.redis.opsForValue().set(RedisConversationEventStore.fenceKey(conversationId, run),
                String.valueOf(runEpoch), Duration.ofHours(1));
        this.redis.opsForValue().set(ClaimCoordinator.claimKey(conversationId),
                claimFence + "|claim-owner", Duration.ofSeconds(60));
        indexRun(conversationId, run);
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

    private static List<String> sessionKeys(String conversationId, String run) {
        List<String> keys = new ArrayList<>(List.of(
                AiSessionService.keyFor(conversationId, TENANT, USER),
                ConversationFactStore.metaKey(conversationId),
                ConversationFactStore.turnsKey(conversationId),
                ConversationFactStore.summaryKey(conversationId),
                ConversationFactStore.feedbackKey(conversationId),
                ConversationFactStore.pendingKey(conversationId),
                ConversationFactStore.artifactRefsKey(conversationId),
                ConversationFactStore.guardKey(conversationId),
                ConversationFactStore.throttleKey(conversationId),
                ClaimCoordinator.claimKey(conversationId),
                ClaimCoordinator.claimFenceKey(conversationId),
                RedisConversationEventStore.eventsKey(conversationId),
                RedisConversationEventStore.snapshotKey(conversationId),
                RedisConversationEventStore.eventTrimKey(conversationId),
                ConversationFactStore.runsKey(conversationId),
                ConversationFactStore.runCountKey(conversationId)));
        if (run != null) {
            keys.addAll(List.of(RedisConversationEventStore.runKey(conversationId, run),
                    RedisConversationEventStore.runStateKey(conversationId, run),
                    RedisConversationEventStore.leaseKey(conversationId, run),
                    RedisConversationEventStore.fenceKey(conversationId, run),
                    RedisConversationEventStore.ackKey(conversationId, run),
                    RedisConversationEventStore.terminalAttemptKey(conversationId, run),
                    RedisConversationEventStore.terminalReceiptKey(conversationId, run)));
        }
        return keys;
    }

    private void deleteKeys(List<String> keys) {
        if (this.redis != null && keys != null && !keys.isEmpty()) {
            this.redis.delete(keys);
        }
    }

    private static void injectIfPresent(Object target, String fieldName, Object value) {
        try {
            ReflectionTestUtils.setField(target, fieldName, value);
        } catch (IllegalArgumentException ignored) {
            // RED 前生产字段尚不存在；实现后字段必须被真实注入。
        }
    }

    private static List<JsonNode> rawFrames(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8)
                .replace("\r\n", "\n");
        List<JsonNode> parsed = new ArrayList<>();
        for (String line : body.split("\n")) {
            String value = line.trim();
            if (value.startsWith("data:")) {
                value = value.substring("data:".length()).trim();
            }
            if (value.startsWith("{")) {
                parsed.add(AiJsonUtils.OBJECT_MAPPER.readTree(value));
            }
        }
        return parsed;
    }

    private static void awaitCondition(ThrowingBooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10L);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    @FunctionalInterface
    private interface ThrowingBooleanSupplier {
        boolean getAsBoolean() throws Exception;
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private ConversationViewSnapshot.ViewMessage messageById(ConversationViewSnapshot snapshot, String messageId) {
        return snapshot.messages().stream()
                .filter(message -> messageId.equals(message.messageId()))
                .findFirst().orElseThrow();
    }

    private String partPayload(ConversationViewSnapshot snapshot, String messageId, String partId) {
        return snapshot.messages().stream().filter(message -> messageId.equals(message.messageId()))
                .flatMap(message -> message.parts().stream())
                .filter(part -> partId.equals(part.partId())).findFirst()
                .map(ConversationViewSnapshot.ViewPart::payload).orElse(null);
    }

    private ConversationTerminalKernel kernel() {
        return new ConversationTerminalKernel(this.terminalCommit, this.facts, this.events,
                new ConversationSnapshotProjector(this.facts, this.events), new RecoveryViewMapper());
    }

    private ConversationTerminalKernel kernel(RecoveryViewMapper.ResultViewResolver resolver) {
        return new ConversationTerminalKernel(this.terminalCommit, this.facts, this.events,
                new ConversationSnapshotProjector(this.facts, this.events), new RecoveryViewMapper(), resolver);
    }

    private RunSnapshot runSnapshot() {
        RunSnapshot run = new RunSnapshot();
        run.setRunId(RUN);
        run.setTurnId(RUN);
        run.setSessionId(CID);
        run.setTenantId(TENANT);
        run.setUserId(USER);
        run.setStatus(RunSnapshot.RUNNING);
        run.setRunEpoch(RUN_EPOCH);
        run.setCreatedAtMs(NOW.toEpochMilli());
        return run;
    }

    private void seedKernel() {
        Map<String, String> meta = new LinkedHashMap<>();
        meta.put("eventSeq", "0");
        meta.put("runVersion", "1");
        meta.put("activeRunId", RUN);
        meta.put("runStatus", "RUNNING");
        this.redis.opsForHash().putAll(ConversationFactStore.metaKey(CID), meta);
        RunSnapshot run = new RunSnapshot();
        run.setRunId(RUN);
        run.setTurnId(RUN);
        run.setSessionId(CID);
        run.setTenantId(TENANT);
        run.setUserId(USER);
        run.setStatus(RunSnapshot.RUNNING);
        run.setRunEpoch(RUN_EPOCH);
        run.setCreatedAtMs(NOW.toEpochMilli());
        try {
            this.redis.opsForValue().set(RedisConversationEventStore.runKey(CID, RUN),
                    AiJsonUtils.OBJECT_MAPPER.writeValueAsString(run), Duration.ofHours(1));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
        this.redis.opsForValue().set(RedisConversationEventStore.runStateKey(CID, RUN), "RUNNING",
                Duration.ofHours(1));
        this.redis.opsForValue().set(RedisConversationEventStore.leaseKey(CID, RUN),
                RUN_EPOCH + "|owner", Duration.ofSeconds(60));
        this.redis.opsForValue().set(RedisConversationEventStore.fenceKey(CID, RUN),
                String.valueOf(RUN_EPOCH), Duration.ofHours(1));
        this.redis.opsForValue().set(ClaimCoordinator.claimKey(CID),
                CLAIM_FENCE + "|claim-owner", Duration.ofSeconds(60));
        indexRun(CID, RUN);
    }

    @SuppressWarnings("unchecked")
    private AiController controller(SessionActivityService activity) {
        AiAvailability availability = mock(AiAvailability.class);
        RedisAvailability redisAvailability = mock(RedisAvailability.class);
        when(redisAvailability.isAvailable()).thenReturn(true);
        when(redisAvailability.reason()).thenReturn("test");
        when(redisAvailability.describeForResponse()).thenReturn(Map.of());
        AiController controller = new AiController(availability, mock(ObjectProvider.class),
                mock(ChatMemory.class), mock(ChatMemoryRepository.class), mock(ConfirmGate.class),
                mock(RunStore.class), mock(RunRegistry.class), mock(CancellationRegistry.class),
                redisAvailability, mock(ThreadPoolTaskExecutor.class), new AiProperties(),
                mock(org.springframework.core.env.Environment.class),
                mock(com.example.configmgr.job.service.JobWatchdog.class));
        ReflectionTestUtils.setField(controller, "conversationEventStore", this.events);
        ReflectionTestUtils.setField(controller, "conversationFactStore", this.facts);
        ReflectionTestUtils.setField(controller, "sessionActivityService", activity);
        return controller;
    }
}
