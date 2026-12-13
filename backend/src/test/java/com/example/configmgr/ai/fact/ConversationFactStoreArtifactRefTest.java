package com.example.configmgr.ai.fact;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.ProtocolJson;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunIdentityScope;
import com.example.configmgr.ai.tenant.TenantUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConversationFactStoreArtifactRefTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-13T00:00:00Z"), ZoneOffset.UTC);

    private static final String CONVERSATION = "conv-artifact";

    private static final String SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private final FakeFactRedis redis = new FakeFactRedis();

    private final ConversationFactStore store =
            new ConversationFactStore(this.redis.redis, new AiProperties(), CLOCK);

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.store.create(CONVERSATION, CLOCK.instant());
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    private static ArtifactRef ref(long version, String summary) {
        return new ArtifactRef("file-1", version, SHA, "报告.xlsx", "application/vnd.ms-excel",
                4096L, summary, "预览");
    }

    private static String pointer(String artifactId, long version) {
        return "{\"artifactId\":\"" + artifactId + "\",\"version\":" + version + "}";
    }

    @Test
    void putArtifactRefWritesEnvelopeAndContentTtl() throws Exception {
        ArtifactRef ref = ref(3L, "导出完成");

        long epoch = this.store.putArtifactRef(CONVERSATION, ref, 1L);

        String field = ref.storageField();
        assertThat(epoch).isEqualTo(2L);
        assertThat(this.redis.hash(ConversationFactStore.artifactRefsKey(CONVERSATION)))
                .containsEntry(field, ProtocolJson.WRITER.writeValueAsString(ref));
        assertThat(this.redis.ttls.get(ConversationFactStore.artifactRefsKey(CONVERSATION)))
                .isEqualTo(Duration.ofHours(24).plusMinutes(30));
        assertThat(this.redis.hash(ConversationFactStore.metaKey(CONVERSATION)))
                .containsEntry("epoch", "2")
                .containsEntry("lastUserActivityAt", String.valueOf(CLOCK.instant().toEpochMilli()));
    }

    @Test
    void putArtifactRefExactReplayKeepsEpochAndDifferentEnvelopeConflicts() throws Exception {
        ArtifactRef ref = ref(3L, "导出完成");
        assertThat(this.store.putArtifactRef(CONVERSATION, ref, 1L)).isEqualTo(2L);

        assertThat(this.store.putArtifactRef(CONVERSATION, ref, 1L))
                .as("使用原 expectedEpoch 的完整信封精确重放不推进 epoch")
                .isEqualTo(2L);
        assertThat(this.redis.hash(ConversationFactStore.metaKey(CONVERSATION)).get("epoch"))
                .isEqualTo("2");

        ArtifactRef changed = new ArtifactRef("file-1", 3L, SHA, "报告.xlsx", "application/vnd.ms-excel",
                4096L, "另一个摘要", "预览");
        assertThatThrownBy(() -> this.store.putArtifactRef(CONVERSATION, changed, 2L))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.CONFLICT));
        assertThat(this.redis.hash(ConversationFactStore.artifactRefsKey(CONVERSATION)))
                .containsEntry(ref.storageField(), ProtocolJson.WRITER.writeValueAsString(ref));
    }

    @Test
    void putArtifactRefRejectsForeignOwnerStaleEpochExpiredAndPurging() {
        assertThatThrownBy(() -> this.store.putArtifactRef(CONVERSATION, ref(1L, "s"), 2L))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.STALE_EPOCH));

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(2L, 202L)) {
            assertThatThrownBy(() -> this.store.putArtifactRef(CONVERSATION, ref(1L, "s"), 1L))
                    .isInstanceOfSatisfying(FactAccessException.class,
                            ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.NOT_FOUND));
        }

        ConversationFactStore expired = new ConversationFactStore(this.redis.redis, new AiProperties(),
                Clock.fixed(CLOCK.instant().plus(Duration.ofHours(25)), ZoneOffset.UTC));
        assertThatThrownBy(() -> expired.putArtifactRef(CONVERSATION, ref(1L, "s"), 1L))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.EXPIRED));

        this.redis.strings.put(ConversationFactStore.guardKey(CONVERSATION), "PURGING:1:1");
        assertThatThrownBy(() -> this.store.putArtifactRef(CONVERSATION, ref(1L, "s"), 1L))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.PURGING));
    }

    @Test
    void putArtifactRefConcurrentWritersAdvanceExactlyOneFact() throws Exception {
        ArtifactRef same = ref(1L, "same");
        long sharedEpoch = this.store.currentEpoch(CONVERSATION);
        List<Long> replayed = runConcurrently(4,
                () -> this.store.putArtifactRef(CONVERSATION, same, sharedEpoch));
        assertThat(replayed).containsOnly(2L);
        assertThat(this.redis.hash(ConversationFactStore.metaKey(CONVERSATION)))
                .containsEntry("epoch", "2")
                .containsEntry("version", "1");

        long nextEpoch = this.store.currentEpoch(CONVERSATION);
        List<Object> outcomes = runConcurrently(2, index -> {
            try {
                return this.store.putArtifactRef(CONVERSATION,
                        ref(2L + index, "different-" + index), nextEpoch);
            } catch (RuntimeException ex) {
                return ex;
            }
        });
        long successes = outcomes.stream().filter(value -> value instanceof Long).count();
        long stale = outcomes.stream().filter(value -> value instanceof FactAccessException ex
                && ex.reason() == FactAccessException.Reason.STALE_EPOCH).count();
        assertThat(successes).isEqualTo(1);
        assertThat(stale).isEqualTo(1);
    }

    @Test
    void findArtifactRefReadsOnlyRequestedFieldsAndMissingIsExplicit() {
        ArtifactRef first = ref(1L, "第一份");
        ArtifactRef second = new ArtifactRef("file-2", 1L, SHA, "b.xlsx", "application/vnd.ms-excel",
                1L, "第二份", null);
        this.store.putArtifactRef(CONVERSATION, first, 1L);
        this.store.putArtifactRef(CONVERSATION, second, 2L);

        ArtifactRef found = this.store.findArtifactRef(CONVERSATION, "file-1", 1L);
        assertThat(found).isEqualTo(first);
        assertThat(this.redis.hMGetFields).as("只 HMGET 请求的 field")
                .containsExactly(first.storageField());

        Map<String, ArtifactRef> batch = this.store.findArtifactRefs(CONVERSATION,
                List.of(first.storageField()));
        assertThat(batch).containsOnlyKeys(first.storageField());
        assertThat(this.store.findArtifactRef(CONVERSATION, "file-2", 99L)).isNull();
    }

    @Test
    void findArtifactRefFailsClosedOnForeignIdentityBadJsonAndGuard() {
        ArtifactRef ref = ref(1L, "s");
        this.store.putArtifactRef(CONVERSATION, ref, 1L);
        String field = ref.storageField();

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(2L, 202L)) {
            assertThatThrownBy(() -> this.store.findArtifactRefs(CONVERSATION, List.of(field)))
                    .isInstanceOfSatisfying(FactAccessException.class,
                            ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.NOT_FOUND));
        }

        this.redis.hash(ConversationFactStore.artifactRefsKey(CONVERSATION)).put(field, "not-json");
        assertThatThrownBy(() -> this.store.findArtifactRef(CONVERSATION, "file-1", 1L))
                .isInstanceOf(IllegalStateException.class);

        this.redis.strings.put(ConversationFactStore.guardKey(CONVERSATION), "PURGING:1:1");
        assertThatThrownBy(() -> this.store.findArtifactRef(CONVERSATION, "file-1", 1L))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.PURGING));
    }

    @Test
    void artifactRefsFollowTouchAndPurgeLifecycle() {
        ArtifactRef ref = ref(1L, "s");
        this.store.putArtifactRef(CONVERSATION, ref, 1L);
        String refsKey = ConversationFactStore.artifactRefsKey(CONVERSATION);

        Instant touchedAt = CLOCK.instant().plusSeconds(30);
        ConversationFactStore later = new ConversationFactStore(this.redis.redis, new AiProperties(),
                Clock.fixed(touchedAt, ZoneOffset.UTC));
        later.touch(CONVERSATION, touchedAt);

        assertThat(this.redis.ttls.get(refsKey))
                .isEqualTo(Duration.ofHours(24).plusMinutes(30));
        assertThat(this.redis.hash(ConversationFactStore.metaKey(CONVERSATION)).get("expiresAt"))
                .isEqualTo(String.valueOf(touchedAt.plus(Duration.ofHours(24)).toEpochMilli()));

        long epoch = later.currentEpoch(CONVERSATION);
        try (RunIdentityScope.Scope ignored =
                     RunIdentityScope.open(1L, TenantUser.SYSTEM_USER_ID)) {
            PurgeResult result = later.delete(CONVERSATION, epoch);
            assertThat(result.completed()).isTrue();
        }
        assertThat(this.redis.exists(refsKey)).isFalse();
        assertThat(this.redis.strings.get(ConversationFactStore.guardKey(CONVERSATION)))
                .startsWith("PURGED:");
    }

    @Test
    void appendAcceptsPairedArtifactRefAndRejectsOrphanDuplicateOrUnpaired() {
        TurnFact paired = new TurnFact("turn-1", 0L, this.store.currentEpoch(CONVERSATION), null,
                CLOCK.instant(), "DONE", List.of(
                new MessageFact("m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact("call-1", 1, "tool_call", "read_file\u0000{}"))),
                new MessageFact("m2", 2L, "tool", "FINAL",
                        List.of(new PartFact("call-1", 1, "artifact_ref", pointer("file-1", 1L))))));

        assertThat(this.store.append(CONVERSATION, paired)).isEqualTo(2L);
        assertThat(this.store.load(CONVERSATION).turns().getFirst().messages().get(1)
                .parts().getFirst().kind()).isEqualTo("artifact_ref");

        TurnFact orphan = new TurnFact("turn-2", 0L, this.store.currentEpoch(CONVERSATION), null,
                CLOCK.instant(), "DONE", List.of(
                new MessageFact("m3", 1L, "tool", "FINAL",
                        List.of(new PartFact("call-2", 1, "artifact_ref", pointer("file-1", 1L))))));
        assertThatThrownBy(() -> this.store.append(CONVERSATION, orphan))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.CONFLICT));

        TurnFact unpaired = new TurnFact("turn-3", 0L, this.store.currentEpoch(CONVERSATION), null,
                CLOCK.instant(), "DONE", List.of(
                new MessageFact("m4", 1L, "assistant", "FINAL", List.of(
                        new PartFact("call-3", 1, "tool_call", "read_file\u0000{}"),
                        new PartFact("text-3", 2, "text", "between"))),
                new MessageFact("m5", 2L, "tool", "FINAL",
                        List.of(new PartFact("call-3", 1, "artifact_ref", pointer("file-1", 1L))))));
        assertThatThrownBy(() -> this.store.append(CONVERSATION, unpaired))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.CONFLICT));

        TurnFact duplicate = new TurnFact("turn-4", 0L, this.store.currentEpoch(CONVERSATION), null,
                CLOCK.instant(), "DONE", List.of(
                new MessageFact("m6", 1L, "assistant", "FINAL",
                        List.of(new PartFact("call-4", 1, "tool_call", "read_file\u0000{}"))),
                new MessageFact("m7", 2L, "tool", "FINAL", List.of(
                        new PartFact("call-4", 1, "artifact_ref", pointer("file-1", 1L)),
                        new PartFact("call-4", 2, "artifact_ref", pointer("file-1", 1L))))));
        assertThatThrownBy(() -> this.store.append(CONVERSATION, duplicate))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.CONFLICT));
    }

    @Test
    void artifactRefPartRejectsNonPointerPayload() {
        List<String> payloads = List.of(
                "{\"artifactId\":\"file-1\",\"version\":1,\"content\":\"大正文\"}",
                "{\"artifactId\":\"file-1\",\"version\":1,\"url\":\"https://x\"}",
                "{\"artifactId\":\"file-1\",\"version\":1,\"path\":\"/tmp/x\"}",
                "{\"artifactId\":\"file-1\"}",
                "{\"artifactId\":\"file-1\",\"version\":0}",
                "not-json");

        for (String payload : payloads) {
            TurnFact turn = new TurnFact("turn-bad", 0L, this.store.currentEpoch(CONVERSATION), null,
                    CLOCK.instant(), "DONE", List.of(
                    new MessageFact("m1", 1L, "assistant", "FINAL",
                            List.of(new PartFact("call-bad", 1, "tool_call", "read_file\u0000{}"))),
                    new MessageFact("m2", 2L, "tool", "FINAL",
                            List.of(new PartFact("call-bad", 1, "artifact_ref", payload)))));
            assertThatThrownBy(() -> this.store.append(CONVERSATION, turn))
                    .as("payload=%s", payload)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void replaceTurnAcceptsPairedArtifactRef() {
        TurnFact initial = new TurnFact("turn-r", 0L, this.store.currentEpoch(CONVERSATION), "req-r",
                CLOCK.instant(), "DONE", List.of(
                new MessageFact("m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact("call-r", 1, "tool_call", "read_file\u0000{}"))),
                new MessageFact("m2", 2L, "tool", "FINAL",
                        List.of(new PartFact("call-r", 1, "tool_result", "old")))));
        this.store.append(CONVERSATION, initial);

        TurnFact replaced = new TurnFact("turn-r", 0L, this.store.currentEpoch(CONVERSATION), "req-r",
                CLOCK.instant(), "DONE", List.of(
                new MessageFact("m1", 1L, "assistant", "FINAL",
                        List.of(new PartFact("call-r", 1, "tool_call", "read_file\u0000{}"))),
                new MessageFact("m2", 2L, "tool", "FINAL",
                        List.of(new PartFact("call-r", 1, "artifact_ref", pointer("file-1", 1L))))));
        this.store.replaceTurn(CONVERSATION, replaced);

        assertThat(this.store.load(CONVERSATION).turns().getFirst().messages().get(1)
                .parts().getFirst().kind()).isEqualTo("artifact_ref");
    }

    private <T> List<T> runConcurrently(int workers, java.util.function.IntFunction<T> action)
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<T>> futures = new ArrayList<>();
        for (int i = 0; i < workers; i++) {
            int index = i;
            futures.add(pool.submit(() -> {
                try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
                    start.await();
                    return action.apply(index);
                }
            }));
        }
        start.countDown();
        List<T> results = new ArrayList<>();
        for (Future<T> future : futures) {
            results.add(future.get(20, java.util.concurrent.TimeUnit.SECONDS));
        }
        pool.shutdownNow();
        return results;
    }

    private List<Long> runConcurrently(int workers, java.util.function.Supplier<Long> action)
            throws Exception {
        return runConcurrently(workers, ignored -> action.get());
    }
}
