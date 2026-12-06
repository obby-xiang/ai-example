package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.gate.CreateTaskReferenceResolver;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.slot.TaskSlotResolver;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.web.AiChatRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CreateEntryCorrectionTest {

    private static final String SESSION_ID = "s-create-entry-correction";

    private final InMemoryRunStore store = spy(new InMemoryRunStore() {
        @Override
        public java.util.Set<String> sessionRunIds(String sessionId) {
            return java.util.Set.of();
        }
    });

    private final AiProperties properties = new AiProperties();

    private final ChatModel chatModel = mock(ChatModel.class);

    private final ChatClient chatClient = mock(ChatClient.class);

    private final ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);

    private final ChatClient.StreamResponseSpec streamSpec = mock(ChatClient.StreamResponseSpec.class);

    private final AiProviderRegistry providerRegistry = mock(AiProviderRegistry.class);

    private final ChatMemory chatMemory = mock(ChatMemory.class);

    private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

    private final AiSessionService sessionService = mock(AiSessionService.class);

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private ScheduledExecutorService watchdogExecutor;

    private ResilientChatService service;

    @BeforeEach
    void setUp() {
        this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "create-entry-correction-watchdog");
            thread.setDaemon(true);
            return thread;
        });
        MessageJsonCodec codec = new MessageJsonCodec();
        this.service = new ResilientChatService(this.providerRegistry, this.chatMemory, codec, this.store,
                mock(RunRegistry.class), this.toolRegistry, mock(ContextBuilder.class), this.sessionService,
                this.properties, this.cancellations, mock(ToolActivityBeacon.class), this.watchdogExecutor);
        ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);
        when(transcript.append(anyString(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyLong(), any(), org.mockito.ArgumentMatchers.anyLong()))
                .thenReturn(true);
        when(transcript.readPage(anyString(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyLong(), any(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(new ConversationTranscriptStore.ReadPage(List.of(), 0L, 1L, null, false, false));
        ReflectionTestUtils.setField(this.service, "transcript", transcript);
        this.service.setTaskSlotResolver(new TaskSlotResolver());
        stubFluentChain();
        when(this.cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.cancellations.onCancel(anyString(), any())).thenReturn(() -> {
        });
        when(this.chatMemory.get(anyString())).thenReturn(List.of());
        when(this.sessionService.ensure(anyString())).thenReturn(true);
        when(this.providerRegistry.target(org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(Optional.of(new AiConfigService.ChatTarget(
                        new AiConfigService.ResolvedProvider(7L, "openai", "http://placeholder",
                                "/chat/completions", "test-model", "sk-test-0123456789", "fp", false),
                        "test-model", true)));
        when(this.providerRegistry.allowUserParams()).thenReturn(true);
        when(this.providerRegistry.supportsToolCalling(any(), any())).thenReturn(true);
        when(this.providerRegistry.current()).thenReturn(runtime());
        when(this.providerRegistry.tryCurrent()).thenReturn(Optional.of(runtime()));
        when(this.providerRegistry.forRequest(any(), any(), any())).thenReturn(runtime());
        ToolCallback createTask = mock(ToolCallback.class);
        ToolDefinition definition = mock(ToolDefinition.class);
        when(definition.name()).thenReturn(AiToolNames.CREATE_TASK);
        when(definition.description()).thenReturn("Create an import or export task after explicit user intent");
        when(definition.inputSchema()).thenReturn("{\"type\":\"object\",\"properties\":{\"type\":{\"type\":\"string\"}}}");
        when(createTask.getToolDefinition()).thenReturn(definition);
        when(this.toolRegistry.forContext(any(AiContext.class))).thenReturn(List.of(createTask));
        answers("首次原文", "第二次原文");
    }

    @AfterEach
    void tearDown() {
        this.watchdogExecutor.shutdownNow();
    }

    @Test
    void onlyUnresolvedReferencesNeedCreateEntryCorrection() {
        PendingToolCall unresolved = unresolved();

        assertThat(this.service.needsCreateEntryCorrection(true, tasks("EXPORT"), true,
                List.of(unresolved), List.of(), false)).isTrue();
        assertThat(this.service.needsCreateEntryCorrection(true, tasks("EXPORT"), true,
                List.of(), List.of(), false)).isFalse();
        assertThat(this.service.needsCreateEntryCorrection(true, tasks("EXPORT"), true,
                List.of(), List.of(Map.of("name", AiToolNames.LIST_TASKS, "executed", true)), false)).isFalse();
    }

    @Test
    void boundTaskOrAnyCreateTaskRecordSuppressesCorrection() {
        AiContext bound = AiContext.of("export", "EXPORT", "SELECT_DEFS", 42L, "ACTIVE", Map.of());
        assertThat(this.service.needsCreateEntryCorrection(true, bound, true, List.of(unresolved()),
                List.of(), false)).isFalse();

        PendingToolCall rejected = pending(PendingToolCall.REJECTED);
        assertThat(this.service.needsCreateEntryCorrection(true, tasks("EXPORT"), true, List.of(rejected),
                List.of(), false)).isFalse();
        PendingToolCall cancelled = pending(PendingToolCall.CANCELLED);
        assertThat(this.service.needsCreateEntryCorrection(true, tasks("IMPORT"), true, List.of(cancelled),
                List.of(), false)).isFalse();
        assertThat(this.service.needsCreateEntryCorrection(true, tasks("IMPORT"), true, List.of(),
                List.of(Map.of("name", AiToolNames.CREATE_TASK)), false)).isFalse();
    }

    @Test
    void resumedUndisclosedOrAlreadyCorrectedTurnSuppressesCorrection() {
        PendingToolCall unresolved = unresolved();
        assertThat(this.service.needsCreateEntryCorrection(false, tasks("EXPORT"), true,
                List.of(unresolved), List.of(), false)).isFalse();
        assertThat(this.service.needsCreateEntryCorrection(true, tasks("IMPORT"), false,
                List.of(unresolved), List.of(), false)).isFalse();
        assertThat(this.service.needsCreateEntryCorrection(true, tasks("EXPORT"), true,
                List.of(unresolved), List.of(), true)).isFalse();
    }

    @Test
    void completedWriteToolStillSuppressesCreateEntryCorrection() {
        PendingToolCall write = pending(PendingToolCall.EXECUTED);
        write.setToolCallId("call-write");
        write.setName(AiToolNames.SELECT_DEFINITIONS);
        write.setKind(PendingToolCall.KIND_BACKEND);
        write.setOutcome(ToolOutcome.OK.wire());
        write.setExecuted(true);
        write.setResultText("written");
        write.setRequestedAtMs(1L);
        write.setResolvedAtMs(2L);
        write.setExecutedAtMs(2L);
        com.example.configmgr.ai.tool.ToolMeta meta = new com.example.configmgr.ai.tool.ToolMeta();
        meta.setName(AiToolNames.SELECT_DEFINITIONS);
        meta.setRiskLevel(com.example.configmgr.ai.tool.ToolMeta.RiskLevel.WRITE);
        meta.setChannel(com.example.configmgr.ai.tool.ToolMeta.Channel.BACKEND);
        when(this.toolRegistry.getMeta(AiToolNames.SELECT_DEFINITIONS)).thenReturn(meta);

        assertThat(this.service.needsCreateEntryCorrection(true, tasks("EXPORT"), true,
                List.of(unresolved(), write), List.of(), false)).isFalse();
    }

    @Test
    void completedReadPendingsAndLedgersMustMatchUniquelyInBothDirections() {
        PendingToolCall first = completedRead("call-read-1", AiToolNames.LIST_TASKS, "first-result");
        PendingToolCall second = completedRead("call-read-2", AiToolNames.LIST_CONFIG_DEFS, "second-result");
        declareReadTool(AiToolNames.LIST_TASKS);
        declareReadTool(AiToolNames.LIST_CONFIG_DEFS);
        Map<String, Object> firstLedger = readLedger(first);
        Map<String, Object> secondLedger = readLedger(second);

        assertThat(this.service.needsCreateEntryCorrection(true, tasks("EXPORT"), true,
                List.of(unresolved(), first, second), List.of(firstLedger, secondLedger), false)).isTrue();
        assertThat(this.service.needsCreateEntryCorrection(true, tasks("EXPORT"), true,
                List.of(unresolved(), first), List.of(), false)).as("missing ledger").isFalse();
        assertThat(this.service.needsCreateEntryCorrection(true, tasks("EXPORT"), true,
                List.of(unresolved(), first), List.of(firstLedger, firstLedger), false)).as("duplicate ledger").isFalse();
        assertThat(this.service.needsCreateEntryCorrection(true, tasks("EXPORT"), true,
                List.of(unresolved(), first), List.of(firstLedger, secondLedger), false)).as("orphan ledger").isFalse();
        Map<String, Object> mismatched = new LinkedHashMap<>(firstLedger);
        mismatched.put("resultText", "different-result");
        assertThat(this.service.needsCreateEntryCorrection(true, tasks("EXPORT"), true,
                List.of(unresolved(), first), List.of(mismatched), false)).as("result mismatch").isFalse();
    }

    @Test
    void plainAnswerFinishesWithoutCreateActionCorrection() {
        chat("run-create-plain-twice", "Create an export task");

        verify(this.chatClient).prompt();
        verify(this.chatModel, never()).stream(any(Prompt.class));
        RunSnapshot snapshot = this.store.get("run-create-plain-twice");
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.DONE);
        assertThat(snapshot.getFinalText()).isEqualTo("首次原文");
        assertThat(AiContext.fromMap(snapshot.getContext()).getExtra())
                .doesNotContainKeys("createEntryCorrectionUsed", "createTaskCorrectionUsed");
        verify(this.emitter, times(1)).delta("首次原文");
        verify(this.emitter, never()).delta("第二次原文");
        assertThat(this.store.pendingsLenient("run-create-plain-twice")).isEmpty();
    }

    @Test
    void pureQuestionHasNoCreationCardOrSecondModelRequest() {
        chat("run-create-question", "How do I create a task?");

        verify(this.chatModel, never()).stream(any(Prompt.class));
        RunSnapshot snapshot = this.store.get("run-create-question");
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.DONE);
        assertThat(snapshot.getFinalText()).isEqualTo("首次原文");
        assertThat(AiContext.fromMap(snapshot.getContext()).getExtra())
                .doesNotContainKey("createEntryCorrectionUsed");
        assertThat(this.store.pendingsLenient("run-create-question")).isEmpty();
        verify(this.emitter, times(1)).delta("首次原文");
        verify(this.emitter, never()).delta("第二次原文");
    }

    @Test
    void lengthWithoutReadHistoryFailsWithoutCreateCorrection() {
        when(this.streamSpec.chatResponse()).thenAnswer(invocation -> Flux.just(response("截断", "length")));

        chat("run-create-length", "Create an import task");

        verify(this.chatModel, never()).stream(any(Prompt.class));
        assertThat(this.store.get("run-create-length").getStatus()).isEqualTo(RunSnapshot.FAILED);
        assertThat(this.store.get("run-create-length").getFinalText()).isEqualTo("截断");
        assertThat(AiContext.fromMap(this.store.get("run-create-length").getContext()).getExtra())
                .doesNotContainKey(ResilientChatService.CREATE_ENTRY_CORRECTION_MARKER);
        assertThat(this.store.pendingsLenient("run-create-length")).isEmpty();
    }

    @Test
    void cancelledFirstTurnDoesNotRequestCreateCorrection() {
        when(this.cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.CANCELLED);

        chat("run-create-cancelled", "Create an export task");

        verify(this.chatClient, never()).prompt();
        verify(this.chatModel, never()).stream(any(Prompt.class));
        assertThat(this.store.pendingsLenient("run-create-cancelled")).isEmpty();
    }

    @Test
    void rejectedRecordWithPendingReadFailureDoesNotCorrect() {
        String runId = "run-create-pending-fault";
        this.store.putPending(runId, pending(PendingToolCall.REJECTED));
        doReturn(List.of()).when(this.store).pendingsLenient(runId);
        doThrow(new IllegalStateException("strict pending read failed")).when(this.store).pendings(runId);

        chat(runId, "Create an export task");

        verify(this.chatModel, never()).stream(any(Prompt.class));
        assertThat(this.store.pendingsLenient(runId)).hasSize(0);
        assertThat(this.store.get(runId).getStatus()).isEqualTo(RunSnapshot.DONE);
    }

    @Test
    void cancelledRecordWithPendingReadFailureDoesNotCorrect() {
        String runId = "run-create-cancelled-pending-fault";
        this.store.putPending(runId, pending(PendingToolCall.CANCELLED));
        doReturn(List.of()).when(this.store).pendingsLenient(runId);
        doThrow(new IllegalStateException("strict pending read failed")).when(this.store).pendings(runId);

        chat(runId, "Create an import task");

        verify(this.chatModel, never()).stream(any(Prompt.class));
        assertThat(this.store.get(runId).getStatus()).isEqualTo(RunSnapshot.DONE);
    }

    @Test
    void ledgerReadFailureDoesNotCorrect() {
        String runId = "run-create-ledger-fault";
        doThrow(new IllegalStateException("strict ledger read failed")).when(this.store).ledger(runId);

        chat(runId, "Create an export task");

        verify(this.chatModel, never()).stream(any(Prompt.class));
        assertThat(this.store.get(runId).getStatus()).isEqualTo(RunSnapshot.DONE);
        assertThat(this.store.pendingsLenient(runId)).isEmpty();
    }

    @Test
    void markerReadFailureDoesNotCorrect() {
        String runId = "run-create-marker-fault";
        Map<String, Object> extra = new java.util.LinkedHashMap<>() {
            @Override
            public java.util.Set<Map.Entry<String, Object>> entrySet() {
                throw new IllegalStateException("marker read failed");
            }
        };
        extra.put("createEntryCorrectionUsed", false);
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(runId);
        snapshot.setSessionId(SESSION_ID);
        snapshot.setContext(Map.of("page", "tasks", "taskType", "EXPORT", "extra", extra));
        doReturn(snapshot).when(this.store).get(runId);

        Boolean due;
        try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
                com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
            due = ReflectionTestUtils.invokeMethod(this.service, "createEntryReferenceCorrectionDue", runId,
                    tasks("EXPORT"), true);
        }

        assertThat(due).isFalse();
        verify(this.chatModel, never()).stream(any(Prompt.class));
    }

    @Test
    void contextAndMarkerReadFailureDoesNotCorrect() {
        String runId = "run-create-context-fault";
        RunSnapshot broken = mock(RunSnapshot.class);
        when(broken.getContext()).thenThrow(new IllegalStateException("context read failed"));
        doReturn(broken).when(this.store).get(runId);

        Boolean due;
        try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
                com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
            due = ReflectionTestUtils.invokeMethod(this.service, "createEntryReferenceCorrectionDue", runId,
                    tasks("EXPORT"), true);
        }

        assertThat(due).isFalse();
        verify(this.chatModel, never()).stream(any(Prompt.class));
    }

    @Test
    void cancelAfterFirstStopBeforeMarkerPreventsSecondUpstream() {
        AtomicBoolean cancelled = new AtomicBoolean();
        when(this.cancellations.cancelState(anyString())).thenAnswer(invocation -> cancelled.get()
                ? CancellationRegistry.CancelState.CANCELLED : CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.streamSpec.chatResponse()).thenAnswer(invocation -> Flux.just(response("首次原文", "stop"))
                .doOnComplete(() -> cancelled.set(true)));

        chat("run-create-cancel-before-marker", "Create an export task");

        verify(this.chatModel, never()).stream(any(Prompt.class));
        assertThat(this.store.get("run-create-cancel-before-marker").getStatus()).isEqualTo(RunSnapshot.CANCELLED);
        assertThat(AiContext.fromMap(this.store.get("run-create-cancel-before-marker").getContext()).getExtra())
                .doesNotContainKey("createEntryCorrectionUsed");
        assertThat(this.store.pendingsLenient("run-create-cancel-before-marker")).isEmpty();
    }

    private void answers(String first, String second) {
        when(this.streamSpec.chatResponse()).thenAnswer(invocation -> Flux.just(response(first, "stop")));
        when(this.chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> Flux.just(response(second, "stop")));
    }

    private void chat(String runId, String message) {
        AiChatRequest request = new AiChatRequest(SESSION_ID, message,
                new AiChatRequest.Context("tasks", null, null, null, Map.of()), null, null);
        try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
                com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
            this.service.chat(runId, request, this.emitter);
        }
    }

    private void stubFluentChain() {
        when(this.chatClient.prompt()).thenReturn(this.requestSpec);
        when(this.requestSpec.system(any(String.class))).thenReturn(this.requestSpec);
        when(this.requestSpec.user(any(String.class))).thenReturn(this.requestSpec);
        when(this.requestSpec.advisors(any(java.util.function.Consumer.class))).thenReturn(this.requestSpec);
        when(this.requestSpec.toolContext(any(Map.class))).thenReturn(this.requestSpec);
        when(this.requestSpec.toolCallbacks(any(List.class))).thenReturn(this.requestSpec);
        when(this.requestSpec.stream()).thenReturn(this.streamSpec);
    }

    private ProviderRuntime runtime() {
        return new ProviderRuntime(7L, "openai", "test-model", "http://placeholder", "/chat/completions",
                "7|fp|u|p", org.springframework.ai.openai.OpenAiChatOptions.builder().model("test-model").build(),
                null, this.chatModel, this.chatClient);
    }

    private static ChatResponse response(String text, String finishReason) {
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content(text).build(),
                org.springframework.ai.chat.metadata.ChatGenerationMetadata.builder().finishReason(finishReason)
                        .build())));
    }

    private void declareReadTool(String name) {
        com.example.configmgr.ai.tool.ToolMeta meta = new com.example.configmgr.ai.tool.ToolMeta();
        meta.setName(name);
        meta.setRiskLevel(com.example.configmgr.ai.tool.ToolMeta.RiskLevel.READ);
        meta.setChannel(com.example.configmgr.ai.tool.ToolMeta.Channel.BACKEND);
        when(this.toolRegistry.getMeta(name)).thenReturn(meta);
    }

    private static PendingToolCall completedRead(String id, String name, String result) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(id);
        pending.setName(name);
        pending.setKind(PendingToolCall.KIND_BACKEND);
        pending.setStatus(PendingToolCall.EXECUTED);
        pending.setOutcome(ToolOutcome.OK.wire());
        pending.setExecuted(true);
        pending.setResultText(result);
        pending.setRequestedAtMs(1L);
        pending.setResolvedAtMs(2L);
        pending.setExecutedAtMs(2L);
        return pending;
    }

    private static Map<String, Object> readLedger(PendingToolCall pending) {
        return Map.of("toolCallId", pending.getToolCallId(), "name", pending.getName(),
                "outcome", ToolOutcome.OK.wire(), "resultText", pending.getResultText());
    }

    private static AiContext tasks(String type) {
        return AiContext.of("tasks", type, null, null, null, Map.of());
    }

    private static PendingToolCall pending(String status) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-create");
        pending.setName(AiToolNames.CREATE_TASK);
        pending.setStatus(status);
        pending.setArguments("{\"type\":\"EXPORT\",\"conditions\":{}}");
        pending.setOutcome(ToolOutcome.REJECTED.wire());
        return pending;
    }

    private static PendingToolCall unresolved() {
        PendingToolCall pending = pending(PendingToolCall.PRECHECK_FAILED);
        pending.setCode(CreateTaskReferenceResolver.UNRESOLVED_CODE);
        pending.setOutcome(ToolOutcome.FAILED.wire());
        return pending;
    }
}
