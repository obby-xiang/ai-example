package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.ProtocolJson;
import com.example.configmgr.ai.fact.ArtifactRef;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationPurgeGuard;
import com.example.configmgr.ai.fact.FactAccessException;
import com.example.configmgr.ai.fact.FeedbackFact;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.PurgeResult;
import com.example.configmgr.ai.fact.SummaryView;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.session.ConversationPurgeService;
import com.example.configmgr.ai.session.RedisSessionClock;
import com.example.configmgr.ai.session.SessionDueIndex;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.math.BigDecimal;
import java.math.BigInteger;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

class B6CoreReadSideRealRedisTest {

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

    private RedisConversationEventStore store;

    private TerminalCommit terminalCommit;

    private String cid;

    private String runId;

    private String turnId;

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
        this.store = new RedisConversationEventStore(this.redis, this.clock);
        this.terminalCommit = new TerminalCommit(this.redis, this.clock);
        this.cid = "b6-core-" + UUID.randomUUID();
        this.runId = RunIds.newRunId(this.cid);
        this.turnId = "turn-" + UUID.randomUUID();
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
    void readPathsFailClosedOnAttemptKeyOrMetaPointer() {
        this.store.append(event("pre-finalize", 0L, emptySnapshot(1L, 0L), "m1", "p1", "hello"));
        this.redis.opsForValue().set(RedisConversationEventStore.terminalAttemptKey(this.cid, this.runId),
                "attempt", Duration.ofMinutes(1));
        assertFinalizingOnAllReadPaths();

        this.redis.delete(RedisConversationEventStore.terminalAttemptKey(this.cid, this.runId));
        putMeta(this.cid, "terminalAttempt", this.runId);
        assertFinalizingOnAllReadPaths();
    }

    private void assertFinalizingOnAllReadPaths() {
        assertThatThrownBy(() -> this.store.snapshot(this.cid))
                .isInstanceOf(ConversationFinalizingException.class);
        assertThatThrownBy(() -> this.store.replay(this.cid, 0L, 10))
                .isInstanceOf(ConversationFinalizingException.class);
        ConversationSnapshotProjector projector = new ConversationSnapshotProjector(this.facts, this.store);
        assertThatThrownBy(() -> projector.project(this.cid))
                .isInstanceOf(ConversationFinalizingException.class);
        assertThatThrownBy(() -> this.store.activeRunEvents(this.cid, this.runId, 200))
                .isInstanceOf(ConversationFinalizingException.class);
        assertThatThrownBy(() -> this.store.head(this.cid))
                .isInstanceOf(ConversationFinalizingException.class);
    }

    @Test
    void activeRunEventsPaginatesBeyond200WithInterleavedRunsAndFailsClosedWhenUnprovable() throws Exception {
        String otherRun = RunIds.newRunId(this.cid);
        int seq = 0;
        int runEvents = 0;
        for (int i = 1; i <= 201; i++) {
            seq++;
            addRawEvent(seq, this.runId, "m-run", "p-" + i, "v" + i);
            runEvents++;
            seq++;
            addRawEvent(seq, otherRun, "m-other-a-" + i, "po-a-" + i, "other");
            seq++;
            addRawEvent(seq, otherRun, "m-other-b-" + i, "po-b-" + i, "other");
        }
        putMeta(this.cid, "eventSeq", String.valueOf(seq));
        this.redis.opsForValue().set(RedisConversationEventStore.eventTrimKey(this.cid), "1",
                Duration.ofMinutes(30));

        List<ConversationDelta> events = this.store.activeRunEvents(this.cid, this.runId, 200);
        assertThat(events).hasSize(runEvents);
        assertThat(events).extracting(ConversationDelta::partId).contains("p-1", "p-201");

        ConversationSnapshotProjector projector = new ConversationSnapshotProjector(this.facts, this.store);
        ConversationViewSnapshot projected = projector.project(this.cid);
        ConversationViewSnapshot.ViewMessage runMessage = projected.messages().stream()
                .filter(message -> "m-run".equals(message.messageId())).findFirst().orElseThrow();
        assertThat(runMessage.parts()).hasSize(runEvents);
        assertThat(runMessage.parts()).extracting(ConversationViewSnapshot.ViewPart::partId)
                .contains("p-1", "p-201");

        this.redis.delete(RedisConversationEventStore.eventTrimKey(this.cid));
        assertThatThrownBy(() -> this.store.activeRunEvents(this.cid, this.runId, 200))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void switchRequiresTerminalReceiptAndSteadyState() throws Exception {
        this.store.append(event("pre-finalize", 0L, emptySnapshot(1L, 0L), "m1", "p1", "hello"));
        this.redis.opsForValue().set(RedisConversationEventStore.runStateKey(this.cid, this.runId), "DONE",
                Duration.ofHours(1));
        String run2 = RunIds.newRunId(this.cid);
        seedActiveRun(this.cid, run2, 2L, CLAIM_FENCE, "RUNNING");
        ConversationViewSnapshot template = new ConversationViewSnapshot(this.cid, 1L, 1L,
                run2, "RUNNING", List.of(), List.of(), false);
        assertThatThrownBy(() -> this.store.switchActiveRun(this.cid, run2, 2L, CLAIM_FENCE,
                1L, "RUNNING", template)).isInstanceOf(FactAccessException.class);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "activeRunId"))
                .isEqualTo(this.runId);

        this.redis.opsForValue().set(RedisConversationEventStore.runStateKey(this.cid, this.runId), "RUNNING",
                Duration.ofHours(1));
        commitActiveRun();
        String snapshotKey = RedisConversationEventStore.snapshotKey(this.cid);
        String originalSnapshot = this.redis.opsForValue().get(snapshotKey);
        this.redis.opsForValue().set(snapshotKey,
                RedisConversationEventStore.uiJson(this.store.snapshot(this.cid).withPosition(1L, 1L)),
                Duration.ofHours(24));
        ConversationViewSnapshot switchedTemplate = new ConversationViewSnapshot(this.cid, 1L, 2L,
                run2, "RUNNING", List.of(), List.of(), false);
        assertThatThrownBy(() -> this.store.switchActiveRun(this.cid, run2, 2L, CLAIM_FENCE,
                1L, "RUNNING", switchedTemplate)).isInstanceOf(AiStateUnavailableException.class);

        this.redis.opsForValue().set(snapshotKey, originalSnapshot, Duration.ofHours(24));
        addRawEvent(3, this.runId, "m-extra", "p-extra", "extra");
        assertThatThrownBy(() -> this.store.switchActiveRun(this.cid, run2, 2L, CLAIM_FENCE,
                1L, "RUNNING", switchedTemplate)).isInstanceOf(AiStateUnavailableException.class);

        this.redis.delete(RedisConversationEventStore.eventTrimKey(this.cid));
        assertThatThrownBy(() -> this.store.switchActiveRun(this.cid, run2, 2L, CLAIM_FENCE,
                1L, "RUNNING", switchedTemplate)).isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void switchRejectsIdleWithoutReceiptEvenWhenTerminalFrameIsTrimmed() throws Exception {
        this.store.append(event("pre-finalize", 0L, emptySnapshot(1L, 0L), "m1", "p1", "hello"));
        commitActiveRun();
        this.redis.delete(RedisConversationEventStore.terminalReceiptKey(this.cid, this.runId));
        this.redis.delete(RedisConversationEventStore.eventsKey(this.cid));
        String run2 = RunIds.newRunId(this.cid);
        seedActiveRun(this.cid, run2, 2L, CLAIM_FENCE, "RUNNING");
        ConversationViewSnapshot template = new ConversationViewSnapshot(this.cid, 1L, 2L,
                run2, "RUNNING", List.of(), List.of(), false);
        assertThatThrownBy(() -> this.store.switchActiveRun(this.cid, run2, 2L, CLAIM_FENCE,
                1L, "RUNNING", template)).isInstanceOf(FactAccessException.class);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "activeRunId"))
                .isEqualTo("");
    }

    @Test
    void switchAllowsIdleWithValidReceiptAfterTerminalFrameExpires() throws Exception {
        this.store.append(event("pre-finalize", 0L, emptySnapshot(1L, 0L), "m1", "p1", "hello"));
        commitActiveRun();
        this.redis.delete(RedisConversationEventStore.eventsKey(this.cid));
        this.redis.delete(RedisConversationEventStore.eventTrimKey(this.cid));
        String run2 = RunIds.newRunId(this.cid);
        seedActiveRun(this.cid, run2, 2L, CLAIM_FENCE, "RUNNING");
        ConversationViewSnapshot template = new ConversationViewSnapshot(this.cid, 1L, 2L,
                run2, "RUNNING", List.of(), List.of(), false);
        ConversationViewSnapshot switched = this.store.switchActiveRun(this.cid, run2, 2L, CLAIM_FENCE,
                1L, "RUNNING", template);
        assertThat(switched.version()).isEqualTo(2L);
        assertThat(switched.coveredSeq()).isEqualTo(2L);
    }

    @Test
    void switchRejectsExpiredReceiptOutcome() throws Exception {
        this.store.append(event("pre-finalize", 0L, emptySnapshot(1L, 0L), "m1", "p1", "hello"));
        commitActiveRun();
        this.redis.opsForHash().put(RedisConversationEventStore.terminalReceiptKey(this.cid, this.runId),
                "terminalOutcome", "EXPIRED");
        String run2 = RunIds.newRunId(this.cid);
        seedActiveRun(this.cid, run2, 2L, CLAIM_FENCE, "RUNNING");
        ConversationViewSnapshot template = new ConversationViewSnapshot(this.cid, 1L, 2L,
                run2, "RUNNING", List.of(), List.of(), false);
        assertThatThrownBy(() -> this.store.switchActiveRun(this.cid, run2, 2L, CLAIM_FENCE,
                1L, "RUNNING", template)).isInstanceOf(FactAccessException.class);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "activeRunId"))
                .isEqualTo("");
    }

    @Test
    void switchAllowsFeedbackWriteAfterTerminalCommit() throws Exception {
        this.store.append(event("pre-finalize", 0L, emptySnapshot(1L, 0L), "m1", "p1", "hello"));
        commitActiveRun();
        long epochBefore = currentEpoch();
        long versionBefore = currentFactVersion();
        this.facts.putFeedback(this.cid, new FeedbackFact("fb-1", "m1", 1, "OK", NOW),
                this.facts.currentEpoch(this.cid));
        assertThat(currentEpoch()).isGreaterThan(epochBefore);
        assertThat(currentFactVersion()).isGreaterThan(versionBefore);
        assertSwitchAfterTerminalSucceeds();
    }

    @Test
    void switchAllowsSummaryWriteAfterTerminalCommit() throws Exception {
        this.store.append(event("pre-finalize", 0L, emptySnapshot(1L, 0L), "m1", "p1", "hello"));
        commitActiveRun();
        long epochBefore = currentEpoch();
        long versionBefore = currentFactVersion();
        this.redis.opsForValue().set(ConversationFactStore.compactionLeaseKey(this.cid),
                "1|summary-owner", java.time.Duration.ofMinutes(1));
        this.redis.opsForValue().set(ConversationFactStore.compactionLeaseFenceKey(this.cid),
                "1", java.time.Duration.ofMinutes(1));
        this.facts.publishSummary(this.cid, new SummaryView("s1", 1L, 1L, "hash", "deepseek", "v1",
                SummaryView.ACTIVE, 0L, 0L, NOW, "AUTO", "summary"), 0L,
                this.facts.currentEpoch(this.cid), new ClaimToken("summary-owner", 1L, NOW.plusSeconds(60)));
        assertThat(currentEpoch()).isGreaterThan(epochBefore);
        assertThat(currentFactVersion()).isGreaterThan(versionBefore);
        assertSwitchAfterTerminalSucceeds();
    }

    @Test
    void switchAllowsArtifactRefWriteAfterTerminalCommit() throws Exception {
        this.store.append(event("pre-finalize", 0L, emptySnapshot(1L, 0L), "m1", "p1", "hello"));
        commitActiveRun();
        long epochBefore = currentEpoch();
        long versionBefore = currentFactVersion();
        ArtifactRef ref = new ArtifactRef("file-1", 1L, "a".repeat(64), "report.txt", "text/plain",
                12L, "summary", null);
        this.facts.putArtifactRef(this.cid, ref, this.facts.currentEpoch(this.cid));
        assertThat(currentEpoch()).isGreaterThan(epochBefore);
        assertThat(currentFactVersion()).isGreaterThan(versionBefore);
        assertSwitchAfterTerminalSucceeds();
    }

    @Test
    void switchRejectsReceiptSequenceRelationMismatch() throws Exception {
        this.store.append(event("pre-finalize", 0L, emptySnapshot(1L, 0L), "m1", "p1", "hello"));
        commitActiveRun();
        this.redis.opsForHash().put(RedisConversationEventStore.terminalReceiptKey(this.cid, this.runId),
                "coveredSeq", "1");
        String run2 = RunIds.newRunId(this.cid);
        seedActiveRun(this.cid, run2, 2L, CLAIM_FENCE, "RUNNING");
        ConversationViewSnapshot template = new ConversationViewSnapshot(this.cid, 1L, 2L,
                run2, "RUNNING", List.of(), List.of(), false);
        assertThatThrownBy(() -> this.store.switchActiveRun(this.cid, run2, 2L, CLAIM_FENCE,
                1L, "RUNNING", template)).isInstanceOf(FactAccessException.class);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "activeRunId"))
                .isEqualTo("");
    }

    private void assertSwitchAfterTerminalSucceeds() {
        String run2 = RunIds.newRunId(this.cid);
        seedActiveRun(this.cid, run2, 2L, CLAIM_FENCE, "RUNNING");
        ConversationViewSnapshot template = new ConversationViewSnapshot(this.cid, 1L, 2L,
                run2, "RUNNING", List.of(), List.of(), false);
        ConversationViewSnapshot switched = this.store.switchActiveRun(this.cid, run2, 2L, CLAIM_FENCE,
                1L, "RUNNING", template);
        assertThat(switched.version()).isEqualTo(2L);
        assertThat(switched.coveredSeq()).isEqualTo(2L);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "activeRunId"))
                .isEqualTo(run2);
    }

    @Test
    void trimValidatesFullSteadyStateBeforeDeletingAnything() {
        ConversationViewSnapshot snapshot = emptySnapshot(1L, 0L);
        for (int i = 1; i <= 3; i++) {
            AppendResult result = this.store.append(event("trim-" + i, i - 1L, snapshot, "m1", "p1", "v" + i));
            assertThat(result.eventSeq()).isEqualTo(i);
            snapshot = this.store.snapshot(this.cid);
        }
        String streamKey = RedisConversationEventStore.eventsKey(this.cid);
        String trimKey = RedisConversationEventStore.eventTrimKey(this.cid);
        this.redis.opsForValue().set(trimKey, "0", Duration.ofMinutes(30));
        assertThatThrownBy(() -> this.store.trim(this.cid, 10))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(this.redis.opsForStream().size(streamKey)).isEqualTo(3L);

        this.redis.opsForValue().set(trimKey, "1", Duration.ofMinutes(30));
        assertThat(this.store.trim(this.cid, 2)).isEqualTo(2L);
        assertThat(this.redis.opsForStream().size(streamKey)).isEqualTo(2L);
        this.redis.opsForValue().set(trimKey, "1", Duration.ofMinutes(30));
        assertThatThrownBy(() -> this.store.trim(this.cid, 10))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(this.redis.opsForStream().size(streamKey)).isEqualTo(2L);
        assertThatThrownBy(() -> this.store.trim(this.cid, 1))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(this.redis.opsForStream().size(streamKey)).isEqualTo(2L);

        this.redis.opsForValue().set(trimKey, "2", Duration.ofMinutes(30));
        putMeta(this.cid, "eventSeq", "4");
        assertThatThrownBy(() -> this.store.trim(this.cid, 1))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(this.redis.opsForStream().size(streamKey)).isEqualTo(2L);

        putMeta(this.cid, "eventSeq", "3");
        String snapshotKey = RedisConversationEventStore.snapshotKey(this.cid);
        this.redis.opsForValue().set(snapshotKey,
                RedisConversationEventStore.uiJson(this.store.snapshot(this.cid).withPosition(1L, 2L)),
                Duration.ofHours(24));
        assertThatThrownBy(() -> this.store.trim(this.cid, 1))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(this.redis.opsForStream().size(streamKey)).isEqualTo(2L);
    }

    @Test
    void deleteRunPurgeAndFactPurgeClearKernelPerRunKeys() throws Exception {
        this.store.append(event("pre-delete", 0L, emptySnapshot(1L, 0L), "m1", "p1", "hello"));
        String attemptKey = RedisConversationEventStore.terminalAttemptKey(this.cid, this.runId);
        String receiptKey = RedisConversationEventStore.terminalReceiptKey(this.cid, this.runId);
        String ackKey = RedisConversationEventStore.ackKey(this.cid, this.runId);
        this.redis.opsForValue().set(attemptKey, "attempt", Duration.ofMinutes(1));
        this.redis.opsForValue().set(receiptKey, "receipt", Duration.ofMinutes(1));

        RunStore runs = new RunStore(this.redis, new AiProperties());
        runs.deleteRun(this.runId);
        assertThat(this.redis.hasKey(attemptKey)).isFalse();
        assertThat(this.redis.hasKey(receiptKey)).isFalse();
        assertThat(this.redis.hasKey(ackKey)).isFalse();
    }

    @Test
    void purgeServiceCleansRuntimeAndKernelKeysThroughUnifiedRunIndex() throws Exception {
        this.store.append(event("pre-purge", 0L, emptySnapshot(1L, 0L), "m1", "p1", "hello"));
        String attemptKey = RedisConversationEventStore.terminalAttemptKey(this.cid, this.runId);
        String receiptKey = RedisConversationEventStore.terminalReceiptKey(this.cid, this.runId);
        String ackKey = RedisConversationEventStore.ackKey(this.cid, this.runId);
        this.redis.opsForValue().set(attemptKey, "attempt", Duration.ofMinutes(1));
        this.redis.opsForValue().set(receiptKey, "receipt", Duration.ofMinutes(1));

        RunStore runs = spy(new RunStore(this.redis, new AiProperties()));
        doAnswer(invocation -> null).when(runs).alignRunDiscoveryTtlToGuard(this.cid);
        when(runs.readRunIndexPage(this.cid, "close-active-runs", null, 100))
                .thenReturn(new RunStore.SessionRunPage(0L, true, List.of()));
        ConversationPurgeGuard guard = mock(ConversationPurgeGuard.class);
        long epoch = this.facts.currentEpoch(this.cid);
        when(guard.acquire(anyString(), anyLong(), anyLong(), any(Duration.class)))
                .thenReturn(new ConversationPurgeGuard.AcquireResult(1,
                        new ConversationPurgeGuard.GuardState("PURGING", epoch, TENANT)));
        when(guard.finish(this.cid, epoch, TENANT)).thenReturn(true);
        SessionDueIndex due = mock(SessionDueIndex.class);
        when(due.remove(this.cid)).thenReturn(true);
        RedisSessionClock purgeClock = mock(RedisSessionClock.class);
        when(purgeClock.now()).thenReturn(NOW.plusSeconds(10));
        when(purgeClock.nowMillis()).thenReturn(NOW.plusSeconds(10).toEpochMilli());
        ConversationPurgeService service = new ConversationPurgeService(this.redis, this.facts, guard, runs,
                mock(RecoveryCoordinator.class), due, purgeClock);
        this.redis.opsForHash().delete(ConversationFactStore.metaKey(this.cid), "activeRunId", "terminalAttempt");
        this.redis.opsForZSet().remove(SessionDueIndex.DUE_KEY, this.cid);

        ConversationPurgeService.PurgeOutcome outcome = service.purge(this.cid,
                new TenantUser(TENANT, USER), epoch, NOW.minusSeconds(1), true);

        assertThat(outcome.status()).as(outcome.toString())
                .isEqualTo(ConversationPurgeService.PurgeOutcome.Status.COMPLETED);
        assertThat(this.redis.hasKey(attemptKey)).isFalse();
        assertThat(this.redis.hasKey(receiptKey)).isFalse();
        assertThat(this.redis.hasKey(ackKey)).isFalse();
        assertThat(this.redis.hasKey(RedisConversationEventStore.eventsKey(this.cid))).isFalse();
        assertThat(this.redis.hasKey(RedisConversationEventStore.snapshotKey(this.cid))).isFalse();
        assertThat(this.redis.hasKey(RedisConversationEventStore.eventTrimKey(this.cid))).isFalse();
    }

    @Test
    void factPurgeRejectsResidualRunsAndPreservesKernelKeys() throws Exception {
        this.store.append(event("pre-fact-purge", 0L, emptySnapshot(1L, 0L), "m1", "p1", "hello"));
        String attemptKey = RedisConversationEventStore.terminalAttemptKey(this.cid, this.runId);
        String receiptKey = RedisConversationEventStore.terminalReceiptKey(this.cid, this.runId);
        String ackKey = RedisConversationEventStore.ackKey(this.cid, this.runId);
        this.redis.opsForValue().set(attemptKey, "attempt", Duration.ofMinutes(1));
        this.redis.opsForValue().set(receiptKey, "receipt", Duration.ofMinutes(1));
        long epoch = this.facts.currentEpoch(this.cid);
        try (RequestContextUtils.SafeCloseable system =
                     RequestContextUtils.useContext(TENANT, TenantUser.SYSTEM_USER_ID)) {
            PurgeResult result = this.facts.delete(this.cid, epoch);
            assertThat(result.completed()).isFalse();
            assertThat(result.phase()).isEqualTo("runKeys");
        }
        assertThat(this.redis.hasKey(attemptKey)).isTrue();
        assertThat(this.redis.hasKey(receiptKey)).isTrue();
        assertThat(this.redis.hasKey(ackKey)).isTrue();
        assertThat(this.redis.hasKey(ConversationFactStore.metaKey(this.cid))).isTrue();
    }

    @Test
    void canonicalJsonUsesProtocolWriterAndSerializationFailureFailsClosed() throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", "  spaced  ");
        payload.put("role", "ASSISTANT");
        payload.put("partKind", "text");
        payload.put("big", new BigInteger("900719925474099312345678901"));
        payload.put("decimal", new BigDecimal("1.2300"));
        ConversationEventCandidate candidate = new ConversationEventCandidate(this.cid, this.runId,
                RUN_EPOCH, CLAIM_FENCE, "protocol-json", 1L, "part_delta", payload, "delta",
                "m1", "p1", true, false, 0L, emptySnapshot(1L, 0L));
        this.store.append(candidate);
        String rawPayload = rawStreamPayload();
        assertThat(rawPayload).isEqualTo(ProtocolJson.WRITER.writeValueAsString(payload));
        assertThat(rawPayload).contains("900719925474099312345678901").doesNotContain("\"900719925474099312345678901\"");
        assertThat(rawPayload).contains("1.2300").doesNotContain("\"1.2300\"");
        ReplayPage page = this.store.replay(this.cid, 0L, 10);
        assertThat(page.events()).hasSize(1);
        assertThat(page.events().getFirst().payload().get("content")).isEqualTo("  spaced  ");

        Map<String, Object> self = new LinkedHashMap<>();
        self.put("id", "call-self");
        self.put("self", self);
        assertThatThrownBy(() -> RedisConversationEventStore.json(self))
                .isInstanceOf(AiStateUnavailableException.class);
        ConversationEventCandidate cyclic = new ConversationEventCandidate(this.cid, this.runId,
                RUN_EPOCH, CLAIM_FENCE, "cyclic", 1L, "part_delta", self, "delta",
                "m1", "p1", true, false, 1L, this.store.snapshot(this.cid));
        assertThatThrownBy(() -> this.store.append(cyclic))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(this.redis.opsForStream().size(RedisConversationEventStore.eventsKey(this.cid))).isEqualTo(1L);

        RecoveryViewMapper badMapper = new RecoveryViewMapper() {
            @Override
            public List<Map<String, Object>> mapTurns(List<TurnFact> turns, ResultViewResolver resolver) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("entryId", "m-bad");
                item.put("type", "ASSISTANT");
                item.put("text", "");
                item.put("toolCalls", List.of(self));
                return List.of(item);
            }
        };
        ConversationSnapshotProjector badProjector = new ConversationSnapshotProjector(
                this.facts, this.store, badMapper, RecoveryViewMapper.NO_RESULT_VIEW);
        assertThatThrownBy(() -> badProjector.project(this.cid))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(this.redis.hasKey(RedisConversationEventStore.snapshotKey(this.cid))).isTrue();
    }

    @Test
    void snapshotAndSseEnvelopeUseAiJsonUtilsDisplaySemantics() throws Exception {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("big", 9007199254740993L);
        metadata.put("decimal", new BigDecimal("1.2300"));
        metadata.put("nullable", null);
        metadata.put("spaced", "  keep  ");
        ConversationViewSnapshot snapshot = new ConversationViewSnapshot(this.cid, 1L, 1L,
                this.runId, "RUNNING", List.of(new ConversationViewSnapshot.ViewMessage("m1", "ASSISTANT",
                "CLOSED", List.of(new ConversationViewSnapshot.ViewPart("p1", "text", "hello", false, true)),
                metadata)), List.of(), false);
        String template = RedisConversationEventStore.snapshotTemplate(snapshot);
        ConversationViewSnapshot rendered = new ConversationViewSnapshot(this.cid,
                RedisConversationEventStore.VERSION_SENTINEL,
                RedisConversationEventStore.COVERED_SENTINEL, this.runId, "RUNNING",
                snapshot.messages(), snapshot.pendingCards(), snapshot.degraded());
        assertThat(template).isEqualTo(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(rendered));
        assertThat(template).contains("\"version\":\"876543210987654321\"")
                .contains("\"big\":\"9007199254740993\"")
                .contains("\"decimal\":\"1.23\"")
                .doesNotContain("1.2300")
                .doesNotContain("\"nullable\":null");

        ConversationViewSnapshot idle = new ConversationViewSnapshot(this.cid, 1L, 1L,
                null, "IDLE", List.of(), List.of(), false);
        String idleTemplate = RedisConversationEventStore.snapshotTemplate(idle);
        assertThat(idleTemplate).contains("\"activeRunId\":null");

        ConversationViewSnapshot trimmed = this.store.readSnapshotJson(
                "{\"conversationId\":\"" + this.cid + "\",\"version\":\"1\",\"coveredSeq\":\"1\","
                        + "\"runStatus\":\"IDLE\",\"messages\":[{\"messageId\":\"m1\",\"role\":\"ASSISTANT\","
                        + "\"status\":\"CLOSED\",\"parts\":[{\"partId\":\"p1\",\"kind\":\"text\","
                        + "\"payload\":\"  display  \",\"open\":false,\"closed\":true}],\"metadata\":{}}],"
                        + "\"pendingCards\":[]}");
        assertThat(trimmed.activeRunId()).isNull();
        assertThat(trimmed.version()).isEqualTo(1L);
        assertThat(trimmed.messages().getFirst().parts().getFirst().payload()).isEqualTo("display");
        assertThatThrownBy(() -> this.store.readSnapshotJson("{invalid"))
                .isInstanceOf(AiStateUnavailableException.class);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("longValue", 9007199254740993L);
        payload.put("decimal", new BigDecimal("1.2300"));
        payload.put("nullable", null);
        payload.put("spaced", "  keep  ");
        ConversationEventCandidate candidate = new ConversationEventCandidate(this.cid, this.runId,
                RUN_EPOCH, CLAIM_FENCE, "sse-delta", 1L, "context_updated", payload,
                null, null, null, null, null, 0L, emptySnapshot(1L, 0L));
        AppendResult result = this.store.append(candidate);
        ConversationDelta expectedDelta = new ConversationDelta(this.cid, 1L, 1L, this.runId,
                "context_updated", payload, null, null, null, null, null);
        assertThat(result.deltaJson())
                .isEqualTo(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(expectedDelta));
        assertThat(result.deltaJson()).contains("\"eventSeq\":\"1\"")
                .contains("\"version\":\"1\"")
                .contains("\"longValue\":\"9007199254740993\"")
                .contains("\"decimal\":\"1.23\"")
                .doesNotContain("1.2300")
                .doesNotContain("\"messageId\"")
                .doesNotContain("\"partId\"")
                .doesNotContain("\"nullable\":null");

        Map<String, Object> failureMetadata = new LinkedHashMap<>();
        failureMetadata.put("broken", new Object() {
            public String getExplode() {
                throw new IllegalStateException("serialization failure");
            }
        });
        ConversationViewSnapshot failureSnapshot = new ConversationViewSnapshot(this.cid, 1L, 1L,
                this.runId, "RUNNING", List.of(new ConversationViewSnapshot.ViewMessage("m-bad",
                "ASSISTANT", "CLOSED", List.of(), failureMetadata)), List.of(), false);
        assertThatThrownBy(() -> RedisConversationEventStore.snapshotTemplate(failureSnapshot))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void projectorToolPayloadsUseAiJsonUtilsDisplaySemantics() throws Exception {
        RecoveryViewMapper displayMapper = new RecoveryViewMapper() {
            @Override
            public List<Map<String, Object>> mapTurns(List<TurnFact> turns, ResultViewResolver resolver) {
                Map<String, Object> call = new LinkedHashMap<>();
                call.put("id", "call-1");
                call.put("longValue", 9007199254740993L);
                call.put("decimal", new BigDecimal("1.2300"));
                call.put("nullable", null);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("entryId", "m-ui");
                item.put("type", "ASSISTANT");
                item.put("text", "");
                item.put("toolCalls", List.of(call));
                return List.of(item);
            }
        };
        ConversationSnapshotProjector projector = new ConversationSnapshotProjector(
                this.facts, this.store, displayMapper, RecoveryViewMapper.NO_RESULT_VIEW);
        ConversationViewSnapshot projected = projector.project(this.cid);
        String payload = projected.messages().getFirst().parts().getFirst().payload();
        Map<String, Object> expected = new LinkedHashMap<>();
        expected.put("id", "call-1");
        expected.put("longValue", 9007199254740993L);
        expected.put("decimal", new BigDecimal("1.2300"));
        expected.put("nullable", null);
        assertThat(payload).isEqualTo(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(expected));
        assertThat(payload).contains("\"longValue\":\"9007199254740993\"").contains("\"decimal\":\"1.23\"")
                .doesNotContain("1.2300").doesNotContain("\"nullable\":null");
    }

    @Test
    void streamTtlIsIndependentOneHourAndNakedSnapshotTrimAreRepaired() throws Exception {
        this.facts.append(this.cid, new TurnFact(this.turnId, 0L, this.facts.currentEpoch(this.cid),
                "req-touch", NOW, "DONE", List.of()));
        this.store.append(event("ttl-1", 0L, emptySnapshot(1L, 0L), "m1", "p1", "hello"));
        String streamKey = RedisConversationEventStore.eventsKey(this.cid);
        String snapshotKey = RedisConversationEventStore.snapshotKey(this.cid);
        String trimKey = RedisConversationEventStore.eventTrimKey(this.cid);
        String ackKey = RedisConversationEventStore.ackKey(this.cid, this.runId);
        Long streamTtl = this.redis.getExpire(streamKey);
        assertThat(streamTtl).isNotNull().isBetween(3500L, 3600L);
        assertThat(this.redis.getExpire(snapshotKey)).isNotNull().isGreaterThan(80000L);
        assertThat(this.redis.getExpire(trimKey)).isNotNull().isGreaterThan(80000L);
        assertThat(this.redis.getExpire(ackKey)).isNotNull().isGreaterThan(80000L);

        this.redis.persist(snapshotKey);
        this.redis.persist(trimKey);
        assertThat(this.redis.getExpire(snapshotKey)).isEqualTo(-1L);
        assertThat(this.redis.getExpire(trimKey)).isEqualTo(-1L);
        ConversationFactStore.TouchResult repaired = this.facts.touchActivity(this.cid,
                NOW.plusSeconds(5), NOW.plusSeconds(5));
        assertThat(repaired.outcome()).isEqualTo(ConversationFactStore.TouchOutcome.RENEWED);
        assertThat(this.redis.getExpire(snapshotKey)).isNotNull().isGreaterThan(80000L);
        assertThat(this.redis.getExpire(trimKey)).isNotNull().isGreaterThan(80000L);
        assertThat(this.redis.getExpire(streamKey)).isNotNull().isLessThanOrEqualTo(3600L);

        this.facts.releaseActivityThrottle(this.cid, repaired.throttleToken());
        this.redis.expire(snapshotKey, Duration.ofSeconds(5));
        this.redis.expire(trimKey, Duration.ofSeconds(5));
        Long shortSnapshot = this.redis.getExpire(snapshotKey);
        Long shortTrim = this.redis.getExpire(trimKey);
        ConversationFactStore.TouchResult extended = this.facts.touchActivity(this.cid,
                NOW.plusSeconds(10), NOW.plusSeconds(10));
        assertThat(extended.outcome()).isEqualTo(ConversationFactStore.TouchOutcome.RENEWED);
        assertThat(this.redis.getExpire(snapshotKey)).isGreaterThan(shortSnapshot + 60L);
        assertThat(this.redis.getExpire(trimKey)).isGreaterThan(shortTrim + 60L);

        this.redis.persist(streamKey);
        assertThat(this.redis.getExpire(streamKey)).isEqualTo(-1L);
        this.store.append(event("ttl-2", 1L, this.store.snapshot(this.cid), "m1", "p1", "world"));
        assertThat(this.redis.getExpire(streamKey)).isNotNull().isBetween(3500L, 3600L);
    }

    @Test
    void terminalAttemptTtlIsNotShorterThanRunRecord() throws Exception {
        this.redis.opsForHash().put(ConversationFactStore.metaKey(this.cid), "expiresAt",
                String.valueOf(NOW.plusSeconds(600).toEpochMilli()));
        String runKey = RedisConversationEventStore.runKey(this.cid, this.runId);
        String runJson = this.redis.opsForValue().get(runKey);
        this.redis.opsForValue().set(runKey, runJson, Duration.ofHours(5));
        String eventId = "terminal-ttl:" + this.runId;
        long attemptTtl = this.terminalCommit.beginFinalizing(this.cid, this.runId, RUN_EPOCH, CLAIM_FENCE,
                "claim-owner", "owner-" + this.runId, eventId, "DONE", 1L);
        assertThat(attemptTtl).isGreaterThan(0L);
        Long attemptExpire = this.redis.getExpire(RedisConversationEventStore.terminalAttemptKey(this.cid, this.runId));
        Long runExpire = this.redis.getExpire(runKey);
        assertThat(attemptExpire).isNotNull().isGreaterThanOrEqualTo(3600L);
        assertThat(runExpire).isNotNull();
        assertThat(attemptExpire).isGreaterThanOrEqualTo(runExpire - 1L);
    }

    @Test
    void viewPartEmptyNullPayloadNormalizeAndNonEmptyPayloadsRemainUnchanged() throws Exception {
        ConversationViewSnapshot.ViewPart empty = new ConversationViewSnapshot.ViewPart(
                "p-empty", "tool", "", true, false);
        assertThat(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(empty)).contains("\"payload\":\"\"");
        ConversationViewSnapshot.ViewPart decoded = AiJsonUtils.OBJECT_MAPPER.readValue(
                AiJsonUtils.OBJECT_MAPPER.writeValueAsString(empty),
                ConversationViewSnapshot.ViewPart.class);
        assertThat(decoded.payload()).isEmpty();
        assertThat(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(decoded)).contains("\"payload\":\"\"");

        ConversationViewSnapshot.ViewPart fromNull = new ConversationViewSnapshot.ViewPart(
                "p-null", "tool", null, true, false);
        assertThat(fromNull.payload()).isEmpty();
        assertThat(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(fromNull)).contains("\"payload\":\"\"");

        ConversationViewSnapshot.ViewPart text = new ConversationViewSnapshot.ViewPart(
                "p-text", "text", "正文", false, true);
        assertThat(text.payload()).isEqualTo("正文");
        assertThat(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(text)).contains("\"payload\":\"正文\"");

        ConversationViewSnapshot.ViewPart toolArgs = new ConversationViewSnapshot.ViewPart(
                "p-tool", "tool_call", "{\"id\":\"call-1\"}", false, true);
        assertThat(toolArgs.payload()).isEqualTo("{\"id\":\"call-1\"}");
        assertThat(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(toolArgs))
                .contains("\"payload\":\"{\\\"id\\\":\\\"call-1\\\"}\"");
    }

    @Test
    void toolStartOpenPartPayloadSurvivesProjectionAndSnapshotJsonRoundTrip() throws Exception {
        Map<String, Object> toolStart = new LinkedHashMap<>();
        toolStart.put("partKind", "tool");
        toolStart.put("role", "ASSISTANT");
        toolStart.put("toolKind", "BACKEND");
        toolStart.put("status", "running");
        toolStart.put("toolCallId", "call-stub-1");
        ConversationEventCandidate candidate = new ConversationEventCandidate(this.cid, this.runId,
                RUN_EPOCH, CLAIM_FENCE, "tool-start-empty", 1L, "tool_start", toolStart, "delta",
                "assistant-" + this.runId, "call-stub-1", true, false, 0L, emptySnapshot(1L, 0L));
        this.store.append(candidate);

        ConversationSnapshotProjector projector = new ConversationSnapshotProjector(this.facts, this.store);
        ConversationViewSnapshot projected = projector.project(this.cid);
        ConversationViewSnapshot.ViewPart part = projected.messages().getFirst().parts().getFirst();
        assertThat(part.partId()).isEqualTo("call-stub-1");
        assertThat(part.kind()).isEqualTo("tool");
        Map<String, Object> projectedPayload = ProtocolJson.MAP_READER.readValue(part.payload());
        assertThat(projectedPayload).containsEntry("id", "call-stub-1")
                .containsEntry("toolCallId", "call-stub-1");
        assertThat(part.open()).isTrue();
        assertThat(part.closed()).isFalse();

        String stored = RedisConversationEventStore.snapshotTemplate(projected);
        assertThat(stored).contains("toolCallId").doesNotContain("\"payload\":\"\"");
        ConversationViewSnapshot decoded = this.store.readSnapshotJson(stored);
        ConversationViewSnapshot.ViewPart decodedPart = decoded.messages().getFirst().parts().getFirst();
        Map<String, Object> decodedPayload = ProtocolJson.MAP_READER.readValue(decodedPart.payload());
        assertThat(decodedPayload).isEqualTo(projectedPayload);
        assertThat(decodedPart.open()).isTrue();
        assertThat(decodedPart.closed()).isFalse();
        String response = RedisConversationEventStore.uiJson(decoded);
        assertThat(response).contains("toolCallId").doesNotContain("\"payload\":\"\"");
    }

    private void commitActiveRun() throws Exception {
        ConversationViewSnapshot current = this.store.snapshot(this.cid);
        long factEpoch = currentEpoch();
        long factVersion = currentFactVersion();
        String finalTurnId = "turn-final-" + UUID.randomUUID();
        this.cleanupKeys.add(ConversationFactStore.turnKey(this.cid, finalTurnId));
        TurnFact finalTurn = new TurnFact(finalTurnId, 0L, factEpoch, "req-final", NOW, "FINAL",
                List.of(new MessageFact("m-final", 0L, "assistant", "FINAL",
                        List.of(new PartFact("p-final", 1, "text", "final")))));
        List<ConversationViewSnapshot.ViewMessage> messages = new ArrayList<>(current.messages());
        messages.add(new ConversationViewSnapshot.ViewMessage("m-final", "ASSISTANT", "CLOSED",
                List.of(new ConversationViewSnapshot.ViewPart("m-final:text", "text", "final", false, true)),
                Map.of()));
        ConversationViewSnapshot terminalSnapshot = new ConversationViewSnapshot(this.cid,
                current.version(), current.coveredSeq(), null, "IDLE", messages, current.pendingCards(),
                current.degraded());
        String eventId = "terminal:" + this.runId + ":DONE";
        TerminalCommitCommand command = new TerminalCommitCommand(this.cid, this.runId, RUN_EPOCH,
                CLAIM_FENCE, "claim-owner", "owner-" + this.runId, "DONE", eventId, current.version(),
                factEpoch, factVersion, current.coveredSeq(), finalTurn, List.of(), terminalSnapshot,
                Map.of("outcome", "DONE"));
        this.terminalCommit.beginFinalizing(this.cid, this.runId, RUN_EPOCH, CLAIM_FENCE,
                "claim-owner", "owner-" + this.runId, eventId, "DONE", current.version());
        this.terminalCommit.commit(command);
    }

    private ConversationEventCandidate event(String eventId, long base, ConversationViewSnapshot snapshotBase,
                                             String messageId, String partId, String content) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", content);
        payload.put("role", "ASSISTANT");
        payload.put("partKind", "text");
        return new ConversationEventCandidate(this.cid, this.runId, RUN_EPOCH, CLAIM_FENCE, eventId,
                snapshotBase.version(), "part_delta", payload, "delta", messageId, partId,
                true, false, base, snapshotBase);
    }

    private ConversationViewSnapshot emptySnapshot(long version, long coveredSeq) {
        return new ConversationViewSnapshot(this.cid, version, coveredSeq, this.runId, "RUNNING",
                List.of(), List.of(), false);
    }

    private void addRawEvent(long seq, String eventRun, String messageId, String partId, String content)
            throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", content);
        payload.put("role", "ASSISTANT");
        payload.put("partKind", "text");
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("seq", String.valueOf(seq));
        fields.put("eventId", "raw-" + seq);
        fields.put("runId", eventRun);
        fields.put("version", "1");
        fields.put("kind", "part_delta");
        fields.put("payload", ProtocolJson.WRITER.writeValueAsString(payload));
        fields.put("replay", "delta");
        fields.put("messageId", messageId);
        fields.put("partId", partId);
        fields.put("open", "1");
        fields.put("closed", "0");
        fields.put("fingerprint", "fp-" + seq);
        this.redis.opsForStream().add(StreamRecords.string(fields)
                .withStreamKey(RedisConversationEventStore.eventsKey(this.cid))
                .withId(RecordId.of(seq, 0)));
    }

    private String rawStreamPayload() {
        List<?> entries = this.redis.opsForStream()
                .range(RedisConversationEventStore.eventsKey(this.cid),
                        org.springframework.data.domain.Range.unbounded());
        assertThat(entries).hasSize(1);
        Object first = entries.getFirst();
        Map<?, ?> value = first instanceof org.springframework.data.redis.connection.stream.MapRecord<?, ?, ?> record
                ? record.getValue() : Map.of();
        return String.valueOf(value.get("payload"));
    }

    private long currentEpoch() {
        return Long.parseLong(String.valueOf(
                this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "epoch")));
    }

    private long currentFactVersion() {
        return Long.parseLong(String.valueOf(
                this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "version")));
    }

    private void seedActiveRun(String conversationId, String run, long runEpoch, long claimFence,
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
        trackRun(conversationId, run);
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
        this.cleanupKeys.add(ConversationFactStore.turnKey(conversationId, this.turnId));
    }

    private void trackRun(String conversationId, String run) {
        this.cleanupKeys.addAll(List.of(RedisConversationEventStore.runKey(conversationId, run),
                RedisConversationEventStore.runStateKey(conversationId, run),
                RedisConversationEventStore.leaseKey(conversationId, run),
                RedisConversationEventStore.fenceKey(conversationId, run),
                RedisConversationEventStore.ackKey(conversationId, run),
                RedisConversationEventStore.terminalAttemptKey(conversationId, run),
                RedisConversationEventStore.terminalReceiptKey(conversationId, run)));
    }

    private void putMeta(String conversationId, String field, String value) {
        this.redis.opsForHash().put(ConversationFactStore.metaKey(conversationId), field, value);
    }
}
