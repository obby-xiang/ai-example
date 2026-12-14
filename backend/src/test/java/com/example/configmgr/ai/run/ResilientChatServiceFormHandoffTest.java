package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.form.DefinitionSelectionForm;
import com.example.configmgr.ai.form.GenerativeFormRules;
import com.example.configmgr.ai.gate.RunContextRefresher;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.projection.ModelProjection;
import com.example.configmgr.ai.projection.ProjectionBuilder;
import com.example.configmgr.ai.projection.ProjectionMessage;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.slot.TaskSlotResolver;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.ReflectionUtils;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <b>生产交棒面（RED 规格）</b>：{@link ResilientChatService#driveResumed} 必须在模型调用前按当前
 * settled pendings 完成表单交棒：
 *
 * <ol>
 * <li>逐条 settled pending 调 {@link RunContextRefresher#next}；</li>
 * <li>调 {@link RunContextRefresher#syncTask} 同步任务权威值；</li>
 * <li>调 {@link TaskSlotResolver#enrich} 补齐槽位；</li>
 * <li>按序调用 {@link DefinitionSelectionForm#parkSelectDefinitionsIfDue} 与
 *     {@link DefinitionSelectionForm#parkIfDue}；任一返回 {@code true} ⇒ 抛真实
 *     {@link RunParkedException}，且不得调用模型。</li>
 * </ol>
 *
 * <p>当前生产尚无 {@code contextRefresher}/{@code definitionSelectionForm} 协作者，也没有这段交棒；
 * 本类按目标契约断言，预期 RED。生产接线后测试应转 GREEN。
 */
class ResilientChatServiceFormHandoffTest {

    private static final String SESSION_ID = "s-form-handoff";

    private static final String RUN_ID = TestRunIds.of(SESSION_ID, "form-handoff");

    private static final String NAV_CALL = "call-navigate";

    private static final String FORM_CALL = DefinitionSelectionForm.toolCallId(RUN_ID, 42L);

    private final InMemoryRunStore store = new InMemoryRunStore();

    private final MessageJsonCodec codec = new MessageJsonCodec();

    private final AiProperties properties = new AiProperties();

    private final AiProviderRegistry providerRegistry = mock(AiProviderRegistry.class);

    private final ChatModel chatModel = mock(ChatModel.class);

    private final ProviderRuntime runtime = new ProviderRuntime(null, "prov", "test-model",
            "http://localhost", "/chat/completions", "test-key", null, null, this.chatModel,
            mock(org.springframework.ai.chat.client.ChatClient.class));

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

    private final RunContextRefresher contextRefresher = mock(RunContextRefresher.class);

    private final TaskSlotResolver taskSlotResolver = mock(TaskSlotResolver.class);

    private final DefinitionSelectionForm definitionSelectionForm = mock(DefinitionSelectionForm.class);

    private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

    private final ContextBuilder contextBuilder = mock(ContextBuilder.class);

    private final ConversationFactStore factStore = mock(ConversationFactStore.class);

    private final ProjectionBuilder projectionBuilder = mock(ProjectionBuilder.class);

    private ScheduledExecutorService watchdogExecutor;

    private ResilientChatService service;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.properties.getPark().setEnabled(true);
        this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "form-handoff-watchdog");
            thread.setDaemon(true);
            return thread;
        });
        this.service = TestChatServices.create(this.providerRegistry, mock(ChatMemory.class), this.codec,
                this.store, mock(RunRegistry.class), this.toolRegistry, this.contextBuilder,
                mock(AiSessionService.class), this.properties, this.cancellations, this.beacon,
                this.watchdogExecutor);
        this.service.setTaskSlotResolver(this.taskSlotResolver);
        requireField(this.service, "contextRefresher", this.contextRefresher);
        requireField(this.service, "definitionSelectionForm", this.definitionSelectionForm);
        ReflectionTestUtils.setField(this.service, "conversationFactStore", this.factStore);
        ReflectionTestUtils.setField(this.service, "projectionBuilder", this.projectionBuilder);

        when(this.providerRegistry.current()).thenReturn(this.runtime);
        when(this.providerRegistry.tryCurrent()).thenReturn(Optional.of(this.runtime));
        when(this.providerRegistry.target(isNull(), eq(this.runtime.modelId())))
                .thenReturn(Optional.of(new AiConfigService.ChatTarget(
                        new AiConfigService.ResolvedProvider(null, this.runtime.providerCode(),
                                this.runtime.baseUrl(), this.runtime.completionsPath(), this.runtime.modelId(),
                                "", "fp", false),
                        this.runtime.modelId(), false)));
        when(this.providerRegistry.forFrozenRequest(any(), eq(this.runtime.modelId()), any(), any(),
                anyBoolean(), any(), any())).thenReturn(this.runtime);
        when(this.cancellations.cancelState(anyString()))
                .thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.cancellations.onCancel(anyString(), any())).thenAnswer(invocation -> (AutoCloseable) () -> {
        });
        when(this.chatModel.stream(any(Prompt.class)))
                .thenThrow(new AssertionError("model must not be called before the form handoff"));
        when(this.toolRegistry.forContext(any(AiContext.class))).thenReturn(List.of());
        when(this.contextBuilder.buildContextMessage(any(AiContext.class))).thenReturn("");
        when(this.factStore.listPending(anyString())).thenReturn(List.of());
        when(this.factStore.loadTail(anyString(), anyInt(), anySet()))
                .thenReturn(ConversationSnapshot.empty(SESSION_ID));
        when(this.projectionBuilder.build(any())).thenReturn(new ModelProjection("system",
                List.of(new ProjectionMessage("user", "history")), List.of()));

        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
        snapshot.setModelId(this.runtime.modelId());
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        long now = System.currentTimeMillis();
        snapshot.setCreatedAtMs(now);
        snapshot.setTurnStartedAtMs(now - 1L);
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        snapshot.setContext(AiContext.of("export", "EXPORT", "SELECT_DEFS", 42L, "ACTIVE",
                java.util.Map.of("pageId", "export", "selectionSynced", true)).toMap());
        snapshot.freezeRequestExtraBody(java.util.Map.of());
        snapshot.freezeReasoningPolicies(null, false);
        this.store.save(snapshot);
    }

    @AfterEach
    void tearDown() {
        this.watchdogExecutor.shutdownNow();
        this.identity.close();
    }

    @Test
    void definitionFormParkedBeforeModelCallThrowsRunParkedException() {
        PendingToolCall navigate = settledNavigate();
        this.store.putPending(RUN_ID, navigate);
        AiContext refreshed = AiContext.of("export", "EXPORT", "SELECT_DEFS", 42L, "ACTIVE",
                java.util.Map.of("pageId", "export", "selectionSynced", true));
        AiContext synced = refreshed;
        AiContext enriched = refreshed;
        when(this.contextRefresher.next(eq(RUN_ID), any(AiContext.class), any(PendingToolCall.class)))
                .thenReturn(Optional.of(refreshed));
        when(this.contextRefresher.syncTask(any(AiContext.class))).thenReturn(Optional.of(synced));
        when(this.taskSlotResolver.enrich(any(AiContext.class), anyString(), anyList())).thenReturn(enriched);
        when(this.definitionSelectionForm.parkSelectDefinitionsIfDue(eq(RUN_ID), any(AiContext.class),
                anyList(), anyList())).thenReturn(false);
        when(this.definitionSelectionForm.parkIfDue(eq(RUN_ID), any(AiContext.class), anyList(), anyList()))
                .thenReturn(true);

        assertThatThrownBy(() -> this.service.driveResumed(RUN_ID, SESSION_ID, refreshed,
                List.of(new UserMessage("导出 CURRENCY")), mock(SseChatEmitter.class)))
                .as("表单已挂起必须走 RunParkedException")
                .isInstanceOf(RunParkedException.class);

        InOrder order = inOrder(this.contextRefresher, this.taskSlotResolver, this.definitionSelectionForm);
        ArgumentCaptor<PendingToolCall> settled = ArgumentCaptor.forClass(PendingToolCall.class);
        order.verify(this.contextRefresher).next(eq(RUN_ID), any(AiContext.class), settled.capture());
        order.verify(this.contextRefresher).syncTask(any(AiContext.class));
        order.verify(this.taskSlotResolver).enrich(any(AiContext.class), anyString(), anyList());
        order.verify(this.definitionSelectionForm).parkSelectDefinitionsIfDue(eq(RUN_ID), any(AiContext.class),
                anyList(), anyList());
        ArgumentCaptor<List<PendingToolCall>> batch = ArgumentCaptor.forClass(List.class);
        order.verify(this.definitionSelectionForm).parkIfDue(eq(RUN_ID), eq(enriched), batch.capture(), anyList());
        assertThat(settled.getValue().getToolCallId()).isEqualTo(NAV_CALL);
        assertThat(batch.getValue()).extracting(PendingToolCall::getToolCallId).contains(NAV_CALL);
        verify(this.chatModel, never()).stream(any(Prompt.class));
    }

    @Test
    void exportFilterParkedBeforeModelCallThrowsRunParkedException() {
        PendingToolCall submission = settledDefinitionSubmission();
        this.store.putPending(RUN_ID, submission);
        AiContext refreshed = AiContext.of("export", "EXPORT", "SELECT_DEFS", 42L, "ACTIVE",
                java.util.Map.of("pageId", "export", "selectionSynced", true));
        when(this.contextRefresher.next(eq(RUN_ID), any(AiContext.class), any(PendingToolCall.class)))
                .thenReturn(Optional.of(refreshed));
        when(this.contextRefresher.syncTask(any(AiContext.class))).thenReturn(Optional.of(refreshed));
        when(this.taskSlotResolver.enrich(any(AiContext.class), anyString(), anyList())).thenReturn(refreshed);
        when(this.definitionSelectionForm.parkSelectDefinitionsIfDue(eq(RUN_ID), any(AiContext.class),
                anyList(), anyList())).thenReturn(true);

        assertThatThrownBy(() -> this.service.driveResumed(RUN_ID, SESSION_ID, refreshed,
                List.of(new UserMessage("导出 CURRENCY")), mock(SseChatEmitter.class)))
                .as("筛选/导出挂起也必须走 RunParkedException")
                .isInstanceOf(RunParkedException.class);

        ArgumentCaptor<List<PendingToolCall>> batch = ArgumentCaptor.forClass(List.class);
        verify(this.definitionSelectionForm).parkSelectDefinitionsIfDue(eq(RUN_ID), eq(refreshed),
                batch.capture(), anyList());
        assertThat(batch.getValue()).extracting(PendingToolCall::getToolCallId).contains(FORM_CALL);
        verify(this.definitionSelectionForm, never()).parkIfDue(anyString(), any(), anyList(), anyList());
        verify(this.chatModel, never()).stream(any(Prompt.class));
    }

    private static PendingToolCall settledNavigate() {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(NAV_CALL);
        pending.setName(RunContextRefresher.TOOL_NAVIGATE);
        pending.setType("function");
        pending.setArguments("{\"page\":\"export\",\"taskId\":42}");
        pending.setKind(PendingToolCall.KIND_FRONTEND);
        pending.setStatus(PendingToolCall.FRONTEND_RESULT);
        pending.setOutcome(ToolOutcome.OK.wire());
        pending.setResultText("前端已执行：navigate_to");
        pending.setReq(Boolean.TRUE);
        return pending;
    }

    private static PendingToolCall settledDefinitionSubmission() {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(FORM_CALL);
        pending.setName(GenerativeFormRules.TOOL_NAME);
        pending.setType("function");
        pending.setArguments("{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"fields\":[{\"key\":\"defCodes\","
                + "\"label\":\"配置项\",\"type\":\"multi_select\",\"required\":true,"
                + "\"options\":[{\"value\":\"CURRENCY\",\"label\":\"币种\"}]}]}}");
        pending.setKind(PendingToolCall.KIND_FRONTEND);
        pending.setStatus(PendingToolCall.FRONTEND_RESULT);
        pending.setOutcome(ToolOutcome.OK.wire());
        pending.setResultText("{\"defCodes\":[\"CURRENCY\"]}");
        pending.setReq(Boolean.TRUE);
        return pending;
    }

    /**
     * 生产必须暴露该协作者字段；缺失即契约不成立（当前预期 RED）。
     */
    private static void requireField(Object target, String fieldName, Object collaborator) {
        if (ReflectionUtils.findField(target.getClass(), fieldName) == null) {
            throw new AssertionError("ResilientChatService must expose field '" + fieldName
                    + "' so driveResumed can run the form handoff before the model call");
        }
        ReflectionTestUtils.setField(target, fieldName, collaborator);
    }
}