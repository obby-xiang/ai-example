package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.TestRunRegistryFactory;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.PlainTextToolResultConverter;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.job.entity.Job;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SpToolCallingManagerJobStatusTest {

    private static final String RUN_ID = "run-manager-job-status";

    private static final String SESSION_ID = "session-manager-job-status";

    private static final String CALL_ID = "call-manager-job-status";

    private static final String CONFLICT_TEXT = "作业 #41 [EXPORT] 状态:RUNNING 进度:1/4 错误:0";

    private final InMemoryRunStore store = new InMemoryRunStore();

    private final AiProperties properties = new AiProperties();

    private final RunRegistry registry = TestRunRegistryFactory.create(this.store, this.properties);

    private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private final CheckJobStatusTool tool = new CheckJobStatusTool();

    private final MessageJsonCodec codec = new MessageJsonCodec();

    private SpToolCallingManager manager;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        when(this.cancellations.cancelState(RUN_ID))
                .thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.toolRegistry.isContextMatched(anyString(), any(AiContext.class))).thenReturn(true);
        when(this.toolRegistry.channelOf(anyString())).thenReturn(ToolMeta.Channel.BACKEND);
        when(this.toolRegistry.riskOf(anyString())).thenReturn(ToolMeta.RiskLevel.READ);
        when(this.toolRegistry.categoryOf(anyString())).thenReturn(ToolMeta.Category.J);
        this.manager = SpToolCallingManagerTestFactory.create(this.store, this.registry, mock(ConfirmGate.class),
                this.toolRegistry, this.codec, mock(ToolActivityBeacon.class), this.cancellations,
                new ToolResultLimiter(this.properties), List.of());
        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setModelId("test-model");
        snapshot.setContext(AiContext.empty().toMap());
        this.store.save(snapshot);
    }

    @AfterEach
    void tearDown() {
        if (this.identity != null) {
            this.identity.close();
        }
    }

    @Test
    void liveExecutionCarriesStructuredJobStatusThroughPendingLedgerModelAndSse() {
        ToolExecutionResult result = execute();

        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.asMap()).containsEntry("outcome", "ok").containsEntry("jobStatus", "FAILED");
        assertThat(this.store.ledger(RUN_ID)).singleElement().satisfies(record ->
                assertThat(record).containsEntry("jobStatus", "FAILED"));
        ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(toolResponse(result).responseData());
        assertThat(envelope.message()).isEqualTo(CONFLICT_TEXT);
        assertThat(envelope.target()).containsEntry("jobId", "41").containsEntry("jobStatus", "FAILED");
        Map<String, Object> frame = lastToolResultFrame();
        assertThat(targetOf(frame)).containsEntry("jobId", "41").containsEntry("jobStatus", "FAILED");
        assertThat(frame).containsEntry("result", CONFLICT_TEXT);
        assertThat(this.tool.invocations).hasValue(1);
    }

    @Test
    void ledgerReplayRestoresStructuredJobStatusWithoutReExecutingTool() {
        execute();
        assertThat(this.tool.invocations).hasValue(1);

        ToolExecutionResult replayed = this.manager.executeToolCalls(prompt(), response());

        assertThat(this.tool.invocations).as("台账重放不得重新执行工具").hasValue(1);
        assertThat(this.store.pending(RUN_ID, CALL_ID).asMap()).containsEntry("jobStatus", "FAILED");
        ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(toolResponse(replayed).responseData());
        assertThat(envelope.message()).isEqualTo(CONFLICT_TEXT);
        assertThat(envelope.target()).containsEntry("jobId", "41").containsEntry("jobStatus", "FAILED");
        assertThat(targetOf(lastToolResultFrame())).containsEntry("jobStatus", "FAILED");
    }

    @Test
    void failedExecutionDoesNotExposeStructuredJobStatus() {
        this.tool.failure = new IllegalStateException("injected tool failure");

        ToolExecutionResult result = execute();

        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.asMap()).containsEntry("outcome", "failed");
        assertThat(pending.asMap().get("jobStatus")).isNull();
        assertThat(this.store.ledger(RUN_ID)).singleElement().satisfies(record ->
                assertThat(record).doesNotContainKey("jobStatus"));
        ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(toolResponse(result).responseData());
        assertThat(envelope.target()).containsEntry("jobId", "41").doesNotContainKey("jobStatus");
        assertThat(targetOf(lastToolResultFrame())).containsEntry("jobId", "41").doesNotContainKey("jobStatus");
    }

    @Test
    void unknownReconciliationAdoptsLedgerJobStatusIntoPending() {
        RunStore mockStore = mock(RunStore.class);
        String unknownCallId = "call-unknown-check-job";
        when(mockStore.idemFor(RUN_ID, unknownCallId)).thenReturn(Map.of(
                "outcome", "ok",
                "resultText", CONFLICT_TEXT,
                "executedBy", "instance-other",
                PendingToolCall.JOB_STATUS, "FAILED"));
        SpToolCallingManager reconciliationManager = SpToolCallingManagerTestFactory.create(mockStore,
                mock(RunRegistry.class), mock(ConfirmGate.class), mock(ToolRegistry.class), mock(MessageJsonCodec.class),
                mock(ToolActivityBeacon.class), mock(CancellationRegistry.class),
                new ToolResultLimiter(this.properties), List.of(), null, null, null,
                new ToolUnknownReconciler(mockStore, mock(ToolResourceLocks.class)));
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(unknownCallId);
        pending.setName("check_job_status");
        pending.setKind(PendingToolCall.KIND_BACKEND);
        pending.setArguments("{\"jobId\":41}");
        pending.setStatus(PendingToolCall.EXECUTED);
        pending.setExecuted(true);
        pending.setOutcome("unknown");

        String text = reconciliationManager.resolvePending(RUN_ID, new Prompt(List.of()), pending);

        assertThat(text).isEqualTo(CONFLICT_TEXT);
        assertThat(pending.asMap()).containsEntry("outcome", "ok").containsEntry("jobStatus", "FAILED");
        verify(mockStore).putPending(RUN_ID, pending);
    }

    private ToolExecutionResult execute() {
        SseChatEmitter out = this.registry.of(RUN_ID);
        out.start(SESSION_ID);
        return this.manager.executeToolCalls(prompt(), response());
    }

    private Prompt prompt() {
        List<ToolCallback> callbacks = List.of(MethodToolCallbackProvider.builder()
                .toolObjects(this.tool)
                .build()
                .getToolCallbacks());
        ToolCallingChatOptions options = ToolCallingChatOptions.builder()
                .toolCallbacks(callbacks)
                .toolContext(Map.of("runId", RUN_ID, "sessionId", SESSION_ID))
                .build();
        return new Prompt(List.of(new UserMessage("查询作业进度")), options);
    }

    private static ChatResponse response() {
        AssistantMessage assistant = AssistantMessage.builder()
                .toolCalls(List.of(new AssistantMessage.ToolCall(CALL_ID, "function", "check_job_status",
                        "{\"jobId\":41}")))
                .build();
        return new ChatResponse(List.of(new Generation(assistant)));
    }

    private static ToolResponseMessage.ToolResponse toolResponse(ToolExecutionResult result) {
        return result.conversationHistory().stream()
                .filter(ToolResponseMessage.class::isInstance)
                .map(ToolResponseMessage.class::cast)
                .flatMap(message -> message.getResponses().stream())
                .filter(response -> CALL_ID.equals(response.id()))
                .findFirst()
                .orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> targetOf(Map<String, Object> frame) {
        Object target = frame.get("target");
        return target instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private Map<String, Object> lastToolResultFrame() {
        List<Map<String, Object>> frames = FrameWire.normalize(this.store.events(RUN_ID)).stream()
                .filter(frame -> "tool_result".equals(String.valueOf(frame.get("type"))))
                .toList();
        assertThat(frames).isNotEmpty();
        return frames.getLast();
    }

    static class CheckJobStatusTool {

        final AtomicInteger invocations = new AtomicInteger();

        volatile RuntimeException failure;

        @Tool(name = "check_job_status", description = "受控替身：返回与结构化状态冲突的展示文本",
                resultConverter = PlainTextToolResultConverter.class)
        @SuppressWarnings("unchecked")
        public String checkJobStatus(
                @ToolParam(description = "作业 ID") Long jobId,
                ToolContext toolContext) {
            this.invocations.incrementAndGet();
            if (toolContext != null && toolContext.getContext().get("jobStatus") instanceof AtomicReference<?> raw) {
                ((AtomicReference<Job.JobStatus>) raw).set(Job.JobStatus.FAILED);
            }
            if (this.failure != null) {
                throw this.failure;
            }
            return CONFLICT_TEXT;
        }
    }
}
