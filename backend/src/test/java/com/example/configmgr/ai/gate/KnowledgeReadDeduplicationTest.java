package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.StreamViolationException;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.common.ConflictException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolExecutionResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class KnowledgeReadDeduplicationTest {

    private static final String RUN_ID = "run-knowledge-deduplication";

    private static final String SESSION_ID = "s-knowledge-deduplication";

    private static final String KB_TOOL = "kb_read_doc";

    private static final String KB_ARGUMENTS = "{\"docId\":\"export-guide\"}";

    private final InMemoryRunStore store = new InMemoryRunStore();

    private final RunRegistry registry = mock(RunRegistry.class);

    private final ConfirmGate gate = mock(ConfirmGate.class);

    private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

    private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final AiProperties properties = new AiProperties();

    private final List<String> executions = new ArrayList<>();

    private com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable identity;

    private final SpToolCallingManager manager = new SpToolCallingManager(this.store, this.registry, this.gate,
            this.toolRegistry, new MessageJsonCodec(), this.beacon, this.cancellations,
            new ToolResultLimiter(this.properties), List.of(), null, null, null, null, new AiProperties(), null) {
        @Override
        String delegateSingle(Prompt prompt, PendingToolCall pending) {
            KnowledgeReadDeduplicationTest.this.executions.add(pending.getToolCallId());
            if ("fake_w_tool".equals(pending.getName())) {
                throw new ConflictException("TASK_FINALIZED", "作业已经完成");
            }
            return "实际读取结果";
        }
    };

    @BeforeEach
    void setUp() {
        SpToolCallingManagerTestFactory.stubRegisteredCallbacks(this.toolRegistry);
        this.identity = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setContext(AiContext.of("export", "EXPORT", "EXPORT", 9L, "ACTIVE", Map.of()).toMap());
        this.store.save(snapshot);
        when(this.cancellations.cancelState(RUN_ID)).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
        when(this.toolRegistry.isContextMatched(anyString(), any(AiContext.class))).thenReturn(true);
        when(this.toolRegistry.isContextMatched(anyString(), any(AiContext.class))).thenReturn(true);
        backend(KB_TOOL, ToolMeta.Category.R, ToolMeta.RiskLevel.READ);
        backend("fake_w_tool", ToolMeta.Category.W, ToolMeta.RiskLevel.WRITE);
        when(this.gate.awaitDecision(eq(RUN_ID), any(PendingToolCall.class))).thenAnswer(invocation -> {
            PendingToolCall pending = invocation.getArgument(1);
            pending.setStatus(PendingToolCall.APPROVED);
            return pending;
        });
    }

    @org.junit.jupiter.api.AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void identicalKnowledgeReadReusesSuccessfulResultThroughExecutionChain() {
        seedReusableResult();

        ToolExecutionResult result = executeDuplicateKnowledgeRead();

        assertThat(this.executions).isEmpty();
        PendingToolCall reused = this.store.pending(RUN_ID, "kb-second");
        assertThat(reused.getStatus()).isEqualTo(PendingToolCall.EXECUTED);
        assertThat(reused.effectiveOutcome()).isEqualTo(ToolOutcome.OK);
        assertThat(reused.getResultText()).isEqualTo("导出步骤");
        assertThat(responses(result)).singleElement().satisfies(response ->
                assertThat(response.responseData()).contains("导出步骤"));
    }

    @Test
    void haltedBatchDoesNotReuseKnowledgeRead() {
        seedReusableResult();

        ToolExecutionResult result = this.manager.executeToolCalls(prompt(), response(
                call("write-first", "fake_w_tool", "{\"type\":\"EXPORT\"}"),
                call("kb-second", KB_TOOL, KB_ARGUMENTS)));

        assertSkipped(result, "kb-second", ToolOutcome.CODE_UPSTREAM_FAILED);
        assertThat(this.executions).doesNotContain("kb-second");
    }

    @Test
    void cancelledRunDoesNotReuseKnowledgeRead() {
        seedReusableResult();
        when(this.cancellations.cancelState(RUN_ID)).thenReturn(CancellationRegistry.CancelState.CANCELLED);

        assertThatThrownBy(this::executeDuplicateKnowledgeRead)
                .isInstanceOfSatisfying(StreamViolationException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(StreamViolationException.CANCELLED));
        assertNotReused();
        assertThat(this.executions).isEmpty();
    }

    @Test
    void exhaustedTurnBudgetDoesNotReuseKnowledgeRead() {
        seedReusableResult();
        when(this.beacon.isBudgetArmed(RUN_ID)).thenReturn(true);

        ToolExecutionResult result = executeDuplicateKnowledgeRead();

        assertSkipped(result, "kb-second", ToolOutcome.CODE_TOOL_BUDGET_EXHAUSTED);
        assertThat(this.executions).isEmpty();
    }

    @Test
    void exhaustedToolStepsDoesNotReuseKnowledgeRead() {
        seedReusableResult();
        RunSnapshot snapshot = this.store.get(RUN_ID);
        snapshot.setToolSteps(this.properties.getResilience().getMaxToolSteps());
        this.store.save(snapshot);

        ToolExecutionResult result = executeDuplicateKnowledgeRead();

        assertSkipped(result, "kb-second", "TOOL_STEP_LIMIT");
        assertThat(this.executions).isEmpty();
    }

    private ToolExecutionResult executeDuplicateKnowledgeRead() {
        return this.manager.executeToolCalls(prompt(), response(call("kb-second", KB_TOOL, KB_ARGUMENTS)));
    }

    private void assertSkipped(ToolExecutionResult result, String callId, String code) {
        ToolResponseMessage.ToolResponse response = responses(result).stream()
                .filter(item -> callId.equals(item.id())).findFirst().orElseThrow();
        ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(response.responseData());
        assertThat(envelope.outcome()).isEqualTo(ToolOutcome.SKIPPED.wire());
        assertThat(envelope.code()).isEqualTo(code);
        assertNotReused();
    }

    private void assertNotReused() {
        PendingToolCall pending = this.store.pending(RUN_ID, "kb-second");
        assertThat(pending.getStatus()).isNotEqualTo(PendingToolCall.EXECUTED);
        assertThat(pending.effectiveOutcome()).isNotEqualTo(ToolOutcome.OK);
        assertThat(pending.getResultText()).isNotEqualTo("导出步骤");
    }

    private void seedReusableResult() {
        PendingToolCall previous = new PendingToolCall();
        previous.setToolCallId("kb-first");
        previous.setName(KB_TOOL);
        previous.setKind(PendingToolCall.KIND_BACKEND);
        previous.setArguments(KB_ARGUMENTS);
        previous.setStatus(PendingToolCall.EXECUTED);
        previous.setOutcome(ToolOutcome.OK.wire());
        previous.setResultText("导出步骤");
        previous.setExecuted(true);
        this.store.putPending(RUN_ID, previous);
    }

    private void backend(String name, ToolMeta.Category category, ToolMeta.RiskLevel risk) {
        when(this.toolRegistry.categoryOf(name)).thenReturn(category);
        when(this.toolRegistry.channelOf(name)).thenReturn(ToolMeta.Channel.BACKEND);
        when(this.toolRegistry.riskOf(name)).thenReturn(risk);
    }

    private static Prompt prompt() {
        ToolCallingChatOptions options = ToolCallingChatOptions.builder()
                .toolContext(Map.of("runId", RUN_ID))
                .build();
        return new Prompt(List.of(new UserMessage("读取导出文档")), options);
    }

    private static AssistantMessage.ToolCall call(String id, String name, String arguments) {
        return new AssistantMessage.ToolCall(id, "function", name, arguments);
    }

    private static ChatResponse response(AssistantMessage.ToolCall... calls) {
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder().toolCalls(List.of(calls)).build())));
    }

    private static List<ToolResponseMessage.ToolResponse> responses(ToolExecutionResult result) {
        List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>();
        for (Message message : result.conversationHistory()) {
            if (message instanceof ToolResponseMessage toolMessage) {
                responses.addAll(toolMessage.getResponses());
            }
        }
        return responses;
    }
}
