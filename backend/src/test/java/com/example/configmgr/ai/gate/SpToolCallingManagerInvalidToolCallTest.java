package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.ReasoningAwareOpenAiChatModel;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionChunk;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionFinishReason;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionRequest;
import org.springframework.retry.support.RetryTemplate;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SpToolCallingManagerInvalidToolCallTest {

    private static final String RUN_ID = "run-invalid-tool-call";

    private static final List<Message> ORIGINAL_INSTRUCTIONS = List.of(
            new SystemMessage("system prompt"), new UserMessage("hi"));

    private final RunStore store = mock(RunStore.class);

    private final RunRegistry registry = mock(RunRegistry.class);

    private final ConfirmGate gate = mock(ConfirmGate.class);

    private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

    private final MessageJsonCodec codec = mock(MessageJsonCodec.class);

    private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final AiProperties properties = new AiProperties();

    private final ToolResultLimiter limiter = new ToolResultLimiter(this.properties);

    private final SpToolCallingManager manager = SpToolCallingManagerTestFactory.create(this.store, this.registry,
            this.gate, this.toolRegistry, this.codec, this.beacon, this.cancellations, this.limiter, List.of());

    @BeforeEach
    void setUp() {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setSessionId("session-invalid-tool-call");
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setStatus(RunSnapshot.RUNNING);
        snapshot.setContext(AiContext.empty().toMap());
        when(this.store.get(RUN_ID)).thenReturn(snapshot);
        when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
    }

    @Test
    void missingNameRejectsWholeBatchBeforePendingOrExecution() {
        AssistantMessage.ToolCall call = new AssistantMessage.ToolCall("call-missing-name", "function", null, "{}");

        ToolExecutionResult result = execute(call);

        assertWholeBatchStructuredFailure(result);
        verifyNoExecutionSideEffects();
    }

    @Test
    void missingToolCallIdRejectsWholeBatchBeforePendingOrExecution() {
        AssistantMessage.ToolCall call = new AssistantMessage.ToolCall(null, "function", "list_tasks", "{}");

        ToolExecutionResult result = execute(call);

        assertWholeBatchStructuredFailure(result);
        verifyNoExecutionSideEffects();
    }

    @Test
    void blankNameAndIdRejectWholeBatchBeforePendingOrExecution() {
        AssistantMessage.ToolCall call = new AssistantMessage.ToolCall("  ", "function", " \t ", "{}");

        ToolExecutionResult result = execute(call);

        assertWholeBatchStructuredFailure(result);
        verifyNoExecutionSideEffects();
    }

    @Test
    void mixedBatchDoesNotPartiallyExecuteValidCallOrClassifyInvalidCall() {
        when(this.toolRegistry.channelOf("list_tasks")).thenReturn(com.example.configmgr.ai.tool.ToolMeta.Channel.BACKEND);
        when(this.toolRegistry.riskOf("list_tasks")).thenReturn(com.example.configmgr.ai.tool.ToolMeta.RiskLevel.READ);

        ToolExecutionResult result = execute(
                new AssistantMessage.ToolCall("call-bad", "function", null, "{}"),
                new AssistantMessage.ToolCall("call-valid", "function", "list_tasks", "{}"));

        assertWholeBatchStructuredFailure(result);
        verifyNoExecutionSideEffects();
    }

    @Test
    void executeWithoutSnapshotRejectsWholeInvalidBatchBeforeToolRegistryOrDelegate() {
        when(this.store.get(RUN_ID)).thenReturn(null);

        ToolExecutionResult result = execute(
                new AssistantMessage.ToolCall(null, "function", "list_tasks", "{}"),
                new AssistantMessage.ToolCall("call-valid", "function", "list_tasks", "{}"));

        assertWholeBatchStructuredFailure(result);
        verifyNoExecutionSideEffects();
        verify(this.store, never()).tryClaimExecution(anyString(), anyString(), anyString());
    }

    @Test
    void failureTextSurvivesCodecRoundTripAndRealOpenAiRequestAssembly() {
        MessageJsonCodec replayCodec = new MessageJsonCodec();
        for (AssistantMessage.ToolCall call : List.of(
                new AssistantMessage.ToolCall(null, "function", "list_tasks", "{}"),
                new AssistantMessage.ToolCall("call-missing-name", "function", null, "{}"),
                new AssistantMessage.ToolCall("  ", "function", " \t ", "{}"))) {
            ToolExecutionResult result = execute(call);
            List<Message> roundTripped = replayCodec.deserializeAll(
                    replayCodec.serializeAll(result.conversationHistory()));

            assertThat(roundTripped).hasSameSizeAs(result.conversationHistory());
            assertThat(roundTripped.stream().map(replayCodec::canonicalJson).toList())
                    .containsExactlyElementsOf(result.conversationHistory().stream()
                            .map(replayCodec::canonicalJson).toList());
            assertThat(roundTripped).noneMatch(AssistantMessage.class::isInstance);
            assertThat(roundTripped).noneMatch(ToolResponseMessage.class::isInstance);

            OpenAiApi api = mock(OpenAiApi.class);
            ArgumentCaptor<ChatCompletionRequest> captor = ArgumentCaptor.forClass(ChatCompletionRequest.class);
            when(api.chatCompletionStream(captor.capture(), any())).thenReturn(Flux.just(doneChunk()));
            OpenAiChatOptions options = OpenAiChatOptions.builder().model("deepseek-flash").build();
            ReasoningAwareOpenAiChatModel model = new ReasoningAwareOpenAiChatModel(api, options,
                    mock(ToolCallingManager.class), RetryTemplate.defaultInstance(), ObservationRegistry.NOOP);

            model.stream(new Prompt(roundTripped, options)).collectList().block();

            verify(api).chatCompletionStream(captor.capture(), any());
            ChatCompletionRequest request = captor.getValue();
            assertThat(request.messages()).noneMatch(message -> message.toolCalls() != null
                    && !message.toolCalls().isEmpty());
            assertThat(request.messages()).noneMatch(message ->
                    message.role() == ChatCompletionMessage.Role.TOOL);
            ChatCompletionMessage failure = request.messages().getLast();
            assertThat(failure.role()).isEqualTo(ChatCompletionMessage.Role.USER);
            assertThat(String.valueOf(failure.content()))
                    .contains("ILLEGAL_ARGUMENT").contains("name").contains("toolCallId");
        }
    }

    private ToolExecutionResult execute(AssistantMessage.ToolCall call) {
        return execute(new AssistantMessage.ToolCall[] {call});
    }

    private ToolExecutionResult execute(AssistantMessage.ToolCall... calls) {
        ToolCallingChatOptions options = ToolCallingChatOptions.builder()
                .toolContext(Map.of("runId", RUN_ID))
                .build();
        Prompt prompt = new Prompt(ORIGINAL_INSTRUCTIONS, options);
        AssistantMessage assistant = AssistantMessage.builder().toolCalls(List.of(calls)).build();
        return this.manager.executeToolCalls(prompt, new ChatResponse(List.of(new Generation(assistant))));
    }

    private static void assertWholeBatchStructuredFailure(ToolExecutionResult result) {
        assertThat(result.returnDirect()).isFalse();
        assertThat(result.conversationHistory()).hasSize(ORIGINAL_INSTRUCTIONS.size() + 1);
        assertThat(result.conversationHistory().subList(0, ORIGINAL_INSTRUCTIONS.size()))
                .containsExactlyElementsOf(ORIGINAL_INSTRUCTIONS);
        assertThat(result.conversationHistory()).noneMatch(AssistantMessage.class::isInstance);
        assertThat(result.conversationHistory()).noneMatch(ToolResponseMessage.class::isInstance);
        Message failureMessage = result.conversationHistory().getLast();
        assertThat(failureMessage).isInstanceOf(UserMessage.class);
        ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(failureMessage.getText());
        assertThat(envelope).isNotNull();
        assertThat(envelope.ok()).isFalse();
        assertThat(envelope.outcome()).isEqualTo(ToolOutcome.FAILED.wire());
        assertThat(envelope.code()).isEqualTo(ToolOutcome.CODE_ILLEGAL_ARGUMENT);
        assertThat(envelope.retryable()).isFalse();
        assertThat(envelope.message()).contains("name").contains("toolCallId");
    }

    private void verifyNoExecutionSideEffects() {
        verifyNoInteractions(this.gate, this.toolRegistry, this.beacon, this.cancellations, this.codec,
                this.registry);
        verify(this.store, never()).putPending(anyString(), any(PendingToolCall.class));
        verify(this.store, never()).saveSuspended(anyString(), any(), any(), any(), any(), any(), any());
        verify(this.store, never()).tryClaimExecution(anyString(), anyString(), anyString());
        verify(this.store, never()).appendLedger(anyString(), any(PendingToolCall.class), anyString());
        verify(this.store, never()).save(any(RunSnapshot.class));
    }

    private static ChatCompletionChunk doneChunk() {
        ChatCompletionMessage delta = new ChatCompletionMessage("好",
                ChatCompletionMessage.Role.ASSISTANT, null, null, null, null, null, null, null);
        ChatCompletionChunk.ChunkChoice choice = new ChatCompletionChunk.ChunkChoice(
                ChatCompletionFinishReason.STOP, 0, delta, null);
        return new ChatCompletionChunk("cmpl-1", List.of(choice), 1750000000L, "deepseek-flash", null, null,
                "chat.completion.chunk", null);
    }
}
