package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.gate.RunContextRefresher;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.slot.TaskSlotResolver;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.ai.web.AiChatRequest;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.export.filter.ExportFilterConditionValidator;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.chat.model.Generation;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Z4：chat 与续跑同操作只读取一次 Task；完整 SYSTEM 重建、fallback 提示词与槽位结果不变，
 * 语言与持久化 extra 不变；无需读取、读取成功、任务不存在与读取异常语义彼此不混淆。
 */
class TaskQueryReuseTest {

    private static final String RUN_ID = "run-task-query-reuse";

    private static final String SESSION_ID = "s-task-query-reuse";

    private static final long TASK_ID = 42L;

    private static final TenantUser IDENTITY = new TenantUser(1L, 101L);

    private static final String SEED_SYSTEM = "PERSONA 行\n<capability_rules>旧规则</capability_rules>\n\n"
            + "## 当前工作区状态\n<workspace_state>\n页面：任务中心\n</workspace_state>\n";

    private final AiProperties properties = new AiProperties();

    private final MessageJsonCodec codec = new MessageJsonCodec();

    private final ToolResultLimiter limiter = new ToolResultLimiter(this.properties);

    private final List<ScheduledExecutorService> executors = new ArrayList<>();

    private RequestContextUtils.SafeCloseable identity;

    @AfterEach
    void tearDown() {
        if (this.identity != null) {
            this.identity.close();
        }
        for (ScheduledExecutorService executor : this.executors) {
            executor.shutdownNow();
        }
    }

    @Test
    void chatReadsTaskOnceAndKeepsPromptSlotsLanguageAndExtraUnchanged() {
        TaskService taskService = mock(TaskService.class);
        Task task = task(TASK_ID, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE, "CURRENCY");
        task.setSettingsJson("{\"selectionInitialized\":true}");
        when(taskService.findById(TASK_ID)).thenReturn(task);
        InMemoryRunStore store = spy(new InMemoryRunStore());
        ChatHarness chat = new ChatHarness(taskService, store);
        this.identity = RequestContextUtils.useContext(IDENTITY, RequestContext.EN);
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("pageId", "export");
        extra.put("selectedDefs", List.of("CURRENCY"));
        extra.put("selectionSynced", true);

        chat.run(RUN_ID, new AiChatRequest.Context("export", "EXPORT", "SELECT_DEFS", TASK_ID,
                "ACTIVE", extra));

        verify(taskService, times(1)).findById(TASK_ID);
        verify(taskService, never()).findByIdRaw(any());
        String systemText = chat.systemText(RUN_ID);
        assertThat(systemText).contains("任务: #42 [EXPORT]").contains("当前步骤: SELECT_DEFS")
                .contains("已确定配置项: CURRENCY").contains("当前 UI locale：EN");
        AiContext persisted = chat.context(RUN_ID);
        assertThat(persisted.getExtra()).containsOnlyKeys("pageId", "selectedDefs", "selectionSynced",
                TaskSlots.EXTRA_KEY);
        assertThat(TaskSlots.fromExtra(persisted.getExtra()).defCodes()).containsExactly("CURRENCY");
        assertThat(TaskSlots.fromExtra(persisted.getExtra()).selectionInitialized()).isTrue();
    }

    @Test
    void chatWithoutTaskIdDoesNotReadTask() {
        TaskService taskService = mock(TaskService.class);
        ChatHarness chat = new ChatHarness(taskService, spy(new InMemoryRunStore()));
        this.identity = RequestContextUtils.useContext(IDENTITY, RequestContext.ZH);

        chat.run(RUN_ID, new AiChatRequest.Context("tasks", null, null, null, null, Map.of()));

        verify(taskService, never()).findById(any());
        verify(taskService, never()).findByIdRaw(any());
        String systemText = chat.systemText(RUN_ID);
        assertThat(systemText).doesNotContain("任务: #").contains("当前 UI locale：ZH");
    }

    @Test
    void chatMissingTaskKeepsOriginalNotFoundSemanticsWithOneRead() {
        TaskService taskService = mock(TaskService.class);
        when(taskService.findById(TASK_ID)).thenThrow(ResourceNotFoundException.of("Task", TASK_ID));
        ChatHarness chat = new ChatHarness(taskService, spy(new InMemoryRunStore()));
        this.identity = RequestContextUtils.useContext(IDENTITY, RequestContext.ZH);
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(TaskSlotResolver.CREATE_TASK_DEF_CODES_KEY, List.of("CURRENCY"));
        extra.put(TaskSlotResolver.CREATE_TASK_TASK_ID_KEY, TASK_ID);

        chat.run(RUN_ID, new AiChatRequest.Context("export", "EXPORT", "SELECT_DEFS", TASK_ID,
                "ACTIVE", extra));

        verify(taskService, times(1)).findById(TASK_ID);
        verify(taskService, never()).findByIdRaw(any());
        String systemText = chat.systemText(RUN_ID);
        assertThat(systemText).contains("任务: #42（加载失败；任务状态、步骤与选择未知）")
                .contains("已确定配置项: CURRENCY");
        AiContext persisted = chat.context(RUN_ID);
        assertThat(TaskSlots.fromExtra(persisted.getExtra()).defCodes()).containsExactly("CURRENCY");
        assertThat(TaskSlots.fromExtra(persisted.getExtra()).isUnavailable()).isFalse();
    }

    @Test
    void chatTaskReadExceptionPropagatesAtReadBoundaryInsteadOfBecomingMissingTask() {
        TaskService taskService = mock(TaskService.class);
        when(taskService.findById(TASK_ID)).thenThrow(new IllegalStateException("task read down"));
        ChatHarness chat = new ChatHarness(taskService, spy(new InMemoryRunStore()));
        this.identity = RequestContextUtils.useContext(IDENTITY, RequestContext.ZH);
        AiChatRequest request = new AiChatRequest(SESSION_ID, "你好",
                new AiChatRequest.Context("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of()),
                null, null, null, null, null, null);
        SseChatEmitter out = chat.registry.of(RUN_ID);

        assertThatThrownBy(() -> chat.service.chat(RUN_ID, request, out))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("task read down");
        verify(taskService, times(1)).findById(TASK_ID);
        verify(taskService, never()).findByIdRaw(any());
    }

    @Test
    void resumeHandoffReadsTaskOnceAndKeepsDynamicSystemAndSlotsUnchanged() {
        TaskService taskService = mock(TaskService.class);
        Task task = task(TASK_ID, Task.TaskType.EXPORT, "EXPORT", Task.TaskStatus.ACTIVE, "CURRENCY");
        task.setSettingsJson("{\"selectionInitialized\":true}");
        when(taskService.findByIdRaw(TASK_ID)).thenReturn(Optional.of(task));
        this.identity = RequestContextUtils.useContext(IDENTITY, RequestContext.EN);
        ResumeHarness resume = new ResumeHarness(taskService, this.codec, this.properties, this.limiter,
                this.executors);
        AiContext seedContext = context(42L, "SELECT_DEFS", "CURRENT");
        resume.seed(SEED_SYSTEM, seedContext, List.of());

        ResumeService.ResumeResult result = resume.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        verify(taskService, times(1)).findByIdRaw(TASK_ID);
        verify(taskService, never()).findById(any());
        AiContext handed = resume.driveContext();
        assertThat(handed.getStep()).isEqualTo("EXPORT");
        List<String> expectedDefs = expectedSlots(task, seedContext);
        assertThat(TaskSlots.fromExtra(handed.getExtra()).defCodes()).containsExactlyInAnyOrderElementsOf(expectedDefs);
        assertThat(TaskSlots.fromExtra(handed.getExtra()).selectionInitialized()).isTrue();
        String systemText = resume.driveSystemText();
        assertThat(systemText).contains("PERSONA 行").contains("任务: #42 [EXPORT]")
                .contains("当前步骤: EXPORT").contains("已确定配置项: CURRENCY")
                .doesNotContain("页面：任务中心");
        TaskService legacyTasks = mock(TaskService.class);
        when(legacyTasks.findById(TASK_ID)).thenReturn(task);
        String expectedWorkspace = new ContextBuilder(legacyTasks).buildContextMessage(handed);
        String expected = ResumeService.replaceDynamicSections(SEED_SYSTEM,
                resume.chatService.capabilityRulesText(handed), expectedWorkspace);
        assertThat(systemText).isEqualTo(expected);
    }

    @Test
    void resumeFullSystemRebuildReadsTaskOnceAndKeepsPromptUnchanged() {
        TaskService taskService = mock(TaskService.class);
        Task task = task(TASK_ID, Task.TaskType.EXPORT, "EXPORT", Task.TaskStatus.ACTIVE, "CURRENCY");
        task.setSettingsJson("{\"selectionInitialized\":true}");
        when(taskService.findByIdRaw(TASK_ID)).thenReturn(Optional.of(task));
        this.identity = RequestContextUtils.useContext(IDENTITY, RequestContext.EN);
        ResumeHarness resume = new ResumeHarness(taskService, this.codec, this.properties, this.limiter,
                this.executors);
        AiContext seedContext = context(42L, "SELECT_DEFS", "CURRENT");
        resume.seed(null, seedContext, List.of());

        ResumeService.ResumeResult result = resume.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        verify(taskService, times(1)).findByIdRaw(TASK_ID);
        verify(taskService, never()).findById(any());
        AiContext handed = resume.driveContext();
        assertThat(handed.getStep()).isEqualTo("EXPORT");
        String systemText = resume.driveSystemText();
        assertThat(systemText).contains("任务: #42 [EXPORT]").contains("当前步骤: EXPORT")
                .contains("已确定配置项: CURRENCY").contains("当前 UI locale：EN");
        assertThat(systemText).isEqualTo(legacySystemPrompt(task, handed));
    }

    @Test
    void resumeSystemFallbackRebuildReadsTaskOnceAndKeepsPromptUnchanged() {
        TaskService taskService = mock(TaskService.class);
        Task task = task(TASK_ID, Task.TaskType.EXPORT, "EXPORT", Task.TaskStatus.ACTIVE, "CURRENCY");
        task.setSettingsJson("{\"selectionInitialized\":true}");
        when(taskService.findByIdRaw(TASK_ID)).thenReturn(Optional.of(task));
        this.identity = RequestContextUtils.useContext(IDENTITY, RequestContext.EN);
        ResumeHarness resume = new ResumeHarness(taskService, this.codec, this.properties, this.limiter,
                this.executors);
        AiContext seedContext = context(42L, "SELECT_DEFS", "CURRENT");
        resume.seed("旧人设\n旧规则（无工作区定界）\n", seedContext, List.of());

        ResumeService.ResumeResult result = resume.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        verify(taskService, times(1)).findByIdRaw(TASK_ID);
        verify(taskService, never()).findById(any());
        AiContext handed = resume.driveContext();
        String systemText = resume.driveSystemText();
        assertThat(systemText).contains("任务: #42 [EXPORT]").contains("当前步骤: EXPORT")
                .contains("已确定配置项: CURRENCY").contains("当前 UI locale：EN");
        assertThat(systemText).isEqualTo(legacySystemPrompt(task, handed));
    }

    @Test
    void resumeNavigateBatchReadsTaskOnceAcrossRefreshSyncSlotsAndSystem() {
        TaskService taskService = mock(TaskService.class);
        Task task = task(TASK_ID, Task.TaskType.EXPORT, "EXPORT", Task.TaskStatus.ACTIVE, "CURRENCY");
        task.setSettingsJson("{\"selectionInitialized\":true}");
        when(taskService.findByIdRaw(TASK_ID)).thenReturn(Optional.of(task));
        this.identity = RequestContextUtils.useContext(IDENTITY, RequestContext.EN);
        ResumeHarness resume = new ResumeHarness(taskService, this.codec, this.properties, this.limiter,
                this.executors);
        AiContext seedContext = context(null, null, "CURRENT");
        PendingToolCall navigate = pending("call-nav", "navigate_to",
                "{\"page\":\"export\",\"taskId\":42}");
        resume.seed(SEED_SYSTEM, seedContext, List.of(navigate));
        resume.settleApproved();

        ResumeService.ResumeResult result = resume.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        verify(taskService, times(1)).findByIdRaw(TASK_ID);
        verify(taskService, never()).findById(any());
        AiContext handed = resume.driveContext();
        assertThat(handed.getTaskId()).isEqualTo(TASK_ID);
        assertThat(handed.getStep()).isEqualTo("EXPORT");
        assertThat(TaskSlots.fromExtra(handed.getExtra()).defCodes()).containsExactly("CURRENCY");
        assertThat(resume.driveSystemText()).contains("任务: #42 [EXPORT]")
                .contains("当前步骤: EXPORT").contains("已确定配置项: CURRENCY");
    }

    @Test
    void resumeWithoutTaskIdDoesNotReadTask() {
        TaskService taskService = mock(TaskService.class);
        this.identity = RequestContextUtils.useContext(IDENTITY, RequestContext.ZH);
        ResumeHarness resume = new ResumeHarness(taskService, this.codec, this.properties, this.limiter,
                this.executors);
        AiContext seedContext = AiContext.of("tasks", null, null, null, null, Map.of());
        resume.seed(SEED_SYSTEM, seedContext, List.of());

        ResumeService.ResumeResult result = resume.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        verify(taskService, never()).findById(any());
        verify(taskService, never()).findByIdRaw(any());
        assertThat(resume.driveContext().getTaskId()).isNull();
    }

    @Test
    void resumeMissingTaskKeepsNotFoundSemanticsWithOneRead() {
        TaskService taskService = mock(TaskService.class);
        when(taskService.findByIdRaw(TASK_ID)).thenReturn(Optional.empty());
        when(taskService.findById(TASK_ID)).thenThrow(ResourceNotFoundException.of("Task", TASK_ID));
        this.identity = RequestContextUtils.useContext(IDENTITY, RequestContext.ZH);
        ResumeHarness resume = new ResumeHarness(taskService, this.codec, this.properties, this.limiter,
                this.executors);
        AiContext seedContext = context(42L, "SELECT_DEFS", "CURRENT");
        resume.seed(SEED_SYSTEM, seedContext, List.of());

        ResumeService.ResumeResult result = resume.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        verify(taskService, times(1)).findByIdRaw(TASK_ID);
        verify(taskService, never()).findById(any());
        assertThat(resume.driveContext().getStep()).isEqualTo("SELECT_DEFS");
        assertThat(resume.driveSystemText()).contains("任务: #42（加载失败；任务状态、步骤与选择未知）");
    }

    @Test
    void resumeTaskReadExceptionIsNotConvertedToMissingTaskOrEmptySlots() {
        TaskService taskService = mock(TaskService.class);
        when(taskService.findByIdRaw(TASK_ID)).thenThrow(new IllegalStateException("task read down"));
        this.identity = RequestContextUtils.useContext(IDENTITY, RequestContext.ZH);
        ResumeHarness resume = new ResumeHarness(taskService, this.codec, this.properties, this.limiter,
                this.executors);
        AiContext seedContext = context(42L, "SELECT_DEFS", "CURRENT");
        resume.seed(SEED_SYSTEM, seedContext, List.of());

        ResumeService.ResumeResult result = resume.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        verify(taskService, times(1)).findByIdRaw(TASK_ID);
        verify(taskService, never()).findById(any());
        AiContext handed = resume.driveContext();
        assertThat(handed.getStep()).isEqualTo("SELECT_DEFS");
        assertThat(TaskSlots.fromExtra(handed.getExtra()).defCodes()).containsExactly("CURRENT");
        assertThat(resume.driveSystemText()).doesNotContain("加载失败");
    }

    @Test
    void resumeBatchReadFailureIsRememberedUnavailableAndNotRetriedByHandoff() {
        TaskService taskService = mock(TaskService.class);
        when(taskService.findByIdRaw(TASK_ID)).thenThrow(new IllegalStateException("task read down"));
        this.identity = RequestContextUtils.useContext(IDENTITY, RequestContext.ZH);
        ResumeHarness resume = new ResumeHarness(taskService, this.codec, this.properties, this.limiter,
                this.executors);
        AiContext seedContext = context(42L, "SELECT_DEFS", "CURRENT");
        PendingToolCall navigate = pending("call-nav-fail", "navigate_to",
                "{\"page\":\"export\",\"taskId\":42}");
        resume.seed(SEED_SYSTEM, seedContext, List.of(navigate));
        resume.settleApproved();

        ResumeService.ResumeResult result = resume.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        verify(taskService, times(1)).findByIdRaw(TASK_ID);
        verify(taskService, never()).findById(any());
        AiContext handed = resume.driveContext();
        assertThat(handed.getTaskId()).isEqualTo(TASK_ID);
        assertThat(handed.getStep()).isEqualTo("SELECT_DEFS");
        assertThat(TaskSlots.fromExtra(handed.getExtra()).defCodes()).containsExactly("CURRENT");
        assertThat(resume.driveSystemText()).isEqualTo(SEED_SYSTEM).doesNotContain("加载失败");
    }

    @Test
    void resumeBatchKeepsFoundBWhenOtherTaskReadFailsAndContinuesWithoutBreak() {
        long beforeTaskId = 7L;
        long taskCId = 43L;
        TaskService taskService = mock(TaskService.class);
        Task taskB = task(TASK_ID, Task.TaskType.EXPORT, "EXPORT", Task.TaskStatus.ACTIVE, "CURRENCY");
        taskB.setSettingsJson("{\"selectionInitialized\":true}");
        when(taskService.findByIdRaw(TASK_ID)).thenReturn(Optional.of(taskB));
        when(taskService.findByIdRaw(taskCId)).thenThrow(new IllegalStateException("C read down"));
        this.identity = RequestContextUtils.useContext(IDENTITY, RequestContext.ZH);
        ResumeHarness resume = new ResumeHarness(taskService, this.codec, this.properties, this.limiter,
                this.executors);
        resume.seed(SEED_SYSTEM, context(beforeTaskId, "SELECT_DEFS", "OLD"), List.of(
                pending("call-b", "navigate_to", "{\"page\":\"export\",\"taskId\":42}"),
                pending("call-c", "navigate_to", "{\"page\":\"import\",\"taskId\":43}"),
                pending("call-b2", "navigate_to", "{\"page\":\"tasks\",\"taskId\":42}")));
        resume.settleApproved();

        ResumeService.ResumeResult result = resume.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        verify(taskService, times(1)).findByIdRaw(TASK_ID);
        verify(taskService, times(1)).findByIdRaw(taskCId);
        verify(taskService, never()).findByIdRaw(beforeTaskId);
        verify(taskService, never()).findById(any());
        AiContext handed = resume.driveContext();
        assertThat(handed.getTaskId()).isEqualTo(TASK_ID);
        assertThat(handed.getPage()).isEqualTo("tasks");
        assertThat(handed.getStep()).isEqualTo("EXPORT");
        assertThat(TaskSlots.fromExtra(handed.getExtra()).defCodes()).containsExactly("CURRENCY");
        assertThat(resume.driveSystemText()).contains("页面：任务中心（tasks）")
                .contains("任务: #42 [EXPORT]").contains("当前步骤: EXPORT")
                .contains("已确定配置项: CURRENCY")
                .doesNotContain("任务: #7").doesNotContain("已确定配置项: OLD");
    }

    @Test
    void resumeBatchSameTaskAfterFailureDoesNotReadAgain() {
        TaskService taskService = mock(TaskService.class);
        when(taskService.findByIdRaw(TASK_ID)).thenThrow(new IllegalStateException("task read down"));
        this.identity = RequestContextUtils.useContext(IDENTITY, RequestContext.ZH);
        ResumeHarness resume = new ResumeHarness(taskService, this.codec, this.properties, this.limiter,
                this.executors);
        resume.seed(SEED_SYSTEM, context(TASK_ID, "SELECT_DEFS", "CURRENT"), List.of(
                pending("call-nav-1", "navigate_to", "{\"page\":\"export\",\"taskId\":42}"),
                pending("call-nav-2", "navigate_to", "{\"page\":\"tasks\",\"taskId\":42}")));
        resume.settleApproved();

        ResumeService.ResumeResult result = resume.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        verify(taskService, times(1)).findByIdRaw(TASK_ID);
        verify(taskService, never()).findById(any());
        AiContext handed = resume.driveContext();
        assertThat(handed.getTaskId()).isEqualTo(TASK_ID);
        assertThat(handed.getStep()).isEqualTo("SELECT_DEFS");
        assertThat(TaskSlots.fromExtra(handed.getExtra()).defCodes()).containsExactly("CURRENT");
        assertThat(resume.driveSystemText()).isEqualTo(SEED_SYSTEM).doesNotContain("加载失败");
    }

    @Test
    void resumeCreateTaskDraftWriteFailureKeepsReadLookupAndBlockedContext() {
        long beforeTaskId = 7L;
        TaskService taskService = mock(TaskService.class);
        Task taskBefore = task(beforeTaskId, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE, "OLD");
        Task taskB = task(TASK_ID, Task.TaskType.EXPORT, "EXPORT", Task.TaskStatus.ACTIVE, "CURRENCY");
        taskB.setSettingsJson("{\"selectionInitialized\":true}");
        when(taskService.findByIdRaw(TASK_ID)).thenReturn(Optional.of(taskB))
                .thenThrow(new IllegalStateException("B second read down"));
        when(taskService.findByIdRaw(beforeTaskId)).thenReturn(Optional.of(taskBefore));
        ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
        when(draftStore.write(anyString(), anyString(), anyList()))
                .thenThrow(new IllegalStateException("draft write down"));
        List<Long> savedTaskIds = new ArrayList<>();
        InMemoryRunStore store = new InMemoryRunStore() {
            @Override
            public void save(RunSnapshot snapshot) {
                Object taskId = snapshot.getContext() == null ? null : snapshot.getContext().get("taskId");
                if (taskId != null) {
                    savedTaskIds.add(Long.valueOf(String.valueOf(taskId)));
                }
                super.save(snapshot);
            }
        };
        this.identity = RequestContextUtils.useContext(IDENTITY, RequestContext.ZH);
        ResumeHarness resume = new ResumeHarness(taskService, this.codec, this.properties, this.limiter,
                this.executors, store, draftStore);
        PendingToolCall createB = pending("call-create-b", "create_task",
                "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],\"conditions\":{\"fields\":[]}}");
        createB.setCreatedTaskId(TASK_ID);
        createB.setKind(PendingToolCall.KIND_CONFIRM);
        createB.setStatus(PendingToolCall.EXECUTED);
        createB.setExecuted(true);
        resume.seed(SEED_SYSTEM, context(beforeTaskId, "SELECT_DEFS", "OLD"), List.of(
                createB,
                pending("call-b2", "navigate_to", "{\"page\":\"tasks\",\"taskId\":42}")));
        resume.settleApproved();

        ResumeService.ResumeResult result = resume.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        verify(taskService, times(1)).findByIdRaw(TASK_ID);
        verify(taskService, never()).findByIdRaw(beforeTaskId);
        verify(taskService, never()).findById(any());
        AiContext handed = resume.driveContext();
        assertThat(handed.getTaskId()).isEqualTo(TASK_ID);
        assertThat(handed.getPage()).isEqualTo("tasks");
        assertThat(handed.getStep()).isEqualTo("EXPORT");
        assertThat(TaskSlots.fromExtra(handed.getExtra()).defCodes()).containsExactly("CURRENCY");
        assertThat(handed.getExtra()).containsEntry(RunContextRefresher.EXTRA_EXPORT_FILTER_DRAFT_WRITE_FAILED,
                Boolean.TRUE);
        assertThat(resume.driveSystemText()).contains("页面：任务中心（tasks）")
                .contains("任务: #42 [EXPORT]").contains("当前步骤: EXPORT")
                .contains("已确定配置项: CURRENCY")
                .doesNotContain("任务: #7").doesNotContain("已确定配置项: OLD");
        AiContext persisted = AiContext.fromMap(resume.store.get(RUN_ID).getContext());
        assertThat(persisted.getTaskId()).isEqualTo(TASK_ID);
        assertThat(persisted.getExtra()).containsEntry(RunContextRefresher.EXTRA_EXPORT_FILTER_DRAFT_WRITE_FAILED,
                Boolean.TRUE);
        assertThat(savedTaskIds).contains(TASK_ID);
    }

    @Test
    void resumeMissingSystemWithTaskReadFailureThrowsStateUnavailable() {
        TaskService taskService = mock(TaskService.class);
        when(taskService.findByIdRaw(TASK_ID)).thenThrow(new IllegalStateException("task read down"));
        this.identity = RequestContextUtils.useContext(IDENTITY, RequestContext.ZH);
        ResumeHarness resume = new ResumeHarness(taskService, this.codec, this.properties, this.limiter,
                this.executors);
        resume.seed(null, context(42L, "SELECT_DEFS", "CURRENT"), List.of());

        assertThatThrownBy(() -> resume.service.resume(RUN_ID))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("Authoritative SYSTEM is missing and reconstruction failed")
                .hasRootCauseInstanceOf(IllegalStateException.class)
                .hasRootCauseMessage("task read down");
        verify(taskService, times(1)).findByIdRaw(TASK_ID);
        verify(taskService, never()).findById(any());
        assertThat(resume.drivenContexts).isEmpty();
    }

    private static List<String> expectedSlots(Task task, AiContext seedContext) {
        TaskService legacyTasks = mock(TaskService.class);
        when(legacyTasks.findById(TASK_ID)).thenReturn(task);
        AiContext enriched = new TaskSlotResolver(legacyTasks).enrich(seedContext);
        return TaskSlots.fromExtra(enriched.getExtra()).defCodes();
    }

    private String legacySystemPrompt(Task task, AiContext handedContext) {
        TaskService legacyTasks = mock(TaskService.class);
        when(legacyTasks.findById(TASK_ID)).thenReturn(task);
        ResilientChatService legacy = new ResilientChatService(mock(AiProviderRegistry.class),
                mock(ChatMemory.class), this.codec, new InMemoryRunStore(), mock(RunRegistry.class),
                emptyToolRegistry(), new ContextBuilder(legacyTasks), mock(AiSessionService.class),
                this.properties, mock(CancellationRegistry.class), mock(ToolActivityBeacon.class),
                mock(ScheduledExecutorService.class));
        return legacy.systemPromptText(handedContext);
    }

    private static ToolRegistry emptyToolRegistry() {
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.forContext(any(AiContext.class))).thenReturn(List.of());
        return registry;
    }

    private static AiContext context(Long taskId, String step, String... defCodes) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(TaskSlots.EXTRA_KEY, new TaskSlots("EXPORT", List.of(defCodes), false, true).toMap());
        extra.put("pageId", "export");
        extra.put("selectionSynced", true);
        return AiContext.of("export", "EXPORT", step, taskId, "ACTIVE", extra);
    }

    private static Task task(long id, Task.TaskType type, String step, Task.TaskStatus status, String... defCodes) {
        Task task = new Task();
        task.setId(id);
        task.setType(type);
        task.setTitle("配置导出任务");
        task.setCurrentStep(step);
        task.setStatus(status);
        List<TaskItem> items = new ArrayList<>();
        int order = 0;
        for (String defCode : defCodes) {
            TaskItem item = new TaskItem();
            item.setTaskId(id);
            item.setDefCode(defCode);
            item.setSortOrder(order++);
            items.add(item);
        }
        task.setItems(items);
        return task;
    }

    private static PendingToolCall pending(String callId, String name, String arguments) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(callId);
        pending.setName(name);
        pending.setType("function");
        pending.setArguments(arguments);
        pending.setKind(PendingToolCall.KIND_FRONTEND);
        pending.setStatus(PendingToolCall.FRONTEND_RESULT);
        pending.setOutcome(ToolOutcome.OK.wire());
        pending.setResultText("前端已执行：" + name);
        return pending;
    }

    private static ChatResponse chunk(String text) {
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content(text).build())));
    }

    private static ChatResponse terminal() {
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("").build(),
                ChatGenerationMetadata.builder().finishReason("stop").build())),
                ChatResponseMetadata.builder().build());
    }

    private final class ChatHarness {

        private final ResilientChatService service;

        private final RunRegistry registry;

        private final InMemoryRunStore store;

        private final ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);

        private final ChatClient.StreamResponseSpec streamSpec = mock(ChatClient.StreamResponseSpec.class);

        private ChatHarness(TaskService taskService, InMemoryRunStore store) {
            this.store = store;
            ChatModel chatModel = mock(ChatModel.class);
            ChatClient chatClient = mock(ChatClient.class);
            AiProviderRegistry providerRegistry = mock(AiProviderRegistry.class);
            ChatMemory chatMemory = mock(ChatMemory.class);
            ToolRegistry toolRegistry = emptyToolRegistry();
            AiSessionService sessionService = mock(AiSessionService.class);
            CancellationRegistry cancellations = mock(CancellationRegistry.class);
            ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);
            ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "task-query-chat-watchdog");
                thread.setDaemon(true);
                return thread;
            });
            TaskQueryReuseTest.this.executors.add(watchdog);
            this.registry = TestRunRegistryFactory.create(store, null);
            this.service = new ResilientChatService(providerRegistry, chatMemory, TaskQueryReuseTest.this.codec,
                    store, this.registry, toolRegistry, new ContextBuilder(taskService), sessionService,
                    TaskQueryReuseTest.this.properties, cancellations, beacon, watchdog);
            this.service.setTaskSlotResolver(new TaskSlotResolver(taskService));
            when(providerRegistry.current()).thenReturn(new ProviderRuntime(7L, "deepseek", "deepseek-flash",
                    "http://placeholder", "/chat/completions", "7|fp|u|p",
                    org.springframework.ai.openai.OpenAiChatOptions.builder().model("deepseek-flash").build(),
                    null, chatModel, chatClient));
            when(cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
            when(cancellations.onCancel(anyString(), any())).thenAnswer(invocation -> (AutoCloseable) () -> {
            });
            when(chatMemory.get(SESSION_ID)).thenReturn(List.of());
            when(sessionService.hasExistingSession(SESSION_ID)).thenReturn(true);
            when(chatClient.prompt()).thenReturn(this.requestSpec);
            when(this.requestSpec.system(any(String.class))).thenReturn(this.requestSpec);
            when(this.requestSpec.user(any(String.class))).thenReturn(this.requestSpec);
            when(this.requestSpec.advisors(any(java.util.function.Consumer.class))).thenReturn(this.requestSpec);
            when(this.requestSpec.toolContext(any(Map.class))).thenReturn(this.requestSpec);
            when(this.requestSpec.toolCallbacks(any(List.class))).thenReturn(this.requestSpec);
            when(this.requestSpec.stream()).thenReturn(this.streamSpec);
            when(this.streamSpec.chatResponse()).thenAnswer(invocation -> reactor.core.publisher.Flux.just(
                    chunk("好了"), terminal()));
        }

        private void run(String runId, AiChatRequest.Context context) {
            AiChatRequest request = new AiChatRequest(SESSION_ID, "请帮我导出", context, null, null, null, null,
                    null, null);
            this.service.chat(runId, request, this.registry.of(runId));
        }

        private String systemText(String runId) {
            ArgumentCaptor<String> systemText = ArgumentCaptor.forClass(String.class);
            verify(this.requestSpec).system(systemText.capture());
            return systemText.getValue();
        }

        private AiContext context(String runId) {
            ArgumentCaptor<AiContext> context = ArgumentCaptor.forClass(AiContext.class);
            verify(this.store).createWithReasoningEffort(eq(runId), eq(SESSION_ID), context.capture(),
                    any(List.class), any(MessageJsonCodec.class), any(), any(), any(), any(), any(), any(),
                    anyLong(), any());
            return context.getValue();
        }
    }

    private final class ResumeHarness {

        private final InMemoryRunStore store;

        private final MessageJsonCodec codec;

        private final RunRegistry registry = mock(RunRegistry.class);

        private final SseChatEmitter emitter = mock(SseChatEmitter.class);

        private final ResilientChatService chatService;

        private final SpToolCallingManager toolCallingManager = mock(SpToolCallingManager.class);

        private final ResumeService service;

        private final List<AiContext> drivenContexts = new ArrayList<>();

        private final List<List<Message>> drivenHistories = new ArrayList<>();

        private ResumeHarness(TaskService taskService, MessageJsonCodec codec, AiProperties properties,
                              ToolResultLimiter limiter, List<ScheduledExecutorService> executors) {
            this(taskService, codec, properties, limiter, executors, new InMemoryRunStore(), null);
        }

        private ResumeHarness(TaskService taskService, MessageJsonCodec codec, AiProperties properties,
                              ToolResultLimiter limiter, List<ScheduledExecutorService> executors,
                              InMemoryRunStore store, ExportFilterDraftStore draftStore) {
            this.store = store;
            this.codec = codec;
            ResilientChatService real = new ResilientChatService(mock(AiProviderRegistry.class),
                    mock(ChatMemory.class), codec, this.store, this.registry, emptyToolRegistry(),
                    new ContextBuilder(taskService), mock(AiSessionService.class), properties,
                    mock(CancellationRegistry.class), mock(ToolActivityBeacon.class),
                    mock(ScheduledExecutorService.class));
            this.chatService = spy(real);
            doAnswer(invocation -> {
                this.drivenContexts.add(invocation.getArgument(2));
                this.drivenHistories.add(new ArrayList<>(invocation.getArgument(3)));
                return null;
            }).when(this.chatService).driveResumed(anyString(), anyString(), any(AiContext.class), anyList(),
                    any(SseChatEmitter.class));
            doAnswer(invocation -> {
                this.drivenContexts.add(invocation.getArgument(2));
                this.drivenHistories.add(new ArrayList<>(invocation.getArgument(3)));
                return null;
            }).when(this.chatService).driveResumed(anyString(), anyString(), any(AiContext.class), anyList(),
                    any(SseChatEmitter.class), anyString());
            when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
            CancellationRegistry cancellations = mock(CancellationRegistry.class);
            when(cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
            when(cancellations.onCancel(anyString(), any())).thenAnswer(invocation -> (AutoCloseable) () -> {
            });
            ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);
            doAnswer(invocation -> {
                invocation.getArgument(0, Runnable.class).run();
                return null;
            }).when(executor).execute(any(Runnable.class));
            RunContextRefresher refresher = new RunContextRefresher(taskService);
            RunStore owners = mock(RunStore.class);
            when(owners.snapshotOwner(anyString())).thenReturn(new RunStore.SnapshotOwner(
                    RunStore.SnapshotOwner.State.ATTRIBUTED, SESSION_ID));
            refresher.setExportFilterDependencies(owners,
                    draftStore != null ? draftStore : mock(ExportFilterDraftStore.class),
                    mock(ExportFilterConditionValidator.class));
            this.service = new ResumeService(this.store, this.registry, codec, this.chatService,
                    this.toolCallingManager, executor, properties, cancellations, limiter);
            this.service.setContextRefresher(refresher);
            this.service.setTaskSlotResolver(new TaskSlotResolver(taskService));
        }

        private void seed(String systemText, AiContext context, List<PendingToolCall> inFlight) {
            RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
            snapshot.setTenantId(1L);
            snapshot.setUserId(101L);
            snapshot.setModelId("test-model");
            snapshot.setLanguage(RequestContextUtils.currentLocale());
            snapshot.setStatus(RunSnapshot.SUSPENDED);
            snapshot.setContext(context.toMap());
            List<Message> history = new ArrayList<>();
            if (systemText != null) {
                history.add(new SystemMessage(systemText));
            }
            history.add(new UserMessage("继续这一轮"));
            snapshot.setMessageJson(this.codec.serializeAll(history));
            snapshot.setInFlightToolCalls(new ArrayList<>(inFlight));
            this.store.save(snapshot);
            for (PendingToolCall pending : inFlight) {
                this.store.putPending(RUN_ID, pending);
            }
        }

        private void settleApproved() {
            when(this.toolCallingManager.resolvePending(eq(RUN_ID), any(Prompt.class), any(PendingToolCall.class)))
                    .thenAnswer(invocation -> {
                        PendingToolCall item = invocation.getArgument(2);
                        PendingToolCall settled = this.store.pending(RUN_ID, item.getToolCallId());
                        if (settled.getOutcome() == null) {
                            settled.setStatus(PendingToolCall.EXECUTED);
                            settled.setOutcome(ToolOutcome.OK.wire());
                            settled.setExecuted(true);
                            this.store.putPending(RUN_ID, settled);
                        }
                        return settled.getResultText();
                    });
        }

        private AiContext driveContext() {
            assertThat(this.drivenContexts).isNotEmpty();
            return this.drivenContexts.getLast();
        }

        private String driveSystemText() {
            assertThat(this.drivenHistories).isNotEmpty();
            Message first = this.drivenHistories.getLast().getFirst();
            assertThat(first).isInstanceOf(SystemMessage.class);
            return first.getText();
        }
    }
}
