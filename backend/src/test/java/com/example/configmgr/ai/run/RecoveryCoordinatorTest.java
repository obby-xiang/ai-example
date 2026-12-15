package com.example.configmgr.ai.run;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.FactAccessException;
import com.example.configmgr.ai.fact.FakeFactRedis;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.PendingCardFact;
import com.example.configmgr.ai.fact.PendingStatus;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * B3a：只读恢复协调器 {@link RecoveryCoordinator} 的行为契约。
 *
 * <p>覆盖 {@code resume} 的全量只读视图、卡版本不一致与陈旧卡的拒绝结局、后台与用户
 * 刷新对 touch 的差异，以及 B1 事实读取故障（UNAVAILABLE + WARN）与未知/跨身份/过期/
 * 清理中的普通结局（NOT_FOUND/EXPIRED/PURGING，不 WARN）。
 */
class RecoveryCoordinatorTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-13T00:00:00Z"), ZoneOffset.UTC);

    private static final long TENANT_ID = 1L;

    private static final long USER_ID = 101L;

    private RecoveryFixture fixture;

    @BeforeEach
    void setUp() {
        this.fixture = new RecoveryFixture(CLOCK);
    }

    @AfterEach
    void tearDown() {
        this.fixture.close();
    }

    @Test
    void resumeReturnsFullMessagesSceneAndCards() throws Exception {
        String conversationId = "conv-full";
        String runId = TestRunIds.of(conversationId, "full");
        this.fixture.seedConversation(conversationId, 12);
        this.fixture.seedRun(conversationId, runId, RunSnapshot.RUNNING);
        this.fixture.seedCard(conversationId, "card-1", runId, 3);

        RecoveryView view = this.fixture.coordinator.resume(conversationId, runId, null);

        assertThat(String.valueOf(view.outcome())).isEqualTo("READY");
        assertThat(view.conversationId()).isEqualTo(conversationId);
        assertThat(view.runId()).isEqualTo(runId);
        assertThat(view.epoch()).isEqualTo(this.fixture.facts.currentEpoch(conversationId));
        assertThat(view.messages()).hasSize(12);
        assertThat(view.scene()).containsEntry("status", RunSnapshot.RUNNING).containsKey("turnId");
        assertThat(view.scene()).doesNotContainKeys("runId", "sessionId", "assistantContent", "finalText", "error");
        assertThat(view.pendingCards()).hasSize(1);

        RecoveryCardView card = view.pendingCards().getFirst();
        assertThat(card.id()).isEqualTo("card-1");
        assertThat(card.type()).isEqualTo("TOOL");
        assertThat(card.status()).isEqualTo(PendingStatus.PENDING);
        assertThat(card.runId()).isEqualTo(runId);
        assertThat(card.version()).isEqualTo(3);
        String cardJson = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(card);
        assertThat(cardJson).contains(runId).doesNotContain("call-card-1", "toolCallId");
    }

    @Test
    void resumeIncludesResolvedResultView() {
        String conversationId = "conv-result-view";
        String runId = TestRunIds.of(conversationId, "result-view");
        RecoveryViewMapper.ResultViewResolver resolver =
                (toolCallId, toolName, resultText) -> Map.of("kind", "LIST_TASKS", "id", "rv-" + toolCallId);
        try (RecoveryFixture fixture = new RecoveryFixture(CLOCK, resolver)) {
            fixture.seedConversation(conversationId, 0);
            fixture.appendToolTurn(conversationId, "call-view", "原始结果");
            fixture.seedRun(conversationId, runId, RunSnapshot.RUNNING);

            RecoveryView view = fixture.coordinator.resume(conversationId, runId, null);

            Map<String, Object> toolItem = view.messages().stream()
                    .filter(item -> item.get("toolResponses") instanceof List)
                    .findFirst()
                    .orElseThrow();
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> responses = (List<Map<String, Object>>) toolItem.get("toolResponses");
            assertThat(responses).hasSize(1);
            assertThat(responses.getFirst()).containsKey("resultView");
            @SuppressWarnings("unchecked")
            Map<String, Object> resultView = (Map<String, Object>) responses.getFirst().get("resultView");
            assertThat(resultView)
                    .containsEntry("kind", "LIST_TASKS")
                    .containsEntry("id", "rv-call-view");
        }
    }

    @Test
    void resumeActiveRunWithoutFactsReturnsReady() {
        String conversationId = "conv-active-no-facts";
        String runId = TestRunIds.of(conversationId, "active-no-facts");
        this.fixture.seedRun(conversationId, runId, RunSnapshot.RUNNING);

        RecoveryView view = this.fixture.coordinator.resume(conversationId, runId, null);

        assertThat(String.valueOf(view.outcome())).isEqualTo("READY");
        assertThat(view.code()).isNull();
        assertThat(view.messages()).isEmpty();
        assertThat(view.pendingCards()).isEmpty();
        assertThat(view.epoch()).isZero();
        assertThat(view.scene()).containsEntry("status", RunSnapshot.RUNNING);
    }

    @Test
    void resumeSceneIsBoundedAndExcludesMessageContent() {
        String conversationId = "conv-bounded-scene";
        String runId = TestRunIds.of(conversationId, "bounded-scene");
        this.fixture.seedConversation(conversationId, 1);
        this.fixture.seedRunWithContent(conversationId, runId, RunSnapshot.RUNNING,
                "secret-assistant", "secret-final", "secret-error");

        RecoveryView view = this.fixture.coordinator.resume(conversationId, runId, null);

        assertThat(view.scene().keySet()).isSubsetOf("turnId", "status", "attempt", "epoch", "errorCode",
                "runDeadline", "pageKey", "taskId", "step");
        assertThat(view.scene()).containsEntry("status", RunSnapshot.RUNNING)
                .containsEntry("pageKey", "EXPORT")
                .containsEntry("taskId", 7L);
        assertThat(view.scene()).doesNotContainKeys("assistantContent", "finalText", "error");
        assertThat(String.valueOf(view.scene()))
                .doesNotContain("secret-assistant", "secret-final", "secret-error");
    }

    @Test
    void resumeTerminalRunWithoutFactsReturnsUnavailable() {
        String conversationId = "conv-terminal-no-facts";
        String runId = TestRunIds.of(conversationId, "terminal-no-facts");
        this.fixture.seedConversation(conversationId, 0);
        this.fixture.seedRun(conversationId, runId, RunSnapshot.DONE);

        RecoveryView view = this.fixture.coordinator.resume(conversationId, runId, null);

        assertThat(String.valueOf(view.outcome())).isEqualTo("UNAVAILABLE");
        assertThat(view.messages()).isEmpty();
        assertThat(view.pendingCards()).isEmpty();
    }

    @Test
    void stopWritesCancelledKeepsContentAndClosesCards() {
        String conversationId = "conv-stop";
        String runId = TestRunIds.of(conversationId, "stop");
        this.fixture.seedConversation(conversationId, 1);
        this.fixture.seedCard(conversationId, "card-stop", runId, 1);
        this.fixture.seedRunWithContent(conversationId, runId, RunSnapshot.SUSPENDED,
                "assistant-body", "final-body", "error-body");

        RecoveryExecutionResult result = this.fixture.coordinator.stop(conversationId, runId);

        assertThat(result.outcome()).isEqualTo("CANCELLED");
        assertThat(result.conversationId()).isEqualTo(conversationId);
        assertThat(result.runId()).isEqualTo(runId);
        assertThat(result.cardId()).isEqualTo("card-stop");
        assertThat(result.cardStatus()).isEqualTo(PendingStatus.CANCELLED);
        RunSnapshot stored = this.fixture.runs.get(runId);
        assertThat(stored.getStatus()).isEqualTo(RunSnapshot.CANCELLED);
        assertThat(stored.isCancelled()).isTrue();
        assertThat(stored.getAssistantContent()).isEqualTo("assistant-body");
        assertThat(stored.getFinalText()).isEqualTo("final-body");
        assertThat(stored.getError()).isEqualTo("error-body");
        assertThat(this.fixture.facts.listPendingFacts(conversationId))
                .filteredOn(card -> "card-stop".equals(card.cardId()))
                .extracting(PendingCardFact::status)
                .containsExactly(PendingStatus.CANCELLED);
    }

    @Test
    void stopIsIdempotentAndNeverRevives() {
        String conversationId = "conv-stop-idempotent";
        String runId = TestRunIds.of(conversationId, "stop-idempotent");
        this.fixture.seedConversation(conversationId, 1);
        this.fixture.seedCard(conversationId, "card-idem", runId, 1);
        this.fixture.seedRun(conversationId, runId, RunSnapshot.SUSPENDED);

        assertThat(this.fixture.coordinator.stop(conversationId, runId).outcome()).isEqualTo("CANCELLED");
        assertThat(this.fixture.coordinator.stop(conversationId, runId).outcome()).isEqualTo("CANCELLED");
        assertThat(this.fixture.runs.get(runId).getStatus()).isEqualTo(RunSnapshot.CANCELLED);

        String doneRun = TestRunIds.of(conversationId, "stop-done");
        this.fixture.seedRunWithContent(conversationId, doneRun, RunSnapshot.DONE,
                "done-assistant", "done-final", null);
        RecoveryExecutionResult done = this.fixture.coordinator.stop(conversationId, doneRun);
        assertThat(done.outcome()).isEqualTo("ALREADY_TERMINAL");
        assertThat(this.fixture.runs.get(doneRun).getStatus()).isEqualTo(RunSnapshot.DONE);
        assertThat(this.fixture.runs.get(doneRun).getFinalText()).isEqualTo("done-final");
    }

    @Test
    void expireWritesExpiredRunAndCardsDistinctOutcome() {
        String conversationId = "conv-expire";
        String runId = TestRunIds.of(conversationId, "expire");
        long now = System.currentTimeMillis();
        this.fixture.seedConversation(conversationId, 1);
        this.fixture.seedCard(conversationId, "card-expire", runId, 1);
        this.fixture.seedCard(conversationId, "card-live", runId, 1);
        this.fixture.seedCard(conversationId, "card-no-timeout", runId, 1);
        this.fixture.seedCard(conversationId, "card-already-cancelled", runId, 1);
        this.fixture.facts.closeCard(conversationId, "card-already-cancelled", PendingStatus.CANCELLED,
                this.fixture.facts.currentEpoch(conversationId));
        this.fixture.seedPending(runId, "call-card-expire", now - 1_000L);
        this.fixture.seedPending(runId, "call-card-live", now + 60_000L);
        this.fixture.seedPending(runId, "call-card-no-timeout", null);
        this.fixture.seedRun(conversationId, runId, RunSnapshot.RUNNING);

        RecoveryExecutionResult result = this.fixture.coordinator.expire(conversationId, runId);

        assertThat(result.outcome()).isEqualTo("EXPIRED");
        assertThat(result.cardId()).isEqualTo("card-expire");
        assertThat(result.cardStatus()).isEqualTo(PendingStatus.EXPIRED);
        assertThat(this.fixture.runs.get(runId).getStatus()).isEqualTo(RunSnapshot.EXPIRED);
        assertThat(this.fixture.runs.get(runId).isCancelled()).isFalse();
        assertThat(cardStatuses(conversationId, "card-expire")).containsExactly(PendingStatus.EXPIRED);
        assertThat(cardStatuses(conversationId, "card-live")).containsExactly(PendingStatus.EXPIRED);
        assertThat(cardStatuses(conversationId, "card-no-timeout")).containsExactly(PendingStatus.EXPIRED);
        assertThat(cardStatuses(conversationId, "card-already-cancelled"))
                .containsExactly(PendingStatus.CANCELLED);
    }

    private List<PendingStatus> cardStatuses(String conversationId, String cardId) {
        return this.fixture.facts.listPendingFacts(conversationId).stream()
                .filter(card -> cardId.equals(card.cardId()))
                .map(PendingCardFact::status)
                .toList();
    }

    @Test
    void resumeHasNoTouchClaimOrSideEffect() {
        String conversationId = "conv-no-side-effect";
        String runId = TestRunIds.of(conversationId, "no-side-effect");
        this.fixture.seedConversation(conversationId, 3);
        this.fixture.seedRun(conversationId, runId, RunSnapshot.RUNNING);
        this.fixture.seedCard(conversationId, "card-nse", runId, 1);

        Instant expiresBefore = this.fixture.facts.load(conversationId).expiresAt();
        long epochBefore = this.fixture.facts.currentEpoch(conversationId);
        String claimKey = ConversationFactStore.baseKey(conversationId) + ":claim";
        assertThat(this.fixture.redis.redis.opsForValue().get(claimKey)).isNull();

        RecoveryView view = this.fixture.coordinator.resume(conversationId, runId, null);

        assertThat(String.valueOf(view.outcome())).isEqualTo("READY");
        assertThat(this.fixture.facts.load(conversationId).expiresAt()).isEqualTo(expiresBefore);
        assertThat(this.fixture.facts.currentEpoch(conversationId)).isEqualTo(epochBefore);
        assertThat(this.fixture.facts.listPendingFacts(conversationId).getFirst().status())
                .isEqualTo(PendingStatus.PENDING);
        assertThat(this.fixture.runs.get(runId).getStatus()).isEqualTo(RunSnapshot.RUNNING);
        assertThat(this.fixture.redis.redis.opsForValue().get(claimKey)).isNull();
    }

    @Test
    void resumeVersionMismatchReturnsSceneChanged() {
        String conversationId = "conv-version";
        String runId = TestRunIds.of(conversationId, "version");
        this.fixture.seedConversation(conversationId, 2);
        this.fixture.seedRun(conversationId, runId, RunSnapshot.SUSPENDED);
        this.fixture.seedCard(conversationId, "card-version", runId, 1);
        Instant expiresBefore = this.fixture.facts.load(conversationId).expiresAt();

        RecoveryView view = this.fixture.coordinator.resume(conversationId, runId,
                new ResumeCommand("card-version", ResumeDecision.APPROVE, 2));

        assertThat(String.valueOf(view.outcome())).isEqualTo("VERSION_MISMATCH");
        assertThat(String.valueOf(view.code())).isEqualTo("SCENE_CHANGED");
        assertThat(this.fixture.facts.listPendingFacts(conversationId).getFirst().status())
                .isEqualTo(PendingStatus.PENDING);
        assertThat(this.fixture.facts.load(conversationId).expiresAt()).isEqualTo(expiresBefore);
    }

    @Test
    void resumeStaleCardRequiresReask() {
        String missingConversation = "conv-card-missing";
        String missingRun = TestRunIds.of(missingConversation, "card-missing");
        this.fixture.seedConversation(missingConversation, 2);
        this.fixture.seedRun(missingConversation, missingRun, RunSnapshot.SUSPENDED);
        RecoveryView missing = this.fixture.coordinator.resume(missingConversation, missingRun,
                new ResumeCommand("card-absent", ResumeDecision.APPROVE, 1));
        assertThat(String.valueOf(missing.outcome())).isEqualTo("STALE_CARD");
        assertThat(String.valueOf(missing.code())).isEqualTo("CARD_REASK_REQUIRED");

        String terminalConversation = "conv-card-terminal";
        String terminalRun = TestRunIds.of(terminalConversation, "card-terminal");
        this.fixture.seedConversation(terminalConversation, 2);
        this.fixture.seedRun(terminalConversation, terminalRun, RunSnapshot.SUSPENDED);
        this.fixture.seedCard(terminalConversation, "card-terminal", terminalRun, 1);
        this.fixture.closeCard(terminalConversation, "card-terminal", PendingStatus.APPROVED);
        RecoveryView terminal = this.fixture.coordinator.resume(terminalConversation, terminalRun,
                new ResumeCommand("card-terminal", ResumeDecision.APPROVE, 1));
        assertThat(String.valueOf(terminal.outcome())).isEqualTo("STALE_CARD");
        assertThat(String.valueOf(terminal.code())).isEqualTo("CARD_REASK_REQUIRED");

        String otherConversation = "conv-card-other-run";
        String otherRun = TestRunIds.of(otherConversation, "target");
        this.fixture.seedConversation(otherConversation, 2);
        this.fixture.seedRun(otherConversation, otherRun, RunSnapshot.SUSPENDED);
        this.fixture.seedCard(otherConversation, "card-other-run", "run-other", 1);
        RecoveryView other = this.fixture.coordinator.resume(otherConversation, otherRun,
                new ResumeCommand("card-other-run", ResumeDecision.APPROVE, 1));
        assertThat(String.valueOf(other.outcome())).isEqualTo("STALE_CARD");
        assertThat(String.valueOf(other.code())).isEqualTo("CARD_REASK_REQUIRED");
        assertThat(this.fixture.facts.listPendingFacts(otherConversation).getFirst().status())
                .isEqualTo(PendingStatus.PENDING);
    }

    @Test
    void backgroundResumeNeverTouches() {
        String conversationId = "conv-background";
        String runId = TestRunIds.of(conversationId, "background");
        this.fixture.seedConversation(conversationId, 4);
        this.fixture.seedRun(conversationId, runId, RunSnapshot.RUNNING);
        this.fixture.seedCard(conversationId, "card-bg", runId, 1);
        Instant expiresBefore = this.fixture.facts.load(conversationId).expiresAt();
        Instant activityBefore = this.fixture.facts.load(conversationId).lastUserActivityAt();

        RecoveryView view = this.fixture.coordinator.resume(conversationId, runId, null);

        assertThat(String.valueOf(view.outcome())).isEqualTo("READY");
        assertThat(this.fixture.facts.load(conversationId).expiresAt()).isEqualTo(expiresBefore);
        assertThat(this.fixture.facts.load(conversationId).lastUserActivityAt()).isEqualTo(activityBefore);
    }

    @Test
    void resumeNeverExtendsConversationExpiry() {
        String conversationId = "conv-user-refresh";
        String runId = TestRunIds.of(conversationId, "user-refresh");
        this.fixture.seedConversation(conversationId, 3);
        this.fixture.seedRun(conversationId, runId, RunSnapshot.SUSPENDED);
        this.fixture.seedCard(conversationId, "card-refresh", runId, 1);
        Instant expiresBefore = this.fixture.facts.load(conversationId).expiresAt();

        RecoveryView failed = this.fixture.coordinator.resume(conversationId, runId,
                new ResumeCommand("card-refresh", ResumeDecision.APPROVE, 99));
        assertThat(String.valueOf(failed.outcome())).isEqualTo("VERSION_MISMATCH");
        assertThat(this.fixture.facts.load(conversationId).expiresAt()).isEqualTo(expiresBefore);

        RecoveryView ready = this.fixture.coordinator.resume(conversationId, runId, null);
        assertThat(String.valueOf(ready.outcome())).isEqualTo("READY");
        assertThat(this.fixture.facts.load(conversationId).expiresAt()).isEqualTo(expiresBefore);
    }

    /**
     * 事实读取的基础设施故障必须是 {@code UNAVAILABLE} 且 WARN+Throwable；
     * 不能像普通业务拒绝那样静默返回。
     */
    @Test
    void resumeFactReadFailureReturnsUnavailableAndWarns() {
        String conversationId = "conv-read-failure";
        String runId = TestRunIds.of(conversationId, "read-failure");
        this.fixture.seedRun(conversationId, runId, RunSnapshot.RUNNING);
        ConversationFactStore broken = mock(ConversationFactStore.class);
        when(broken.load(anyString()))
                .thenThrow(new DataAccessResourceFailureException("redis unavailable"));
        RecoveryCoordinator coordinator = new RecoveryCoordinator(broken, this.fixture.runs,
                this.fixture.mapper, RecoveryViewMapper.NO_RESULT_VIEW);

        try (WarnCapture warn = new WarnCapture(RecoveryCoordinator.class)) {
            RecoveryView view = coordinator.resume(conversationId, runId, null);

            assertThat(String.valueOf(view.outcome())).isEqualTo("UNAVAILABLE");
            assertThat(view.messages()).isEmpty();
            assertThat(view.scene()).isEmpty();
            assertThat(view.pendingCards()).isEmpty();
            assertThat(warn.events()).isNotEmpty();
            assertThat(warn.events()).anySatisfy(event ->
                    assertThat(event.getThrowableProxy()).isNotNull());
        }
    }

    /**
     * 未知会话、跨身份会话与 run 不属于该会话都是普通 {@code NOT_FOUND}，
     * 不进入故障日志；跨身份不得泄露存在性。
     */
    @Test
    void resumeUnknownOrCrossOwnerReturnsNotFoundWithoutWarn() {
        String otherConversation = "conv-other-owner";
        String otherRun = TestRunIds.of(otherConversation, "other-owner");
        this.fixture.seedConversation(otherConversation, 1);
        this.fixture.seedRun(otherConversation, otherRun, RunSnapshot.RUNNING);

        String mismatchedRunId = TestRunIds.of("conv-run-elsewhere", "other-conversation");
        String mismatchedConversation = "conv-run-mismatch";
        this.fixture.seedConversation(mismatchedConversation, 1);
        this.fixture.seedRun("conv-run-elsewhere", mismatchedRunId, RunSnapshot.RUNNING);

        try (WarnCapture warn = new WarnCapture(RecoveryCoordinator.class)) {
            RecoveryView unknown = this.fixture.coordinator.resume("conv-absent", "run-absent", null);
            assertThat(String.valueOf(unknown.outcome())).isEqualTo("NOT_FOUND");

            try (RequestContextUtils.SafeCloseable ignored =
                         RequestContextUtils.useContext(TENANT_ID, 202L)) {
                RecoveryView crossOwner = this.fixture.coordinator.resume(otherConversation, otherRun, null);
                assertThat(String.valueOf(crossOwner.outcome())).isEqualTo("NOT_FOUND");
            }

            RecoveryView mismatched = this.fixture.coordinator.resume(mismatchedConversation,
                    mismatchedRunId, null);
            assertThat(String.valueOf(mismatched.outcome())).isEqualTo("NOT_FOUND");

            assertThat(warn.events()).isEmpty();
        }
    }

    /**
     * EXPIRED/PURGING 保留 B0 的独立结局，不并入 UNAVAILABLE；两者都是正常业务结果，
     * 不 WARN。
     */
    @Test
    void resumeExpiredAndPurgingUseFrozenOutcomes() {
        String expiredConversation = "conv-expired";
        String expiredRun = TestRunIds.of(expiredConversation, "expired");
        this.fixture.seedConversation(expiredConversation, 2);
        this.fixture.seedRun(expiredConversation, expiredRun, RunSnapshot.SUSPENDED);
        this.fixture.seedCard(expiredConversation, "card-expired", expiredRun, 1);

        String purgingConversation = "conv-purging";
        String purgingRun = TestRunIds.of(purgingConversation, "purging");
        this.fixture.seedConversation(purgingConversation, 1);
        this.fixture.seedRun(purgingConversation, purgingRun, RunSnapshot.RUNNING);
        this.fixture.markPurging(purgingConversation);

        try (WarnCapture warn = new WarnCapture(RecoveryCoordinator.class)) {
            RecoveryView expired = this.fixture.coordinatorAt(Clock.offset(CLOCK, Duration.ofHours(25)))
                    .resume(expiredConversation, expiredRun, null);
            assertThat(String.valueOf(expired.outcome())).isEqualTo("EXPIRED");
            assertThat(expired.messages()).isEmpty();

            RecoveryView purging = this.fixture.coordinator.resume(purgingConversation, purgingRun, null);
            assertThat(String.valueOf(purging.outcome())).isEqualTo("PURGING");
            assertThat(purging.messages()).isEmpty();

            assertThat(warn.events()).isEmpty();
        }
    }

    /**
     * B3a 专用夹具：真实 B1 存储 + 真实 InMemory RunStore；只有协调器构造按定稿依赖装配。
     */
    private static final class RecoveryFixture implements AutoCloseable {

        private final AiProperties properties = new AiProperties();

        private final FakeFactRedis redis = new FakeFactRedis();

        private final ConversationFactStore facts;

        private final InMemoryRunStore runs = new InMemoryRunStore() {
            @Override
            public boolean isWritePermitted(String runId, ClaimToken claim, String action) {
                return claim != null;
            }
        };

        private final ClaimCoordinator claims = mock(ClaimCoordinator.class);

        private final ClaimToken claimToken = new ClaimToken("owner-test", 1L, Instant.now().plusSeconds(60));

        private final ConversationTerminalKernel kernel = mock(ConversationTerminalKernel.class);

        private final RecoveryViewMapper mapper = new RecoveryViewMapper();

        private final RecoveryViewMapper.ResultViewResolver resolver;

        private final RecoveryCoordinator coordinator;

        private final RequestContextUtils.SafeCloseable identity;

        private RecoveryFixture(Clock clock) {
            this(clock, RecoveryViewMapper.NO_RESULT_VIEW);
        }

        private RecoveryFixture(Clock clock, RecoveryViewMapper.ResultViewResolver resolver) {
            this.identity = RequestContextUtils.useContext(TENANT_ID, USER_ID);
            this.facts = new ConversationFactStore(this.redis.redis, this.properties, clock);
            this.resolver = resolver;
            stubKernel();
            when(this.claims.tryClaim(org.mockito.ArgumentMatchers.any()))
                    .thenReturn(java.util.Optional.of(this.claimToken));
            when(this.claims.release(org.mockito.ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.any())).thenReturn(true);
            this.coordinator = new RecoveryCoordinator(this.facts, this.runs, this.mapper, resolver,
                    this.claims, null, null);
            org.springframework.test.util.ReflectionTestUtils.setField(this.coordinator, "terminalKernel",
                    this.kernel);
        }

        private void stubKernel() {
            when(this.kernel.tryCommit(org.mockito.ArgumentMatchers.any(RunSnapshot.class),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.any(TurnFact.class),
                    org.mockito.ArgumentMatchers.anyString()))
                    .thenAnswer(invocation -> fakeCommit(invocation.getArgument(0), invocation.getArgument(1),
                            invocation.getArgument(2), Map.of()));
            when(this.kernel.tryCommit(org.mockito.ArgumentMatchers.any(RunSnapshot.class),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.any(TurnFact.class),
                    org.mockito.ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.anyMap()))
                    .thenAnswer(invocation -> fakeCommit(invocation.getArgument(0), invocation.getArgument(1),
                            invocation.getArgument(2), invocation.getArgument(5)));
        }

        @SuppressWarnings("unchecked")
        private ConversationTerminalKernel.Result fakeCommit(RunSnapshot run, ClaimToken claim, String status,
                                                             Map<String, PendingStatus> overrides) {
            if (claim == null) {
                return ConversationTerminalKernel.Result.unavailable();
            }
            run.setStatus(status);
            if (RunSnapshot.CANCELLED.equals(status)) {
                run.setCancelled(true);
            }
            this.runs.save(run);
            PendingStatus target = switch (status) {
                case RunSnapshot.DONE -> PendingStatus.APPROVED;
                case RunSnapshot.EXPIRED -> PendingStatus.EXPIRED;
                default -> PendingStatus.CANCELLED;
            };
            String conversationId = run.getSessionId();
            for (PendingCardFact card : this.facts.listPendingFacts(conversationId)) {
                if (!java.util.Objects.equals(run.getRunId(), card.runId())
                        || card.status() != PendingStatus.PENDING) {
                    continue;
                }
                PendingStatus cardStatus = overrides.getOrDefault(card.cardId(), target);
                this.facts.closeCard(conversationId, card.cardId(), cardStatus,
                        this.facts.currentEpoch(conversationId), card.version());
            }
            return ConversationTerminalKernel.Result.success();
        }

        private void seedConversation(String conversationId, int turns) {
            this.facts.create(conversationId, CLOCK.instant());
            for (int index = 0; index < turns; index++) {
                appendTurn(conversationId, index);
            }
        }

        private void appendTurn(String conversationId, int index) {
            String turnId = "turn-" + index;
            for (int attempt = 1; attempt <= 5; attempt++) {
                long epoch = this.facts.currentEpoch(conversationId);
                try {
                    this.facts.append(conversationId, new TurnFact(turnId, 0L, epoch, null,
                            CLOCK.instant().plusSeconds(index), "DONE",
                            List.of(new MessageFact(turnId + ":m", 1L, "user", "FINAL",
                                    List.of(new PartFact("p-" + index, 1, "text", "问题" + index))))));
                    return;
                } catch (FactAccessException ex) {
                    if (ex.reason() != FactAccessException.Reason.STALE_EPOCH || attempt == 5) {
                        throw ex;
                    }
                }
            }
        }

        private void seedRun(String conversationId, String runId, String status) {
            this.runs.save(runSnapshot(conversationId, runId, status));
        }

        private void seedRunWithContent(String conversationId, String runId, String status,
                                        String assistantContent, String finalText, String error) {
            RunSnapshot snapshot = runSnapshot(conversationId, runId, status);
            snapshot.setAssistantContent(assistantContent);
            snapshot.setFinalText(finalText);
            snapshot.setError(error);
            this.runs.save(snapshot);
        }

        private RunSnapshot runSnapshot(String conversationId, String runId, String status) {
            RunSnapshot snapshot = new RunSnapshot();
            snapshot.setRunId(runId);
            snapshot.setSessionId(conversationId);
            snapshot.setTenantId(TENANT_ID);
            snapshot.setUserId(USER_ID);
            snapshot.setStatus(status);
            snapshot.setCreatedAtMs(CLOCK.millis());
            snapshot.setUpdatedAtMs(CLOCK.millis());
            Map<String, Object> context = new LinkedHashMap<>();
            context.put("page", "EXPORT");
            context.put("taskId", 7L);
            snapshot.setContext(context);
            return snapshot;
        }

        private void appendToolTurn(String conversationId, String toolCallId, String resultText) {
            Map<String, Object> metadata = Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, toolCallId);
            List<MessageFact> messages = List.of(
                    new MessageFact("m-assistant-" + toolCallId, 1L, "assistant", "FINAL",
                            List.of(new PartFact(toolCallId, 1, "tool_call", "list_tasks\u0000{}")), metadata),
                    new MessageFact("m-tool-" + toolCallId, 2L, "tool", "FINAL",
                            List.of(new PartFact(toolCallId, 1, "tool_result", resultText)), metadata));
            for (int attempt = 1; attempt <= 5; attempt++) {
                long epoch = this.facts.currentEpoch(conversationId);
                try {
                    this.facts.append(conversationId, new TurnFact("turn-" + toolCallId, 0L, epoch, null,
                            CLOCK.instant(), "DONE", messages));
                    return;
                } catch (FactAccessException ex) {
                    if (ex.reason() != FactAccessException.Reason.STALE_EPOCH || attempt == 5) {
                        throw ex;
                    }
                }
            }
        }

        private void seedCard(String conversationId, String cardId, String runId, int version) {
            long epoch = this.facts.currentEpoch(conversationId);
            this.facts.putPending(conversationId, new PendingCardFact(cardId, "TOOL", runId,
                    runId, 1, version, PendingStatus.PENDING, null, "call-" + cardId, CLOCK.instant().toEpochMilli()),
                    epoch);
        }

        private void seedPending(String runId, String toolCallId, Long expiresAt) {
            PendingToolCall pending = new PendingToolCall();
            pending.setToolCallId(toolCallId);
            pending.setName("tool-" + toolCallId);
            pending.setStatus(PendingToolCall.PENDING);
            pending.setKind(PendingToolCall.KIND_BACKEND);
            pending.setArguments("{}");
            pending.setExpiresAt(expiresAt);
            this.runs.putPending(runId, pending);
        }

        private void closeCard(String conversationId, String cardId, PendingStatus status) {
            this.facts.closeCard(conversationId, cardId, status,
                    this.facts.currentEpoch(conversationId));
        }

        private RecoveryCoordinator coordinatorAt(Clock clock) {
            return new RecoveryCoordinator(
                    new ConversationFactStore(this.redis.redis, this.properties, clock),
                    this.runs, this.mapper, this.resolver);
        }

        private void markPurging(String conversationId) {
            this.redis.redis.opsForValue().set(ConversationFactStore.guardKey(conversationId),
                    "PURGING:" + this.facts.currentEpoch(conversationId) + ":" + TENANT_ID);
        }

        @Override
        public void close() {
            this.identity.close();
        }
    }

    /**
     * 只捕获目标类的 WARN 事件，避免把夹具/其他组件的日志混入断言。
     */
    private static final class WarnCapture implements AutoCloseable {

        private final Logger logger;

        private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

        private WarnCapture(Class<?> type) {
            this.logger = (Logger) LoggerFactory.getLogger(type);
            this.appender.start();
            this.logger.addAppender(this.appender);
        }

        private List<ILoggingEvent> events() {
            return this.appender.list.stream()
                    .filter(event -> event.getLevel() == Level.WARN)
                    .toList();
        }

        @Override
        public void close() {
            this.logger.detachAppender(this.appender);
        }
    }
}
