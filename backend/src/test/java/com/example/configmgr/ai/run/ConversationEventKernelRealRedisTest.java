package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.ProtocolJson;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.FactAccessException;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.PendingCardFact;
import com.example.configmgr.ai.fact.PendingStatus;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B6 Batch1 新内核的真实 Redis 同槽 Lua 证据；仅允许连接一次性隔离实例（禁 6379），
 * 未提供 {@code -Dai.test.redis.port} 时明确 NOT_RUN（跳过，不伪造 PASS）。
 */
class ConversationEventKernelRealRedisTest {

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
        RedisStandaloneConfiguration configuration = new RedisStandaloneConfiguration("127.0.0.1", Integer.parseInt(port.trim()));
        this.factory = new LettuceConnectionFactory(configuration);
        this.factory.afterPropertiesSet();
        this.factory.start();
        this.redis = new StringRedisTemplate(this.factory);
        this.redis.afterPropertiesSet();
        this.identity = RequestContextUtils.useContext(TENANT, USER);
        this.facts = new ConversationFactStore(this.redis, new AiProperties(), this.clock);
        this.store = new RedisConversationEventStore(this.redis, this.clock);
        this.terminalCommit = new TerminalCommit(this.redis, this.clock);
        this.cid = "b6-conv-" + UUID.randomUUID();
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
    void appendSequentialAndReplayStatuses() {
        ConversationViewSnapshot snapshot = emptySnapshot(1L, 0L);
        AppendResult first = this.store.append(event(this.cid, this.runId, "evt-1", 0L, snapshot, "m1", "p1", "a"));
        assertThat(first.eventSeq()).isEqualTo(1L);
        assertThat(first.lowSeq()).isEqualTo(1L);
        assertThat(first.duplicate()).isFalse();
        ConversationViewSnapshot afterFirst = this.store.snapshot(this.cid);
        assertThat(afterFirst.coveredSeq()).isEqualTo(1L);
        assertThat(afterFirst.version()).isEqualTo(1L);
        assertThat(afterFirst.activeRunId()).isEqualTo(this.runId);

        AppendResult second = this.store.append(event(this.cid, this.runId, "evt-2", 1L, afterFirst, "m1", "p1", "b"));
        AppendResult third = this.store.append(event(this.cid, this.runId, "evt-3", 2L, this.store.snapshot(this.cid), "m1", "p1", "c"));
        assertThat(List.of(second.eventSeq(), third.eventSeq())).containsExactly(2L, 3L);
        assertThat(third.lowSeq()).isEqualTo(1L);

        ReplayPage page = this.store.replay(this.cid, 0L, 2);
        assertThat(page.status()).isEqualTo(ReplayPage.ReplayStatus.OK);
        assertThat(page.highSeq()).isEqualTo(3L);
        assertThat(page.lowSeq()).isEqualTo(1L);
        assertThat(page.events()).extracting(ConversationDelta::eventSeq).containsExactly(1L, 2L);
        ReplayPage tail = this.store.replay(this.cid, 2L, 10);
        assertThat(tail.events()).extracting(ConversationDelta::eventSeq).containsExactly(3L);
        ReplayPage empty = this.store.replay(this.cid, 3L, 10);
        assertThat(empty.status()).isEqualTo(ReplayPage.ReplayStatus.OK);
        assertThat(empty.events()).isEmpty();
        assertThat(this.store.replay(this.cid, 4L, 10).status()).isEqualTo(ReplayPage.ReplayStatus.CURSOR_AHEAD);
        assertThat(this.store.replay(this.cid, 0L, 10, 99L, null).status())
                .isEqualTo(ReplayPage.ReplayStatus.VERSION_MISMATCH);
        assertThat(this.store.replay(this.cid, 0L, 10, 1L, "other-run").status())
                .isEqualTo(ReplayPage.ReplayStatus.RUN_SWITCH);
    }

    @Test
    void concurrentTwoInstancesKeepContinuousSequence() throws Exception {
        RedisConversationEventStore left = new RedisConversationEventStore(this.redis, this.clock);
        RedisConversationEventStore right = new RedisConversationEventStore(this.redis, this.clock);
        int perWriter = 5;
        AtomicReference<Throwable> failure = new AtomicReference<>();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            for (int writer = 0; writer < 2; writer++) {
                final int writerIndex = writer;
                final RedisConversationEventStore current = writer == 0 ? left : right;
                pool.execute(() -> {
                    try {
                        start.await(5, TimeUnit.SECONDS);
                        runWriter(current, writerIndex, perWriter);
                    } catch (Throwable ex) {
                        failure.compareAndSet(null, ex);
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }
        assertThat(failure.get()).isNull();
        ReplayPage all = this.store.replay(this.cid, 0L, 20);
        assertThat(all.status()).isEqualTo(ReplayPage.ReplayStatus.OK);
        assertThat(all.events()).hasSize(perWriter * 2);
        assertThat(all.events()).extracting(ConversationDelta::eventSeq)
                .containsExactlyElementsOf(sequence(1L, perWriter * 2L));
    }

    private void runWriter(RedisConversationEventStore writer, int writerIndex, int count) throws Exception {
        for (int item = 0; item < count; item++) {
            String eventId = "evt-" + writerIndex + "-" + item;
            boolean done = false;
            int attempts = 0;
            while (!done && attempts++ < 100) {
                long base = writer.head(this.cid).coveredSeq();
                ConversationViewSnapshot snapshot = base == 0L
                        ? emptySnapshot(1L, 0L) : writer.snapshot(this.cid);
                try {
                    writer.append(event(this.cid, this.runId, eventId, base, snapshot,
                            "m-" + writerIndex, "p-" + item, "c-" + writerIndex + "-" + item));
                    done = true;
                } catch (FactAccessException ex) {
                    if (ex.reason() != FactAccessException.Reason.CONFLICT) {
                        throw ex;
                    }
                }
            }
            assertThat(done).as("writer event archived before retry bound").isTrue();
        }
    }

    @Test
    void trimAdvancesLowSeqOnlyByRealSurvivorBoundary() {
        ConversationViewSnapshot snapshot = emptySnapshot(1L, 0L);
        for (int index = 1; index <= 5; index++) {
            snapshot = this.store.append(event(this.cid, this.runId, "trim-" + index, index - 1L,
                    snapshot, "m1", "p1", "v" + index)).eventSeq() == index ? this.store.snapshot(this.cid) : snapshot;
        }
        assertThat(this.store.trim(this.cid, 2)).isEqualTo(4L);
        assertThat(this.redis.opsForValue().get(RedisConversationEventStore.eventTrimKey(this.cid))).isEqualTo("4");
        assertThat(this.store.replay(this.cid, 2L, 10).status()).isEqualTo(ReplayPage.ReplayStatus.ARCHIVE_GAP);
        ReplayPage boundary = this.store.replay(this.cid, 3L, 10);
        assertThat(boundary.status()).isEqualTo(ReplayPage.ReplayStatus.OK);
        assertThat(boundary.events()).extracting(ConversationDelta::eventSeq).containsExactly(4L, 5L);
        assertThat(this.store.replay(this.cid, 4L, 10).events()).extracting(ConversationDelta::eventSeq)
                .containsExactly(5L);
        assertThat(this.store.trim(this.cid, 1)).isEqualTo(5L);
        assertThat(this.store.replay(this.cid, 3L, 10).status()).isEqualTo(ReplayPage.ReplayStatus.ARCHIVE_GAP);
        assertThat(this.store.replay(this.cid, 4L, 10).events()).extracting(ConversationDelta::eventSeq)
                .containsExactly(5L);
        AppendResult sixth = this.store.append(event(this.cid, this.runId, "trim-6", 5L,
                this.store.snapshot(this.cid), "m1", "p1", "v6"));
        assertThat(sixth.eventSeq()).isEqualTo(6L);
        assertThat(this.redis.opsForValue().get(RedisConversationEventStore.eventTrimKey(this.cid))).isEqualTo("5");
        this.redis.delete(RedisConversationEventStore.eventTrimKey(this.cid));
        assertThat(this.store.replay(this.cid, 5L, 10).status()).isEqualTo(ReplayPage.ReplayStatus.UNAVAILABLE);
    }

    @Test
    void emptyStreamUsesHighWaterPlusOneBeforeAndAfterNextXadd() {
        ConversationViewSnapshot snapshot = emptySnapshot(1L, 0L);
        for (int index = 1; index <= 3; index++) {
            snapshot = this.store.append(event(this.cid, this.runId, "empty-" + index, index - 1L,
                    snapshot, "m1", "p1", "e" + index)).eventSeq() == index ? this.store.snapshot(this.cid) : snapshot;
        }
        this.redis.delete(RedisConversationEventStore.eventsKey(this.cid));
        this.redis.opsForValue().set(RedisConversationEventStore.eventTrimKey(this.cid), "1");
        ReplayPage gap = this.store.replay(this.cid, 2L, 10);
        assertThat(gap.status()).isEqualTo(ReplayPage.ReplayStatus.ARCHIVE_GAP);
        assertThat(gap.highSeq()).isEqualTo(3L);
        assertThat(gap.lowSeq()).isEqualTo(4L);
        ReplayPage empty = this.store.replay(this.cid, 3L, 10);
        assertThat(empty.status()).isEqualTo(ReplayPage.ReplayStatus.OK);
        assertThat(empty.events()).isEmpty();
        assertThat(empty.lowSeq()).isEqualTo(4L);
        assertThat(this.store.replay(this.cid, 4L, 10).status()).isEqualTo(ReplayPage.ReplayStatus.CURSOR_AHEAD);

        this.redis.delete(RedisConversationEventStore.eventTrimKey(this.cid));
        assertThat(this.store.replay(this.cid, 2L, 10).status()).isEqualTo(ReplayPage.ReplayStatus.ARCHIVE_GAP);
        assertThat(this.store.replay(this.cid, 3L, 10).status()).isEqualTo(ReplayPage.ReplayStatus.OK);

        AppendResult fourth = this.store.append(event(this.cid, this.runId, "empty-4", 3L,
                this.store.snapshot(this.cid), "m1", "p1", "e4"));
        assertThat(fourth.eventSeq()).isEqualTo(4L);
        assertThat(fourth.lowSeq()).isEqualTo(4L);
        assertThat(this.store.replay(this.cid, 3L, 10).events()).extracting(ConversationDelta::eventSeq)
                .containsExactly(4L);
        AppendResult fifth = this.store.append(event(this.cid, this.runId, "empty-5", 4L,
                this.store.snapshot(this.cid), "m1", "p1", "e5"));
        assertThat(fifth.eventSeq()).isEqualTo(5L);
        assertThat(this.store.replay(this.cid, 4L, 10).events()).extracting(ConversationDelta::eventSeq)
                .containsExactly(5L);

        this.redis.delete(RedisConversationEventStore.eventsKey(this.cid));
        this.redis.delete(RedisConversationEventStore.snapshotKey(this.cid));
        this.redis.opsForValue().set(RedisConversationEventStore.eventTrimKey(this.cid), "1");
        ConversationSnapshotProjector projector = new ConversationSnapshotProjector(this.facts, this.store);
        ConversationViewSnapshot rebuilt = projector.project(this.cid);
        assertThat(rebuilt.version()).isEqualTo(1L);
        assertThat(rebuilt.coveredSeq()).isEqualTo(5L);
        AppendResult sixth = this.store.append(event(this.cid, this.runId, "empty-6", 5L,
                rebuilt, "m1", "p1", "e6"));
        assertThat(sixth.eventSeq()).isEqualTo(6L);
        assertThat(sixth.lowSeq()).isEqualTo(6L);
        assertThat(this.store.snapshot(this.cid).coveredSeq()).isEqualTo(6L);
    }

    @Test
    void switchActiveRunAdvancesVersionAndOldRunWritesBecomeStale() throws Exception {
        AppendResult pre = this.store.append(event(this.cid, this.runId, "pre-switch", 0L,
                emptySnapshot(1L, 0L), "m1", "p1", "hello"));
        long factEpoch = currentEpoch(this.cid);
        long factVersion = currentFactVersion(this.cid);
        String finalTurnId = "turn-switch-" + UUID.randomUUID();
        this.cleanupKeys.add(ConversationFactStore.turnKey(this.cid, finalTurnId));
        TurnFact finalTurn = new TurnFact(finalTurnId, 0L, factEpoch, "req-switch", NOW, "FINAL",
                List.of(new MessageFact("m-final", 0L, "assistant", "FINAL",
                        List.of(new PartFact("p-final", 1, "text", "done")))));
        ConversationViewSnapshot terminalBase = new ConversationViewSnapshot(this.cid, 1L, pre.eventSeq(),
                null, "IDLE", List.of(new ConversationViewSnapshot.ViewMessage("m-final", "ASSISTANT", "CLOSED",
                List.of(new ConversationViewSnapshot.ViewPart("m-final:text", "text", "done", false, true)),
                Map.of())), List.of(), false);
        String terminalEventId = "terminal-switch-" + this.runId;
        TerminalCommitCommand terminalCommand = new TerminalCommitCommand(this.cid, this.runId,
                RUN_EPOCH, CLAIM_FENCE, "claim-owner", "owner-" + this.runId, "DONE", terminalEventId,
                1L, factEpoch, factVersion, pre.eventSeq(), finalTurn, List.of(), terminalBase,
                Map.of("outcome", "DONE"));
        this.terminalCommit.beginFinalizing(this.cid, this.runId, RUN_EPOCH, CLAIM_FENCE,
                "claim-owner", "owner-" + this.runId, terminalEventId, "DONE", 1L);
        this.terminalCommit.commit(terminalCommand);

        String run2 = RunIds.newRunId(this.cid);
        seedActiveRun(this.cid, run2, 2L, CLAIM_FENCE, "RUNNING");
        ConversationViewSnapshot template = new ConversationViewSnapshot(this.cid, 1L, pre.eventSeq() + 1L,
                run2, "RUNNING", List.of(), List.of(), false);
        ConversationViewSnapshot switched = this.store.switchActiveRun(this.cid, run2, 2L, CLAIM_FENCE,
                1L, "RUNNING", template);
        assertThat(switched.version()).isEqualTo(2L);
        assertThat(switched.coveredSeq()).isEqualTo(2L);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "runVersion"))
                .isEqualTo("2");
        assertThat(this.store.snapshot(this.cid).activeRunId()).isEqualTo(run2);

        assertThatThrownBy(() -> this.store.append(new ConversationEventCandidate(this.cid, this.runId,
                1L, CLAIM_FENCE, "old-run-event", 1L, "part_delta",
                Map.of("content", "old", "role", "ASSISTANT", "partKind", "text"), "delta",
                "m-old", "p-old", true, false, 2L,
                new ConversationViewSnapshot(this.cid, 1L, 2L, this.runId, "RUNNING", List.of(), List.of(), false))))
                .isInstanceOf(FactAccessException.class);
        AppendResult newRunEvent = this.store.append(new ConversationEventCandidate(this.cid, run2,
                2L, CLAIM_FENCE, "new-run-event", 2L, "part_delta",
                Map.of("content", "new", "role", "ASSISTANT", "partKind", "text"), "delta",
                "m-new", "p-new", true, false, 2L,
                new ConversationViewSnapshot(this.cid, 2L, 2L, run2, "RUNNING", List.of(), List.of(), false)));
        assertThat(newRunEvent.eventSeq()).isEqualTo(3L);
        assertThat(newRunEvent.version()).isEqualTo(2L);
        this.store.trim(this.cid, 1);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "runVersion"))
                .isEqualTo("2");
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "version"))
                .isNotNull();
    }

    @Test
    void switchRejectsNonTerminalOldRun() throws Exception {
        String run2 = RunIds.newRunId(this.cid);
        seedActiveRun(this.cid, run2, 2L, CLAIM_FENCE, "RUNNING");
        ConversationViewSnapshot template = new ConversationViewSnapshot(this.cid, 1L, 0L,
                run2, "RUNNING", List.of(), List.of(), false);
        assertThatThrownBy(() -> this.store.switchActiveRun(this.cid, run2, 2L, CLAIM_FENCE,
                1L, "RUNNING", template)).isInstanceOf(FactAccessException.class);
    }

    @Test
    void otherRunTerminalStateAndAttemptDoNotLockActiveRun() throws Exception {
        String other = RunIds.newRunId(this.cid);
        seedActiveRun(this.cid, other, RUN_EPOCH, CLAIM_FENCE, "DONE");
        this.redis.opsForValue().set(RedisConversationEventStore.terminalAttemptKey(this.cid, other),
                "terminalAttempt", Duration.ofHours(1));
        AppendResult result = this.store.append(event(this.cid, this.runId, "isolated-1", 0L,
                emptySnapshot(1L, 0L), "m1", "p1", "ok"));
        assertThat(result.eventSeq()).isEqualTo(1L);
    }

    @Test
    void terminalCommitFinalizingFenceIdempotencyAndB1Invariants() throws Exception {
        AppendResult first = this.store.append(event(this.cid, this.runId, "pre-terminal", 0L,
                emptySnapshot(1L, 0L), "m1", "p1", "hello"));
        assertThat(first.eventSeq()).isEqualTo(1L);
        this.facts.putPending(this.cid, new PendingCardFact("card-1", "select", this.runId, this.turnId,
                1, 1, PendingStatus.PENDING, null, "call-1", NOW.toEpochMilli()), currentEpoch(this.cid));
        this.facts.putPending(this.cid, new PendingCardFact("card-other", "select", "other-run", this.turnId,
                1, 1, PendingStatus.PENDING, null, "call-2", NOW.plusSeconds(1).toEpochMilli()), currentEpoch(this.cid));
        long factEpoch = currentEpoch(this.cid);
        long factVersion = currentFactVersion(this.cid);
        String finalTurnId = "turn-final-" + UUID.randomUUID();
        this.cleanupKeys.add(ConversationFactStore.turnKey(this.cid, finalTurnId));
        TurnFact finalTurn = new TurnFact(finalTurnId, 0L, factEpoch, "req-final", NOW, "FINAL",
                List.of(new MessageFact("m-user", 0L, "user", "FINAL", List.of(new PartFact("p-user", 1, "text", "hi"))),
                        new MessageFact("m-assistant", 0L, "assistant", "FINAL",
                                List.of(new PartFact("p-assistant", 1, "text", "done")))));
        ConversationViewSnapshot terminalSnapshot = new ConversationViewSnapshot(this.cid, 1L, 1L,
                null, "IDLE", List.of(
                new ConversationViewSnapshot.ViewMessage("m-user", "USER", "CLOSED",
                        List.of(new ConversationViewSnapshot.ViewPart("m-user:text", "text", "hi", false, true)),
                        Map.of()),
                new ConversationViewSnapshot.ViewMessage("m-assistant", "ASSISTANT", "CLOSED",
                        List.of(new ConversationViewSnapshot.ViewPart("m-assistant:text", "text", "done",
                                false, true)), Map.of())),
                List.of(new ConversationViewSnapshot.ViewPendingCard("card-1", "select", this.runId, this.turnId,
                        1, 1, "APPROVED", "APPROVED", "call-1", NOW.toEpochMilli())), false);
        TerminalCommitCommand command = new TerminalCommitCommand(this.cid, this.runId, RUN_EPOCH, CLAIM_FENCE,
                "claim-owner", "owner-" + this.runId, "DONE", "terminal-evt-1", 1L, factEpoch, factVersion,
                1L, finalTurn,
                List.of(new TerminalCommitCommand.CardSettlement("card-1", 1, "APPROVED", "APPROVED")),
                terminalSnapshot, Map.of("outcome", "DONE"));

        long attemptTtl = this.terminalCommit.beginFinalizing(this.cid, this.runId, RUN_EPOCH, CLAIM_FENCE,
                "claim-owner", "owner-" + this.runId, "terminal-evt-1", "DONE", 1L);
        assertThat(attemptTtl).isPositive();
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "terminalAttempt"))
                .isEqualTo(this.runId);
        assertThatThrownBy(() -> this.store.snapshot(this.cid)).isInstanceOf(ConversationFinalizingException.class);
        assertThatThrownBy(() -> this.store.replay(this.cid, 0L, 10))
                .isInstanceOf(ConversationFinalizingException.class);
        assertThatThrownBy(() -> this.store.append(event(this.cid, this.runId, "blocked", 1L,
                this.store.snapshot(this.cid), "m1", "p1", "blocked")))
                .isInstanceOf(ConversationFinalizingException.class);

        TerminalCommitCommand staleFact = new TerminalCommitCommand(this.cid, this.runId, RUN_EPOCH, CLAIM_FENCE,
                "claim-owner", "owner-" + this.runId, "DONE", "terminal-evt-1", 1L, factEpoch + 99,
                factVersion, 1L, finalTurn,
                List.of(new TerminalCommitCommand.CardSettlement("card-1", 1, "APPROVED", "APPROVED")),
                terminalSnapshot, Map.of("outcome", "DONE"));
        assertThatThrownBy(() -> this.terminalCommit.commit(staleFact)).isInstanceOf(FactAccessException.class);
        TerminalCommitCommand staleVersion = new TerminalCommitCommand(this.cid, this.runId, RUN_EPOCH, CLAIM_FENCE,
                "claim-owner", "owner-" + this.runId, "DONE", "terminal-evt-1", 1L, factEpoch,
                factVersion + 99, 1L, finalTurn,
                List.of(new TerminalCommitCommand.CardSettlement("card-1", 1, "APPROVED", "APPROVED")),
                terminalSnapshot, Map.of("outcome", "DONE"));
        assertThatThrownBy(() -> this.terminalCommit.commit(staleVersion)).isInstanceOf(FactAccessException.class);
        assertThat(metaEventSeq()).isEqualTo("1");
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "terminalAttempt"))
                .isEqualTo(this.runId);

        TurnFact badPairing = new TurnFact(finalTurnId, 0L, factEpoch, "req-final", NOW, "DONE",
                List.of(new MessageFact("m-assistant", 0L, "assistant", "FINAL",
                        List.of(new PartFact("call-x", 1, "tool_call", "list\u0000{}")))));
        TerminalCommitCommand badTurn = new TerminalCommitCommand(this.cid, this.runId, RUN_EPOCH, CLAIM_FENCE,
                "claim-owner", "owner-" + this.runId, "DONE", "terminal-evt-1", 1L, factEpoch, factVersion,
                1L, badPairing,
                List.of(new TerminalCommitCommand.CardSettlement("card-1", 1, "APPROVED", "APPROVED")),
                terminalSnapshot, Map.of("outcome", "DONE"));
        assertThatThrownBy(() -> this.terminalCommit.commit(badTurn)).isInstanceOf(FactAccessException.class);
        assertThat(metaEventSeq()).isEqualTo("1");

        TerminalCommitResult result = this.terminalCommit.commit(command);
        assertThat(result.duplicate()).isFalse();
        assertThat(result.eventSeq()).isEqualTo(2L);
        assertThat(result.coveredSeq()).isEqualTo(2L);
        assertThat(result.lowSeq()).isEqualTo(1L);
        assertThat(result.factEpoch()).isEqualTo(factEpoch + 1);
        assertThat(result.factVersion()).isEqualTo(factVersion + 1);
        assertThat(metaEventSeq()).isEqualTo("2");
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "terminalAttempt")).isNull();
        assertThat(this.redis.hasKey(RedisConversationEventStore.terminalAttemptKey(this.cid, this.runId))).isFalse();
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "runVersion")).isEqualTo("1");
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "epoch"))
                .isEqualTo(String.valueOf(factEpoch + 1));
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "version"))
                .isEqualTo(String.valueOf(factVersion + 1));
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "activeRunId")).isEqualTo("");
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "runStatus")).isEqualTo("IDLE");
        assertThat(this.redis.opsForValue().get(RedisConversationEventStore.runStateKey(this.cid, this.runId)))
                .isEqualTo("DONE");
        RunSnapshot persistedRun = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.readValue(
                this.redis.opsForValue().get(RedisConversationEventStore.runKey(this.cid, this.runId)),
                RunSnapshot.class);
        assertThat(persistedRun.getStatus()).isEqualTo(RunSnapshot.DONE);
        assertThat(this.redis.opsForValue().get(ConversationFactStore.runCountKey(this.cid)))
                .as("TerminalCommit 首次不改变 run-count").isEqualTo("1");
        assertThat(this.redis.opsForZSet().zCard(ConversationFactStore.runsKey(this.cid))).isEqualTo(1L);
        Double terminalScore = this.redis.opsForZSet().score(ConversationFactStore.runsKey(this.cid), this.runId);
        assertThat(terminalScore).isNotNull();
        long countTtl = this.redis.getExpire(ConversationFactStore.runCountKey(this.cid), TimeUnit.MILLISECONDS);
        long runsTtl = this.redis.getExpire(ConversationFactStore.runsKey(this.cid), TimeUnit.MILLISECONDS);
        long runTtl = this.redis.getExpire(RedisConversationEventStore.runKey(this.cid, this.runId),
                TimeUnit.MILLISECONDS);
        long receiptTtl = this.redis.getExpire(RedisConversationEventStore.terminalReceiptKey(this.cid, this.runId),
                TimeUnit.MILLISECONDS);
        assertThat(countTtl).isPositive().isGreaterThanOrEqualTo(runTtl - 2_000L)
                .isGreaterThanOrEqualTo(receiptTtl - 2_000L);
        assertThat(runsTtl).isPositive().isGreaterThanOrEqualTo(runTtl - 2_000L)
                .isGreaterThanOrEqualTo(receiptTtl - 2_000L);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.pendingKey(this.cid), "card-1"))
                .asString().contains("APPROVED");
        assertThat(this.redis.opsForHash().get(ConversationFactStore.pendingKey(this.cid), "card-other"))
                .asString().contains("PENDING");
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "pendingTool:call-1")).isNull();
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "pendingTool:call-2")).isNotNull();
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "cardClosedEpoch:card-1"))
                .isEqualTo(String.valueOf(factEpoch + 1));
        assertThat(this.facts.load(this.cid).turns()).extracting(TurnFact::turnId).contains(finalTurnId);

        ConversationViewSnapshot finalSnapshot = this.store.snapshot(this.cid);
        assertThat(finalSnapshot.activeRunId()).isNull();
        assertThat(finalSnapshot.runStatus()).isEqualTo("IDLE");
        assertThat(finalSnapshot.coveredSeq()).isEqualTo(2L);
        ReplayPage terminalPage = this.store.replay(this.cid, 1L, 10);
        assertThat(terminalPage.status()).isEqualTo(ReplayPage.ReplayStatus.OK);
        assertThat(terminalPage.events()).extracting(ConversationDelta::kind).containsExactly("terminal");

        TerminalCommitResult duplicate = this.terminalCommit.commit(command);
        assertThat(duplicate.duplicate()).isTrue();
        assertThat(duplicate.eventSeq()).isEqualTo(2L);
        assertThat(metaEventSeq()).isEqualTo("2");
        assertThat(this.redis.opsForValue().get(ConversationFactStore.runCountKey(this.cid)))
                .as("TerminalCommit 精确重放不改变 run-count").isEqualTo("1");
        assertThat(this.redis.opsForZSet().zCard(ConversationFactStore.runsKey(this.cid))).isEqualTo(1L);
        assertThat(this.redis.opsForZSet().score(ConversationFactStore.runsKey(this.cid), this.runId))
                .isEqualTo(terminalScore);
        TerminalCommitCommand differentOutcome = new TerminalCommitCommand(this.cid, this.runId, RUN_EPOCH,
                CLAIM_FENCE, "claim-owner", "owner-" + this.runId, "FAILED", "terminal-evt-1", 1L,
                factEpoch, factVersion, 1L, finalTurn, List.of(), terminalSnapshot, Map.of("outcome", "FAILED"));
        assertThatThrownBy(() -> this.terminalCommit.commit(differentOutcome))
                .isInstanceOf(FactAccessException.class);
        TurnFact changedTurn = new TurnFact(finalTurnId, 0L, factEpoch, "req-final", NOW, "FINAL",
                List.of(new MessageFact("m-assistant", 0L, "assistant", "FINAL",
                        List.of(new PartFact("p-assistant", 1, "text", "changed")))));
        assertThatThrownBy(() -> this.terminalCommit.commit(new TerminalCommitCommand(this.cid, this.runId,
                RUN_EPOCH, CLAIM_FENCE, "claim-owner", "owner-" + this.runId, "DONE", "terminal-evt-1",
                1L, factEpoch, factVersion, 1L, changedTurn,
                List.of(new TerminalCommitCommand.CardSettlement("card-1", 1, "APPROVED", "APPROVED")),
                terminalSnapshot, Map.of("outcome", "DONE")))).isInstanceOf(FactAccessException.class);
        assertThatThrownBy(() -> this.terminalCommit.commit(new TerminalCommitCommand(this.cid, this.runId,
                RUN_EPOCH, CLAIM_FENCE, "claim-owner", "owner-" + this.runId, "DONE", "terminal-evt-1",
                1L, factEpoch, factVersion, 1L, finalTurn, List.of(), terminalSnapshot,
                Map.of("outcome", "DONE")))).isInstanceOf(FactAccessException.class);
        ConversationViewSnapshot changedSnapshot = new ConversationViewSnapshot(this.cid, 1L, 1L,
                null, "IDLE", List.of(
                new ConversationViewSnapshot.ViewMessage("m-user", "USER", "CLOSED",
                        List.of(new ConversationViewSnapshot.ViewPart("m-user:text", "text", "hi", false, true)),
                        Map.of()),
                new ConversationViewSnapshot.ViewMessage("m-assistant", "ASSISTANT", "CLOSED",
                        List.of(new ConversationViewSnapshot.ViewPart("m-assistant:text", "text", "changed",
                                false, true)), Map.of())),
                List.of(new ConversationViewSnapshot.ViewPendingCard("card-1", "select", this.runId, this.turnId,
                        1, 1, "APPROVED", "APPROVED", "call-1", NOW.toEpochMilli())), false);
        assertThatThrownBy(() -> this.terminalCommit.commit(new TerminalCommitCommand(this.cid, this.runId,
                RUN_EPOCH, CLAIM_FENCE, "claim-owner", "owner-" + this.runId, "DONE", "terminal-evt-1",
                1L, factEpoch, factVersion, 1L, finalTurn,
                List.of(new TerminalCommitCommand.CardSettlement("card-1", 1, "APPROVED", "APPROVED")),
                changedSnapshot, Map.of("outcome", "DONE")))).isInstanceOf(FactAccessException.class);
        assertThatThrownBy(() -> this.terminalCommit.commit(new TerminalCommitCommand(this.cid, this.runId,
                RUN_EPOCH, CLAIM_FENCE, "claim-owner", "owner-" + this.runId, "DONE", "terminal-evt-1",
                1L, factEpoch, factVersion, 1L, finalTurn,
                List.of(new TerminalCommitCommand.CardSettlement("card-1", 1, "APPROVED", "APPROVED")),
                terminalSnapshot, Map.of("outcome", "DONE", "changed", "1"))))
                .isInstanceOf(FactAccessException.class);
    }

    @Test
    void appendIdempotencyPartialRecoveryAndMismatchedReadsFailClosed() {
        ConversationEventCandidate original = event(this.cid, this.runId, "idem-1", 0L,
                emptySnapshot(1L, 0L), "m1", "p1", "stable");
        AppendResult first = this.store.append(original);
        assertThat(first.eventSeq()).isEqualTo(1L);
        AppendResult duplicate = this.store.append(original);
        assertThat(duplicate.duplicate()).isTrue();
        assertThat(duplicate.eventSeq()).isEqualTo(1L);
        assertThat(streamLength()).isEqualTo(1L);
        ConversationEventCandidate conflicting = event(this.cid, this.runId, "idem-1", 0L,
                emptySnapshot(1L, 0L), "m1", "p1", "different");
        assertThatThrownBy(() -> this.store.append(conflicting)).isInstanceOf(FactAccessException.class);

        ConversationViewSnapshot goodSnapshot = this.store.snapshot(this.cid);
        this.redis.delete(RedisConversationEventStore.ackKey(this.cid, this.runId));
        this.redis.opsForValue().set(RedisConversationEventStore.snapshotKey(this.cid),
                RedisConversationEventStore.json(goodSnapshot.withPosition(1L, 0L)));
        putMeta(this.cid, "eventSeq", "0");
        assertThatThrownBy(() -> this.store.snapshot(this.cid)).isInstanceOf(AiStateUnavailableException.class);
        assertThat(this.store.replay(this.cid, 0L, 10).status()).isEqualTo(ReplayPage.ReplayStatus.UNAVAILABLE);
        AppendResult repaired = this.store.append(original);
        assertThat(repaired.duplicate()).isTrue();
        assertThat(repaired.eventSeq()).isEqualTo(1L);
        assertThat(streamLength()).isEqualTo(1L);
        assertThat(metaEventSeq()).isEqualTo("1");
        assertThat(this.store.snapshot(this.cid).coveredSeq()).isEqualTo(1L);

        this.redis.delete(RedisConversationEventStore.ackKey(this.cid, this.runId));
        this.redis.opsForValue().set(RedisConversationEventStore.snapshotKey(this.cid),
                RedisConversationEventStore.json(goodSnapshot.withPosition(1L, 0L)));
        assertThat(this.store.replay(this.cid, 0L, 10).status()).isEqualTo(ReplayPage.ReplayStatus.UNAVAILABLE);
        AppendResult repairedSnapshot = this.store.append(original);
        assertThat(repairedSnapshot.duplicate()).isTrue();
        assertThat(this.store.snapshot(this.cid).coveredSeq()).isEqualTo(1L);

        this.redis.delete(RedisConversationEventStore.ackKey(this.cid, this.runId));
        this.redis.opsForValue().set(RedisConversationEventStore.eventTrimKey(this.cid), "2");
        assertThatThrownBy(() -> this.store.snapshot(this.cid)).isInstanceOf(AiStateUnavailableException.class);
        assertThat(this.store.replay(this.cid, 0L, 10).status()).isEqualTo(ReplayPage.ReplayStatus.UNAVAILABLE);
        this.redis.delete(RedisConversationEventStore.eventTrimKey(this.cid));
        assertThat(this.store.replay(this.cid, 0L, 10).status()).isEqualTo(ReplayPage.ReplayStatus.UNAVAILABLE);
        AppendResult repairedTrim = this.store.append(original);
        assertThat(repairedTrim.duplicate()).isTrue();
        assertThat(this.redis.opsForValue().get(RedisConversationEventStore.eventTrimKey(this.cid))).isEqualTo("1");
        assertThat(this.store.replay(this.cid, 0L, 10).status()).isEqualTo(ReplayPage.ReplayStatus.OK);

        putMeta(this.cid, "eventSeq", "2");
        assertThatThrownBy(() -> this.store.snapshot(this.cid)).isInstanceOf(AiStateUnavailableException.class);
        assertThat(this.store.replay(this.cid, 0L, 10).status()).isEqualTo(ReplayPage.ReplayStatus.UNAVAILABLE);
    }

    @Test
    void projectorMaterializesB1PendingAndActiveEventParts() {
        TurnFact turn = new TurnFact(this.turnId, 0L, currentEpoch(this.cid), "req-turn", NOW, "DONE",
                List.of(new MessageFact("m-b1", 0L, "assistant", "FINAL",
                        List.of(new PartFact("p-b1", 1, "text", "completed")))));
        this.facts.append(this.cid, turn);
        this.facts.putPending(this.cid, new PendingCardFact("card-proj", "select", this.runId, this.turnId,
                1, 1, PendingStatus.PENDING, null, "call-proj", NOW.toEpochMilli()), currentEpoch(this.cid));
        ConversationSnapshotProjector projector = new ConversationSnapshotProjector(this.facts, this.store);
        ConversationViewSnapshot projected = projector.project(this.cid);
        assertThat(projected.messages()).extracting(ConversationViewSnapshot.ViewMessage::messageId).contains("m-b1");
        assertThat(projected.pendingCards()).extracting(ConversationViewSnapshot.ViewPendingCard::cardId)
                .contains("card-proj");

        this.store.append(event(this.cid, this.runId, "proj-live-1", 0L, projected, "m-live", "p-live", "hello"));
        ConversationViewSnapshot afterLive = projector.project(this.cid);
        assertThat(afterLive.messages()).extracting(ConversationViewSnapshot.ViewMessage::messageId)
                .contains("m-b1", "m-live");
        assertThat(payloadOf(afterLive, "m-live", "p-live")).isEqualTo("hello");

        this.store.append(event(this.cid, this.runId, "proj-live-2", 1L, afterLive, "m-live", "p-live", " world"));
        ConversationViewSnapshot afterDelta = projector.project(this.cid);
        assertThat(payloadOf(afterDelta, "m-live", "p-live")).isEqualTo("hello world");
        this.store.append(event(this.cid, this.runId, "proj-live-3", 2L, afterDelta, "m-live", "p-live", "reset"));
        ConversationViewSnapshot afterFull = projector.project(this.cid);
        assertThat(payloadOf(afterFull, "m-live", "p-live")).isEqualTo("reset");
        assertThat(afterFull.coveredSeq()).isEqualTo(3L);
        assertThat(this.store.snapshot(this.cid).messages()).extracting(ConversationViewSnapshot.ViewMessage::messageId)
                .contains("m-live");
    }

    private ConversationEventCandidate event(String conversationId, String runId, String eventId, long base,
                                            ConversationViewSnapshot snapshotBase, String messageId, String partId,
                                            String content) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", content);
        payload.put("role", "ASSISTANT");
        payload.put("partKind", "text");
        String replay = "full".equals(snapshotBase.messages().isEmpty() ? null : "delta") ? "full" : "delta";
        if ("reset".equals(content)) {
            replay = "full";
        }
        return new ConversationEventCandidate(conversationId, runId, RUN_EPOCH, CLAIM_FENCE, eventId,
                snapshotBase.version(), "part_delta", payload, replay, messageId, partId, true, false,
                base, snapshotBase);
    }

    private ConversationViewSnapshot emptySnapshot(long version, long coveredSeq) {
        return new ConversationViewSnapshot(this.cid, version, coveredSeq, this.runId, "RUNNING",
                List.of(), List.of(), false);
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
        this.redis.opsForZSet().add(ConversationFactStore.runsKey(conversationId), runId, 1.0);
        Long zcard = this.redis.opsForZSet().zCard(ConversationFactStore.runsKey(conversationId));
        this.redis.opsForValue().set(ConversationFactStore.runCountKey(conversationId),
                String.valueOf(zcard == null ? 0L : zcard));
        trackRun(conversationId, runId);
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
                ConversationFactStore.purgeScanCursorKey(conversationId),
                base + ":claim:fence"));
        this.cleanupKeys.add(ConversationFactStore.turnKey(conversationId, this.turnId));
    }

    private void trackRun(String conversationId, String runId) {
        this.cleanupKeys.addAll(List.of(RedisConversationEventStore.runKey(conversationId, runId),
                RedisConversationEventStore.runStateKey(conversationId, runId),
                RedisConversationEventStore.leaseKey(conversationId, runId),
                RedisConversationEventStore.fenceKey(conversationId, runId),
                RedisConversationEventStore.ackKey(conversationId, runId),
                RedisConversationEventStore.terminalAttemptKey(conversationId, runId),
                RedisConversationEventStore.terminalReceiptKey(conversationId, runId)));
    }

    private void putMeta(String conversationId, String field, String value) {
        this.redis.opsForHash().put(ConversationFactStore.metaKey(conversationId), field, value);
    }

    private String metaEventSeq() {
        return String.valueOf(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "eventSeq"));
    }

    private long currentEpoch(String conversationId) {
        return Long.parseLong(String.valueOf(
                this.redis.opsForHash().get(ConversationFactStore.metaKey(conversationId), "epoch")));
    }

    private long currentFactVersion(String conversationId) {
        return Long.parseLong(String.valueOf(
                this.redis.opsForHash().get(ConversationFactStore.metaKey(conversationId), "version")));
    }

    private long streamLength() {
        Long size = this.redis.opsForStream().size(RedisConversationEventStore.eventsKey(this.cid));
        return size == null ? 0L : size;
    }

    private String payloadOf(ConversationViewSnapshot snapshot, String messageId, String partId) {
        return snapshot.messages().stream().filter(message -> messageId.equals(message.messageId()))
                .flatMap(message -> message.parts().stream())
                .filter(part -> partId.equals(part.partId())).findFirst().map(ConversationViewSnapshot.ViewPart::payload)
                .orElse(null);
    }

    private static List<Long> sequence(long from, long to) {
        List<Long> values = new ArrayList<>();
        for (long current = from; current <= to; current++) {
            values.add(current);
        }
        return values;
    }
}
