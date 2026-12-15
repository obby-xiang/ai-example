package com.example.configmgr.ai.fact;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunIdentityScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doReturn;

class ConversationFactStoreTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-13T00:00:00Z"), ZoneOffset.UTC);

    private final FakeFactRedis redis = new FakeFactRedis();

    private final java.util.Set<String> created = ConcurrentHashMap.newKeySet();

    private RequestContextUtils.SafeCloseable identity;

    private ConversationFactStore store;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.store = new ConversationFactStore(this.redis.redis, new AiProperties(), CLOCK);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    private void append(String conversationId, TurnFact turn) {
        if (this.created.add(conversationId)) {
            this.store.create(conversationId, turn.startedAt());
        }
        FactAccessException last = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            long epoch = this.store.currentEpoch(conversationId);
            try {
                this.store.append(conversationId, turn.withEpoch(epoch));
                return;
            } catch (FactAccessException ex) {
                if (ex.reason() != FactAccessException.Reason.STALE_EPOCH) {
                    throw ex;
                }
                last = ex;
            }
        }
        throw last;
    }

    private static SummaryView view(String id, long seq, String content) {
        return new SummaryView(id, 0L, seq, "hash-" + id, "m", "v1", SummaryView.ACTIVE,
                1L, 1L, CLOCK.instant(), "AUTO", content);
    }

    private void putSummary(String conversationId, SummaryView view) {
        long epoch = this.store.currentEpoch(conversationId);
        java.util.Map<String, String> summary = this.redis.hashes.getOrDefault(
                ConversationFactStore.summaryKey(conversationId), java.util.Map.of());
        long expectedVersion = 0L;
        String activeId = summary.get("activeId");
        if (activeId != null) {
            try {
                java.util.Map<?, ?> active = com.example.configmgr.ai.config.ProtocolJson.READER
                        .forType(java.util.Map.class).readValue(summary.get("v:" + activeId));
                expectedVersion = ((Number) active.get("version")).longValue();
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
        }
        this.redis.strings.put(ConversationFactStore.compactionLeaseKey(conversationId), "1|test");
        this.redis.strings.put(ConversationFactStore.compactionLeaseFenceKey(conversationId), "1");
        SummaryView candidate = new SummaryView(view.summaryId(), expectedVersion + 1L,
                view.summaryCoveredSeq(), view.coveredHash(), view.model(), view.promptVersion(),
                SummaryView.ACTIVE, view.inputTokens(), view.outputTokens(), view.createdAt(),
                view.reason(), view.content());
        this.store.publishSummary(conversationId, candidate, expectedVersion, epoch,
                new ClaimToken("test", 1L, CLOCK.instant()));
    }

    private void putFeedbackCurrent(String conversationId, FeedbackFact feedback) {
        this.store.putFeedback(conversationId, feedback, this.store.currentEpoch(conversationId));
    }

    private void cancelFeedbackCurrent(String conversationId, String messageId) {
        this.store.cancelFeedback(conversationId, messageId,
                this.store.currentEpoch(conversationId));
    }

    private void putPendingCurrent(String conversationId, PendingCardFact card) {
        this.store.putPending(conversationId, card, this.store.currentEpoch(conversationId));
    }

    private long systemEpoch(String conversationId) {
        try (RunIdentityScope.Scope ignored =
                     RunIdentityScope.open(1L, TenantUser.SYSTEM_USER_ID)) {
            Long epoch = this.store.currentEpochForSystem(conversationId);
            assertThat(epoch).isNotNull();
            return epoch;
        }
    }

    private void closeCardCurrent(String conversationId, String cardId, PendingStatus status) {
        FactAccessException last = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            try {
                this.store.closeCard(conversationId, cardId, status,
                        this.store.currentEpoch(conversationId));
                return;
            } catch (FactAccessException ex) {
                if (ex.reason() != FactAccessException.Reason.STALE_EPOCH) {
                    throw ex;
                }
                last = ex;
            }
        }
        throw last;
    }

    @Test
    void loadUnknownReturnsEmptySnapshot() {
        ConversationSnapshot snapshot = this.store.load("conv-unknown");

        assertThat(snapshot.exists()).isFalse();
        assertThat(snapshot.conversationId()).isEqualTo("conv-unknown");
        assertThat(snapshot.turns()).isEmpty();
        assertThat(snapshot.summaryView()).isNull();
        assertThat(snapshot.feedback()).isEmpty();
    }

    @Test
    void summaryViewIsSeparateAndCoveredSeqMonotonic() {
        Instant t0 = CLOCK.instant();
        append("conv-s", new TurnFact("turn-s", 0L, 1L, null, t0, "DONE",
                List.of(new MessageFact("m1", 1L, "user", "FINAL",
                        List.of(new PartFact("p1", 1, "text", "hello"))))));
        putSummary("conv-s", view("s1", 1L, "summary-text"));
        assertThat(this.store.load("conv-s").turns()).hasSize(1);
        assertThat(this.store.load("conv-s").turns().get(0).messages().get(0).parts().get(0).payload())
                .isEqualTo("hello");
        assertThat(this.store.load("conv-s").summaryView().summaryCoveredSeq()).isEqualTo(1L);

        putSummary("conv-s", view("s2", 2L, "summary-2"));
        assertThat(this.store.load("conv-s").summaryView().summaryCoveredSeq()).isEqualTo(2L);
        assertThat(this.store.load("conv-s").summaryView().summaryId()).isEqualTo("s2");
        assertThat(this.store.load("conv-s").turns().get(0).messages().get(0).parts().get(0).payload())
                .isEqualTo("hello");
    }

    @Test
    void feedbackGoesOnlyToFeedbackHash() {
        Instant t0 = CLOCK.instant();
        append("conv-f", new TurnFact("turn-f", 0L, 1L, null, t0, "DONE",
                List.of(new MessageFact("m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact("p1", 1, "text", "answer"))))));

        putFeedbackCurrent("conv-f", new FeedbackFact("f1", "m1", 1, "helpful", t0));

        ConversationSnapshot snapshot = this.store.load("conv-f");
        assertThat(snapshot.feedback()).extracting(FeedbackFact::feedbackId).containsExactly("f1");
        assertThat(snapshot.turns()).hasSize(1);
        assertThat(snapshot.turns().get(0).messages()).hasSize(1);
        assertThat(snapshot.turns().get(0).messages().get(0).messageId()).isEqualTo("m1");
        assertThat(this.redis.hash(ConversationFactStore.feedbackKey("conv-f")))
                .containsKey("m1");
        assertThat(this.redis.hash(ConversationFactStore.turnKey("conv-f", "turn-f")))
                .doesNotContainKey("f1");
    }

    @Test
    void deleteRemovesFactsWithoutTouchingGuardOrDue() {
        Instant t0 = CLOCK.instant();
        append("conv-d", new TurnFact("turn-d", 0L, 1L, null, t0, "DONE",
                List.of(new MessageFact("m1", 1L, "user", "FINAL",
                        List.of(new PartFact("p1", 1, "text", "bye"))))));
        this.redis.zsets.computeIfAbsent("ai:v1:due", ignored -> new ConcurrentHashMap<>())
                .put("conv-d", 1.0);

        long epoch = systemEpoch("conv-d");
        try (RunIdentityScope.Scope ignored =
                     RunIdentityScope.open(1L, TenantUser.SYSTEM_USER_ID)) {
            PurgeResult result = this.store.delete("conv-d", epoch);
            assertThat(result.completed()).isTrue();
            assertThat(result.deletedKeys()).isPositive();
        }

        assertThat(this.redis.exists(ConversationFactStore.metaKey("conv-d"))).isFalse();
        assertThat(this.redis.exists(ConversationFactStore.turnsKey("conv-d"))).isFalse();
        assertThat(this.redis.exists(ConversationFactStore.turnKey("conv-d", "turn-d"))).isFalse();
        assertThat(this.redis.strings.get(ConversationFactStore.guardKey("conv-d"))).isNull();
        assertThat(this.redis.zsets.get("ai:v1:due")).containsKey("conv-d");

        ConversationFactStore.TouchResult touched = this.store.touchActivity("conv-d",
                t0.plusSeconds(60), t0.plusSeconds(60));
        assertThat(touched.outcome()).isEqualTo(ConversationFactStore.TouchOutcome.NOT_FOUND);
        assertThat(this.redis.exists(ConversationFactStore.metaKey("conv-d"))).isFalse();
    }

    @Test
    void pendingCardsCloseToDistinctTerminalStatuses() {
        Instant t0 = CLOCK.instant();
        append("conv-p", new TurnFact("turn-p", 0L, 1L, null, t0, "DONE", List.of()));
        putPendingCurrent("conv-p", new PendingCardFact("c1", "CONFIRM", "run-1", "turn-p", 1,
                PendingStatus.PENDING, t0.toEpochMilli()));
        putPendingCurrent("conv-p", new PendingCardFact("c2", "CONFIRM", "run-1", "turn-p", 1,
                PendingStatus.PENDING, t0.toEpochMilli()));
        putPendingCurrent("conv-p", new PendingCardFact("c3", "CONFIRM", "run-1", "turn-p", 1,
                PendingStatus.PENDING, t0.toEpochMilli()));
        putPendingCurrent("conv-p", new PendingCardFact("c4", "CONFIRM", "run-1", "turn-p", 1,
                PendingStatus.PENDING, t0.toEpochMilli()));

        closeCardCurrent("conv-p", "c1", PendingStatus.APPROVED);
        closeCardCurrent("conv-p", "c2", PendingStatus.REJECTED);
        closeCardCurrent("conv-p", "c3", PendingStatus.CANCELLED);
        closeCardCurrent("conv-p", "c4", PendingStatus.EXPIRED);

        assertThat(this.store.listPending("conv-p")).extracting(PendingCard::status)
                .containsExactly(PendingStatus.APPROVED, PendingStatus.REJECTED,
                        PendingStatus.CANCELLED, PendingStatus.EXPIRED);
    }

    @Test
    void pendingFactJsonUsesCanonicalCreatedAtMsAndSortsByIt() {
        Instant t0 = CLOCK.instant();
        long ms = t0.toEpochMilli();
        append("conv-ms", new TurnFact("turn-ms", 0L, 1L, null, t0, "DONE", List.of()));
        putPendingCurrent("conv-ms", new PendingCardFact("card-ms-2", "CONFIRM", "run-1", "turn-ms", 1,
                PendingStatus.PENDING, ms + 5));
        putPendingCurrent("conv-ms", new PendingCardFact("card-ms-1", "CONFIRM", "run-1", "turn-ms", 1,
                PendingStatus.PENDING, ms));

        String raw = this.redis.hash(ConversationFactStore.pendingKey("conv-ms")).get("card-ms-1");
        assertThat(raw).contains("\"createdAtMs\":" + ms).doesNotContain("\"createdAt\":");
        List<PendingCardFact> facts = this.store.listPendingFacts("conv-ms");
        assertThat(facts).extracting(PendingCardFact::cardId).containsExactly("card-ms-1", "card-ms-2");
        assertThat(facts).extracting(PendingCardFact::createdAtMs).containsExactly(ms, ms + 5);
    }

    @Test
    void listPendingProjectsOnlyIdTypeStatus() throws Exception {
        Instant t0 = CLOCK.instant();
        append("conv-pl", new TurnFact("turn-pl", 0L, 1L, null, t0, "DONE", List.of()));
        putPendingCurrent("conv-pl", new PendingCardFact("card-1", "FILTER", "run-secret",
                "turn-pl", 3, PendingStatus.PENDING, t0.toEpochMilli()));

        List<PendingCard> cards = this.store.listPending("conv-pl");

        assertThat(cards).containsExactly(new PendingCard("card-1", "FILTER", PendingStatus.PENDING,
                "turn-pl"));
        assertThat(PendingCard.class.getRecordComponents()).extracting(
                component -> component.getName()).containsExactly("id", "type", "status", "turnId");
        String json = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.writeValueAsString(cards.get(0));
        assertThat(json).doesNotContain("run-secret", "turn-pl", "version", "turnId");
    }

    @Test
    void concurrentAppendKeepsUniqueSeqAndTtl() throws Exception {
        Instant t0 = CLOCK.instant();
        append("conv-c", new TurnFact("base", 0L, 1L, null, t0, "DONE", List.of()));
        String meta = ConversationFactStore.metaKey("conv-c");
        Duration ttlBefore = this.redis.ttls.get(meta);
        int workers = 4;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(workers);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>();
        for (int i = 0; i < workers; i++) {
            int index = i;
            futures.add(pool.submit(() -> {
                try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
                    start.await();
                    append("conv-c", new TurnFact("t" + index, 0L, 1L, null,
                            t0.plusSeconds(index + 1), "DONE", List.of()));
                }
                return null;
            }));
        }
        start.countDown();
        for (java.util.concurrent.Future<?> future : futures) {
            future.get(20, java.util.concurrent.TimeUnit.SECONDS);
        }
        pool.shutdownNow();

        ConversationSnapshot snapshot = this.store.load("conv-c");
        assertThat(snapshot.turns()).hasSize(workers + 1);
        assertThat(snapshot.turns()).extracting(TurnFact::turnSeq).doesNotHaveDuplicates();
        assertThat(this.redis.ttls.get(meta)).isGreaterThanOrEqualTo(ttlBefore);
    }

    @Test
    void crossTenantLoadReturnsEmptyAndWritesAreRejected() {
        Instant t0 = CLOCK.instant();
        append("conv-iso", new TurnFact("turn-iso", 0L, 1L, null, t0, "DONE", List.of()));
        putPendingCurrent("conv-iso", new PendingCardFact("card-iso", "CONFIRM", "run-1",
                "turn-iso", 1, PendingStatus.PENDING, t0.toEpochMilli()));

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(2L, 202L)) {
            assertThat(this.store.load("conv-iso").exists()).isFalse();
            assertThat(this.store.listPending("conv-iso")).isEmpty();
            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> append("conv-iso",
                                    new TurnFact("turn-x", 0L, 1L, null, t0, "DONE", List.of())))
                    .isInstanceOfSatisfying(FactAccessException.class,
                            ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.NOT_FOUND));
            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> closeCardCurrent("conv-iso", "card-iso", PendingStatus.APPROVED))
                    .isInstanceOfSatisfying(FactAccessException.class,
                            ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.NOT_FOUND));
        }
    }

    @Test
    void sessionKeysShareSlotAndCarryTieredTtl() {
        Instant t0 = CLOCK.instant();
        append("conv-k", new TurnFact("turn-k", 0L, 1L, null, t0, "DONE", List.of()));
        putSummary("conv-k", view("s-k", 1L, "x"));
        putFeedbackCurrent("conv-k", new FeedbackFact("f-k", "m1", 1, "r", t0));
        putPendingCurrent("conv-k", new PendingCardFact("card-k", "CONFIRM", "run-1",
                "turn-k", 1, PendingStatus.PENDING, t0.toEpochMilli()));

        String base = ConversationFactStore.baseKey("conv-k");
        assertThat(base).isEqualTo("ai:v1:{c:conv-k}");
        assertThat(base).doesNotContain("1:101");
        assertThat(ConversationFactStore.metaKey("conv-k")).startsWith(base + ":");
        assertThat(ConversationFactStore.turnsKey("conv-k")).startsWith(base + ":");
        assertThat(ConversationFactStore.turnKey("conv-k", "turn-k")).startsWith(base + ":");
        assertThat(ConversationFactStore.summaryKey("conv-k")).startsWith(base + ":");
        assertThat(ConversationFactStore.feedbackKey("conv-k")).startsWith(base + ":");
        assertThat(ConversationFactStore.pendingKey("conv-k")).startsWith(base + ":");

        Duration five = Duration.ofHours(24).plusMinutes(5);
        Duration thirty = Duration.ofHours(24).plusMinutes(30);
        assertThat(this.redis.ttls.get(ConversationFactStore.metaKey("conv-k"))).isEqualTo(five);
        assertThat(this.redis.ttls.get(ConversationFactStore.turnsKey("conv-k"))).isEqualTo(five);
        assertThat(this.redis.ttls.get(ConversationFactStore.turnKey("conv-k", "turn-k"))).isEqualTo(five);
        assertThat(this.redis.ttls.get(ConversationFactStore.summaryKey("conv-k"))).isEqualTo(thirty);
        assertThat(this.redis.ttls.get(ConversationFactStore.feedbackKey("conv-k"))).isEqualTo(thirty);
        assertThat(this.redis.ttls.get(ConversationFactStore.pendingKey("conv-k"))).isEqualTo(thirty);
    }

    @Test
    void putSummaryViewCannotMoveCoveredSeqBackward() {
        Instant t0 = CLOCK.instant();
        append("conv-sb", new TurnFact("turn-sb", 0L, 1L, null, t0, "DONE", List.of()));
        putSummary("conv-sb", view("s1", 3L, "new"));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> putSummary("conv-sb", view("s2", 2L, "old")))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.CONFLICT));
        assertThat(this.store.load("conv-sb").summaryView().summaryCoveredSeq()).isEqualTo(3L);
    }

    @Test
    void expiredConversationRejectsWritesAndDoesNotExtend() {
        Instant t0 = CLOCK.instant();
        append("conv-e", new TurnFact("turn-e", 0L, 1L, null, t0, "DONE", List.of()));
        putPendingCurrent("conv-e", new PendingCardFact("card-e", "CONFIRM", "r", "turn-e",
                1, PendingStatus.PENDING, t0.toEpochMilli()));
        String meta = ConversationFactStore.metaKey("conv-e");
        long expiresBefore = Long.parseLong(this.redis.hash(meta).get("expiresAt"));
        ConversationFactStore expired = new ConversationFactStore(this.redis.redis,
                new AiProperties(), Clock.fixed(t0.plus(Duration.ofHours(25)), ZoneOffset.UTC));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> expired.append("conv-e",
                        new TurnFact("turn-e2", 0L, 1L, null, t0, "DONE", List.of())))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.EXPIRED));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> expired.publishSummary("conv-e",
                        view("s", 1L, "x"), 0L, 1L, new ClaimToken("test", 1L, t0)))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.EXPIRED));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> expired.putFeedback("conv-e",
                        new FeedbackFact("f", "m1", 1, "r", t0), 1L))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.EXPIRED));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> expired.putPending("conv-e",
                        new PendingCardFact("card-e2", "CONFIRM", "r", "turn-e",
                                1, PendingStatus.PENDING, t0.toEpochMilli()), 1L))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.EXPIRED));
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> expired.closeCard("conv-e", "card-e", PendingStatus.APPROVED, 1L))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.EXPIRED));

        ConversationFactStore.TouchResult touched = expired.touchActivity("conv-e",
                t0.plus(Duration.ofHours(25)), t0.plus(Duration.ofHours(25)));
        assertThat(touched.outcome()).isEqualTo(ConversationFactStore.TouchOutcome.EXPIRED);
        assertThat(Long.parseLong(this.redis.hash(meta).get("expiresAt"))).isEqualTo(expiresBefore);
    }

    @Test
    void guardBlocksEveryWriteAndKeepsOldFeedback() {
        Instant t0 = CLOCK.instant();
        append("conv-g", new TurnFact("turn-g", 0L, 1L, null, t0, "DONE", List.of()));
        putSummary("conv-g", view("s", 1L, "old"));
        putFeedbackCurrent("conv-g", new FeedbackFact("f", "m1", 1, "old", t0));
        putPendingCurrent("conv-g", new PendingCardFact("card-g", "CONFIRM", "r", "turn-g",
                1, PendingStatus.PENDING, t0.toEpochMilli()));
        String feedbackBefore = this.redis.hash(ConversationFactStore.feedbackKey("conv-g")).get("m1");
        this.redis.strings.put(ConversationFactStore.guardKey("conv-g"), "PURGING:9");
        this.redis.ttls.put(ConversationFactStore.guardKey("conv-g"), Duration.ofHours(1));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> append("conv-g",
                        new TurnFact("turn-g2", 0L, 1L, null, t0, "DONE", List.of())))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.PURGING));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> putSummary("conv-g", view("s2", 2L, "new")))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.PURGING));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> putFeedbackCurrent("conv-g",
                        new FeedbackFact("f2", "m1", -1, "new", t0)))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.PURGING));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> putPendingCurrent("conv-g",
                        new PendingCardFact("card-g2", "CONFIRM", "r", "turn-g",
                                1, PendingStatus.PENDING, t0.toEpochMilli())))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.PURGING));
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> closeCardCurrent("conv-g", "card-g", PendingStatus.APPROVED))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.PURGING));

        assertThat(this.redis.hash(ConversationFactStore.feedbackKey("conv-g")).get("m1"))
                .isEqualTo(feedbackBefore);
    }

    @Test
    void unknownSchemaVersionFailsClosed() {
        Instant t0 = CLOCK.instant();
        append("conv-sv", new TurnFact("turn-sv", 0L, 1L, null, t0, "DONE", List.of()));
        this.redis.hash(ConversationFactStore.metaKey("conv-sv")).put("schemaVersion", "99");

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> this.store.load("conv-sv"))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason())
                                .isEqualTo(FactAccessException.Reason.SCHEMA_UNSUPPORTED));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> putSummary("conv-sv", view("s", 1L, "x")))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason())
                                .isEqualTo(FactAccessException.Reason.SCHEMA_UNSUPPORTED));
    }

    @Test
    void feedbackSupportsChangeCancelAndIdempotent() {
        Instant t0 = CLOCK.instant();
        append("conv-fb", new TurnFact("turn-fb", 0L, 1L, null, t0, "DONE", List.of()));
        FeedbackFact first = new FeedbackFact("f1", "m1", 1, "old", t0);
        putFeedbackCurrent("conv-fb", first);
        putFeedbackCurrent("conv-fb", new FeedbackFact("f2", "m1", 1, "old", t0.plusSeconds(5)));

        List<FeedbackFact> afterDuplicate = this.store.load("conv-fb").feedback();
        assertThat(afterDuplicate).hasSize(1);
        assertThat(afterDuplicate.get(0).feedbackId()).isEqualTo("f1");
        assertThat(afterDuplicate.get(0).createdAt()).isEqualTo(t0);

        putFeedbackCurrent("conv-fb", new FeedbackFact("f2", "m1", -1, "new", t0.plusSeconds(9)));
        List<FeedbackFact> afterChange = this.store.load("conv-fb").feedback();
        assertThat(afterChange).hasSize(1);
        assertThat(afterChange.get(0).rating()).isEqualTo(-1);
        assertThat(afterChange.get(0).reasonCode()).isEqualTo("new");
        assertThat(afterChange.get(0).feedbackId()).isEqualTo("f1");

        cancelFeedbackCurrent("conv-fb", "m1");
        cancelFeedbackCurrent("conv-fb", "m1");
        assertThat(this.store.load("conv-fb").feedback()).isEmpty();
    }

    @Test
    void d03AssignsOrderAndEnforcesClientRequestIdempotency() {
        Instant t0 = CLOCK.instant();
        TurnFact turn = new TurnFact("turn-d3", 0L, 1L, "req-1", t0, "DONE",
                List.of(new MessageFact("m1", 0L, "user", "FINAL",
                                List.of(new PartFact("p1", 0, "text", "one"),
                                        new PartFact("p2", 0, "text", "two"))),
                        new MessageFact("m2", 0L, "assistant", "FINAL",
                                List.of(new PartFact("p3", 0, "text", "three")))));
        append("conv-d3", turn);
        append("conv-d3", new TurnFact("turn-d3", 0L, 1L, "req-1", t0, "DONE",
                turn.messages()));

        ConversationSnapshot snapshot = this.store.load("conv-d3");
        assertThat(snapshot.turns()).hasSize(1);
        assertThat(snapshot.turns().get(0).messages()).extracting(MessageFact::messageSeq)
                .containsExactly(1L, 2L);
        assertThat(snapshot.turns().get(0).messages().get(0).parts())
                .extracting(PartFact::partSeq).containsExactly(1, 2);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> append("conv-d3",
                        new TurnFact("turn-other", 0L, 1L, "req-1", t0, "DONE", List.of())))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.CONFLICT));
    }

    @Test
    void d03ToolPairingIsEnforcedInB1() {
        Instant t0 = CLOCK.instant();
        String callId = "call-1";
        TurnFact valid = new TurnFact("turn-pair", 0L, 1L, null, t0, "DONE",
                List.of(new MessageFact("m1", 0L, "assistant", "FINAL",
                        List.of(new PartFact(callId, 0, "tool_call", "{}"),
                                new PartFact(callId, 0, "tool_result", "{}")))));
        append("conv-pair", valid);
        assertThat(this.store.load("conv-pair").turns()).hasSize(1);

        TurnFact orphan = new TurnFact("turn-orphan", 0L, 1L, null, t0, "DONE",
                List.of(new MessageFact("m1", 0L, "tool", "FINAL",
                        List.of(new PartFact("orphan", 0, "tool_result", "{}")))));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> append("conv-orphan", orphan))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.CONFLICT));

        TurnFact duplicate = new TurnFact("turn-dup", 0L, 1L, null, t0, "DONE",
                List.of(new MessageFact("m1", 0L, "assistant", "FINAL",
                        List.of(new PartFact("dup", 0, "tool_call", "{}"),
                                new PartFact("dup", 0, "tool_result", "{}"),
                                new PartFact("dup", 0, "tool_result", "{}")))));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> append("conv-dup", duplicate))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.CONFLICT));

        TurnFact unpaired = new TurnFact("turn-unpaired", 0L, 1L, null, t0, "DONE",
                List.of(new MessageFact("m1", 0L, "assistant", "FINAL",
                        List.of(new PartFact("unpaired", 0, "tool_call", "{}")))));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> append("conv-unpaired", unpaired))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.CONFLICT));

        TurnFact reuse = new TurnFact("turn-reuse", 0L, 1L, null, t0, "DONE",
                List.of(new MessageFact("m1", 0L, "assistant", "FINAL",
                        List.of(new PartFact(callId, 0, "tool_call", "{}"),
                                new PartFact(callId, 0, "tool_result", "{}")))));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> append("conv-pair", reuse))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.CONFLICT));

        TurnFact interleaved = new TurnFact("turn-interleaved", 0L, 1L, null, t0, "DONE",
                List.of(new MessageFact("m1", 0L, "assistant", "FINAL",
                        List.of(new PartFact("a", 0, "tool_call", "{}"),
                                new PartFact("b", 0, "tool_call", "{}"),
                                new PartFact("a", 0, "tool_result", "{}"),
                                new PartFact("b", 0, "tool_result", "{}")))));
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> append("conv-interleaved", interleaved))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.CONFLICT));

        append("conv-pending", new TurnFact("turn-pending-0", 0L, 1L, null, t0, "DONE", List.of()));
        putPendingCurrent("conv-pending", new PendingCardFact("card-pending", "CONFIRM", "r",
                "turn-pending", 1, 1, PendingStatus.PENDING, null, "call-pending", t0.toEpochMilli()));
        append("conv-pending", new TurnFact("turn-pending", 0L, 1L, null, t0, "DONE",
                List.of(new MessageFact("m1", 0L, "assistant", "FINAL",
                        List.of(new PartFact("call-pending", 0, "tool_call", "{}"))))));
        assertThat(this.store.load("conv-pending").turns()).hasSize(2);
    }

    @Test
    void d03ReplayDoesNotAdvanceEpochOrAddFacts() {
        Instant t0 = CLOCK.instant();
        this.store.create("conv-replay", t0);
        TurnFact turn = new TurnFact("turn-replay", 0L, 1L, "req-replay", t0, "DONE",
                List.of(new MessageFact("m1", 0L, "assistant", "FINAL",
                        List.of(new PartFact("call-r", 0, "tool_call", "{}"),
                                new PartFact("call-r", 0, "tool_result", "{}")))));
        long firstEpoch = this.store.append("conv-replay", turn);
        long secondEpoch = this.store.append("conv-replay", turn);

        assertThat(secondEpoch).isEqualTo(firstEpoch);
        ConversationSnapshot snapshot = this.store.load("conv-replay");
        assertThat(firstEpoch).isEqualTo(2L);
        assertThat(snapshot.turns()).hasSize(1);
        assertThat(snapshot.turns().get(0).turnSeq()).isEqualTo(1L);
        assertThat(snapshot.turns().get(0).messages()).hasSize(1);
        assertThat(snapshot.turns().get(0).messages().get(0).parts()).hasSize(2);
        assertThat(snapshot.turns().get(0).messages().get(0).parts())
                .extracting(PartFact::kind).containsExactly("tool_call", "tool_result");
        assertThat(snapshot.epoch()).isEqualTo(firstEpoch);
        assertThat(this.redis.hash(ConversationFactStore.metaKey("conv-replay")).get("turnSeq"))
                .isEqualTo("1");
        assertThat(this.redis.hash(ConversationFactStore.metaKey("conv-replay")).get("version"))
                .isEqualTo("1");
    }

    @Test
    void d03TwoClientsBothStartAtEpochOneAndSecondIsStale() {
        Instant t0 = CLOCK.instant();
        this.store.create("conv-race", t0);
        long firstSees = this.store.currentEpoch("conv-race");
        long secondSees = this.store.currentEpoch("conv-race");

        this.store.append("conv-race", new TurnFact("turn-first", 0L, firstSees, null, t0,
                "DONE", List.of()));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> this.store.append("conv-race",
                        new TurnFact("turn-second", 0L, secondSees, null, t0, "DONE", List.of())))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.STALE_EPOCH));
    }

    @Test
    void currentEpochKeepsLegacyGuardSemantics() {
        Instant t0 = CLOCK.instant();
        append("conv-eg", new TurnFact("turn-eg", 0L, 1L, null, t0, "DONE", List.of()));
        assertThat(this.store.currentEpoch("conv-eg")).isEqualTo(2L);

        this.redis.strings.put(ConversationFactStore.guardKey("conv-eg"), "PURGING:9:1");
        assertThat(this.store.currentEpoch("conv-eg")).isEqualTo(2L);

        this.redis.strings.put(ConversationFactStore.guardKey("conv-eg"), "PURGED:9:1");
        assertThat(this.store.currentEpoch("conv-eg")).isEqualTo(2L);
    }

    @Test
    void ownerAccessReturnsGuardStateWithoutReadingTurns() {
        Instant t0 = CLOCK.instant();
        append("conv-oa", new TurnFact("turn-oa", 0L, 1L, null, t0, "DONE", List.of()));
        this.redis.hash(ConversationFactStore.turnKey("conv-oa", "turn-oa"))
                .put("fact", "{not-json");

        assertThat(this.store.ownerAccess("conv-oa"))
                .isEqualTo(ConversationFactStore.OwnerAccess.OWNED);

        this.redis.strings.put(ConversationFactStore.guardKey("conv-oa"), "PURGING:9:1");
        assertThat(this.store.ownerAccess("conv-oa"))
                .isEqualTo(ConversationFactStore.OwnerAccess.PURGING);

        this.redis.strings.put(ConversationFactStore.guardKey("conv-oa"), "PURGED:9:1");
        assertThat(this.store.ownerAccess("conv-oa"))
                .isEqualTo(ConversationFactStore.OwnerAccess.EXPIRED);
        this.redis.strings.remove(ConversationFactStore.guardKey("conv-oa"));

        org.mockito.Mockito.verify(this.redis.redis.opsForZSet(), org.mockito.Mockito.never())
                .zCard(org.mockito.ArgumentMatchers.anyString());
        org.mockito.Mockito.verify(this.redis.redis.opsForZSet(), org.mockito.Mockito.never())
                .reverseRange(org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong());
        org.mockito.Mockito.verify(this.redis.redis.opsForZSet(), org.mockito.Mockito.never())
                .range(org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong());

        try (RequestContextUtils.SafeCloseable other = RequestContextUtils.useContext(1L, 202L)) {
            assertThat(this.store.ownerAccess("conv-oa"))
                    .isEqualTo(ConversationFactStore.OwnerAccess.NOT_FOUND);
        }
    }

    @Test
    void staleEpochIsRejected() {
        Instant t0 = CLOCK.instant();
        append("conv-ep", new TurnFact("turn-ep1", 0L, 1L, null, t0, "DONE", List.of()));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> this.store.append("conv-ep",
                        new TurnFact("turn-ep2", 0L, 1L, null, t0, "DONE", List.of())))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.STALE_EPOCH));

        this.store.append("conv-ep",
                new TurnFact("turn-ep3", 0L, 2L, null, t0, "DONE", List.of()));
        assertThat(this.store.load("conv-ep").turns()).hasSize(2);
    }

    @Test
    void deleteAfterMetaGoneRequiresMatchingPurgingGuard() {
        Instant t0 = CLOCK.instant();
        append("conv-gf", new TurnFact("turn-gf", 0L, 1L, null, t0, "DONE", List.of()));
        long epoch = systemEpoch("conv-gf");

        try (RunIdentityScope.Scope ignored =
                     RunIdentityScope.open(1L, TenantUser.SYSTEM_USER_ID)) {
            assertThat(this.store.delete("conv-gf", epoch).completed()).isTrue();
            PurgeResult withoutGuard = this.store.delete("conv-gf", epoch);
            assertThat(withoutGuard.completed()).isFalse();
            assertThat(withoutGuard.phase()).isEqualTo("ABSENT");

            this.redis.strings.put(ConversationFactStore.guardKey("conv-gf"),
                    "PURGING:" + epoch + ":1");
            this.redis.ttls.put(ConversationFactStore.guardKey("conv-gf"), Duration.ofHours(1));
            PurgeResult resumed = this.store.delete("conv-gf", epoch);
            assertThat(resumed.completed()).isTrue();
            assertThat(resumed.deletedKeys()).isZero();

            PurgeResult otherFence = this.store.delete("conv-gf", epoch - 1L);
            assertThat(otherFence.completed()).isFalse();
            assertThat(otherFence.phase()).isEqualTo("ABSENT");
        }
        assertThat(this.redis.strings.get(ConversationFactStore.guardKey("conv-gf")))
                .isEqualTo("PURGING:" + epoch + ":1");
    }

    @Test
    void loadReadsAllBatchesAndDetectsEpochChange() {
        Instant t0 = CLOCK.instant();
        for (int i = 0; i < 65; i++) {
            append("conv-pg", new TurnFact("turn-" + i, 0L, 1L, null, t0, "DONE", List.of()));
        }
        assertThat(this.store.load("conv-pg").turns()).hasSize(65);

        String meta = ConversationFactStore.metaKey("conv-pg");
        long version = Long.parseLong(this.redis.hash(meta).get("version"));
        this.redis.beforeZCard = () -> this.redis.hash(meta).put("version", Long.toString(version + 1));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> this.store.load("conv-pg"))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.CONFLICT));
    }

    @Test
    void partialFactDeleteKeepsMetaAndResumesWithoutGuardMutation() {
        Instant t0 = CLOCK.instant();
        append("conv-pf", new TurnFact("turn-pf", 0L, 1L, null, t0, "DONE", List.of()));
        putPendingCurrent("conv-pf", new PendingCardFact("card-pf", "CONFIRM", "r", "turn-pf",
                1, PendingStatus.PENDING, t0.toEpochMilli()));
        this.redis.failDeleteContaining = ":pending";
        long epoch = systemEpoch("conv-pf");

        try (RunIdentityScope.Scope ignored =
                     RunIdentityScope.open(1L, TenantUser.SYSTEM_USER_ID)) {
            PurgeResult partial = this.store.delete("conv-pf", epoch);
            assertThat(partial.completed()).isFalse();
            assertThat(partial.phase()).isEqualTo("pending");
            assertThat(this.redis.strings.get(ConversationFactStore.guardKey("conv-pf"))).isNull();
            assertThat(this.redis.exists(ConversationFactStore.metaKey("conv-pf"))).isTrue();

            this.redis.failDeleteContaining = null;
            PurgeResult completed = this.store.delete("conv-pf", epoch);
            assertThat(completed.completed()).isTrue();
        }
        assertThat(this.redis.strings.get(ConversationFactStore.guardKey("conv-pf"))).isNull();
        assertThat(this.redis.exists(ConversationFactStore.metaKey("conv-pf"))).isFalse();
    }

    @Test
    void guardOnlyRecoveryDeletesResidualContentKeysBeforeCompleted() {
        Instant t0 = CLOCK.instant();
        append("conv-go", new TurnFact("turn-go", 0L, 1L, null, t0, "DONE", List.of()));
        putPendingCurrent("conv-go", new PendingCardFact("card-go", "CONFIRM", "r", "turn-go",
                1, PendingStatus.PENDING, t0.toEpochMilli()));
        putSummary("conv-go", view("s", 1L, "x"));
        putFeedbackCurrent("conv-go", new FeedbackFact("f", "m1", 1, "x", t0));
        this.redis.hash(ConversationFactStore.artifactRefsKey("conv-go")).put("file-1", "{}");
        long epoch = this.store.currentEpoch("conv-go");
        this.redis.hashes.remove(ConversationFactStore.metaKey("conv-go"));
        this.redis.strings.put(ConversationFactStore.guardKey("conv-go"), "PURGING:" + epoch + ":1");

        try (RunIdentityScope.Scope ignored =
                     RunIdentityScope.open(1L, TenantUser.SYSTEM_USER_ID)) {
            PurgeResult result = this.store.delete("conv-go", epoch);
            assertThat(result.completed()).isTrue();
            assertThat(result.deletedKeys()).as("guard-only 恢复必须真实删除残留内容与 turn/turns")
                    .isGreaterThanOrEqualTo(6);
        }
        assertThat(this.redis.exists(ConversationFactStore.pendingKey("conv-go"))).isFalse();
        assertThat(this.redis.exists(ConversationFactStore.summaryKey("conv-go"))).isFalse();
        assertThat(this.redis.exists(ConversationFactStore.feedbackKey("conv-go"))).isFalse();
        assertThat(this.redis.exists(ConversationFactStore.artifactRefsKey("conv-go"))).isFalse();
        assertThat(this.redis.exists(ConversationFactStore.turnKey("conv-go", "turn-go"))).isFalse();
        assertThat(this.redis.exists(ConversationFactStore.turnsKey("conv-go"))).isFalse();
        assertThat(this.redis.strings.get(ConversationFactStore.guardKey("conv-go"))).isNotNull();
    }

    @Test
    void guardOnlyRecoveryDeleteFailureIsNotCompleted() {
        Instant t0 = CLOCK.instant();
        append("conv-gf", new TurnFact("turn-gf", 0L, 1L, null, t0, "DONE", List.of()));
        putPendingCurrent("conv-gf", new PendingCardFact("card-gf", "CONFIRM", "r", "turn-gf",
                1, PendingStatus.PENDING, t0.toEpochMilli()));
        long epoch = this.store.currentEpoch("conv-gf");
        this.redis.hashes.remove(ConversationFactStore.metaKey("conv-gf"));
        this.redis.strings.put(ConversationFactStore.guardKey("conv-gf"), "PURGING:" + epoch + ":1");
        this.redis.failDeleteContaining = ":pending";

        try (RunIdentityScope.Scope ignored =
                     RunIdentityScope.open(1L, TenantUser.SYSTEM_USER_ID)) {
            PurgeResult result = this.store.delete("conv-gf", epoch);
            assertThat(result.completed()).isFalse();
            assertThat(result.phase()).isEqualTo("pending");
        }
        this.redis.failDeleteContaining = null;
        assertThat(this.redis.exists(ConversationFactStore.pendingKey("conv-gf"))).isTrue();
    }

    @Test
    void concurrentCloseKeepsFirstTerminalStatus() throws Exception {
        Instant t0 = CLOCK.instant();
        append("conv-cc", new TurnFact("turn-cc", 0L, 1L, null, t0, "DONE", List.of()));
        putPendingCurrent("conv-cc", new PendingCardFact("card-cc", "CONFIRM", "r", "turn-cc",
                1, PendingStatus.PENDING, t0.toEpochMilli()));
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>();
        for (PendingStatus status : List.of(PendingStatus.APPROVED, PendingStatus.REJECTED)) {
            futures.add(pool.submit(() -> {
                try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
                    start.await();
                    closeCardCurrent("conv-cc", "card-cc", status);
                }
                return null;
            }));
        }
        start.countDown();
        for (java.util.concurrent.Future<?> future : futures) {
            future.get(20, java.util.concurrent.TimeUnit.SECONDS);
        }
        pool.shutdownNow();

        List<PendingCard> cards = this.store.listPending("conv-cc");
        assertThat(cards).hasSize(1);
        assertThat(cards.get(0).status()).isIn(PendingStatus.APPROVED, PendingStatus.REJECTED);
    }

    @Test
    void closedPendingCardNoLongerExemptsUnpairedToolCall() {
        Instant t0 = CLOCK.instant();
        for (PendingStatus status : List.of(PendingStatus.APPROVED,
                PendingStatus.CANCELLED, PendingStatus.EXPIRED)) {
            String conversationId = "conv-close-" + status;
            String cardId = "card-close-" + status;
            String callId = "call-close-" + status;
            append(conversationId, new TurnFact("turn-close-" + status, 0L, 1L, null, t0,
                    "DONE", List.of()));
            putPendingCurrent(conversationId, new PendingCardFact(cardId, "CONFIRM", "r",
                    "turn-close-" + status, 1, 1, PendingStatus.PENDING, null, callId, t0.toEpochMilli()));
            closeCardCurrent(conversationId, cardId, status);

            TurnFact unpaired = new TurnFact("turn-after-" + status, 0L, 1L, null, t0, "DONE",
                    List.of(new MessageFact("m1", 0L, "assistant", "FINAL",
                            List.of(new PartFact(callId, 0, "tool_call", "{}")))));
            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> append(conversationId, unpaired))
                    .isInstanceOfSatisfying(FactAccessException.class,
                            ex -> assertThat(ex.reason())
                                    .isEqualTo(FactAccessException.Reason.CONFLICT));
        }
    }

    @Test
    void systemPurgeHandlesExpiredMetaAndIsIdempotent() {
        Instant t0 = CLOCK.instant();
        append("conv-exp-sys", new TurnFact("turn-exp-sys", 0L, 1L, null, t0, "DONE", List.of()));
        ConversationFactStore expired = new ConversationFactStore(this.redis.redis,
                new AiProperties(), Clock.fixed(t0.plus(Duration.ofHours(25)), ZoneOffset.UTC));

        try (RunIdentityScope.Scope ignored =
                     RunIdentityScope.open(1L, TenantUser.SYSTEM_USER_ID)) {
            Long epoch = expired.currentEpochForSystem("conv-exp-sys");
            assertThat(epoch).isNotNull();
            assertThat(expired.delete("conv-exp-sys", epoch).completed()).isTrue();
            assertThat(expired.delete("conv-exp-sys", epoch).completed()).isFalse();

            this.redis.strings.put(ConversationFactStore.guardKey("conv-exp-sys"),
                    "PURGING:" + epoch + ":1");
            this.redis.ttls.put(ConversationFactStore.guardKey("conv-exp-sys"),
                    Duration.ofHours(1));
            PurgeResult resumed = expired.delete("conv-exp-sys", epoch);
            assertThat(resumed.completed()).isTrue();
            assertThat(resumed.deletedKeys()).isZero();
        }
        assertThat(this.redis.strings.get(ConversationFactStore.guardKey("conv-exp-sys")))
                .startsWith("PURGING:");
        assertThat(this.redis.exists(ConversationFactStore.metaKey("conv-exp-sys"))).isFalse();
    }

    @Test
    void currentEpochForSystemReadsMetaGuardAndAbsent() {
        Instant t0 = CLOCK.instant();
        try (RunIdentityScope.Scope ignored =
                     RunIdentityScope.open(1L, TenantUser.SYSTEM_USER_ID)) {
            this.store.create("conv-sys", t0);
            assertThat(this.store.currentEpochForSystem("conv-sys")).isEqualTo(1L);
            this.store.append("conv-sys", new TurnFact("turn-sys", 0L, 1L, null, t0,
                    "DONE", List.of()));
            assertThat(this.store.currentEpochForSystem("conv-sys")).isEqualTo(2L);

            this.redis.strings.put(ConversationFactStore.guardKey("conv-sys"), "PURGING:2:1");
            this.redis.hash(ConversationFactStore.metaKey("conv-sys")).clear();
            this.redis.hash(ConversationFactStore.metaKey("conv-sys")).put("expiresAt", "1");
            assertThat(this.store.currentEpochForSystem("conv-sys")).isEqualTo(2L);

            this.redis.strings.put(ConversationFactStore.guardKey("conv-sys"), "PURGED:2:1");
            assertThat(this.store.currentEpochForSystem("conv-sys")).isEqualTo(2L);

            this.redis.strings.remove(ConversationFactStore.guardKey("conv-sys"));
            this.redis.hash(ConversationFactStore.metaKey("conv-sys")).clear();
            assertThat(this.store.currentEpochForSystem("conv-sys")).isNull();
        }
    }

    @Test
    void purgeRequiresSystemIdentityAndExactFence() {
        Instant t0 = CLOCK.instant();
        append("conv-auth", new TurnFact("turn-auth", 0L, 1L, null, t0, "DONE", List.of()));
        long epoch = systemEpoch("conv-auth");

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> this.store.delete("conv-auth", epoch))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason())
                                .isEqualTo(FactAccessException.Reason.UNAUTHORIZED));
        try (RunIdentityScope.Scope ignored =
                     RunIdentityScope.open(2L, TenantUser.SYSTEM_USER_ID)) {
            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> this.store.delete("conv-auth", epoch))
                    .isInstanceOfSatisfying(FactAccessException.class,
                            ex -> assertThat(ex.reason())
                                    .isEqualTo(FactAccessException.Reason.UNAUTHORIZED));
        }
        try (RunIdentityScope.Scope ignored =
                     RunIdentityScope.open(1L, TenantUser.SYSTEM_USER_ID)) {
            assertThat(this.store.delete("conv-auth", epoch).completed()).isTrue();
        }
    }

    @Test
    void deleteWithStaleFenceKeepsFactsUntouched() {
        Instant t0 = CLOCK.instant();
        append("conv-in", new TurnFact("turn-in", 0L, 1L, null, t0, "DONE", List.of()));
        putPendingCurrent("conv-in", new PendingCardFact("card-in", "CONFIRM", "r", "turn-in",
                1, PendingStatus.PENDING, t0.toEpochMilli()));
        long epoch = systemEpoch("conv-in");

        try (RunIdentityScope.Scope ignored =
                     RunIdentityScope.open(1L, TenantUser.SYSTEM_USER_ID)) {
            PurgeResult stale = this.store.delete("conv-in", epoch + 1L);
            assertThat(stale.stale()).isTrue();
            assertThat(stale.completed()).isFalse();
            assertThat(this.redis.exists(ConversationFactStore.metaKey("conv-in"))).isTrue();
            assertThat(this.redis.exists(ConversationFactStore.pendingKey("conv-in"))).isTrue();
            assertThat(this.redis.strings.get(ConversationFactStore.guardKey("conv-in"))).isNull();

            assertThat(this.store.delete("conv-in", epoch).completed()).isTrue();
        }
        assertThat(this.redis.strings.get(ConversationFactStore.guardKey("conv-in"))).isNull();
        assertThat(this.redis.exists(ConversationFactStore.metaKey("conv-in"))).isFalse();
    }

    @Test
    void metaGoneWithMatchingPurgingGuardReDeletesResidualFacts() {
        Instant t0 = CLOCK.instant();
        append("conv-mg", new TurnFact("turn-mg", 0L, 1L, null, t0, "DONE", List.of()));
        long epoch = systemEpoch("conv-mg");
        this.redis.strings.put(ConversationFactStore.guardKey("conv-mg"), "PURGING:" + epoch + ":1");
        this.redis.ttls.put(ConversationFactStore.guardKey("conv-mg"), Duration.ofHours(1));
        this.redis.hash(ConversationFactStore.metaKey("conv-mg")).clear();

        try (RunIdentityScope.Scope ignored =
                     RunIdentityScope.open(1L, TenantUser.SYSTEM_USER_ID)) {
            PurgeResult result = this.store.delete("conv-mg", epoch);
            assertThat(result.completed()).isTrue();
            assertThat(result.deletedKeys()).as("meta 已删但仍有残留事实：guard-only 必须幂等重删").isEqualTo(3);
        }
        assertThat(this.redis.exists(ConversationFactStore.turnKey("conv-mg", "turn-mg"))).isFalse();
        assertThat(this.redis.exists(ConversationFactStore.turnsKey("conv-mg"))).isFalse();
        assertThat(this.redis.exists(ConversationFactStore.metaKey("conv-mg"))).isFalse();
        assertThat(this.redis.strings.get(ConversationFactStore.guardKey("conv-mg")))
                .isEqualTo("PURGING:" + epoch + ":1");
    }

    @Test
    void deleteNeverRemovesDueOrWritesGuard() {
        Instant t0 = CLOCK.instant();
        append("conv-due", new TurnFact("turn-due", 0L, 1L, null, t0, "DONE", List.of()));
        this.redis.zsets.computeIfAbsent("ai:v1:due", ignored -> new ConcurrentHashMap<>())
                .put("conv-due", 1.0);
        long epoch = systemEpoch("conv-due");
        try (RunIdentityScope.Scope ignored =
                     RunIdentityScope.open(1L, TenantUser.SYSTEM_USER_ID)) {
            assertThat(this.store.delete("conv-due", epoch).completed()).isTrue();
        }
        assertThat(this.redis.zsets.get("ai:v1:due")).containsKey("conv-due");
        assertThat(this.redis.strings.get(ConversationFactStore.guardKey("conv-due"))).isNull();
    }

    @Test
    void metaGoneWithMatchingPurgedGuardCompletesZero() {
        Instant t0 = CLOCK.instant();
        append("conv-dz", new TurnFact("turn-dz", 0L, 1L, null, t0, "DONE", List.of()));
        long epoch = systemEpoch("conv-dz");
        try (RunIdentityScope.Scope ignored =
                     RunIdentityScope.open(1L, TenantUser.SYSTEM_USER_ID)) {
            assertThat(this.store.delete("conv-dz", epoch).completed()).isTrue();
        }

        this.redis.strings.put(ConversationFactStore.guardKey("conv-dz"),
                "PURGED:" + epoch + ":1");
        this.redis.ttls.put(ConversationFactStore.guardKey("conv-dz"), Duration.ofHours(1));
        try (RunIdentityScope.Scope ignored =
                     RunIdentityScope.open(1L, TenantUser.SYSTEM_USER_ID)) {
            PurgeResult result = this.store.delete("conv-dz", epoch);
            assertThat(result.completed()).isTrue();
            assertThat(result.deletedKeys()).isZero();
        }
        assertThat(this.redis.strings.get(ConversationFactStore.guardKey("conv-dz")))
                .isEqualTo("PURGED:" + epoch + ":1");
    }

    @Test
    void listPendingRejectsPurgingAndExpired() {
        Instant t0 = CLOCK.instant();
        append("conv-lp", new TurnFact("turn-lp", 0L, 1L, null, t0, "DONE", List.of()));
        putPendingCurrent("conv-lp", new PendingCardFact("card-lp", "CONFIRM", "r", "turn-lp",
                1, PendingStatus.PENDING, t0.toEpochMilli()));
        this.redis.strings.put(ConversationFactStore.guardKey("conv-lp"), "PURGING:2:1");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> this.store.listPending("conv-lp"))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.PURGING));

        this.redis.strings.remove(ConversationFactStore.guardKey("conv-lp"));
        ConversationFactStore expired = new ConversationFactStore(this.redis.redis,
                new AiProperties(), Clock.fixed(t0.plus(Duration.ofHours(25)), ZoneOffset.UTC));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> expired.listPending("conv-lp"))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.EXPIRED));
    }

    @Test
    void schemaVersionIsEnforcedOnAppendActivityAndList() {
        Instant t0 = CLOCK.instant();
        append("conv-si", new TurnFact("turn-si", 0L, 1L, null, t0, "DONE", List.of()));
        this.redis.hash(ConversationFactStore.metaKey("conv-si")).put("schemaVersion", "99");

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> append("conv-si",
                        new TurnFact("turn-si2", 0L, 1L, null, t0, "DONE", List.of())))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason())
                                .isEqualTo(FactAccessException.Reason.SCHEMA_UNSUPPORTED));
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> this.store.touchActivity("conv-si", t0, t0))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason())
                                .isEqualTo(FactAccessException.Reason.SCHEMA_UNSUPPORTED));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> this.store.listPending("conv-si"))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason())
                                .isEqualTo(FactAccessException.Reason.SCHEMA_UNSUPPORTED));
    }

    @Test
    void epochZeroCannotBypassStaleWriteProtection() {
        Instant t0 = CLOCK.instant();
        append("conv-e0", new TurnFact("turn-e0", 0L, 1L, null, t0, "DONE", List.of()));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new TurnFact("turn-zero", 0L, 0L,
                        null, t0, "DONE", List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> this.store.append("conv-e0",
                        new TurnFact("turn-e0b", 0L, 1L, null, t0, "DONE", List.of())))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.STALE_EPOCH));
    }

    @Test
    void unknownAndForeignCardUseOwnerAndForeignIdentity() {
        Instant t0 = CLOCK.instant();
        append("conv-nf2", new TurnFact("turn-nf2", 0L, 1L, null, t0, "DONE", List.of()));
        putPendingCurrent("conv-nf2", new PendingCardFact("card-nf2", "CONFIRM", "r", "turn-nf2",
                1, PendingStatus.PENDING, t0.toEpochMilli()));

        FactAccessException unknown = org.assertj.core.api.Assertions.catchThrowableOfType(
                () -> closeCardCurrent("conv-nf2", "card-random", PendingStatus.APPROVED),
                FactAccessException.class);
        FactAccessException foreign;
        FactAccessException appendUnknown;
        FactAccessException appendForeign;
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(2L, 202L)) {
            foreign = org.assertj.core.api.Assertions.catchThrowableOfType(
                    () -> closeCardCurrent("conv-nf2", "card-nf2", PendingStatus.APPROVED),
                    FactAccessException.class);
            appendUnknown = org.assertj.core.api.Assertions.catchThrowableOfType(
                    () -> this.store.append("conv-random-new", new TurnFact("turn-random", 0L, 1L,
                            null, t0, "DONE", List.of())), FactAccessException.class);
            appendForeign = org.assertj.core.api.Assertions.catchThrowableOfType(
                    () -> this.store.append("conv-nf2", new TurnFact("turn-foreign", 0L, 1L,
                            null, t0, "DONE", List.of())), FactAccessException.class);
        }
        assertThat(unknown.reason()).isEqualTo(FactAccessException.Reason.NOT_FOUND);
        assertThat(foreign.reason()).isEqualTo(FactAccessException.Reason.NOT_FOUND);
        assertThat(unknown.getMessage()).isEqualTo(foreign.getMessage());
        assertThat(appendUnknown.reason()).isEqualTo(FactAccessException.Reason.NOT_FOUND);
        assertThat(appendForeign.reason()).isEqualTo(FactAccessException.Reason.NOT_FOUND);
        assertThat(appendUnknown.getMessage()).isEqualTo(appendForeign.getMessage());
    }

    @Test
    void loadReportsGuardAndMetaDisappearance() {
        Instant t0 = CLOCK.instant();
        append("conv-lg", new TurnFact("turn-lg", 0L, 1L, null, t0, "DONE", List.of()));
        this.redis.strings.put(ConversationFactStore.guardKey("conv-lg"), "PURGING:7:1");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> this.store.load("conv-lg"))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.PURGING));

        this.redis.strings.put(ConversationFactStore.guardKey("conv-lg"), "PURGED:7:1");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> this.store.load("conv-lg"))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.EXPIRED));

        this.redis.strings.remove(ConversationFactStore.guardKey("conv-lg"));
        this.redis.hash(ConversationFactStore.metaKey("conv-lg")).clear();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> this.store.load("conv-lg"))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.EXPIRED));
    }

    @Test
    void appendThenLoadIsVisibleAndOrderStable() {
        Instant t0 = CLOCK.instant();
        append("conv-a", new TurnFact("turn-1", 0L, 1L, null, t0, "DONE",
                List.of(new MessageFact("m1", 1L, "user", "FINAL",
                        List.of(new PartFact("p1", 1, "text", "hello"))))));
        append("conv-a", new TurnFact("turn-2", 0L, 1L, null, t0.plusSeconds(1), "DONE",
                List.of(new MessageFact("m2", 2L, "assistant", "FINAL",
                        List.of(new PartFact("p2", 1, "text", "world"))))));

        ConversationSnapshot snapshot = this.store.load("conv-a");

        assertThat(snapshot.exists()).isTrue();
        assertThat(snapshot.turns()).extracting(TurnFact::turnId)
                .containsExactly("turn-1", "turn-2");
        assertThat(snapshot.turns()).extracting(TurnFact::turnSeq)
                .containsExactly(1L, 2L);
        assertThat(snapshot.turns().getFirst().messages()).extracting(MessageFact::messageId)
                .containsExactly("m1");
    }

    @Test
    void appendAndReplaceFailClosedWhenJsonPatchRejected() {
        this.store.create("conv-patch-fail", CLOCK.instant());
        long epoch = this.store.currentEpoch("conv-patch-fail");
        doReturn(-14L).when(this.redis.redis)
                .execute(any(RedisScript.class), anyList(), any(Object[].class));

        TurnFact appendTurn = new TurnFact("turn-patch-append", 0L, epoch, "req-patch-append",
                CLOCK.instant(), "FINAL", List.of());
        assertThatThrownBy(() -> this.store.append("conv-patch-fail", appendTurn))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("json patch failed");

        TurnFact replaceTurn = new TurnFact("turn-patch-replace", 0L, epoch, "req-patch-replace",
                CLOCK.instant(), "FINAL", List.of());
        assertThatThrownBy(() -> this.store.replaceTurn("conv-patch-fail", replaceTurn))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("json patch failed");
    }

    @Test
    void loadTailWithRequiredTurnIncludesTurnOlderThanTail() {
        Instant t0 = CLOCK.instant();
        for (int index = 1; index <= 12; index++) {
            append("conv-tail", new TurnFact("turn-" + index, 0L, 1L, null, t0.plusSeconds(index),
                    "DONE", List.of()));
        }

        ConversationSnapshot snapshot = this.store.loadTail("conv-tail", 5, java.util.Set.of("turn-1"));

        assertThat(snapshot.turns()).extracting(TurnFact::turnId)
                .containsExactly("turn-1", "turn-8", "turn-9", "turn-10", "turn-11", "turn-12");
        assertThat(snapshot.turns()).extracting(TurnFact::turnSeq).isSorted();
    }

    @Test
    void replaceTurnReplacesSameRunWithoutCrossTurnToolConflict() {
        append("conv-replace", toolTurn("turn-replace", "req-tool", 1L, ""));
        long seqBefore = this.store.load("conv-replace").turns().getFirst().turnSeq();
        long epoch = this.store.currentEpoch("conv-replace");

        this.store.replaceTurn("conv-replace", toolTurn("turn-replace", "req-final", epoch, "最终答案"));

        ConversationSnapshot snapshot = this.store.load("conv-replace");
        assertThat(snapshot.turns()).extracting(TurnFact::turnId).containsExactly("turn-replace");
        assertThat(snapshot.turns().getFirst().turnSeq()).isEqualTo(seqBefore);
        assertThat(snapshot.turns().getFirst().messages()).flatExtracting(MessageFact::parts)
                .extracting(PartFact::partId).contains("call-1");
        assertThat(snapshot.turns().getFirst().messages().getLast().parts())
                .extracting(PartFact::payload).contains("最终答案");
    }

    @Test
    void replaceTurnKeepsToolPairingValidationWithinTurn() {
        Instant t0 = CLOCK.instant();
        append("conv-replace-pair", toolTurn("turn-pair", "req-tool", 1L, ""));
        long epoch = this.store.currentEpoch("conv-replace-pair");
        TurnFact broken = new TurnFact("turn-pair", 0L, epoch, "req-final", t0, "DONE",
                List.of(new MessageFact("m1", 1L, "tool", "FINAL",
                        List.of(new PartFact("call-1", 1, "tool_result", "orphan")))));

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> this.store.replaceTurn("conv-replace-pair", broken))
                .isInstanceOfSatisfying(FactAccessException.class, ex ->
                        assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.CONFLICT));
    }

    @Test
    void replaceTurnDoesNotIncreaseTurnSeqOnRepeat() {
        append("conv-replace-repeat", toolTurn("turn-repeat", "req-tool", 1L, ""));
        long seqBefore = this.store.load("conv-replace-repeat").turns().getFirst().turnSeq();

        long epoch = this.store.currentEpoch("conv-replace-repeat");
        this.store.replaceTurn("conv-replace-repeat", toolTurn("turn-repeat", "req-final", epoch, "答案一"));
        long epochAfterFirst = this.store.currentEpoch("conv-replace-repeat");
        this.store.replaceTurn("conv-replace-repeat", toolTurn("turn-repeat", "req-final-2",
                epochAfterFirst, "答案二"));

        ConversationSnapshot snapshot = this.store.load("conv-replace-repeat");
        assertThat(snapshot.turns().getFirst().turnSeq()).isEqualTo(seqBefore);
        assertThat(snapshot.turns()).hasSize(1);
        assertThat(this.store.currentEpoch("conv-replace-repeat")).isEqualTo(epochAfterFirst + 1L);
        assertThat(snapshot.turns().getFirst().messages().getLast().parts())
                .extracting(PartFact::payload).contains("答案二");
    }

    @Test
    void listPendingFactsKeepsModelViewMinimal() {
        Instant t0 = CLOCK.instant();
        append("conv-pf", new TurnFact("turn-pf", 0L, 1L, null, t0, "DONE", List.of()));
        putPendingCurrent("conv-pf", new PendingCardFact("card-pf", "FILTER", "run-pf-secret",
                "turn-pf", 1, 7, PendingStatus.PENDING, null, "call-pf-secret", t0.toEpochMilli()));

        List<PendingCardFact> facts = this.store.listPendingFacts("conv-pf");

        assertThat(facts).hasSize(1);
        PendingCardFact stored = facts.getFirst();
        assertThat(stored.cardId()).isEqualTo("card-pf");
        assertThat(stored.type()).isEqualTo("FILTER");
        assertThat(stored.runId()).isEqualTo("run-pf-secret");
        assertThat(stored.version()).isEqualTo(7);
        assertThat(stored.toolCallId()).isEqualTo("call-pf-secret");
        assertThat(stored.status()).isEqualTo(PendingStatus.PENDING);

        PendingCard modelCard = this.store.listPending("conv-pf").getFirst();
        assertThat(PendingCard.class.getRecordComponents()).extracting(
                component -> component.getName()).containsExactly("id", "type", "status", "turnId");
        var projection = new com.example.configmgr.ai.projection.ProjectionBuilder()
                .build(new com.example.configmgr.ai.projection.ProjectionInput(
                        "", "", List.of(modelCard), List.of()));
        String rendered = String.valueOf(projection);
        assertThat(rendered).contains("card-pf", "FILTER", "PENDING");
        assertThat(rendered).doesNotContain("run-pf-secret", "call-pf-secret");
    }

    @Test
    void closeCardVersionMismatchDoesNotWrite() {
        Instant t0 = CLOCK.instant();
        append("conv-vm", new TurnFact("turn-vm", 0L, 1L, null, t0, "DONE", List.of()));
        putPendingCurrent("conv-vm", new PendingCardFact("card-vm", "TOOL", "run-vm", "turn-vm",
                1, 1, PendingStatus.PENDING, null, "call-vm", t0.toEpochMilli()));
        long epoch = this.store.currentEpoch("conv-vm");

        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        this.store.closeCard("conv-vm", "card-vm", PendingStatus.APPROVED, epoch, 2))
                .isInstanceOfSatisfying(FactAccessException.class, ex ->
                        assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.VERSION_MISMATCH));

        assertThat(this.store.listPendingFacts("conv-vm").getFirst().status())
                .isEqualTo(PendingStatus.PENDING);
        assertThat(this.store.currentEpoch("conv-vm")).isEqualTo(epoch);
    }

    @Test
    void closeCardTerminalKeepsFirstOutcome() {
        Instant t0 = CLOCK.instant();
        append("conv-tf", new TurnFact("turn-tf", 0L, 1L, null, t0, "DONE", List.of()));
        putPendingCurrent("conv-tf", new PendingCardFact("card-tf", "TOOL", "run-tf", "turn-tf",
                1, 1, PendingStatus.PENDING, null, "call-tf", t0.toEpochMilli()));
        long epoch = this.store.currentEpoch("conv-tf");

        long first = this.store.closeCard("conv-tf", "card-tf", PendingStatus.APPROVED, epoch, 1);
        assertThat(first).isGreaterThan(epoch);
        assertThat(this.store.currentEpoch("conv-tf")).isEqualTo(first);
        assertThat(this.store.listPendingFacts("conv-tf").getFirst().status())
                .isEqualTo(PendingStatus.APPROVED);

        long replay = this.store.closeCard("conv-tf", "card-tf", PendingStatus.APPROVED, epoch, 1);
        assertThat(replay).isEqualTo(first);
        assertThat(this.store.currentEpoch("conv-tf")).isEqualTo(first);

        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        this.store.closeCard("conv-tf", "card-tf", PendingStatus.REJECTED, epoch, 1))
                .isInstanceOfSatisfying(FactAccessException.class, ex ->
                        assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.STALE_CARD));

        assertThat(this.store.listPendingFacts("conv-tf").getFirst().status())
                .isEqualTo(PendingStatus.APPROVED);
        assertThat(this.store.currentEpoch("conv-tf")).isEqualTo(first);
    }

    private static TurnFact toolTurn(String turnId, String clientRequestId, long epoch, String finalText) {
        List<MessageFact> messages = new java.util.ArrayList<>(List.of(
                new MessageFact(turnId + ":m1", 1L, "user", "FINAL",
                        List.of(new PartFact("p1", 1, "text", "问题"))),
                new MessageFact(turnId + ":m2", 2L, "assistant", "FINAL",
                        List.of(new PartFact("call-1", 1, "tool_call", "tool\u0000{}"))),
                new MessageFact(turnId + ":m3", 3L, "tool", "FINAL",
                        List.of(new PartFact("call-1", 1, "tool_result", "ok")))));
        if (!finalText.isEmpty()) {
            messages.add(new MessageFact(turnId + ":m4", 4L, "assistant", "FINAL",
                    List.of(new PartFact("p4", 1, "text", finalText))));
        }
        return new TurnFact(turnId, 0L, epoch, clientRequestId, CLOCK.instant(), "DONE", messages);
    }
}
