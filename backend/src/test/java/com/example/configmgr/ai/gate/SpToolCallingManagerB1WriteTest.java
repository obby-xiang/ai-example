package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.FakeFactRedis;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SpToolCallingManagerB1WriteTest {

    private static final String RUN_ID = "run-b1-write";

    private static final String SESSION_ID = "conv-b1-write";

    private final FakeFactRedis fake = new FakeFactRedis();

    private final ConversationFactStore facts = new ConversationFactStore(this.fake.redis,
            new AiProperties(), Clock.systemUTC());

    private RequestContextUtils.SafeCloseable identity;

    private final RunSnapshot snapshot = new RunSnapshot();

    private SpToolCallingManager manager;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.snapshot.setRunId(RUN_ID);
        this.snapshot.setSessionId(SESSION_ID);
        this.snapshot.setRequestText("问题");
        this.snapshot.setTenantId(1L);
        this.snapshot.setUserId(101L);
        RunStore store = mock(RunStore.class);
        when(store.get(RUN_ID)).thenReturn(this.snapshot);
        this.manager = new SpToolCallingManager(store, null, null, null, null, null, null, null,
                List.of(), null, null, null, null, new AiProperties(), mock(ExecutorService.class));
        ReflectionTestUtils.setField(this.manager, "conversationFactStore", this.facts);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void toolBatchAndFinalAppendProduceSingleTurnFact() {
        this.snapshot.setClientRequestId("req-tool");
        List<Message> batch = List.of(new UserMessage("问题"),
                assistantWithToolCall("call-1"), toolResponse("call-1"));
        ReflectionTestUtils.invokeMethod(this.manager, "appendHistoryFacts", RUN_ID, batch, "RUNNING");
        ConversationSnapshot afterBatch = this.facts.load(SESSION_ID);
        assertThat(afterBatch.turns()).hasSize(1);
        long seqAfterBatch = afterBatch.turns().getFirst().turnSeq();

        this.snapshot.setClientRequestId("req-final");
        List<Message> finalHistory = new ArrayList<>(batch);
        finalHistory.add(new AssistantMessage("最终答案"));
        ReflectionTestUtils.invokeMethod(this.manager, "appendHistoryFacts", RUN_ID, finalHistory, "DONE");

        ConversationSnapshot afterFinal = this.facts.load(SESSION_ID);
        assertThat(afterFinal.turns()).as("同一 run 只保留一个 TurnFact").hasSize(1);
        assertThat(afterFinal.turns().getFirst().turnSeq()).isEqualTo(seqAfterBatch);
        assertThat(afterFinal.turns().getFirst().messages()).flatExtracting(MessageFact::parts)
                .extracting(PartFact::partId).contains("call-1");
        assertThat(afterFinal.turns().getFirst().messages().getLast().parts())
                .extracting(PartFact::payload).contains("最终答案");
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
}
