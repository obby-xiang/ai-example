package com.example.configmgr.ai.fact;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.ProtocolJson;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.run.RedisConversationEventStore;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真实 Redis 上的 B1 事实写入 JSON 契约；仅允许连接一次性隔离实例（禁 6379），
 * 未提供 {@code -Dai.test.redis.port} 时明确 NOT_RUN（跳过，不伪造 PASS）。
 */
class ConversationFactStoreRealRedisTest {

    private static final String PORT_PROPERTY = "ai.test.redis.port";

    private static final String FORBIDDEN_PORT = "6379";

    private static final long TENANT = 1L;

    private static final long USER = 101L;

    private static final Instant NOW = Instant.parse("2026-12-14T10:00:00Z");

    private static final String SENTINEL_PARTS = "__FACT_EMPTY_PARTS_SENTINEL_4e2c9a__";

    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    private LettuceConnectionFactory factory;

    private StringRedisTemplate redis;

    private RequestContextUtils.SafeCloseable identity;

    private ConversationFactStore facts;

    private String cid;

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
        this.cid = "fact-real-" + UUID.randomUUID();
        this.facts.create(this.cid, NOW);
        this.cleanupKeys.addAll(List.of(
                ConversationFactStore.metaKey(this.cid),
                ConversationFactStore.turnsKey(this.cid),
                ConversationFactStore.summaryKey(this.cid),
                ConversationFactStore.feedbackKey(this.cid),
                ConversationFactStore.pendingKey(this.cid),
                ConversationFactStore.artifactRefsKey(this.cid),
                RedisConversationEventStore.snapshotKey(this.cid),
                RedisConversationEventStore.eventTrimKey(this.cid),
                ConversationFactStore.guardKey(this.cid),
                ConversationFactStore.throttleKey(this.cid),
                ConversationFactStore.runsKey(this.cid),
                ConversationFactStore.runCountKey(this.cid),
                ConversationFactStore.purgeScanCursorKey(this.cid),
                ClaimCoordinator.claimKey(this.cid)));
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
    void appendEmptyPartsPersistsJsonArrayAndLoadsBackAsEmptyList() {
        trackTurn("turn-append-empty");
        long epochBefore = this.facts.currentEpoch(this.cid);
        long versionBefore = this.facts.currentFactVersion(this.cid);
        TurnFact turn = new TurnFact("turn-append-empty", 0L, epochBefore, "req-empty-1", NOW, "FINAL",
                List.of(new MessageFact("m-empty", 0L, "assistant", "FINAL", List.of(), Map.of())));

        long nextEpoch = this.facts.append(this.cid, turn);

        assertThat(nextEpoch).isEqualTo(epochBefore + 1L);
        assertThat(this.facts.currentEpoch(this.cid)).isEqualTo(nextEpoch);
        assertThat(this.facts.currentFactVersion(this.cid)).isEqualTo(versionBefore + 1L);
        String raw = rawFact("turn-append-empty");
        assertThat(raw).contains("\"parts\":[]").doesNotContain("\"parts\":{}");
        assertThat(this.redis.opsForHash().get(
                ConversationFactStore.turnKey(this.cid, "turn-append-empty"), "turnSeq")).isEqualTo("1");
        assertThat(this.redis.opsForHash().get(
                ConversationFactStore.turnKey(this.cid, "turn-append-empty"), "epoch"))
                .isEqualTo(String.valueOf(nextEpoch));

        ConversationSnapshot loaded = this.facts.load(this.cid);
        TurnFact stored = loaded.turns().getFirst();
        assertThat(stored.turnSeq()).isEqualTo(1L);
        assertThat(stored.epoch()).isEqualTo(nextEpoch);
        MessageFact message = stored.messages().getFirst();
        assertThat(message.messageSeq()).isEqualTo(1L);
        assertThat(message.parts()).isEmpty();
    }

    @Test
    void replaceTurnWithEmptyPartsKeepsTurnSeqAndReplacesMessages() {
        trackTurn("turn-replace");
        long epochBefore = this.facts.currentEpoch(this.cid);
        this.facts.append(this.cid, new TurnFact("turn-replace", 0L, epochBefore, "req-replace-1", NOW,
                "FINAL", List.of(new MessageFact("m-old", 0L, "assistant", "FINAL",
                        List.of(new PartFact("p-old", 0, "text", "初始")), Map.of()))));
        long epochAfterAppend = this.facts.currentEpoch(this.cid);
        long versionAfterAppend = this.facts.currentFactVersion(this.cid);
        long turnSeqBefore = this.facts.load(this.cid).turns().getFirst().turnSeq();

        TurnFact replacement = new TurnFact("turn-replace", 0L, epochAfterAppend, "req-replace-2",
                NOW.plusSeconds(1), "FINAL", List.of(
                new MessageFact("m-empty", 0L, "assistant", "FINAL", List.of(), Map.of()),
                new MessageFact("m-text", 0L, "user", "FINAL",
                        List.of(new PartFact("p-text", 0, "text", "第二版正文")), Map.of())));
        long nextEpoch = this.facts.replaceTurn(this.cid, replacement);

        assertThat(nextEpoch).isEqualTo(epochAfterAppend + 1L);
        assertThat(this.facts.currentEpoch(this.cid)).isEqualTo(nextEpoch);
        assertThat(this.facts.currentFactVersion(this.cid)).isEqualTo(versionAfterAppend + 1L);
        String raw = rawFact("turn-replace");
        assertThat(raw).contains("\"parts\":[]").doesNotContain("\"parts\":{}");
        ConversationSnapshot loaded = this.facts.load(this.cid);
        assertThat(loaded.turns()).hasSize(1);
        TurnFact stored = loaded.turns().getFirst();
        assertThat(stored.turnSeq()).isEqualTo(turnSeqBefore);
        assertThat(stored.epoch()).isEqualTo(nextEpoch);
        assertThat(stored.messages()).hasSize(2);
        assertThat(stored.messages().getFirst().parts()).isEmpty();
        assertThat(stored.messages().getLast().parts()).extracting(PartFact::payload)
                .containsExactly("第二版正文");
    }

    @Test
    void nonEmptyContentUnicodeAndMetadataPartsObjectRemainExact() {
        trackTurn("turn-content");
        String text = "正文 \"parts\":{} 与 😀";
        String toolArgs = "{\"query\":\"中文参数 \\\"parts\\\":{}\"}";
        String toolCallPayload = "导出工具\u0000" + toolArgs;
        String toolResultPayload = "工具结果 \"parts\":{} ✅";
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("parts", Map.of());
        metadata.put("nested", Map.of("k", "值"));
        long epochBefore = this.facts.currentEpoch(this.cid);
        TurnFact turn = new TurnFact("turn-content", 0L, epochBefore, "req-content", NOW, "DONE",
                List.of(
                        new MessageFact("m-user", 0L, "user", "FINAL",
                                List.of(new PartFact("p-user", 0, "text", text)), Map.of()),
                        new MessageFact("m-assistant", 0L, "assistant", "FINAL",
                                List.of(new PartFact("call-1", 0, "tool_call", toolCallPayload)), metadata),
                        new MessageFact("m-tool", 0L, "tool", "FINAL",
                                List.of(new PartFact("call-1", 0, "tool_result", toolResultPayload)), Map.of())));

        this.facts.append(this.cid, turn);

        String raw = rawFact("turn-content");
        assertThat(raw).contains("\"parts\":{}").doesNotContain("\"parts\":[]");
        ConversationSnapshot loaded = this.facts.load(this.cid);
        TurnFact stored = loaded.turns().getFirst();
        assertThat(stored.messages()).hasSize(3);
        assertThat(stored.messages().get(0).parts()).extracting(PartFact::payload).containsExactly(text);
        assertThat(stored.messages().get(1).parts()).extracting(PartFact::payload)
                .containsExactly(toolCallPayload);
        assertThat(stored.messages().get(2).parts()).extracting(PartFact::payload)
                .containsExactly(toolResultPayload);
        Map<String, Object> storedMetadata = stored.messages().get(1).metadata();
        assertThat(storedMetadata.get("parts")).isEqualTo(Map.of());
        assertThat(storedMetadata.get("nested")).isEqualTo(Map.of("k", "值"));
    }

    @Test
    void appendPreservesRawProtocolJsonForRichMetadataAndEmptyParts() throws Exception {
        trackTurn("turn-rich-append");
        long epochBefore = this.facts.currentEpoch(this.cid);
        String textPayload = "正文 \"parts\":[] __FACT_EMPTY_PARTS_SENTINEL_4e2c9a__ 😀";
        TurnFact turn = new TurnFact("turn-rich-append", 0L, epochBefore, "req-rich-append", NOW, "FINAL",
                List.of(
                        new MessageFact("m-meta", 0L, "assistant", "FINAL", List.of(), richMetadata()),
                        new MessageFact("m-text", 0L, "user", "FINAL", List.of(
                                new PartFact("p-a", 0, "text", textPayload),
                                new PartFact("p-b", 0, "text", "second")), Map.of())));

        long nextEpoch = this.facts.append(this.cid, turn);

        String raw = rawFact("turn-rich-append");
        String expected = ProtocolJson.WRITER.writeValueAsString(withAssignedSeq(turn, 1L, nextEpoch));
        assertThat(raw).isEqualTo(expected);
        assertThat(raw).contains("\"parts\":[]").contains("\"emptyArray\":[]")
                .contains("\"emptyObject\":{}").contains("\"sentinelParts\":{\"parts\":\""
                        + SENTINEL_PARTS + "\"}");
        ConversationSnapshot loaded = this.facts.load(this.cid);
        assertThat(loaded.degraded()).isFalse();
        assertThat(loaded.turns()).hasSize(1);
        TurnFact stored = loaded.turns().getFirst();
        assertThat(stored.turnSeq()).isEqualTo(1L);
        assertThat(stored.epoch()).isEqualTo(nextEpoch);
        assertRichMetadata(stored.messages().getFirst().metadata());
        assertThat(stored.messages().get(1).parts()).extracting(PartFact::payload)
                .containsExactly(textPayload, "second");
        assertThat(stored.messages().get(1).parts()).extracting(PartFact::partSeq)
                .containsExactly(1, 2);
    }

    @Test
    void appendPreservesEmptyMessagesArrayVerbatim() throws Exception {
        trackTurn("turn-empty-messages-append");
        long epochBefore = this.facts.currentEpoch(this.cid);
        TurnFact turn = new TurnFact("turn-empty-messages-append", 0L, epochBefore, "req-empty-messages",
                NOW, "FINAL", List.of());

        long nextEpoch = this.facts.append(this.cid, turn);

        String raw = rawFact("turn-empty-messages-append");
        String expected = ProtocolJson.WRITER.writeValueAsString(withAssignedSeq(turn, 1L, nextEpoch));
        assertThat(raw).isEqualTo(expected);
        assertThat(raw).contains("\"messages\":[]");
        ConversationSnapshot loaded = this.facts.load(this.cid);
        assertThat(loaded.degraded()).isFalse();
        assertThat(loaded.turns().getFirst().messages()).isEmpty();
    }

    @Test
    void replacePreservesRawProtocolJsonForRichMetadataAndEmptyParts() throws Exception {
        trackTurn("turn-rich-replace");
        long epoch0 = this.facts.currentEpoch(this.cid);
        this.facts.append(this.cid, new TurnFact("turn-rich-replace", 0L, epoch0, "req-rich-initial", NOW,
                "FINAL", List.of(new MessageFact("m-old", 0L, "assistant", "FINAL", List.of(),
                Map.of()))));
        long epochBeforeReplace = this.facts.currentEpoch(this.cid);
        long turnSeqBefore = this.facts.load(this.cid).turns().getFirst().turnSeq();
        String textPayload = "替换正文 \"parts\":[] __FACT_EMPTY_PARTS_SENTINEL_4e2c9a__";
        TurnFact replacement = new TurnFact("turn-rich-replace", 0L, epochBeforeReplace,
                "req-rich-replace", NOW.plusSeconds(1), "FINAL", List.of(
                new MessageFact("m-meta", 0L, "assistant", "FINAL", List.of(), richMetadata()),
                new MessageFact("m-text", 0L, "user", "FINAL", List.of(
                        new PartFact("p-a", 0, "text", textPayload),
                        new PartFact("p-b", 0, "text", "second")), Map.of())));

        long nextEpoch = this.facts.replaceTurn(this.cid, replacement);

        String raw = rawFact("turn-rich-replace");
        String expected = ProtocolJson.WRITER.writeValueAsString(
                withAssignedSeq(replacement, turnSeqBefore, nextEpoch));
        assertThat(raw).isEqualTo(expected);
        ConversationSnapshot loaded = this.facts.load(this.cid);
        assertThat(loaded.degraded()).isFalse();
        TurnFact stored = loaded.turns().getFirst();
        assertThat(stored.turnSeq()).isEqualTo(turnSeqBefore);
        assertThat(stored.epoch()).isEqualTo(nextEpoch);
        assertRichMetadata(stored.messages().getFirst().metadata());
        assertThat(stored.messages().get(1).parts()).extracting(PartFact::partSeq)
                .containsExactly(1, 2);
    }

    @Test
    void replacePreservesEmptyMessagesArrayVerbatim() throws Exception {
        trackTurn("turn-empty-messages-replace");
        long epoch0 = this.facts.currentEpoch(this.cid);
        this.facts.append(this.cid, new TurnFact("turn-empty-messages-replace", 0L, epoch0,
                "req-empty-initial", NOW, "FINAL", List.of(new MessageFact("m-old", 0L, "assistant",
                "FINAL", List.of(new PartFact("p-old", 0, "text", "old")), Map.of()))));
        long epochBeforeReplace = this.facts.currentEpoch(this.cid);
        long turnSeqBefore = this.facts.load(this.cid).turns().getFirst().turnSeq();
        TurnFact replacement = new TurnFact("turn-empty-messages-replace", 0L, epochBeforeReplace,
                "req-empty-replace", NOW.plusSeconds(1), "FINAL", List.of());

        long nextEpoch = this.facts.replaceTurn(this.cid, replacement);

        String raw = rawFact("turn-empty-messages-replace");
        String expected = ProtocolJson.WRITER.writeValueAsString(
                withAssignedSeq(replacement, turnSeqBefore, nextEpoch));
        assertThat(raw).isEqualTo(expected);
        assertThat(raw).contains("\"messages\":[]");
        ConversationSnapshot loaded = this.facts.load(this.cid);
        assertThat(loaded.degraded()).isFalse();
        assertThat(loaded.turns().getFirst().messages()).isEmpty();
    }

    @Test
    void malformedFactJsonReturnsMinusFourteenWithoutMutatingExistingContent() throws Exception {
        trackTurn("turn-valid");
        trackTurn("turn-bad");
        long initialEpoch = this.facts.currentEpoch(this.cid);
        this.facts.append(this.cid, new TurnFact("turn-valid", 0L, initialEpoch, "req-valid", NOW, "FINAL",
                List.of(new MessageFact("m-valid", 0L, "assistant", "FINAL", List.of(), Map.of()))));
        long epoch = this.facts.currentEpoch(this.cid);
        Map<Object, Object> metaBefore = new LinkedHashMap<>(
                this.redis.opsForHash().entries(ConversationFactStore.metaKey(this.cid)));
        Map<Object, Object> turnBefore = new LinkedHashMap<>(this.redis.opsForHash()
                .entries(ConversationFactStore.turnKey(this.cid, "turn-valid")));
        String factBefore = rawFact("turn-valid");
        java.util.Set<String> turnsBefore = this.redis.opsForZSet()
                .range(ConversationFactStore.turnsKey(this.cid), 0L, -1L);
        Long ttlBefore = this.redis.getExpire(
                ConversationFactStore.metaKey(this.cid), TimeUnit.MILLISECONDS);
        assertThat(ttlBefore).isNotNull().isPositive();
        String malformed = "{\"turnId\":\"turn-bad\",\"messages\":[";

        long appendResult = executeFactPatchScript("APPEND_SCRIPT", "turn-bad", epoch, malformed);
        assertThat(appendResult).isEqualTo(-14L);
        assertFactStateUnchanged(metaBefore, turnBefore, factBefore, turnsBefore, ttlBefore);

        long replaceResult = executeFactPatchScript("REPLACE_SCRIPT", "turn-valid", epoch, malformed);
        assertThat(replaceResult).isEqualTo(-14L);
        assertFactStateUnchanged(metaBefore, turnBefore, factBefore, turnsBefore, ttlBefore);
    }

    @SuppressWarnings("unchecked")
    private long executeFactPatchScript(String scriptField, String turnId, long epoch, String malformedFactJson)
            throws Exception {
        Field field = ConversationFactStore.class.getDeclaredField(scriptField);
        field.setAccessible(true);
        RedisScript<Long> script = (RedisScript<Long>) field.get(null);
        Map<Object, Object> meta = this.redis.opsForHash().entries(ConversationFactStore.metaKey(this.cid));
        long expiresAt = Long.parseLong(String.valueOf(meta.get("expiresAt")));
        Long result = this.redis.execute(script,
                List.of(ConversationFactStore.metaKey(this.cid),
                        ConversationFactStore.turnsKey(this.cid),
                        ConversationFactStore.turnKey(this.cid, turnId),
                        ConversationFactStore.guardKey(this.cid),
                        ClaimCoordinator.claimKey(this.cid)),
                String.valueOf(TENANT), String.valueOf(USER), String.valueOf(NOW.toEpochMilli()),
                String.valueOf(expiresAt), String.valueOf(ConversationFactStore.META_GRACE.toMillis()),
                String.valueOf(ConversationFactStore.META_GRACE.toMillis()), turnId, malformedFactJson,
                String.valueOf(epoch), "req-malformed", "-");
        assertThat(result).isNotNull();
        return result;
    }

    private void assertFactStateUnchanged(Map<Object, Object> metaBefore, Map<Object, Object> turnBefore,
                                          String factBefore, java.util.Set<String> turnsBefore, long ttlBefore) {
        assertThat(this.redis.opsForHash().entries(ConversationFactStore.metaKey(this.cid)))
                .isEqualTo(metaBefore);
        assertThat(this.redis.opsForHash()
                .entries(ConversationFactStore.turnKey(this.cid, "turn-valid")))
                .isEqualTo(turnBefore);
        assertThat(rawFact("turn-valid")).isEqualTo(factBefore);
        assertThat(this.redis.opsForZSet().range(ConversationFactStore.turnsKey(this.cid), 0L, -1L))
                .isEqualTo(turnsBefore);
        assertThat(this.redis.hasKey(ConversationFactStore.turnKey(this.cid, "turn-bad"))).isFalse();
        assertThat(this.redis.opsForZSet().score(ConversationFactStore.turnsKey(this.cid), "turn-bad"))
                .isNull();
        Long ttlAfter = this.redis.getExpire(
                ConversationFactStore.metaKey(this.cid), TimeUnit.MILLISECONDS);
        assertThat(ttlAfter).isNotNull().isPositive().isLessThanOrEqualTo(ttlBefore)
                .isGreaterThan(ttlBefore - 5_000L);
    }

    @Test
    void idempotentReplayStaleEpochAndWrongClaimKeepStoredFactUnchanged() {
        trackTurn("turn-idem");
        trackTurn("turn-stale");
        trackTurn("turn-claim-ok");
        long initialEpoch = this.facts.currentEpoch(this.cid);
        long nextEpoch = this.facts.append(this.cid, new TurnFact("turn-idem", 0L, initialEpoch, "req-idem",
                NOW, "FINAL", List.of(new MessageFact("m-empty", 0L, "assistant", "FINAL", List.of(), Map.of()))));
        String rawAfterFirst = rawFact("turn-idem");
        long versionAfterFirst = this.facts.currentFactVersion(this.cid);
        long epochAfterFirst = this.facts.currentEpoch(this.cid);
        assertThat(nextEpoch).isEqualTo(epochAfterFirst);

        long replayEpoch = this.facts.append(this.cid, new TurnFact("turn-idem", 0L, initialEpoch, "req-idem",
                NOW, "FINAL", List.of(new MessageFact("m-other", 0L, "assistant", "FINAL",
                        List.of(new PartFact("p-other", 0, "text", "不应写入")), Map.of()))));
        assertThat(replayEpoch).isEqualTo(epochAfterFirst);
        assertThat(rawFact("turn-idem")).isEqualTo(rawAfterFirst);
        assertThat(this.facts.currentFactVersion(this.cid)).isEqualTo(versionAfterFirst);
        assertThat(this.facts.currentEpoch(this.cid)).isEqualTo(epochAfterFirst);
        assertThat(this.facts.load(this.cid).turns()).hasSize(1);

        assertThatThrownBy(() -> this.facts.append(this.cid, new TurnFact("turn-stale", 0L, initialEpoch,
                "req-stale", NOW, "FINAL", List.of())))
                .isInstanceOfSatisfying(FactAccessException.class, ex ->
                        assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.STALE_EPOCH));
        assertThat(rawFact("turn-idem")).isEqualTo(rawAfterFirst);
        assertThat(this.redis.hasKey(ConversationFactStore.turnKey(this.cid, "turn-stale"))).isFalse();
        assertThat(this.facts.currentFactVersion(this.cid)).isEqualTo(versionAfterFirst);
        assertThat(this.facts.currentEpoch(this.cid)).isEqualTo(epochAfterFirst);

        this.redis.opsForValue().set(ClaimCoordinator.claimKey(this.cid), "7|claim-owner",
                Duration.ofMinutes(1));
        ClaimToken wrongClaim = new ClaimToken("other-owner", 7L, NOW.plusSeconds(60));
        assertThatThrownBy(() -> this.facts.append(this.cid, new TurnFact("turn-claim-ok", 0L,
                epochAfterFirst, "req-claim-bad", NOW, "FINAL", List.of()), wrongClaim))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(rawFact("turn-idem")).isEqualTo(rawAfterFirst);
        assertThat(this.redis.hasKey(ConversationFactStore.turnKey(this.cid, "turn-claim-ok"))).isFalse();
        assertThat(this.facts.currentFactVersion(this.cid)).isEqualTo(versionAfterFirst);
        assertThat(this.facts.currentEpoch(this.cid)).isEqualTo(epochAfterFirst);

        ClaimToken validClaim = new ClaimToken("claim-owner", 7L, NOW.plusSeconds(60));
        long claimedEpoch = this.facts.append(this.cid, new TurnFact("turn-claim-ok", 0L,
                epochAfterFirst, "req-claim-ok", NOW, "FINAL", List.of()), validClaim);
        assertThat(claimedEpoch).isEqualTo(epochAfterFirst + 1L);
    }

    @Test
    void toolPairingAndCrossTurnToolCallIdConflictRemainEnforced() {
        trackTurn("turn-bad-pair");
        trackTurn("turn-tool-1");
        trackTurn("turn-tool-2");
        long initialEpoch = this.facts.currentEpoch(this.cid);
        long initialVersion = this.facts.currentFactVersion(this.cid);
        TurnFact orphan = new TurnFact("turn-bad-pair", 0L, initialEpoch, "req-bad-pair", NOW, "FINAL",
                List.of(new MessageFact("m-tool", 0L, "tool", "FINAL",
                        List.of(new PartFact("call-orphan", 0, "tool_result", "orphan")), Map.of())));
        assertThatThrownBy(() -> this.facts.append(this.cid, orphan))
                .isInstanceOfSatisfying(FactAccessException.class, ex ->
                        assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.CONFLICT));
        assertThat(this.redis.hasKey(ConversationFactStore.turnKey(this.cid, "turn-bad-pair"))).isFalse();
        assertThat(this.facts.currentEpoch(this.cid)).isEqualTo(initialEpoch);
        assertThat(this.facts.currentFactVersion(this.cid)).isEqualTo(initialVersion);

        this.facts.append(this.cid, new TurnFact("turn-tool-1", 0L, initialEpoch, "req-tool-1", NOW,
                "SUSPENDED", List.of(new MessageFact("m-tool", 0L, "assistant", "FINAL",
                        List.of(new PartFact("call-shared", 0, "tool_call", "tool\u0000{}")), Map.of()))));
        long epochAfterFirst = this.facts.currentEpoch(this.cid);
        String rawFirst = rawFact("turn-tool-1");
        long versionAfterFirst = this.facts.currentFactVersion(this.cid);

        assertThatThrownBy(() -> this.facts.append(this.cid, new TurnFact("turn-tool-2", 0L, epochAfterFirst,
                "req-tool-2", NOW, "SUSPENDED", List.of(new MessageFact("m-tool", 0L, "assistant", "FINAL",
                        List.of(new PartFact("call-shared", 0, "tool_call", "tool\u0000{}")), Map.of())))))
                .isInstanceOfSatisfying(FactAccessException.class, ex ->
                        assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.CONFLICT));
        assertThat(rawFact("turn-tool-1")).isEqualTo(rawFirst);
        assertThat(this.redis.hasKey(ConversationFactStore.turnKey(this.cid, "turn-tool-2"))).isFalse();
        assertThat(this.facts.currentEpoch(this.cid)).isEqualTo(epochAfterFirst);
        assertThat(this.facts.currentFactVersion(this.cid)).isEqualTo(versionAfterFirst);
    }

    @Test
    void touchRenewsMetaWhenOnlyMetaAndTurnsExistAndAllOptionalKeysMissing() {
        Instant later = NOW.plusSeconds(10);
        trackTurn("turn-real-activity");
        this.facts.append(this.cid, new TurnFact("turn-real-activity", 0L,
                this.facts.currentEpoch(this.cid), "req-real-activity", NOW, "FINAL",
                List.of(new MessageFact("m-real", 0L, "assistant", "FINAL", List.of(), Map.of()))));
        List<String> optionalKeys = optionalKeys();
        optionalKeys.forEach(key -> assertThat(this.redis.hasKey(key)).as("optional key absent: %s", key).isFalse());
        this.redis.expire(ConversationFactStore.metaKey(this.cid), Duration.ofSeconds(60));
        String beforeActivity = String.valueOf(this.redis.opsForHash()
                .get(ConversationFactStore.metaKey(this.cid), "lastUserActivityAt"));
        String beforeExpires = String.valueOf(this.redis.opsForHash()
                .get(ConversationFactStore.metaKey(this.cid), "expiresAt"));

        ConversationFactStore.TouchResult result = this.facts.touchActivity(this.cid, later, later);

        assertThat(result.outcome()).isEqualTo(ConversationFactStore.TouchOutcome.RENEWED);
        assertThat(result.advanced()).isTrue();
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "lastUserActivityAt"))
                .isEqualTo(String.valueOf(later.toEpochMilli()))
                .isNotEqualTo(beforeActivity);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "expiresAt"))
                .isEqualTo(String.valueOf(result.expiresAt().toEpochMilli()))
                .isNotEqualTo(beforeExpires);
        assertThat(this.redis.getExpire(ConversationFactStore.metaKey(this.cid), TimeUnit.MILLISECONDS))
                .isGreaterThan(60_000L);
        assertTtlAround(this.redis.getExpire(ConversationFactStore.metaKey(this.cid), TimeUnit.MILLISECONDS),
                Duration.ofHours(24).plusMinutes(5));
        assertThat(this.redis.getExpire(ConversationFactStore.turnsKey(this.cid), TimeUnit.MILLISECONDS))
                .isGreaterThan(60_000L);
        assertTtlAround(this.redis.getExpire(ConversationFactStore.turnsKey(this.cid), TimeUnit.MILLISECONDS),
                Duration.ofHours(24).plusMinutes(5));
        optionalKeys.forEach(key -> assertThat(this.redis.hasKey(key)).as("optional key still absent: %s", key).isFalse());
    }

    @Test
    void touchWithZeroTurnsAndAllOptionalKeysMissingRenewsMeta() {
        Instant later = NOW.plusSeconds(10);
        List<String> optionalKeys = optionalKeys();
        optionalKeys.forEach(key -> assertThat(this.redis.hasKey(key)).as("optional key absent: %s", key).isFalse());
        this.redis.expire(ConversationFactStore.metaKey(this.cid), Duration.ofSeconds(60));

        ConversationFactStore.TouchResult result = this.facts.touchActivity(this.cid, later, later);

        assertThat(result.outcome()).isEqualTo(ConversationFactStore.TouchOutcome.RENEWED);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "lastUserActivityAt"))
                .isEqualTo(String.valueOf(later.toEpochMilli()));
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "expiresAt"))
                .isEqualTo(String.valueOf(result.expiresAt().toEpochMilli()));
        assertThat(this.redis.getExpire(ConversationFactStore.metaKey(this.cid), TimeUnit.MILLISECONDS))
                .isGreaterThan(60_000L);
        assertTtlAround(this.redis.getExpire(ConversationFactStore.metaKey(this.cid), TimeUnit.MILLISECONDS),
                Duration.ofHours(24).plusMinutes(5));
        assertThat(this.redis.hasKey(ConversationFactStore.turnsKey(this.cid))).isFalse();
    }

    @Test
    void touchRenewsMetaAndExistingOptionalKeys() {
        Instant later = NOW.plusSeconds(10);
        List<String> optionalKeys = optionalKeys();
        for (String key : optionalKeys) {
            this.redis.opsForValue().set(key, "present", Duration.ofSeconds(60));
        }
        this.redis.expire(ConversationFactStore.metaKey(this.cid), Duration.ofSeconds(60));

        ConversationFactStore.TouchResult result = this.facts.touchActivity(this.cid, later, later);

        assertThat(result.outcome()).isEqualTo(ConversationFactStore.TouchOutcome.RENEWED);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "lastUserActivityAt"))
                .isEqualTo(String.valueOf(later.toEpochMilli()));
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "expiresAt"))
                .isEqualTo(String.valueOf(result.expiresAt().toEpochMilli()));
        assertThat(this.redis.getExpire(ConversationFactStore.metaKey(this.cid), TimeUnit.MILLISECONDS))
                .isGreaterThan(60_000L);
        assertTtlAround(this.redis.getExpire(ConversationFactStore.metaKey(this.cid), TimeUnit.MILLISECONDS),
                Duration.ofHours(24).plusMinutes(5));
        for (String key : optionalKeys) {
            assertThat(this.redis.hasKey(key)).as("optional key exists: %s", key).isTrue();
            assertThat(this.redis.opsForValue().get(key)).isEqualTo("present");
            assertThat(this.redis.getExpire(key, TimeUnit.MILLISECONDS))
                    .as("optional key TTL renewed: %s", key).isGreaterThan(60_000L);
            assertTtlAround(this.redis.getExpire(key, TimeUnit.MILLISECONDS),
                    Duration.ofHours(24).plusMinutes(30));
        }
    }

    @Test
    void touchRepairsNakedOptionalKeysWithContentGraceTier() {
        Instant later = NOW.plusSeconds(10);
        List<String> optionalKeys = optionalKeys();
        for (String key : optionalKeys) {
            this.redis.opsForValue().set(key, "present");
        }
        this.redis.expire(ConversationFactStore.metaKey(this.cid), Duration.ofSeconds(60));

        ConversationFactStore.TouchResult result = this.facts.touchActivity(this.cid, later, later);

        assertThat(result.outcome()).isEqualTo(ConversationFactStore.TouchOutcome.RENEWED);
        assertTtlAround(this.redis.getExpire(ConversationFactStore.metaKey(this.cid), TimeUnit.MILLISECONDS),
                Duration.ofHours(24).plusMinutes(5));
        for (String key : optionalKeys) {
            assertThat(this.redis.getExpire(key, TimeUnit.MILLISECONDS))
                    .as("naked optional key repaired: %s", key).isGreaterThan(60_000L);
            assertTtlAround(this.redis.getExpire(key, TimeUnit.MILLISECONDS),
                    Duration.ofHours(24).plusMinutes(30));
        }
    }

    @Test
    void touchDoesNotShortenLongerTtls() {
        Instant later = NOW.plusSeconds(10);
        trackTurn("turn-long-ttl");
        this.facts.append(this.cid, new TurnFact("turn-long-ttl", 0L,
                this.facts.currentEpoch(this.cid), "req-long-ttl", NOW, "FINAL",
                List.of(new MessageFact("m-long", 0L, "assistant", "FINAL", List.of(), Map.of()))));
        this.redis.expire(ConversationFactStore.turnsKey(this.cid), Duration.ofHours(48));
        this.redis.expire(ConversationFactStore.turnKey(this.cid, "turn-long-ttl"), Duration.ofHours(48));
        String summaryKey = ConversationFactStore.summaryKey(this.cid);
        this.redis.opsForValue().set(summaryKey, "present", Duration.ofHours(48));
        this.redis.expire(ConversationFactStore.metaKey(this.cid), Duration.ofSeconds(60));

        ConversationFactStore.TouchResult result = this.facts.touchActivity(this.cid, later, later);

        assertThat(result.outcome()).isEqualTo(ConversationFactStore.TouchOutcome.RENEWED);
        assertThat(this.redis.getExpire(ConversationFactStore.turnsKey(this.cid), TimeUnit.MILLISECONDS))
                .isGreaterThan(Duration.ofHours(47).toMillis());
        assertThat(this.redis.getExpire(ConversationFactStore.turnKey(this.cid, "turn-long-ttl"),
                TimeUnit.MILLISECONDS)).isGreaterThan(Duration.ofHours(47).toMillis());
        assertThat(this.redis.getExpire(summaryKey, TimeUnit.MILLISECONDS))
                .isGreaterThan(Duration.ofHours(47).toMillis());
        assertTtlAround(this.redis.getExpire(ConversationFactStore.metaKey(this.cid), TimeUnit.MILLISECONDS),
                Duration.ofHours(24).plusMinutes(5));
    }

    @Test
    void touchRenewsMoreThanSixtyFourTurnsInRealBatches() {
        Instant later = NOW.plusSeconds(10);
        for (int i = 0; i < 65; i++) {
            String turnId = "turn-batch-" + i;
            trackTurn(turnId);
            this.facts.append(this.cid, new TurnFact(turnId, 0L, this.facts.currentEpoch(this.cid),
                    "req-batch-" + i, NOW, "FINAL",
                    List.of(new MessageFact("m-batch-" + i, 0L, "assistant", "FINAL", List.of(), Map.of()))));
        }
        this.redis.expire(ConversationFactStore.turnsKey(this.cid), Duration.ofSeconds(60));
        this.redis.expire(ConversationFactStore.turnKey(this.cid, "turn-batch-0"), Duration.ofSeconds(60));
        this.redis.expire(ConversationFactStore.turnKey(this.cid, "turn-batch-63"), Duration.ofSeconds(60));
        this.redis.expire(ConversationFactStore.turnKey(this.cid, "turn-batch-64"), Duration.ofSeconds(60));
        this.redis.expire(ConversationFactStore.metaKey(this.cid), Duration.ofSeconds(60));

        ConversationFactStore.TouchResult result = this.facts.touchActivity(this.cid, later, later);

        assertThat(result.outcome()).isEqualTo(ConversationFactStore.TouchOutcome.RENEWED);
        assertTtlAround(this.redis.getExpire(ConversationFactStore.metaKey(this.cid), TimeUnit.MILLISECONDS),
                Duration.ofHours(24).plusMinutes(5));
        for (String turnId : List.of("turn-batch-0", "turn-batch-63", "turn-batch-64")) {
            assertThat(this.redis.getExpire(ConversationFactStore.turnKey(this.cid, turnId),
                    TimeUnit.MILLISECONDS)).isGreaterThan(60_000L);
            assertTtlAround(this.redis.getExpire(ConversationFactStore.turnKey(this.cid, turnId),
                    TimeUnit.MILLISECONDS), Duration.ofHours(24).plusMinutes(5));
        }
    }

    @Test
    void activityScriptZeroTurnExistingTurnsKeyUsesMetaGraceTier() throws Exception {
        this.redis.opsForZSet().add(ConversationFactStore.turnsKey(this.cid), "sentinel", 1.0);
        this.redis.expire(ConversationFactStore.turnsKey(this.cid), Duration.ofSeconds(60));

        List<?> raw = runActivityScriptDirect(
                List.of(ConversationFactStore.metaKey(this.cid),
                        ConversationFactStore.turnsKey(this.cid),
                        ConversationFactStore.guardKey(this.cid)),
                0, 1);

        assertThat(asLong(raw.get(0))).isEqualTo(0L);
        assertTtlAround(this.redis.getExpire(ConversationFactStore.turnsKey(this.cid), TimeUnit.MILLISECONDS),
                Duration.ofHours(24).plusMinutes(5));
    }

    @Test
    void activityScriptZeroTurnNakedTurnsKeyRepairsWithMetaGraceTier() throws Exception {
        this.redis.opsForZSet().add(ConversationFactStore.turnsKey(this.cid), "sentinel", 1.0);
        this.redis.persist(ConversationFactStore.turnsKey(this.cid));

        List<?> raw = runActivityScriptDirect(
                List.of(ConversationFactStore.metaKey(this.cid),
                        ConversationFactStore.turnsKey(this.cid),
                        ConversationFactStore.guardKey(this.cid)),
                0, 1);

        assertThat(asLong(raw.get(0))).isEqualTo(0L);
        assertTtlAround(this.redis.getExpire(ConversationFactStore.turnsKey(this.cid), TimeUnit.MILLISECONDS),
                Duration.ofHours(24).plusMinutes(5));
    }

    @Test
    void activityScriptRejectsMissingTurnsKeyWhenNonZeroTurnCount() throws Exception {
        trackTurn("turn-missing");
        List<?> raw = runActivityScriptDirect(
                List.of(ConversationFactStore.metaKey(this.cid),
                        ConversationFactStore.turnsKey(this.cid),
                        ConversationFactStore.guardKey(this.cid),
                        ConversationFactStore.turnKey(this.cid, "turn-missing")),
                1, 0);

        assertThat(asLong(raw.get(0))).isEqualTo(-4L);
        assertThat(this.redis.hasKey(ConversationFactStore.turnsKey(this.cid))).isFalse();
    }

    @Test
    void turnSetChangedAfterRangeReadReturnsMinusEightWithoutRenewalWrites() throws Exception {
        Instant later = NOW.plusSeconds(10);
        StringRedisTemplate racing = new StringRedisTemplate(this.factory) {
            @Override
            public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
                if (script.getScriptAsString().contains("FACT_ACTIVITY_TOUCH")) {
                    Thread mutator = new Thread(() -> redis.opsForZSet()
                            .add(ConversationFactStore.turnsKey(cid), "late-turn", 1L));
                    mutator.start();
                    try {
                        mutator.join();
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("interrupted while mutating turn set", ex);
                    }
                }
                return super.execute(script, keys, args);
            }
        };
        racing.afterPropertiesSet();
        ConversationFactStore racingFacts = new ConversationFactStore(racing, new AiProperties(), this.clock);
        this.redis.expire(ConversationFactStore.metaKey(this.cid), Duration.ofSeconds(60));
        String beforeActivity = String.valueOf(this.redis.opsForHash()
                .get(ConversationFactStore.metaKey(this.cid), "lastUserActivityAt"));
        String beforeExpires = String.valueOf(this.redis.opsForHash()
                .get(ConversationFactStore.metaKey(this.cid), "expiresAt"));

        assertThatThrownBy(() -> racingFacts.touchActivity(this.cid, later, later))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("turn set changed");
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "lastUserActivityAt"))
                .isEqualTo(beforeActivity);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.metaKey(this.cid), "expiresAt"))
                .isEqualTo(beforeExpires);
        assertThat(this.redis.getExpire(ConversationFactStore.metaKey(this.cid), TimeUnit.MILLISECONDS))
                .isLessThanOrEqualTo(60_000L);
        assertThat(this.redis.opsForZSet().score(ConversationFactStore.turnsKey(this.cid), "late-turn"))
                .isEqualTo(1.0d);
    }

    @SuppressWarnings("unchecked")
    private RedisScript<List> activityTouchScript() throws Exception {
        Field field = ConversationFactStore.class.getDeclaredField("ACTIVITY_TOUCH_SCRIPT");
        field.setAccessible(true);
        return (RedisScript<List>) field.get(null);
    }

    private List<?> runActivityScriptDirect(List<String> keys, int turnCount, int expectedTotal) throws Exception {
        Instant later = NOW.plusSeconds(10);
        List<String> allKeys = new ArrayList<>(keys);
        allKeys.add(ConversationFactStore.runCountKey(this.cid));
        allKeys.add(ConversationFactStore.runsKey(this.cid));
        return this.redis.execute(activityTouchScript(), allKeys,
                String.valueOf(later.toEpochMilli()),
                String.valueOf(later.toEpochMilli()),
                String.valueOf(AiProperties.SESSION_ACTIVITY_TTL.toMillis()),
                String.valueOf(ConversationFactStore.META_GRACE.toMillis()),
                String.valueOf(ConversationFactStore.CONTENT_GRACE.toMillis()),
                String.valueOf(turnCount), String.valueOf(expectedTotal));
    }

    private static long asLong(Object raw) {
        if (raw instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(String.valueOf(raw));
    }

    private static void assertTtlAround(Long actual, Duration expected) {
        assertThat(actual).isNotNull();
        long expectedMillis = expected.toMillis();
        assertThat(actual).isBetween(expectedMillis - 5_000L, expectedMillis + 5_000L);
    }

    private List<String> optionalKeys() {
        return List.of(
                ConversationFactStore.summaryKey(this.cid),
                ConversationFactStore.feedbackKey(this.cid),
                ConversationFactStore.pendingKey(this.cid),
                ConversationFactStore.artifactRefsKey(this.cid),
                RedisConversationEventStore.snapshotKey(this.cid),
                RedisConversationEventStore.eventTrimKey(this.cid));
    }

    private void trackTurn(String turnId) {
        this.cleanupKeys.add(ConversationFactStore.turnKey(this.cid, turnId));
    }

    private String rawFact(String turnId) {
        Object raw = this.redis.opsForHash().get(ConversationFactStore.turnKey(this.cid, turnId), "fact");
        return raw == null ? null : String.valueOf(raw);
    }

    private static TurnFact withAssignedSeq(TurnFact turn, long turnSeq, long epoch) {
        List<MessageFact> messages = new ArrayList<>();
        long messageSeq = 1L;
        for (MessageFact message : turn.messages()) {
            List<PartFact> parts = new ArrayList<>();
            int partSeq = 1;
            for (PartFact part : message.parts()) {
                parts.add(part.withPartSeq(partSeq++));
            }
            MessageFact assigned = message.withMessageSeq(messageSeq++);
            messages.add(new MessageFact(assigned.messageId(), assigned.messageSeq(), assigned.role(),
                    assigned.status(), parts, assigned.metadata()));
        }
        return new TurnFact(turn.turnId(), turnSeq, epoch, turn.clientRequestId(), turn.startedAt(),
                turn.status(), messages);
    }

    private static Map<String, Object> richMetadata() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("string", "引号 \" 反斜杠 \\ 换行 \n 制表 \t 控制 \u0001 中文 😀");
        metadata.put("sentinelDirect", SENTINEL_PARTS);
        Map<String, Object> sentinelParts = new LinkedHashMap<>();
        sentinelParts.put("parts", SENTINEL_PARTS);
        metadata.put("sentinelParts", sentinelParts);
        metadata.put("boolTrue", true);
        metadata.put("boolFalse", false);
        metadata.put("intValue", 7);
        metadata.put("longValue", 9007199254740993L);
        metadata.put("doubleValue", 1.5d);
        metadata.put("nullValue", null);
        Map<String, Object> nestedMessage = new LinkedHashMap<>();
        nestedMessage.put("parts", new ArrayList<>());
        nestedMessage.put("text", "nested \"parts\":[]");
        Map<String, Object> deep = new LinkedHashMap<>();
        deep.put("emptyArray", new ArrayList<>());
        deep.put("value", "深度");
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("turnSeq", 77);
        nested.put("epoch", 88);
        nested.put("partSeq", 55);
        nested.put("parts", new ArrayList<>());
        nested.put("messages", new ArrayList<>(List.of(nestedMessage)));
        nested.put("emptyObject", new LinkedHashMap<>());
        nested.put("deep", deep);
        metadata.put("nested", nested);
        metadata.put("emptyArray", new ArrayList<>());
        metadata.put("emptyObject", new LinkedHashMap<>());
        List<Object> mixed = new ArrayList<>();
        mixed.add("x");
        mixed.add(1);
        mixed.add(true);
        mixed.add(null);
        mixed.add(new ArrayList<>());
        metadata.put("mixedArray", mixed);
        return metadata;
    }

    private static void assertRichMetadata(Map<String, Object> stored) {
        Map<String, Object> expected = richMetadata();
        assertThat(stored.get("string")).isEqualTo(expected.get("string"));
        assertThat(stored.get("sentinelDirect")).isEqualTo(SENTINEL_PARTS);
        assertThat(stored.get("sentinelParts")).isEqualTo(Map.of("parts", SENTINEL_PARTS));
        assertThat(stored.get("boolTrue")).isEqualTo(true);
        assertThat(stored.get("boolFalse")).isEqualTo(false);
        assertThat(((Number) stored.get("intValue")).intValue()).isEqualTo(7);
        assertThat(((Number) stored.get("longValue")).longValue()).isEqualTo(9007199254740993L);
        assertThat(((Number) stored.get("doubleValue")).doubleValue()).isEqualTo(1.5d);
        assertThat(stored).containsKey("nullValue");
        assertThat(stored.get("nullValue")).isNull();
        assertThat(stored.get("emptyArray")).isEqualTo(List.of());
        assertThat(stored.get("emptyObject")).isEqualTo(Map.of());
        Map<?, ?> nested = (Map<?, ?>) stored.get("nested");
        assertThat(((Number) nested.get("turnSeq")).intValue()).isEqualTo(77);
        assertThat(((Number) nested.get("epoch")).intValue()).isEqualTo(88);
        assertThat(((Number) nested.get("partSeq")).intValue()).isEqualTo(55);
        assertThat(nested.get("parts")).isEqualTo(List.of());
        assertThat(nested.get("emptyObject")).isEqualTo(Map.of());
        Map<?, ?> nestedMessage = (Map<?, ?>) ((List<?>) nested.get("messages")).getFirst();
        assertThat(nestedMessage.get("parts")).isEqualTo(List.of());
        assertThat(nestedMessage.get("text")).isEqualTo("nested \"parts\":[]");
        Map<?, ?> deep = (Map<?, ?>) nested.get("deep");
        assertThat(deep.get("emptyArray")).isEqualTo(List.of());
        assertThat(deep.get("value")).isEqualTo("深度");
        List<?> mixed = (List<?>) stored.get("mixedArray");
        assertThat(mixed).hasSize(5);
        assertThat(mixed.get(0)).isEqualTo("x");
        assertThat(((Number) mixed.get(1)).intValue()).isEqualTo(1);
        assertThat(mixed.get(2)).isEqualTo(true);
        assertThat(mixed.get(3)).isNull();
        assertThat(mixed.get(4)).isEqualTo(List.of());
    }
}
