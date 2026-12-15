package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.FakeFactRedis;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PendingCard;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.history.TranscriptEntries;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.run.MessageTurnFactAdapter;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AiControllerFailureFactsTest {

    private static final String RUN_ID = "run-failure-facts";

    private static final String SESSION_ID = "conv-failure-facts";

    private static final ClaimToken CLAIM = new ClaimToken("owner-failure-facts", 1L,
            Instant.now().plusSeconds(60));

    private final FakeFactRedis fake = new FakeFactRedis();

    private ConversationFactStore facts = org.mockito.Mockito.spy(new ConversationFactStore(this.fake.redis,
            new AiProperties(), Clock.systemUTC()));

    private RequestContextUtils.SafeCloseable identity;

    private AiController controller;

    private RunSnapshot snapshot;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.snapshot = new RunSnapshot();
        this.snapshot.setRunId(RUN_ID);
        this.snapshot.setSessionId(SESSION_ID);
        this.snapshot.setTenantId(1L);
        this.snapshot.setUserId(101L);
        this.snapshot.setClientRequestId("req-final");
        this.fake.putStringValue(com.example.configmgr.ai.run.ClaimCoordinator.claimKey(SESSION_ID),
                CLAIM.fence() + "|" + CLAIM.ownerToken());
        this.controller = new AiController(null, null, null, null, null, null, null, null, null,
                null, new AiProperties(), null, null);
        ReflectionTestUtils.setField(this.controller, "conversationFactStore", this.facts);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void failureWriteReplacesToolBatchTurnAndKeepsFailureMetadata() {
        seedToolBatchTurn();
        long seqAfterBatch = this.facts.load(SESSION_ID).turns().getFirst().turnSeq();
        List<Message> history = toolPairHistory();
        history.add(failedAssistant("AI_UPSTREAM_TIMEOUT"));

        ReflectionTestUtils.invokeMethod(this.controller, "appendFailureFacts", this.snapshot,
                "AI_UPSTREAM_TIMEOUT", history, CLAIM);

        ConversationSnapshot afterFailure = this.facts.load(SESSION_ID);
        org.mockito.Mockito.verify(this.facts).loadTail(SESSION_ID, 1);
        assertThat(afterFailure.turns()).as("同一 run 只保留一个 TurnFact").hasSize(1);
        assertThat(afterFailure.turns().getFirst().turnSeq()).isEqualTo(seqAfterBatch);
        assertThat(afterFailure.turns().getFirst().status()).isEqualTo("FAILED");
        assertThat(afterFailure.turns().getFirst().messages().getLast().metadata())
                .containsEntry(TranscriptEntries.ERROR_CODE_KEY, "AI_UPSTREAM_TIMEOUT");
        assertThat(afterFailure.turns().getFirst().messages().getLast().parts())
                .extracting(PartFact::payload).contains("半截");
    }

    @Test
    void failureWriteKeepsUnresolvedCallPendingAndIsIdempotent() {
        List<Message> history = new ArrayList<>(List.of(new UserMessage("问题"),
                assistantWithToolCall("call-x"), failedAssistant("AI_UPSTREAM_TIMEOUT")));

        ReflectionTestUtils.invokeMethod(this.controller, "appendFailureFacts", this.snapshot,
                "AI_UPSTREAM_TIMEOUT", history, CLAIM);
        long seqAfterFirst = this.facts.load(SESSION_ID).turns().getFirst().turnSeq();
        ReflectionTestUtils.invokeMethod(this.controller, "appendFailureFacts", this.snapshot,
                "AI_UPSTREAM_TIMEOUT", history, CLAIM);

        org.mockito.Mockito.verify(this.facts, org.mockito.Mockito.times(2)).loadTail(SESSION_ID, 1);
        ConversationSnapshot after = this.facts.load(SESSION_ID);
        assertThat(after.turns()).hasSize(1);
        assertThat(after.turns().getFirst().turnSeq()).isEqualTo(seqAfterFirst);
        List<PendingCard> pending = this.facts.listPending(SESSION_ID);
        assertThat(pending).extracting(PendingCard::id).contains("tool:call-x");
    }

    @Test
    void feedbackUsesBoundedTailEpochRead() {
        String feedbackSessionId = "12345";
        AiSessionService sessions = org.mockito.Mockito.mock(AiSessionService.class);
        org.mockito.Mockito.when(sessions.anchorExists(feedbackSessionId, 1L, 101L)).thenReturn(true);
        ReflectionTestUtils.setField(this.controller, "aiSessionService", sessions);
        this.facts.create(feedbackSessionId, Instant.now());

        org.springframework.http.ResponseEntity<?> response = this.controller.feedback(Map.of(
                "sessionId", feedbackSessionId, "messageId", "m-1", "rating", 1));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        org.mockito.Mockito.verify(this.facts).loadTail(feedbackSessionId, 1);
    }

    private void seedToolBatchTurn() {
        MessageTurnFactAdapter.AdaptedTurn adapted = new MessageTurnFactAdapter().adapt(RUN_ID, 1L,
                "req-tool", "RUNNING", Instant.now(), toolPairHistory());
        this.facts.create(SESSION_ID, Instant.now());
        this.facts.replaceTurn(SESSION_ID, adapted.turn());
    }

    private static List<Message> toolPairHistory() {
        return new ArrayList<>(List.of(new UserMessage("问题"),
                assistantWithToolCall("call-1"), toolResponse("call-1")));
    }

    private static AssistantMessage assistantWithToolCall(String toolCallId) {
        return AssistantMessage.builder().content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall(toolCallId, "function", "tool-x", "{}")))
                .build();
    }

    private static ToolResponseMessage toolResponse(String toolCallId) {
        return ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse(toolCallId, "tool-x", "ok"))).build();
    }

    private static AssistantMessage failedAssistant(String code) {
        return AssistantMessage.builder().content("半截")
                .properties(Map.of(TranscriptEntries.ERROR_CODE_KEY, code)).build();
    }
}
