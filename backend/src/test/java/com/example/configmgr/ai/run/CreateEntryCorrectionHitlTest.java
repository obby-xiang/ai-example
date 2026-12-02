package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.CreateTaskReferenceResolver;
import com.example.configmgr.ai.gate.InputSanitizer;
import com.example.configmgr.ai.gate.RunContextRefresher;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.gate.ToolPreflightService;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.history.SyntheticMessages;
import com.example.configmgr.ai.history.TranscriptEntry;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.TaskSlotResolver;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.ai.tool.ToolResultUserText;
import com.example.configmgr.ai.tools.AiTools;
import com.example.configmgr.ai.web.AiChatRequest;
import com.example.configmgr.ai.web.AiController;
import com.example.configmgr.ai.web.ConfirmRequest;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.export.filter.ExportFilterConditionValidator;
import com.example.configmgr.export.filter.ExportFilterControl;
import com.example.configmgr.export.filter.ExportFilterDefinition;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportFilterOptionService;
import com.example.configmgr.export.filter.ExportFilterSchemaService;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.export.filter.ExportLaunchService;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.ReasoningAwareOpenAiChatModel;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionChunk;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionFinishReason;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CreateEntryCorrectionHitlTest {

    private static final String RUN_ID = "run-create-entry-hitl";

    private static final String SESSION_ID = "s-create-entry-hitl";

    private static final String CALL_ID = "call-create-entry";

    private static final String CORRECTED_CALL_ID = "call-corrected-entry";

    private static final String DEF_040 = "MERP_HTAX_SS_040";

    private static final String DEF_050 = "MERP_HTAX_SS_050";

    private static final String DEF_140 = "MERP_HTAX_SS_140";

    private static final String UNRESOLVED_ARGUMENTS = "{\"type\":\"EXPORT\",\"defCodes\":[\"cny货币字典\"],\"conditions\":{}}";

    private static final String ARGUMENTS = "{\"type\":\"EXPORT\",\"title\":\"raw title\",\"defCodes\":[\"CURRENCY\"],"
            + "\"conditions\":{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"CNY\"}]}}";

    private final InMemoryRunStore store = new InMemoryRunStore(true) {
        @Override
        public java.util.Set<String> sessionRunIds(String sessionId) {
            return java.util.Set.of();
        }
    };

    private final ObjectMapper mapper = new ObjectMapper();

    private final MessageJsonCodec codec = new MessageJsonCodec(this.mapper);

    private final RunRegistry registry = TestRunRegistryFactory.create(this.store, this.mapper, null);

    private final AiProperties properties = new AiProperties();

    private final ChatClient chatClient = mock(ChatClient.class);

    private final ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);

    private final ChatClient.StreamResponseSpec streamSpec = mock(ChatClient.StreamResponseSpec.class);

    private final AiProviderRegistry providerRegistry = mock(AiProviderRegistry.class);

    private final ChatMemory chatMemory = mock(ChatMemory.class);

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private final AiSessionService sessionService = mock(AiSessionService.class);

    private final TaskService taskService = mock(TaskService.class);

    private final JobService jobService = mock(JobService.class);

    private final ExportLaunchService exportLaunchService = mock(ExportLaunchService.class);

    private final ExportFilterDraftStore exportDraftStore = mock(ExportFilterDraftStore.class);

    private final ExportFilterSchemaService exportSchemaService = mock(ExportFilterSchemaService.class);

    private final DefinitionService definitionService = mock(DefinitionService.class);

    private final ConfigDataRowRepository dataRows = mock(ConfigDataRowRepository.class);

    private final OpenAiApi api = mock(OpenAiApi.class);

    private final ToolActivityBeacon beacon = new ToolActivityBeacon();

    private final ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);

    private AnnotationConfigApplicationContext toolContext;

    private ScheduledExecutorService watchdogExecutor;

    private ResilientChatService service;

    private SpToolCallingManager manager;

    private ToolPreflightService preflight;

    private ConfirmGate gate;

    private ResumeService resumeService;

    private ReasoningAwareOpenAiChatModel model;

    private static DefinitionCatalog definitionCatalog() {
        return () -> List.of(
                new SlotDefinition("CURRENCY", "货币字典", List.of(
                        new SlotDefinition.SlotField("code", "货币代码", true, List.of()))),
                new SlotDefinition(DEF_040, "税制配置", List.of(
                        new SlotDefinition.SlotField("taxRegimeCode", "税制编码", true, List.of()),
                        new SlotDefinition.SlotField("taxUnitCode", "计税单元编码", false, List.of()),
                        enumField("taxSystemType", "税务体系类型",
                                new SlotDefinition.SlotOption("ITX", "间接税"),
                                new SlotDefinition.SlotOption("WHT", "代扣税")),
                        enumField("enableFlag", "有效标识",
                                new SlotDefinition.SlotOption("Y", "有效"),
                                new SlotDefinition.SlotOption("N", "无效")))),
                new SlotDefinition(DEF_050, "税种配置", List.of(
                        new SlotDefinition.SlotField("taxCategoryCode", "税种编码", true, List.of()),
                        enumField("enableFlag", "有效标识",
                                new SlotDefinition.SlotOption("Y", "有效"),
                                new SlotDefinition.SlotOption("N", "无效")),
                        openTextField("taxCategoryType", "税种类型",
                                new SlotDefinition.SlotOption("VAT", "增值税"),
                                new SlotDefinition.SlotOption("Reverse Charge", "抵销税"),
                                new SlotDefinition.SlotOption("WHT Income Tax", "代扣所得税")))),
                new SlotDefinition(DEF_140, "税则配置", List.of(
                        new SlotDefinition.SlotField("taxRuleCode", "税则编码", true, List.of()))));
    }

    private static SlotDefinition.SlotField enumField(String code, String label,
                                                       SlotDefinition.SlotOption... options) {
        List<SlotDefinition.SlotOption> optionList = List.of(options);
        return new SlotDefinition.SlotField(code, label, false,
                optionList.stream().map(SlotDefinition.SlotOption::value).toList(), optionList);
    }

    private static SlotDefinition.SlotField openTextField(String code, String label,
                                                           SlotDefinition.SlotOption... options) {
        List<SlotDefinition.SlotOption> optionList = List.of(options);
        return new SlotDefinition.SlotField(code, label, false,
                optionList.stream().map(SlotDefinition.SlotOption::value).toList(), optionList, true);
    }

    @BeforeEach
    void setUp() {
        this.properties.getPark().setEnabled(true);
        this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "create-entry-hitl-watchdog");
            thread.setDaemon(true);
            return thread;
        });
        this.toolContext = new AnnotationConfigApplicationContext();
        this.toolContext.getBeanFactory().registerSingleton("definitionService", this.definitionService);
        this.toolContext.getBeanFactory().registerSingleton("taskService", this.taskService);
        this.toolContext.getBeanFactory().registerSingleton("jobService", this.jobService);
        this.toolContext.getBeanFactory().registerSingleton("exportLaunchService", this.exportLaunchService);
        this.toolContext.getBeanFactory().registerSingleton("runStore", this.store);
        this.toolContext.getBeanFactory().registerSingleton("objectMapper", this.mapper);
        this.toolContext.registerBean(com.example.configmgr.ai.slot.DefinitionSlotCatalog.class);
        this.toolContext.registerBean(AiTools.class);
        this.toolContext.registerBean(ToolRegistry.class);
        this.toolContext.refresh();
        ToolRegistry toolRegistry = this.toolContext.getBean(ToolRegistry.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<ResumeService> resumes = mock(ObjectProvider.class);
        when(resumes.getIfAvailable()).thenAnswer(invocation -> this.resumeService);
        this.gate = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations,
                this.beacon, List.of(), resumes, Runnable::run);
        this.gate.setExportFilterDraftStore(this.exportDraftStore);
        this.preflight = org.mockito.Mockito.spy(new ToolPreflightService(this.jobService, mock(TaskFileRepository.class),
                mock(ConfigStagingRowRepository.class), this.definitionService));
        this.preflight.setExportFilterSchemaService(this.exportSchemaService);
        this.preflight.setExportFilterConditionValidator(new ExportFilterConditionValidator(
                this.exportSchemaService, mock(ExportFilterOptionService.class)));
        when(this.exportSchemaService.schemaFor("CURRENCY")).thenReturn(List.of(
                new ExportFilterDefinition("code", "货币代码", ExportFilterControl.EXACT_TEXT, null, false)));
        when(this.exportSchemaService.schemaFor(DEF_040)).thenReturn(List.of(
                new ExportFilterDefinition("taxCalcCommunityCode", "计税单元", ExportFilterControl.MULTI_SELECT,
                        null, false),
                new ExportFilterDefinition("taxSystemType", "税务体系类型", ExportFilterControl.EXACT_TEXT,
                        null, false),
                new ExportFilterDefinition("enableFlag", "有效标识", ExportFilterControl.EXACT_TEXT,
                        null, false)));
        when(this.exportSchemaService.schemaFor(DEF_050)).thenReturn(List.of(
                new ExportFilterDefinition("enableFlag", "有效标识", ExportFilterControl.EXACT_TEXT,
                        null, false),
                new ExportFilterDefinition("taxCategoryType", "税种类型", ExportFilterControl.EXACT_TEXT,
                        null, false)));
        when(this.exportSchemaService.schemaFor(DEF_140)).thenReturn(List.of(
                new ExportFilterDefinition("taxCalcCommunityCode", "计税单元", ExportFilterControl.MULTI_SELECT,
                        null, false),
                new ExportFilterDefinition("taxRuleCode", "税则编码", ExportFilterControl.EXACT_TEXT, null, false)));
        this.preflight.setExportFilterOptionService(mock(ExportFilterOptionService.class));
        this.preflight.setExportFilterDraftStore(this.exportDraftStore);
        this.manager = new SpToolCallingManager(this.store, this.registry, this.gate, toolRegistry,
                this.codec, this.beacon, this.cancellations, new ToolResultLimiter(this.properties), List.of(),
                preflight, null, null, null, this.properties);
        this.manager.setExportFilterDraftStore(this.exportDraftStore);
        CreateTaskReferenceResolver referenceResolver = new CreateTaskReferenceResolver(definitionCatalog(), this.mapper,
                this.definitionService, this.dataRows, new com.example.configmgr.export.filter.TaxUnitCatalog(),
                new ExportFilterConditionValidator(this.exportSchemaService, mock(ExportFilterOptionService.class)));
        manager.setCreateTaskReferenceResolver(referenceResolver);
        ConfigDefinition currency = new ConfigDefinition();
        currency.setCode("CURRENCY");
        currency.setName("货币字典");
        currency.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
        com.example.configmgr.definition.entity.ConfigField code = new com.example.configmgr.definition.entity.ConfigField();
        code.setCode("code");
        code.setLabel("货币代码");
        currency.setFields(List.of(code));
        when(this.definitionService.findByCode("CURRENCY")).thenReturn(currency);
        ConfigDefinition regime = new ConfigDefinition();
        regime.setCode(DEF_040);
        regime.setName("税制配置");
        regime.setLevel(ConfigDefinition.ConfigLevel.TAX_UNIT);
        com.example.configmgr.definition.entity.ConfigField regimeCode =
                new com.example.configmgr.definition.entity.ConfigField();
        regimeCode.setCode("taxRegimeCode");
        regimeCode.setLabel("税制编码");
        regime.setFields(List.of(regimeCode));
        when(this.definitionService.findByCode(DEF_040)).thenReturn(regime);
        ConfigDataRow cny = new ConfigDataRow();
        cny.setRowKey("CNY");
        when(this.dataRows.findRow("CURRENCY", "GLOBAL", null, "CNY")).thenReturn(Optional.of(cny));
        manager.setContextRefresher(new RunContextRefresher(this.taskService));
        ReflectionTestUtils.setField(manager, "transcript", this.transcript);
        this.model = new ReasoningAwareOpenAiChatModel(this.api,
                OpenAiChatOptions.builder().model("test-model").build(), manager, RetryTemplate.defaultInstance(),
                ObservationRegistry.NOOP, 7L, true);
        this.service = new ResilientChatService(this.providerRegistry, this.chatMemory, this.codec, this.store,
                this.registry, toolRegistry, mock(ContextBuilder.class), this.sessionService, this.properties,
                this.cancellations, this.beacon, this.watchdogExecutor);
        when(this.transcript.append(anyString(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyLong(), any(), org.mockito.ArgumentMatchers.anyLong()))
                .thenReturn(true);
        when(this.transcript.readPage(anyString(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyLong(), any(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(ConversationTranscriptStore.ReadPage.EMPTY);
        ReflectionTestUtils.setField(this.service, "transcript", this.transcript);
        ReflectionTestUtils.setField(this.service, "createTaskReferenceResolver", referenceResolver);
        ReflectionTestUtils.setField(this.service, "definitionCatalog", definitionCatalog());
        ReflectionTestUtils.setField(this.service, "objectMapper", this.mapper);
        this.service.setTaskSlotResolver(new TaskSlotResolver());
        ThreadPoolTaskExecutor suspendExecutor = mock(ThreadPoolTaskExecutor.class);
        org.mockito.Mockito.doAnswer(invocation -> {
            invocation.getArgument(0, Runnable.class).run();
            return null;
        }).when(suspendExecutor).execute(any(Runnable.class));
        this.resumeService = new ResumeService(this.store, this.registry, this.codec, this.service, manager,
                suspendExecutor, mock(StringRedisTemplate.class), this.properties, this.cancellations,
                new ToolResultLimiter(this.properties));
        this.resumeService.setContextRefresher(new RunContextRefresher(this.taskService));
        this.resumeService.setTaskSlotResolver(new TaskSlotResolver());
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
        ProviderRuntime runtime = new ProviderRuntime(7L, "openai", "test-model", "http://placeholder",
                "/chat/completions", "7|fp|u|p", OpenAiChatOptions.builder().model("test-model").build(),
                this.api, model, this.chatClient);
        when(this.providerRegistry.current()).thenReturn(runtime);
        when(this.providerRegistry.tryCurrent()).thenReturn(Optional.of(runtime));
        when(this.providerRegistry.forRequest(any(), any(), any())).thenReturn(runtime);
        when(this.providerRegistry.target(any(), anyString())).thenReturn(Optional.of(new AiConfigService.ChatTarget(
                new AiConfigService.ResolvedProvider(7L, "openai", "http://placeholder", "/chat/completions",
                        "test-model", "sk-test-0123456789", "fp", false), "test-model", true)));
        when(this.providerRegistry.forFrozenRequest(any(), any(), any(), any(),
                org.mockito.ArgumentMatchers.anyBoolean(), any(), any())).thenReturn(runtime);
        when(this.streamSpec.chatResponse()).thenAnswer(invocation -> Flux.just(response("请先告诉我要导出的配置")));
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunkWithText(CALL_ID, AiToolNames.CREATE_TASK, ARGUMENTS,
                                "请先告诉我要导出的配置")),
                        Flux.just(textChunk("已创建任务")));
    }

    @AfterEach
    void tearDown() {
        this.watchdogExecutor.shutdownNow();
        this.toolContext.close();
    }

    @Test
    void unresolvedOriginalSentenceTriggersOneCorrectionAndCanonicalizesBeforeHitl() throws Exception {
        useRealChatClient();
        String original = "{\"type\":\"EXPORT\",\"defCodes\":[\"税制配置\"],\"conditions\":{\"fields\":["
                + "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\","
                + "\"value\":[\"Synthetic Tax Unit 000\"]}]}}";
        String corrected = "{\"type\":\"EXPORT\",\"title\":\"raw title\",\"defCodes\":[\"税制配置\"],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\","
                + "\"value\":[\"TU0001\"]}]}}";
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, original)),
                        Flux.just(toolCallChunk(CORRECTED_CALL_ID, AiToolNames.CREATE_TASK, corrected)),
                        Flux.just(textChunk("已创建任务")));

        chat();

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(snapshot.getAssistantContent()).isBlank();
        assertThat(AiContext.fromMap(snapshot.getContext()).getExtra())
                .containsEntry("createEntryCorrectionUsed", true);
        assertOriginalUnresolved();
        assertThat(this.store.archivedTypes(RUN_ID)).doesNotContain("tool_result");
        assertThat(snapshot.getMessageJson().toString()).contains(CreateTaskReferenceResolver.UNRESOLVED_CODE);
        PendingToolCall pending = this.store.pending(RUN_ID, CORRECTED_CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getArguments()).contains("\"defCodes\":[\"MERP_HTAX_SS_040\"]")
                .contains("\"fieldCode\":\"taxCalcCommunityCode\"").contains("\"value\":[\"TU0001\"]")
                .doesNotContain("\"defCode\":\"MERP_HTAX_SS_040\"");
        assertThat(pending.getPreflight()).containsKey("reportHash");
        assertThat(this.store.archivedTypes(RUN_ID)).contains("confirm_request")
                .allMatch(type -> !type.contains("form"));
        verifyNoInteractions(this.taskService);
        ArgumentCaptor<ChatCompletionRequest> upstream = ArgumentCaptor.forClass(ChatCompletionRequest.class);
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(2))
                .chatCompletionStream(upstream.capture(), any());
        ChatCompletionRequest correction = upstream.getAllValues().get(1);
        assertThat(correction.messages().getLast().content()).contains("Synthetic Tax Unit 000")
                .contains("MERP_HTAX_SS_040").contains("TAX_UNIT_VALUE").contains("unresolved")
                .contains("TU0001").contains("TU0002")
                .contains("originalUserMessage").contains("Create an export task").contains("重新生成完整")
                .contains("createTaskSchema").contains("defCodes")
                .doesNotContain("submit_action_plan");
        assertThat(correction.toolChoice()).isNull();

        @SuppressWarnings({ "unchecked", "rawtypes" })
        ArgumentCaptor<List<TranscriptEntry>> appended = ArgumentCaptor.forClass((Class) List.class);
        org.mockito.Mockito.verify(this.transcript, org.mockito.Mockito.atLeastOnce()).append(anyString(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), appended.capture(),
                org.mockito.ArgumentMatchers.anyLong());
        List<TranscriptEntry> pendingEntries = appended.getAllValues().stream().flatMap(List::stream)
                .filter(entry -> RUN_ID.equals(entry.runId())).toList();
        when(this.transcript.readPage(anyString(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyLong(), any(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(new ConversationTranscriptStore.ReadPage(pendingEntries, pendingEntries.size(), 1L,
                        null, false, false));
        stubCreatedTask();
        ConfirmGate.Submission submission = submitDecision(RUN_ID, CORRECTED_CALL_ID, true);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        assertThat(this.store.pending(RUN_ID, CORRECTED_CALL_ID).getCreatedTaskId()).isNotNull();
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.DONE);
        org.mockito.Mockito.verify(this.taskService).createIdempotent(Task.TaskType.EXPORT, "raw title", RUN_ID);
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(3))
                .chatCompletionStream(any(ChatCompletionRequest.class), any());
        assertTemporaryMarkerAbsent(this.store.get(RUN_ID));
    }

    @Test
    void enumCorrectionCarriesLabelsAndCanonicalizesBothConfigurationsInOneRetry() throws Exception {
        useRealChatClient();
        String original = "{\"type\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_040\",\"MERP_HTAX_SS_050\"],"
                + "\"conditions\":{\"fields\":[{\"defCode\":\"MERP_HTAX_SS_040\","
                + "\"fieldCode\":\"taxSystemType\",\"operator\":\"EQ\",\"value\":\"未知税制\"}]}}";
        String corrected = "{\"type\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_040\",\"MERP_HTAX_SS_050\"],"
                + "\"conditions\":{\"fields\":["
                + "{\"defCode\":\"MERP_HTAX_SS_040\",\"fieldCode\":\"taxSystemType\",\"operator\":\"EQ\",\"value\":\"间接税\"},"
                + "{\"defCode\":\"MERP_HTAX_SS_040\",\"fieldCode\":\"enableFlag\",\"operator\":\"EQ\",\"value\":\"有效\"},"
                + "{\"defCode\":\"MERP_HTAX_SS_050\",\"fieldCode\":\"enableFlag\",\"operator\":\"EQ\",\"value\":\"有效\"},"
                + "{\"defCode\":\"MERP_HTAX_SS_050\",\"fieldCode\":\"taxCategoryType\",\"operator\":\"EQ\",\"value\":\"增值税\"}]}}";
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, original)),
                        Flux.just(toolCallChunk(CORRECTED_CALL_ID, AiToolNames.CREATE_TASK, corrected)));

        chat();

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(AiContext.fromMap(snapshot.getContext()).getExtra())
                .containsEntry("createEntryCorrectionUsed", true);
        assertThat(this.store.pending(RUN_ID, CORRECTED_CALL_ID).getArguments())
                .contains("\"value\":\"ITX\"").contains("\"value\":\"VAT\"")
                .contains("\"defCode\":\"MERP_HTAX_SS_040\"")
                .contains("\"defCode\":\"MERP_HTAX_SS_050\"")
                .doesNotContain("间接税", "增值税", "有效");
        assertThat(this.store.pending(RUN_ID, CORRECTED_CALL_ID).getArguments())
                .contains("\"fieldCode\":\"enableFlag\",\"operator\":\"EQ\",\"value\":\"Y\"");
        verifyNoInteractions(this.taskService);
        ArgumentCaptor<ChatCompletionRequest> upstream = ArgumentCaptor.forClass(ChatCompletionRequest.class);
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(2))
                .chatCompletionStream(upstream.capture(), any());
        assertThat(upstream.getAllValues().get(1).messages().getLast().content())
                .contains("originalUserMessage").contains("未知税制").contains("ENUM_VALUE")
                .contains("\"options\"").contains("\"openText\":true").contains("\"value\":\"ITX\"")
                .contains("\"label\":\"间接税\"").contains("\"label\":\"有效\"")
                .contains("\"label\":\"增值税\"").contains("重新生成完整");
    }

    @Test
    void knownDefinitionWithInvalidFieldStillParksAndCreatesWithoutPrefill() {
        useRealChatClient();
        String arguments = "{\"type\":\"EXPORT\",\"title\":\"raw title\",\"defCodes\":[\"MERP_HTAX_SS_040\"],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"taxUnitCode\",\"operator\":\"IN\","
                + "\"value\":[\"TU0001\",\"TU0002\"]}]}}";
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, arguments)),
                        Flux.just(textChunk("已创建任务")));

        chat();

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getArguments()).contains("\"defCodes\":[\"MERP_HTAX_SS_040\"]")
                .contains("\"conditions\":{}").doesNotContain("taxUnitCode");
        assertThat(this.store.archivedTypes(RUN_ID)).containsOnlyOnce("confirm_request");
        @SuppressWarnings("unchecked")
        Map<String, Object> audit = (Map<String, Object>) ReflectionTestUtils.getField(pending,
                "conditionPrefillAudit");
        assertThat(audit).isNotNull();
        assertThat(audit.get("originalConditions")).asString().contains("taxUnitCode", "TU0001", "TU0002");
        assertThat(audit.get("discarded")).asString().contains("EXPORT_FILTER", "INVALID_PREFILL");

        stubCreatedTask();
        ConfirmGate.Submission submission = submitDecision(RUN_ID, CALL_ID, true);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        org.mockito.Mockito.verify(this.taskService).createIdempotent(Task.TaskType.EXPORT, "raw title", RUN_ID);
    }

    @Test
    void knownDefinitionWithUnknownValueStillParksAndCreatesWithoutPrefill() {
        useRealChatClient();
        String arguments = "{\"type\":\"EXPORT\",\"title\":\"raw title\",\"defCodes\":[\"MERP_HTAX_SS_040\"],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"enableFlag\",\"operator\":\"EQ\",\"value\":\"0021\"}]}}";
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, arguments)),
                        Flux.just(textChunk("已创建任务")));

        chat();

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getArguments()).contains("\"defCodes\":[\"MERP_HTAX_SS_040\"]")
                .contains("\"conditions\":{}").doesNotContain("0021");
        assertThat(pending.getConditionPrefillAudit().get("originalConditions")).asString().contains("0021");
        assertThat(pending.getConditionPrefillAudit().get("discarded")).asString().contains("ENUM_VALUE", "NOT_FOUND");
        assertThat(this.store.archivedTypes(RUN_ID)).containsOnlyOnce("confirm_request");

        stubCreatedTask();
        ConfirmGate.Submission submission = submitDecision(RUN_ID, CALL_ID, true);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        org.mockito.Mockito.verify(this.taskService).createIdempotent(Task.TaskType.EXPORT, "raw title", RUN_ID);
    }

    @Test
    void knownDefinitionWithUnparseableConditionsStillParksWithoutPrefill() {
        useRealChatClient();
        String arguments = "{\"type\":\"EXPORT\",\"title\":\"raw title\",\"defCodes\":[\"MERP_HTAX_SS_040\"],"
                + "\"conditions\":\"not-an-object\"}";
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, arguments)),
                        Flux.just(textChunk("已创建任务")));

        chat();

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getArguments()).contains("\"conditions\":{}").doesNotContain("not-an-object");
        assertThat(pending.getConditionPrefillAudit().get("originalConditions")).asString().contains("not-an-object");
        assertThat(pending.getConditionPrefillAudit().get("discarded")).asString()
                .contains("CONDITIONS", "INVALID_STRUCTURE");
        assertThat(this.store.archivedTypes(RUN_ID)).containsOnlyOnce("confirm_request");

        stubCreatedTask();
        ConfirmGate.Submission submission = submitDecision(RUN_ID, CALL_ID, true);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        org.mockito.Mockito.verify(this.taskService).createIdempotent(Task.TaskType.EXPORT, "raw title", RUN_ID);
    }

    @Test
    void compositeDefinitionAndExactTaxUnitCreatesWithPublicPrefill() {
        useRealChatClient();
        String arguments = "{\"type\":\"EXPORT\",\"title\":\"raw title\",\"defCodes\":[\"0021税则配置\"],"
                + "\"conditions\":{}}";
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, arguments)),
                        Flux.just(textChunk("已创建任务")));

        chat();

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getArguments()).contains("\"defCodes\":[\"MERP_HTAX_SS_140\"]")
                .contains("\"fieldCode\":\"taxCalcCommunityCode\"")
                .contains("\"operator\":\"IN\"").contains("\"value\":[\"0021\"]");
        assertThat(pending.getConditionPrefillAudit().get("inferences")).asString()
                .contains("0021税则配置", DEF_140, "EXACT_TAX_UNIT");
        assertThat(this.store.archivedTypes(RUN_ID)).containsOnlyOnce("confirm_request");
        assertThat(AiContext.fromMap(snapshot.getContext()).getExtra())
                .doesNotContainKey("createEntryCorrectionUsed");

        stubCreatedTask();
        ConfirmGate.Submission submission = submitDecision(RUN_ID, CALL_ID, true);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        org.mockito.Mockito.verify(this.taskService).createIdempotent(Task.TaskType.EXPORT, "raw title", RUN_ID);
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(2))
                .chatCompletionStream(any(ChatCompletionRequest.class), any());
    }

    @Test
    void compositeDefinitionKeepsExistingLegalConditions() {
        useRealChatClient();
        String arguments = "{\"type\":\"EXPORT\",\"title\":\"raw title\",\"defCodes\":[\"0021税则配置\"],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"taxRuleCode\",\"operator\":\"EQ\","
                + "\"value\":\"RULE001\"}]}}";
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, arguments)),
                        Flux.just(textChunk("已创建任务")));

        chat();

        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getArguments()).contains("\"fieldCode\":\"taxRuleCode\"")
                .contains("\"value\":\"RULE001\"").doesNotContain("taxCalcCommunityCode");
        assertThat(pending.getConditionPrefillAudit().get("originalConditions")).asString()
                .contains("taxRuleCode", "RULE001");
        assertThat((java.util.List<Map<String, Object>>) pending.getConditionPrefillAudit().get("inferences"))
                .allSatisfy(inference -> assertThat(inference).containsEntry("applied", false));
    }

    @Test
    void compositeDefinitionDoesNotOverwriteExistingPublicValue() {
        useRealChatClient();
        String arguments = "{\"type\":\"EXPORT\",\"title\":\"raw title\",\"defCodes\":[\"0021税则配置\"],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"EQ\","
                + "\"value\":\"0001\"}]}}";
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, arguments)),
                        Flux.just(textChunk("已创建任务")));

        chat();

        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getArguments()).contains("\"fieldCode\":\"taxCalcCommunityCode\"")
                .contains("\"value\":[\"0001\"]").doesNotContain("0021");
        assertThat(pending.getConditionPrefillAudit().get("originalConditions")).asString()
                .contains("taxCalcCommunityCode", "0001");
        assertThat((java.util.List<Map<String, Object>>) pending.getConditionPrefillAudit().get("inferences"))
                .allSatisfy(inference -> assertThat(inference).containsEntry("applied", false));
    }

    @Test
    void differentCompositeTaxUnitsDoNotOverwriteEachOther() {
        useRealChatClient();
        String arguments = "{\"type\":\"EXPORT\",\"title\":\"raw title\","
                + "\"defCodes\":[\"0001税制配置\",\"0002税种配置\"],\"conditions\":{}}";
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, arguments)),
                        Flux.just(textChunk("已创建任务")));

        chat();

        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getArguments()).contains("\"conditions\":{}")
                .doesNotContain("taxCalcCommunityCode");
        assertThat(pending.getConditionPrefillAudit().get("originalConditions")).asString()
                .isEqualTo("{}");
        assertThat((java.util.List<Map<String, Object>>) pending.getConditionPrefillAudit().get("inferences"))
                .allSatisfy(inference -> assertThat(inference).containsEntry("applied", false));
    }

    @Test
    void resolvedCreateTaskParksDirectlyWithoutCorrection() {
        useRealChatClient();
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, ARGUMENTS)));

        chat();

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(AiContext.fromMap(snapshot.getContext()).getExtra())
                .doesNotContainKey("createEntryCorrectionUsed");
        assertThat(this.store.pending(RUN_ID, CALL_ID).getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(this.store.archivedTypes(RUN_ID)).contains("confirm_request");
        verifyNoInteractions(this.taskService);
        org.mockito.Mockito.verify(this.api).chatCompletionStream(any(ChatCompletionRequest.class), any());
    }

    @Test
    void failedCreateWithoutToolFollowUpDoesNotReportDone() {
        useRealChatClient();
        String arguments = "{\"type\":\"UNKNOWN_TASK_TYPE\",\"title\":\"raw title\",\"defCodes\":[\"CURRENCY\"]}";
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, arguments)),
                        Flux.just(textChunk("让我修正后重试。")));

        chat();

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.FAILED);
        assertThat(snapshot.getError()).contains(ErrorCodes.CREATE_ENTRY_CLARIFICATION_REQUIRED);
        assertThat(snapshot.getFinalText()).isEmpty();
        assertThat(AiContext.fromMap(snapshot.getContext()).getExtra())
                .doesNotContainKey("createEntryCorrectionUsed");
        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
        assertThat(pending.getCode()).isEqualTo(ToolOutcome.CODE_PRECHECK_FAILED);
        assertThat(pending.isExecuted()).isFalse();
        assertThat(this.store.archivedTypes(RUN_ID)).doesNotContain("confirm_request");
        verifyNoInteractions(this.taskService);
        verifyNoInteractions(this.jobService);
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(2))
                .chatCompletionStream(any(ChatCompletionRequest.class), any());
    }

    @Test
    void correctedSuccessfulCreateDoesNotTriggerFailureClarification() {
        useRealChatClient();
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, UNRESOLVED_ARGUMENTS)),
                        Flux.just(toolCallChunk(CORRECTED_CALL_ID, AiToolNames.CREATE_TASK, ARGUMENTS)),
                        Flux.just(textChunk("已创建任务")));

        chat();

        assertOriginalUnresolved();
        assertThat(this.store.pending(RUN_ID, CORRECTED_CALL_ID).getStatus()).isEqualTo(PendingToolCall.PENDING);
        stubCreatedTask();
        ConfirmGate.Submission submission = submitDecision(RUN_ID, CORRECTED_CALL_ID, true);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        assertThat(this.store.pending(RUN_ID, CORRECTED_CALL_ID).getCreatedTaskId()).isNotNull();
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.DONE);
        org.mockito.Mockito.verify(this.taskService).createIdempotent(Task.TaskType.EXPORT, "raw title", RUN_ID);
    }

    @Test
    void failedCreateFromEarlierModelRequestDoesNotReportDone() {
        useRealChatClient();
        String arguments = "{\"type\":\"UNKNOWN_TASK_TYPE\",\"defCodes\":[\"CURRENCY\"]}";
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, arguments)))
                .thenAnswer(invocation -> {
                    PendingToolCall failed = this.store.pending(RUN_ID, CALL_ID);
                    failed.setRequestedAtMs(1L);
                    failed.setResolvedAtMs(2L);
                    failed.setExecutedAtMs(0L);
                    this.store.putPending(RUN_ID, failed);
                    return Flux.just(textChunk("让我修正后重试。"));
                });

        chat();

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(this.store.pending(RUN_ID, CALL_ID).getRequestedAtMs()).isEqualTo(1L);
        assertThat(this.store.pending(RUN_ID, CALL_ID).getResolvedAtMs()).isEqualTo(2L);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.FAILED);
        assertThat(snapshot.getError()).contains(ErrorCodes.CREATE_ENTRY_CLARIFICATION_REQUIRED);
    }

    @Test
    void unreadableCreateFactsDoNotReportDone() {
        useRealChatClient();
        String arguments = "{\"type\":\"UNKNOWN_TASK_TYPE\",\"defCodes\":[\"CURRENCY\"]}";
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, arguments)))
                .thenAnswer(invocation -> {
                    InMemoryRunStore failing = org.mockito.Mockito.spy(this.store);
                    org.mockito.Mockito.doAnswer(read -> {
                        if (java.util.Arrays.stream(Thread.currentThread().getStackTrace())
                                .anyMatch(frame -> "hasFailedCreateTask".equals(frame.getMethodName()))) {
                            throw new IllegalStateException("strict pending read failed");
                        }
                        return this.store.pendings(RUN_ID);
                    }).when(failing).pendings(RUN_ID);
                    ReflectionTestUtils.setField(this.service, "store", failing);
                    return Flux.just(textChunk("让我修正后重试。"));
                });

        chat();

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.FAILED);
        assertThat(snapshot.getError()).contains(ErrorCodes.CREATE_ENTRY_CLARIFICATION_REQUIRED);
    }

    @Test
    void exportExplicitEmptyConditionsParksForConfirmation() {
        useRealChatClient();
        String arguments = "{\"type\":\"EXPORT\",\"title\":\"raw title\",\"defCodes\":[\"CURRENCY\"],\"conditions\":{}}";
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, arguments)));

        chat();

        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getArguments()).isEqualTo(arguments);
        assertThat(pending.getPreflight()).containsKey("reportHash");
        assertThat(this.store.archivedTypes(RUN_ID)).containsOnlyOnce("confirm_request");
        verifyNoInteractions(this.taskService);
        org.mockito.Mockito.verify(this.api).chatCompletionStream(any(ChatCompletionRequest.class), any());
    }

    @Test
    void reasoningOnlyCreateCorrectionFailsAfterTwoRequestsWithActionableMessage() throws Exception {
        useRealChatClient();
        com.example.configmgr.ai.conformance.FrameWire wire;
        try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
                     com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
            wire = com.example.configmgr.ai.conformance.FrameWire.attachTo(this.registry.of(RUN_ID));
        }
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, UNRESOLVED_ARGUMENTS)),
                        Flux.just(reasoningOnlyChunk("纠正后的推理")),
                        Flux.just(textChunk("不应发起第三次请求")));

        chat();

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.FAILED);
        assertThat(snapshot.getError()).contains(ErrorCodes.CREATE_ENTRY_CLARIFICATION_REQUIRED)
                .contains("未能确定配置项或筛选条件，请补充后再试。");
        assertThat(snapshot.getMessageJson().toString()).contains("纠正后的推理");
        assertThat(snapshot.getFinalText()).isEmpty();
        verifyNoInteractions(this.taskService);
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(2))
                .chatCompletionStream(any(ChatCompletionRequest.class), any());
        assertThat(wire.frames()).filteredOn(frame -> "retry".equals(frame.get("type"))).isEmpty();
        assertThat(wire.frames()).filteredOn(frame -> "error".equals(frame.get("type"))).singleElement()
                .satisfies(frame -> {
                    assertThat(frame.get("code")).isEqualTo(ErrorCodes.CREATE_ENTRY_CLARIFICATION_REQUIRED);
                    assertThat(frame.get("message")).isEqualTo("未能确定配置项或筛选条件，请补充后再试。");
                    assertThat(String.valueOf(frame.get("message"))).doesNotContain("run-create-entry-hitl", "finishReason");
                });
        assertThat(wire.frames()).filteredOn(frame -> "delta".equals(frame.get("type"))
                        && "reasoning".equals(frame.get("kind")))
                .extracting(frame -> frame.get("text")).containsExactly("纠正后的推理");

        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<List<TranscriptEntry>> appended = ArgumentCaptor.forClass((Class) List.class);
        org.mockito.Mockito.verify(this.transcript, org.mockito.Mockito.atLeastOnce()).append(anyString(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), appended.capture(),
                org.mockito.ArgumentMatchers.anyLong());
        assertThat(appended.getAllValues().stream().flatMap(List::stream))
                .anyMatch(entry -> "纠正后的推理".equals(entry.reasoning()));
    }

    @Test
    void nonCreateCreateCorrectionBodyBecomesTheSameClarificationFailure() throws Exception {
        useRealChatClient();
        com.example.configmgr.ai.conformance.FrameWire wire;
        try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
                     com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
            wire = com.example.configmgr.ai.conformance.FrameWire.attachTo(this.registry.of(RUN_ID));
        }
        String misleading = "我将为您创建导出任务，条件为计税单元编码00。";
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, UNRESOLVED_ARGUMENTS)),
                        Flux.just(textChunk(misleading)));

        chat();

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.FAILED);
        assertThat(snapshot.getError()).contains(ErrorCodes.CREATE_ENTRY_CLARIFICATION_REQUIRED)
                .contains("未能确定配置项或筛选条件，请补充后再试。");
        assertThat(snapshot.getFinalText()).isEmpty();
        verifyNoInteractions(this.taskService);
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(2))
                .chatCompletionStream(any(ChatCompletionRequest.class), any());
        assertThat(this.store.archivedTypes(RUN_ID)).doesNotContain("confirm_request");
        assertThat(wire.frames()).filteredOn(frame -> "error".equals(frame.get("type"))).singleElement()
                .satisfies(frame -> {
                    assertThat(frame.get("code")).isEqualTo(ErrorCodes.CREATE_ENTRY_CLARIFICATION_REQUIRED);
                    assertThat(frame.get("message")).isEqualTo("未能确定配置项或筛选条件，请补充后再试。");
                });
        assertThat(wire.frames()).filteredOn(frame -> "delta".equals(frame.get("type"))
                        && !"reasoning".equals(frame.get("kind")))
                .noneMatch(frame -> misleading.equals(frame.get("text")));
    }

    @Test
    void contentFilteredCorrectionKeepsSafetyFailureInsteadOfCreateClarification() throws Exception {
        useRealChatClient();
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, UNRESOLVED_ARGUMENTS)),
                        Flux.just(contentFilteredChunk()));

        chat();

        assertFailedWithoutFollowUp();
        assertOriginalUnresolved();
        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getError()).contains(ErrorCodes.CONTENT_FILTERED)
                .doesNotContain(ErrorCodes.CREATE_ENTRY_CLARIFICATION_REQUIRED);
        assertThat(snapshot.getMessageJson()).doesNotContain("未能确定配置项或筛选条件，请补充后再试。");
    }

    @Test
    void settledReadToolsWithUnresolvedCreateStillCorrectExactlyOnce() throws Exception {
        useRealChatClient();
        String misleading = "现在创建导出任务：";
        seedCompletedReadForCorrection("call-read-tasks", AiToolNames.LIST_TASKS);
        seedCompletedReadForCorrection("call-read-defs", AiToolNames.LIST_CONFIG_DEFS);
        seedCompletedReadForCorrection("call-read-workspace", AiToolNames.GET_WORKSPACE_STATE);
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, UNRESOLVED_ARGUMENTS)),
                        Flux.just(textChunk(misleading)));

        chat();

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getError()).contains(ErrorCodes.CREATE_ENTRY_CLARIFICATION_REQUIRED);
        assertThat(snapshot.getFinalText()).isEmpty();
        assertThat(snapshot.getMessageJson()).doesNotContain(misleading);
        assertFailedWithoutFollowUp();
        assertOriginalUnresolved();
        assertThat(this.store.ledger(RUN_ID)).hasSize(3)
                .allSatisfy(record -> assertThat(record.get("outcome")).isEqualTo(ToolOutcome.OK.wire()));
    }

    @Test
    void failedCorrectionStopsWithoutSecondCorrectionCompensationCardOrTask() {
        useRealChatClient();
        String unresolved = "{\"type\":\"EXPORT\",\"defCodes\":[\"cny货币字典\"],\"conditions\":{}}";
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, unresolved)),
                        Flux.just(toolCallChunk("call-corrected", AiToolNames.CREATE_TASK, unresolved)));

        chat();

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.FAILED);
        assertThat(AiContext.fromMap(snapshot.getContext()).getExtra())
                .containsEntry("createEntryCorrectionUsed", true);
        assertThat(this.store.pendingsLenient(RUN_ID)).hasSize(2)
                .allSatisfy(pending -> {
                    assertThat(pending.getCode()).isEqualTo(CreateTaskReferenceResolver.UNRESOLVED_CODE);
                    assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
                    assertThat(pending.isExecuted()).isFalse();
                });
        assertThat(this.store.archivedTypes(RUN_ID)).doesNotContain("confirm_request")
                .allMatch(type -> !type.contains("form"))
                .contains("tool_result");
        assertThat(this.store.pending(RUN_ID, "call-corrected").isTranscriptSegmentRequired()).isTrue();
        verifyNoInteractions(this.taskService);
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(2))
                .chatCompletionStream(any(ChatCompletionRequest.class), any());
    }

    @Test
    void correctedMissingTypeFailsClosedWithoutTypeFormOrNextHop() {
        useRealChatClient();
        com.example.configmgr.ai.form.TaskTypeForm taskTypeForm = mock(com.example.configmgr.ai.form.TaskTypeForm.class);
        this.manager.setTaskTypeForm(taskTypeForm);
        unresolvedThenCorrected(AiToolNames.CREATE_TASK, "{\"defCodes\":[],\"conditions\":{}}");

        chat();

        assertFailedWithoutFollowUp();
        assertOriginalUnresolved();
        PendingToolCall corrected = this.store.pending(RUN_ID, CORRECTED_CALL_ID);
        assertThat(corrected.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
        assertThat(corrected.getCode()).isEqualTo(CreateTaskReferenceResolver.FAILED_CODE);
        verifyNoInteractions(taskTypeForm);
    }

    @Test
    void correctedOtherToolFailsClosedWithoutExecutionOrNextHop() {
        this.properties.getResilience().setTotalBudget(java.time.Duration.ofSeconds(2));
        useRealChatClient();
        unresolvedThenCorrected(AiToolNames.LIST_TASKS, "{}");

        chat();

        assertFailedWithoutFollowUp();
        assertOriginalUnresolved();
        PendingToolCall corrected = this.store.pending(RUN_ID, CORRECTED_CALL_ID);
        assertThat(corrected.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
        assertThat(corrected.getCode()).isEqualTo(CreateTaskReferenceResolver.FAILED_CODE);
        assertThat(corrected.isExecuted()).isFalse();
    }

    @Test
    void correctedMultipleToolsFailClosedWithoutHitl() {
        this.properties.getResilience().setTotalBudget(java.time.Duration.ofSeconds(2));
        useRealChatClient();
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, UNRESOLVED_ARGUMENTS)),
                        Flux.just(toolCallChunk(List.of(
                                new ChatCompletionMessage.ToolCall(CORRECTED_CALL_ID, "function",
                                        new ChatCompletionMessage.ChatCompletionFunction(AiToolNames.CREATE_TASK, ARGUMENTS)),
                                new ChatCompletionMessage.ToolCall("call-other-tool", "function",
                                        new ChatCompletionMessage.ChatCompletionFunction(AiToolNames.LIST_TASKS, "{}"))))));

        chat();

        assertFailedWithoutFollowUp();
        assertOriginalUnresolved();
        PendingToolCall corrected = this.store.pending(RUN_ID, CORRECTED_CALL_ID);
        assertThat(corrected.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
        assertThat(corrected.getCode()).isEqualTo(CreateTaskReferenceResolver.FAILED_CODE);
        PendingToolCall other = this.store.pending(RUN_ID, "call-other-tool");
        assertThat(other.getStatus()).isEqualTo(PendingToolCall.SKIPPED);
        assertThat(other.isExecuted()).isFalse();
    }

    @Test
    void referencesUnresolvedCorrectionWithEmptyConditionsStillFailsClosed() throws Exception {
        useRealChatClient();
        unresolvedThenCorrected(AiToolNames.CREATE_TASK,
                "{\"type\":\"EXPORT\",\"title\":\"raw title\",\"defCodes\":[],\"conditions\":{}}");

        chat();

        assertFailedWithoutFollowUp();
        assertOriginalUnresolved();
        PendingToolCall corrected = this.store.pending(RUN_ID, CORRECTED_CALL_ID);
        assertThat(corrected.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
        assertThat(corrected.getCode()).isEqualTo(CreateTaskReferenceResolver.FAILED_CODE);
        assertTemporaryMarkerAbsent(this.store.get(RUN_ID));
    }

    @Test
    void correctedMissingConditionsFailsClosedWithoutHitlOrThirdCall() throws Exception {
        useRealChatClient();
        unresolvedThenCorrected(AiToolNames.CREATE_TASK,
                "{\"type\":\"EXPORT\",\"title\":\"raw title\",\"defCodes\":[\"CURRENCY\"]}");

        chat();

        assertFailedWithoutFollowUp();
        assertOriginalUnresolved();
        PendingToolCall corrected = this.store.pending(RUN_ID, CORRECTED_CALL_ID);
        assertThat(corrected.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
        assertThat(corrected.getCode()).isEqualTo(CreateTaskReferenceResolver.FAILED_CODE);
        assertThat(corrected.isExecuted()).isFalse();
        assertArchivedToolResult(CORRECTED_CALL_ID, CreateTaskReferenceResolver.FAILED_CODE,
                "本次未创建任务，请稍后重试。");
        assertTemporaryMarkerAbsent(this.store.get(RUN_ID));
    }

    @Test
    void correctedAuthorityFailureDoesNotBlameUserInHistory() throws Exception {
        useRealChatClient();
        when(this.definitionService.findByCode("CURRENCY"))
                .thenThrow(new IllegalStateException("authoritative data read failed"));
        unresolvedThenCorrected(AiToolNames.CREATE_TASK, ARGUMENTS);

        chat();

        assertFailedWithoutFollowUp();
        assertOriginalUnresolved();
        PendingToolCall corrected = this.store.pending(RUN_ID, CORRECTED_CALL_ID);
        assertThat(corrected.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
        assertThat(corrected.getCode()).isEqualTo(CreateTaskReferenceResolver.FAILED_CODE);
        assertThat(corrected.isExecuted()).isFalse();
        assertArchivedToolResult(CORRECTED_CALL_ID, CreateTaskReferenceResolver.FAILED_CODE,
                "本次未创建任务，请稍后重试。");
        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getError()).doesNotContain(ErrorCodes.CREATE_ENTRY_CLARIFICATION_REQUIRED);
        assertThat(snapshot.getMessageJson()).doesNotContain("未能确定配置项或筛选条件，请补充后再试。");
    }

    @Test
    void correctedImportFailureDoesNotAskForFilterConditionsInHistory() throws Exception {
        useRealChatClient();
        unresolvedThenCorrected(AiToolNames.CREATE_TASK, "{\"type\":\"IMPORT\",\"defCodes\":null}");

        chat();

        assertFailedWithoutFollowUp();
        assertOriginalUnresolved();
        PendingToolCall corrected = this.store.pending(RUN_ID, CORRECTED_CALL_ID);
        assertThat(corrected.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
        assertThat(corrected.getCode()).isEqualTo(CreateTaskReferenceResolver.FAILED_CODE);
        assertThat(corrected.isExecuted()).isFalse();
        assertThat(corrected.getArguments()).doesNotContain("conditions");
        assertArchivedToolResult(CORRECTED_CALL_ID, CreateTaskReferenceResolver.FAILED_CODE,
                "本次未创建任务，请稍后重试。");
        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getError()).doesNotContain(ErrorCodes.CREATE_ENTRY_CLARIFICATION_REQUIRED);
        assertThat(snapshot.getMessageJson()).doesNotContain("未能确定配置项或筛选条件，请补充后再试。");
    }

    @Test
    void correctedNullConditionsFailsClosedWithoutHitlOrThirdCall() throws Exception {
        useRealChatClient();
        unresolvedThenCorrected(AiToolNames.CREATE_TASK,
                "{\"type\":\"EXPORT\",\"title\":\"raw title\",\"defCodes\":[\"CURRENCY\"],\"conditions\":null}");

        chat();

        assertFailedWithoutFollowUp();
        assertOriginalUnresolved();
        PendingToolCall corrected = this.store.pending(RUN_ID, CORRECTED_CALL_ID);
        assertThat(corrected.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
        assertThat(corrected.getCode()).isEqualTo(CreateTaskReferenceResolver.FAILED_CODE);
        assertThat(corrected.isExecuted()).isFalse();
        assertTemporaryMarkerAbsent(this.store.get(RUN_ID));
    }

    @Test
    void correctedResolutionFailureReturnsDirectWithoutNextHopOrVisibleToolJson() throws Exception {
        this.properties.getResilience().setTotalBudget(java.time.Duration.ofSeconds(2));
        useRealChatClient();
        unresolvedThenCorrected(AiToolNames.CREATE_TASK,
                "{\"type\":\"EXPORT\",\"defCodes\":null,\"conditions\":{}}");

        chat();

        assertFailedWithoutFollowUp();
        assertOriginalUnresolved();
        PendingToolCall corrected = this.store.pending(RUN_ID, CORRECTED_CALL_ID);
        assertThat(corrected.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
        assertThat(corrected.getCode()).isEqualTo(CreateTaskReferenceResolver.FAILED_CODE);
        assertThat(this.store.get(RUN_ID).getAssistantContent()).isBlank();
        assertTemporaryMarkerAbsent(this.store.get(RUN_ID));
    }

    @Test
    void correctedResolvedPreflightFailureReturnsDirectWithoutNextHop() throws Exception {
        this.properties.getResilience().setTotalBudget(java.time.Duration.ofSeconds(2));
        useRealChatClient();
        ToolPreflightService.PreflightReport failure = new ToolPreflightService.PreflightReport(false,
                Map.of("type", "EXPORT"), List.of(new ToolPreflightService.PreflightReport.Check(
                        "forced preflight failure", false, "corrected preflight must stop")),
                "forced", "", null, "forced-report");
        org.mockito.Mockito.doReturn(failure).when(this.preflight)
                .inspect(org.mockito.ArgumentMatchers.eq(AiToolNames.CREATE_TASK),
                        org.mockito.ArgumentMatchers.eq(ARGUMENTS), any(AiContext.class));
        unresolvedThenCorrected(AiToolNames.CREATE_TASK, ARGUMENTS);
        FrameWire wire;
        try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
                com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
            wire = FrameWire.attachTo(this.registry.of(RUN_ID));
        }

        chat();

        assertFailedWithoutFollowUp();
        assertOriginalUnresolved();
        PendingToolCall corrected = this.store.pending(RUN_ID, CORRECTED_CALL_ID);
        assertThat(corrected.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
        assertThat(corrected.getCode()).isEqualTo(com.example.configmgr.ai.tool.ToolOutcome.CODE_PRECHECK_FAILED);
        assertTemporaryMarkerAbsent(this.store.get(RUN_ID), wire);
    }

    @Test
    void userTextDoesNotManufactureReferencesOrConditions() {
        this.properties.getResilience().setTotalBudget(java.time.Duration.ofSeconds(2));
        useRealChatClient();
        unresolvedThenCorrected(AiToolNames.CREATE_TASK, ARGUMENTS);

        chatWithMessage("cny货币字典");

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(AiContext.fromMap(snapshot.getContext()).getExtra())
                .containsEntry("createEntryCorrectionUsed", true);
        assertOriginalUnresolved();
        PendingToolCall corrected = this.store.pending(RUN_ID, CORRECTED_CALL_ID);
        assertThat(corrected.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(corrected.getArguments()).isEqualTo(ARGUMENTS);
        verifyNoInteractions(this.taskService);
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(2))
                .chatCompletionStream(any(ChatCompletionRequest.class), any());
    }

    @Test
    void correctedExplicitEmptyConditionFieldsFailClosedWithoutHitlOrThirdCall() throws Exception {
        useRealChatClient();
        unresolvedThenCorrected(AiToolNames.CREATE_TASK,
                "{\"type\":\"EXPORT\",\"title\":\"raw title\",\"defCodes\":[\"CURRENCY\"],\"conditions\":{\"fields\":[]}}");

        chat();

        assertFailedWithoutFollowUp();
        assertOriginalUnresolved();
        PendingToolCall corrected = this.store.pending(RUN_ID, CORRECTED_CALL_ID);
        assertThat(corrected.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
        assertThat(corrected.getCode()).isEqualTo(CreateTaskReferenceResolver.FAILED_CODE);
        assertThat(corrected.isExecuted()).isFalse();
        assertTemporaryMarkerAbsent(this.store.get(RUN_ID));
    }

    @Test
    void approvedCorrectionDoesNotMarkLaterNavigateToAsCorrectedBatch() throws Exception {
        useRealChatClient();
        String navigationCall = "call-navigate-after-correction";
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, UNRESOLVED_ARGUMENTS)),
                        Flux.just(toolCallChunk(CORRECTED_CALL_ID, AiToolNames.CREATE_TASK, ARGUMENTS)),
                        Flux.just(toolCallChunk(navigationCall, AiToolNames.NAVIGATE_TO,
                                "{\"page\":\"export\",\"taskId\":42}")));
        FrameWire wire;
        try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
                com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
            wire = FrameWire.attachTo(this.registry.of(RUN_ID));
        }
        chat();
        stubCreatedTask();

        ConfirmGate.Submission submission = submitDecision(RUN_ID, CORRECTED_CALL_ID, true);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        PendingToolCall navigation = this.store.pending(RUN_ID, navigationCall);
        assertThat(navigation.getName()).isEqualTo(AiToolNames.NAVIGATE_TO);
        assertThat(navigation.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(navigation.getKind()).isEqualTo(PendingToolCall.KIND_FRONTEND);
        org.mockito.Mockito.verify(this.taskService).createIdempotent(Task.TaskType.EXPORT, "raw title", RUN_ID);
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(3))
                .chatCompletionStream(any(ChatCompletionRequest.class), any());
        assertTemporaryMarkerAbsent(snapshot, wire);
    }

    @Test
    void importCreateTaskOmitsConditionsAndPassesPreflightIntoHitl() {
        useRealChatClient();
        String arguments = "{\"type\":\"IMPORT\",\"title\":\"raw import title\",\"defCodes\":[]}";
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, arguments)),
                        Flux.just(textChunk("已创建导入任务")));

        chat();

        RunSnapshot suspended = this.store.get(RUN_ID);
        assertThat(suspended.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getKind()).isEqualTo(PendingToolCall.KIND_CONFIRM);
        assertThat(pending.getArguments()).isEqualTo(arguments);
        assertThat(pending.getArguments()).doesNotContain("conditions");
        assertThat(pending.getPreflight()).containsKey("reportHash");
        verifyNoInteractions(this.taskService);
        verifyNoInteractions(this.jobService);

        Task created = new Task();
        created.setId(42L);
        created.setType(Task.TaskType.IMPORT);
        created.setTitle("raw import title");
        created.setCurrentStep("SELECT_DEFS");
        created.setStatus(Task.TaskStatus.ACTIVE);
        created.setItems(List.of());
        when(this.taskService.createIdempotent(Task.TaskType.IMPORT, "raw import title", RUN_ID))
                .thenReturn(new TaskService.CreateOutcome(created, false));
        when(this.taskService.findById(42L)).thenReturn(created);
        when(this.taskService.findByIdRaw(42L)).thenReturn(Optional.of(created));

        ConfirmGate.Submission submission = submitDecision(true);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.DONE);
        org.mockito.Mockito.verify(this.taskService).createIdempotent(Task.TaskType.IMPORT, "raw import title", RUN_ID);
        verifyNoInteractions(this.jobService);
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(2))
                .chatCompletionStream(any(ChatCompletionRequest.class), any());
    }

    @Test
    void rejectedCreateTaskDoesNotCorrectAgainOrExecute() throws Exception {
        useRealChatClient();
        unresolvedThenCorrected(AiToolNames.CREATE_TASK, ARGUMENTS);
        chat();
        assertOriginalUnresolved();
        assertThat(this.store.pending(RUN_ID, CORRECTED_CALL_ID).getStatus()).isEqualTo(PendingToolCall.PENDING);

        ConfirmGate.Submission submission = submitDecision(RUN_ID, CORRECTED_CALL_ID, false);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(2))
                .chatCompletionStream(any(ChatCompletionRequest.class), any());
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.CANCELLED);
        assertThat(this.store.pending(RUN_ID, CORRECTED_CALL_ID).getStatus()).isEqualTo(PendingToolCall.REJECTED);
        assertThat(this.store.archivedTypes(RUN_ID)).containsOnlyOnce("confirm_request");
        verifyNoInteractions(this.taskService);
        verifyNoInteractions(this.jobService);
        assertThat(this.store.ledger(RUN_ID)).noneMatch(record -> AiToolNames.CREATE_TASK.equals(record.get("name"))
                && Boolean.TRUE.equals(record.get("executed")));
        List<Message> settledHistory = this.codec.deserializeAll(this.store.get(RUN_ID).getMessageJson());
        assertThat(settledHistory).filteredOn(AssistantMessage.class::isInstance)
                .map(AssistantMessage.class::cast)
                .allSatisfy(assistant -> assertThat(assistant.getMetadata())
                        .doesNotContainEntry(ResilientChatService.STOPPED_KEY, true));
        assertThat(settledHistory).anyMatch(message -> message instanceof ToolResponseMessage responses
                && responses.getResponses().stream().anyMatch(response -> CORRECTED_CALL_ID.equals(response.id())));
        assertHistoryToolResult(settledHistory, CORRECTED_CALL_ID, "rejected", "REJECTED", "已拒绝，本次未执行。",
                this.store.pending(RUN_ID, CORRECTED_CALL_ID).getResultText());
        assertTemporaryMarkerAbsent(this.store.get(RUN_ID));
        List<Map<String, Object>> frames = FrameWire.normalize(this.store.events(RUN_ID));
        assertThat(frames).filteredOn(frame -> "done".equals(frame.get("type"))).singleElement()
                .satisfies(frame -> assertThat(frame).containsEntry("userStopped", false));
    }

    @Test
    void inlineRejectedCreateTaskDoesNotMarkAssistantStopped() throws Exception {
        this.properties.getPark().setEnabled(false);
        useRealChatClient();
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, ARGUMENTS)));
        FrameWire wire;
        try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
                com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
            wire = FrameWire.attachTo(this.registry.of(RUN_ID));
        }
        ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "inline-reject-stopped-test");
            thread.setDaemon(true);
            return thread;
        });
        try {
            Future<?> driving = executor.submit(() -> chat());
            wire.awaitType("confirm_request", 5000L);
            assertThat(submitDecision(RUN_ID, CALL_ID, false).outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
            driving.get(10, TimeUnit.SECONDS);

            assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.CANCELLED);
            assertThat(this.store.pending(RUN_ID, CALL_ID).getStatus()).isEqualTo(PendingToolCall.REJECTED);
            List<Message> settledHistory = this.codec.deserializeAll(this.store.get(RUN_ID).getMessageJson());
            assertThat(settledHistory).filteredOn(AssistantMessage.class::isInstance)
                    .map(AssistantMessage.class::cast)
                    .allSatisfy(assistant -> assertThat(assistant.getMetadata())
                            .doesNotContainEntry(ResilientChatService.STOPPED_KEY, true));
            verifyNoInteractions(this.taskService);
            verifyNoInteractions(this.jobService);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void cancelledCreateTaskDoesNotCorrectAgainOrExecute() throws Exception {
        useRealChatClient();
        unresolvedThenCorrected(AiToolNames.CREATE_TASK, ARGUMENTS);
        chat();
        assertOriginalUnresolved();
        assertThat(this.store.pending(RUN_ID, CORRECTED_CALL_ID).getStatus()).isEqualTo(PendingToolCall.PENDING);

        try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
                com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
            this.service.cancelParked(RUN_ID);
        }

        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.CANCELLED);
        assertThat(this.store.pending(RUN_ID, CORRECTED_CALL_ID).getStatus()).isEqualTo(PendingToolCall.CANCELLED);
        List<Message> settledHistory = this.codec.deserializeAll(this.store.get(RUN_ID).getMessageJson());
        assertThat(settledHistory).anyMatch(message -> message instanceof AssistantMessage assistant
                && Boolean.TRUE.equals(assistant.getMetadata().get(ResilientChatService.STOPPED_KEY)));
        assertHistoryToolResult(settledHistory, CORRECTED_CALL_ID, "cancelled", "RUN_CANCELLED",
                "本轮已停止，该操作未执行。", this.store.pending(RUN_ID, CORRECTED_CALL_ID).getResultText());
        assertThat(this.store.archivedTypes(RUN_ID)).containsOnlyOnce("confirm_request");
        verifyNoInteractions(this.taskService);
        verifyNoInteractions(this.jobService);
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(2))
                .chatCompletionStream(any(ChatCompletionRequest.class), any());
        assertTemporaryMarkerAbsent(this.store.get(RUN_ID));
    }

    @Test
    void frontendCancelledToolKeepsFrontendCancellationInHistory() throws Exception {
        useRealChatClient();
        unresolvedThenCorrected(AiToolNames.CREATE_TASK, ARGUMENTS);
        chat();
        PendingToolCall pending = this.store.pending(RUN_ID, CORRECTED_CALL_ID);
        pending.setStatus(PendingToolCall.FRONTEND_CANCELLED);
        pending.setOutcome(ToolOutcome.CANCELLED.wire());
        pending.setCode(ToolOutcome.CODE_FRONTEND_CANCELLED);
        pending.setResultText("前端原始放弃回执");
        this.store.putPending(RUN_ID, pending);

        try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
                com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
            this.service.cancelParkedForDecision(RUN_ID);
        }

        List<Message> settledHistory = this.codec.deserializeAll(this.store.get(RUN_ID).getMessageJson());
        assertHistoryToolResult(settledHistory, CORRECTED_CALL_ID, "cancelled", "FRONTEND_CANCELLED",
                "已取消，本次操作未完成。", "前端原始放弃回执");
        assertThat(settledHistory).filteredOn(AssistantMessage.class::isInstance)
                .map(AssistantMessage.class::cast)
                .allSatisfy(assistant -> assertThat(assistant.getMetadata())
                        .doesNotContainEntry(ResilientChatService.STOPPED_KEY, true));
        verifyNoInteractions(this.taskService);
        verifyNoInteractions(this.jobService);
    }

    @Test
    void preflightFailureDoesNotCorrectAgainOrEnterConfirmGate() {
        useRealChatClient();
        String invalid = ARGUMENTS;
        ToolPreflightService.PreflightReport failure = new ToolPreflightService.PreflightReport(false,
                Map.of("type", "EXPORT"), List.of(new ToolPreflightService.PreflightReport.Check(
                        "forced preflight failure", false, "ordinary preflight failure may continue")),
                "forced", "", null, "forced-report");
        org.mockito.Mockito.doReturn(failure).when(this.preflight)
                .inspect(org.mockito.ArgumentMatchers.eq(AiToolNames.CREATE_TASK),
                        org.mockito.ArgumentMatchers.eq(invalid), any(AiContext.class));
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, invalid)),
                        Flux.just(textChunk("预检未通过")));

        chat();

        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
        assertThat(pending.getCode()).isEqualTo(com.example.configmgr.ai.tool.ToolOutcome.CODE_PRECHECK_FAILED);
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.DONE);
        assertThat(this.store.archivedTypes(RUN_ID)).doesNotContain("confirm_request");
        verifyNoInteractions(this.taskService);
        verifyNoInteractions(this.jobService);
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(2))
                .chatCompletionStream(any(ChatCompletionRequest.class), any());
    }

    @Test
    void finalTranscriptReconcilesExistingPendingEntriesWithoutDuplicates() {
        useRealChatClient();
        chat();
        @SuppressWarnings({ "unchecked", "rawtypes" })
        ArgumentCaptor<List<TranscriptEntry>> appended = ArgumentCaptor.forClass((Class) List.class);
        org.mockito.Mockito.verify(this.transcript, org.mockito.Mockito.atLeastOnce()).append(anyString(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), appended.capture(),
                org.mockito.ArgumentMatchers.anyLong());
        List<TranscriptEntry> pendingEntries = appended.getAllValues().stream().flatMap(List::stream)
                .filter(entry -> RUN_ID.equals(entry.runId())).toList();
        when(this.transcript.readPage(anyString(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyLong(), any(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(new ConversationTranscriptStore.ReadPage(pendingEntries, pendingEntries.size(), 1L,
                        null, false, false));
        stubCreatedTask();

        ConfirmGate.Submission submission = submitDecision(true);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        org.mockito.Mockito.verify(this.transcript, org.mockito.Mockito.atLeastOnce()).readPage(anyString(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), any(),
                org.mockito.ArgumentMatchers.anyInt());
        org.mockito.Mockito.verify(this.transcript, org.mockito.Mockito.never()).remove(anyString(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), any(),
                org.mockito.ArgumentMatchers.anyLong());
        for (List<TranscriptEntry> batch : appended.getAllValues()) {
            assertThat(batch).extracting(TranscriptEntry::entryId).doesNotHaveDuplicates();
        }
        List<TranscriptEntry> finalBatch = appended.getAllValues().getLast();
        assertThat(finalBatch).anyMatch(entry -> "assistant".equals(entry.kind())
                && "请先告诉我要导出的配置".equals(entry.text())
                && entry.toolCalls().stream().anyMatch(call -> CALL_ID.equals(call.id())));
        assertThat(finalBatch).noneMatch(entry -> SyntheticMessages.ORIGIN_SYNTHETIC.equals(entry.origin()));
    }

    @Test
    void secondToolReasoningIsDroppedWhenFirstHasNoReasoning() {
        assertSecondToolReasoningIsIsolated(null);
    }

    @Test
    void secondToolReasoningKeepsOnlyFirstReasoning() {
        assertSecondToolReasoningIsIsolated("first-reasoning");
    }

    private void assertSecondToolReasoningIsIsolated(String firstReasoning) {
        useRealChatClient();
        String unresolved = "{\"type\":\"EXPORT\",\"defCodes\":[\"cny货币字典\"],\"conditions\":{}}";
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunkWithReasoning(CALL_ID, AiToolNames.CREATE_TASK, unresolved,
                                firstReasoning)),
                        Flux.just(toolCallChunkWithReasoning(CORRECTED_CALL_ID, AiToolNames.CREATE_TASK, ARGUMENTS,
                                "second-reasoning")),
                        Flux.just(textChunk("已创建任务")));

        chat();

        RunSnapshot suspended = this.store.get(RUN_ID);
        assertThat(suspended.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertOriginalUnresolved();
        assertThat(this.store.pending(RUN_ID, CORRECTED_CALL_ID).getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(String.valueOf(suspended.getAssistantMetadata())).doesNotContain("second-reasoning");
        if (firstReasoning == null) {
            assertThat(suspended.getAssistantMetadata()).doesNotContainKey(ResilientChatService.REASONING_METADATA_KEY);
        } else {
            assertThat(suspended.getAssistantMetadata()).containsEntry(ResilientChatService.REASONING_METADATA_KEY,
                    firstReasoning);
        }
        verifyNoInteractions(this.taskService);

        @SuppressWarnings({ "unchecked", "rawtypes" })
        ArgumentCaptor<List<TranscriptEntry>> appended = ArgumentCaptor.forClass((Class) List.class);
        org.mockito.Mockito.verify(this.transcript, org.mockito.Mockito.atLeastOnce()).append(anyString(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), appended.capture(),
                org.mockito.ArgumentMatchers.anyLong());
        assertThat(appended.getAllValues().stream().flatMap(List::stream))
                .allSatisfy(entry -> assertThat(String.valueOf(entry.reasoning())).doesNotContain("second-reasoning"));

        stubCreatedTask();
        ConfirmGate.Submission submission = submitDecision(RUN_ID, CORRECTED_CALL_ID, true);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        org.mockito.Mockito.verify(this.taskService).createIdempotent(Task.TaskType.EXPORT, "raw title", RUN_ID);
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(3))
                .chatCompletionStream(any(ChatCompletionRequest.class), any());
        List<Message> recovered = this.codec.deserializeAll(this.store.get(RUN_ID).getMessageJson());
        assertThat(recovered).allSatisfy(message -> assertThat(message.getMetadata().toString())
                .doesNotContain("second-reasoning"));
        if (firstReasoning != null) {
            assertThat(recovered).anyMatch(message -> firstReasoning.equals(
                    message.getMetadata().get(ResilientChatService.REASONING_METADATA_KEY)));
        }
        ArgumentCaptor<ChatCompletionRequest> upstream = ArgumentCaptor.forClass(ChatCompletionRequest.class);
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(3))
                .chatCompletionStream(upstream.capture(), any());
        assertThat(upstream.getAllValues().stream().flatMap(request -> request.messages().stream()))
                .allSatisfy(message -> assertThat(String.valueOf(message.reasoningContent()))
                        .doesNotContain("second-reasoning"));
        if (firstReasoning != null) {
            assertThat(upstream.getAllValues().stream().flatMap(request -> request.messages().stream()))
                    .anyMatch(message -> firstReasoning.equals(message.reasoningContent()));
        }
    }

    @Test
    void tamperedPendingExportDraftIsRejectedWithoutLaunch() {
        this.resumeService = null;
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setSessionId(SESSION_ID);
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
                com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
            this.store.save(snapshot);
        }
        ExportFilterDraftStore.Draft current = new ExportFilterDraftStore.Draft(List.of(
                new ExportJobInput.Item("CURRENCY", Map.of("code", "CNY"))), 1L);
        String fingerprint = ToolPreflightService.exportFingerprint(42L, current.items());
        when(this.exportDraftStore.read(SESSION_ID, RUN_ID)).thenReturn(current);
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-start-export");
        pending.setName(AiToolNames.START_EXPORT);
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setStatus(PendingToolCall.PENDING);
        pending.setArguments(ToolPreflightService.confirmedExportArguments("{\"taskId\":42}", current)
                .replace(fingerprint, "sha256:tampered"));
        try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
                com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
            this.store.putPending(RUN_ID, pending);
        }
        ExportJobInput submitted = new ExportJobInput(42L, current.items(), current.revision(), fingerprint);

        assertThatExceptionOfType(RunContextRefresher.ExportFilterDraftWriteException.class)
                .isThrownBy(() -> {
                    try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
                            com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
                        this.gate.submitDecision(RUN_ID, "call-start-export", true, "approved", submitted);
                    }
                })
                .withCauseInstanceOf(IllegalArgumentException.class);

        assertThat(this.store.pending(RUN_ID, "call-start-export").getStatus()).isEqualTo(PendingToolCall.PENDING);
        org.mockito.Mockito.verify(this.exportDraftStore, org.mockito.Mockito.never())
                .write(anyString(), anyString(), any());
        verifyNoInteractions(this.exportLaunchService);
    }

    @Test
    void confirmRequestPassesCompleteEditedInputToGate() throws Exception {
        ConfirmGate controllerGate = mock(ConfirmGate.class);
        RunStore controllerStore = mock(RunStore.class);
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-start-export");
        pending.setName(AiToolNames.START_EXPORT);
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setStatus(PendingToolCall.PENDING);
        pending.setArguments("{\"taskId\":42}");
        when(controllerStore.pendingLenient(RUN_ID, "call-start-export")).thenReturn(pending);
        when(controllerStore.instanceId()).thenReturn("test-instance");
        ExportJobInput edited = new ExportJobInput(42L, List.of(new ExportJobInput.Item("CURRENCY",
                Map.of("code", "USD"))), 7L, "sha256:edited");
        when(controllerGate.submitDecision(org.mockito.ArgumentMatchers.eq(RUN_ID),
                org.mockito.ArgumentMatchers.eq("call-start-export"), org.mockito.ArgumentMatchers.eq(true),
                org.mockito.ArgumentMatchers.eq("approved"), any(ExportJobInput.class)))
                .thenReturn(new ConfirmGate.Submission(ConfirmGate.Outcome.ACCEPTED, pending, false, null,
                        ConfirmGate.ResumeTrigger.notApplicable()));
        AiController controller = new AiController(mock(AiAvailability.class), null, null, null, null, null, null,
                controllerGate, controllerStore, this.registry, this.cancellations, null, null, this.mapper,
                this.properties, null, null);
        ReflectionTestUtils.setField(controller, "inputSanitizer", new InputSanitizer());
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
        ConfirmRequest request = new ConfirmRequest(RUN_ID, "call-start-export", true, "approved", null, edited);

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/ai/confirm")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content(this.mapper.writeValueAsString(request)))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());

        ArgumentCaptor<ExportJobInput> forwarded = ArgumentCaptor.forClass(ExportJobInput.class);
        org.mockito.Mockito.verify(controllerGate).submitDecision(org.mockito.ArgumentMatchers.eq(RUN_ID),
                org.mockito.ArgumentMatchers.eq("call-start-export"), org.mockito.ArgumentMatchers.eq(true),
                org.mockito.ArgumentMatchers.eq("approved"), forwarded.capture());
        assertThat(forwarded.getValue().items()).singleElement().satisfies(item -> {
            assertThat(item.defCode()).isEqualTo("CURRENCY");
            assertThat(item.conditions()).containsEntry("code", "USD");
        });
        assertThat(forwarded.getValue().revision()).isEqualTo(7L);
        assertThat(forwarded.getValue().fingerprint()).isEqualTo("sha256:edited");
    }

    @Test
    void exportCorrectionKeepsOriginalTextAndStartExportHitl() throws Exception {
        this.properties.getPark().setEnabled(false);
        Task ready = new Task();
        ready.setId(42L);
        ready.setType(Task.TaskType.EXPORT);
        ready.setTitle("raw title");
        ready.setCurrentStep("EXPORT");
        ready.setStatus(Task.TaskStatus.ACTIVE);
        TaskItem item = new TaskItem();
        item.setDefCode("CURRENCY");
        item.setStatus("READY");
        ready.setItems(List.of(item));
        when(this.taskService.findById(42L)).thenReturn(ready);
        when(this.taskService.findByIdRaw(42L)).thenReturn(Optional.of(ready));
        when(this.jobService.findTask(42L)).thenReturn(Optional.of(ready));
        when(this.jobService.latestPrecheck(42L)).thenReturn(Optional.empty());
        Job started = new Job();
        started.setId(9L);
        started.setTaskId(42L);
        started.setJobType(Job.JobType.EXPORT);
        started.setStatus(Job.JobStatus.RUNNING);
        when(this.exportLaunchService.launch(any(ExportJobInput.class))).thenReturn(started);
        when(this.exportSchemaService.schemaFor("CURRENCY")).thenReturn(List.of(
                new ExportFilterDefinition("code", "货币代码", ExportFilterControl.EXACT_TEXT, null, false),
                new ExportFilterDefinition("name", "货币名称", ExportFilterControl.FUZZY_TEXT, null, false)));
        AtomicLong draftRevision = new AtomicLong();
        AtomicReference<ExportFilterDraftStore.Draft> currentDraft = new AtomicReference<>();
        AtomicReference<String> submittedFingerprint = new AtomicReference<>();
        when(this.exportDraftStore.write(anyString(), anyString(), any())).thenAnswer(invocation -> {
            ExportFilterDraftStore.Draft written = new ExportFilterDraftStore.Draft(
                    invocation.getArgument(2, List.class), draftRevision.incrementAndGet());
            currentDraft.set(written);
            return written;
        });
        when(this.exportDraftStore.read(anyString(), anyString())).thenAnswer(invocation -> currentDraft.get());
        when(this.exportDraftStore.confirm(anyString(), anyString(), anyString()))
                .thenAnswer(invocation -> currentDraft.get());
        when(this.exportDraftStore.readConfirmed(anyString(), anyString()))
                .thenAnswer(invocation -> currentDraft.get());
        PendingToolCall created = new PendingToolCall();
        created.setToolCallId("call-create-export");
        created.setName(AiToolNames.CREATE_TASK);
        created.setKind(PendingToolCall.KIND_CONFIRM);
        created.setStatus(PendingToolCall.EXECUTED);
        created.setOutcome(com.example.configmgr.ai.tool.ToolOutcome.OK.wire());
        created.setArguments("{\"type\":\"EXPORT\"}");
        created.setCreatedTaskId(42L);
        created.setExecuted(true);
        created.setResolvedAtMs(System.currentTimeMillis());
        this.store.putPending(RUN_ID, created);
        when(this.streamSpec.chatResponse()).thenAnswer(invocation -> Flux.just(response("准备导出")));
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk("call-start-export", AiToolNames.START_EXPORT,
                                "{\"taskId\":42}")),
                        Flux.just(textChunk("已启动导出")));
        AiChatRequest request = new AiChatRequest(SESSION_ID, "Start the export",
                new AiChatRequest.Context("export", "EXPORT", "EXPORT", 42L, "ACTIVE", Map.of()), null, null);
        FrameWire wire;
        try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
                com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
            wire = FrameWire.attachTo(this.registry.of(RUN_ID));
        }
        ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "export-correction-test");
            thread.setDaemon(true);
            return thread;
        });
        try {
            Future<RunSnapshot> driving = executor.submit(() -> {
                try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
                        com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
                    this.service.chat(RUN_ID, request, this.registry.of(RUN_ID));
                    return this.store.get(RUN_ID);
                }
            });
            wire.awaitType("confirm_request", 5000L);
            submittedFingerprint.set(ToolPreflightService.exportFingerprint(42L, currentDraft.get().items()));
            try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
                    com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
                ExportJobInput edited = new ExportJobInput(42L, List.of(new ExportJobInput.Item("CURRENCY",
                        Map.of("code", "USD"))), 1L, submittedFingerprint.get());
                assertThat(this.gate.submitDecision(RUN_ID, "call-start-export", true, "approved", edited).outcome())
                        .isEqualTo(ConfirmGate.Outcome.ACCEPTED);
            }
            assertThat(driving.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(RunSnapshot.DONE);
        } finally {
            executor.shutdownNow();
        }

        ArgumentCaptor<ExportJobInput> launched = ArgumentCaptor.forClass(ExportJobInput.class);
        org.mockito.Mockito.verify(this.exportLaunchService).launch(launched.capture());
        assertThat(launched.getValue().items()).singleElement().satisfies(launchedItem -> {
            assertThat(launchedItem.defCode()).isEqualTo("CURRENCY");
            assertThat(launchedItem.conditions()).containsEntry("code", "USD");
        });
        assertThat(launched.getValue().revision()).isEqualTo(2L);
        assertThat(launched.getValue().fingerprint()).isNotEqualTo(submittedFingerprint.get())
                .isEqualTo(ToolPreflightService.exportFingerprint(42L, launched.getValue().items()));
        org.mockito.Mockito.verify(this.jobService, org.mockito.Mockito.never())
                .createAndStart(42L, Job.JobType.EXPORT);
        org.mockito.Mockito.verify(this.taskService, org.mockito.Mockito.never())
                .createIdempotent(any(), anyString(), anyString());
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(2))
                .chatCompletionStream(any(ChatCompletionRequest.class), any());
        @SuppressWarnings({ "unchecked", "rawtypes" })
        ArgumentCaptor<List<TranscriptEntry>> appended = ArgumentCaptor.forClass((Class) List.class);
        org.mockito.Mockito.verify(this.transcript, org.mockito.Mockito.atLeastOnce()).append(anyString(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), appended.capture(),
                org.mockito.ArgumentMatchers.anyLong());
        List<TranscriptEntry> entries = appended.getAllValues().stream().flatMap(List::stream).toList();
        assertThat(entries).anyMatch(entry -> "assistant".equals(entry.kind())
                && "准备导出".equals(entry.text())
                && entry.toolCalls().stream().anyMatch(call -> "call-start-export".equals(call.id())));
        assertThat(entries).noneMatch(entry -> SyntheticMessages.ORIGIN_SYNTHETIC.equals(entry.origin()));
    }

    @Test
    void predecessorDoneDoesNotPolluteDirectCreateTaskInNewRun() {
        useRealChatClient();
        String predecessorRun = "run-predecessor-done";
        String currentRun = "run-current-direct-create";
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(textChunk("前驱正文")),
                        Flux.just(toolCallChunkWithText(CALL_ID, AiToolNames.CREATE_TASK, ARGUMENTS, "当前正文")),
                        Flux.just(textChunk("已创建任务")));
        chat(predecessorRun, Map.of());
        RunSnapshot predecessor = this.store.get(predecessorRun);
        assertThat(predecessor.getStatus()).isEqualTo(RunSnapshot.DONE);
        Map<String, Object> reused = new java.util.LinkedHashMap<>(
                AiContext.fromMap(predecessor.getContext()).getExtra());
        reused.put("createEntryCorrectionPrefix", "前驱正文");
        reused.put(CorrectionPrefixes.EXPORT_CORRECTION_PREFIX_KEY, "前驱正文");
        reused.put(CorrectionPrefixes.PARKED_FULL_TEXT_KEY, "前驱正文");
        reused.put(CorrectionPrefixes.PENDING_SEGMENT_KEY, "前驱正文");

        chat(currentRun, reused);

        RunSnapshot suspended = this.store.get(currentRun);
        assertThat(suspended.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(suspended.getAssistantContent()).isEqualTo("当前正文");
        assertThat(suspended.getInFlightToolCalls()).singleElement().satisfies(call ->
                assertThat(call.getArguments()).isEqualTo(ARGUMENTS));
        stubCreatedTask(currentRun);
        ConfirmGate.Submission submission = submitDecision(currentRun, true);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        RunSnapshot done = this.store.get(currentRun);
        assertThat(done.getStatus()).isEqualTo(RunSnapshot.DONE);
        assertThat(done.getFinalText()).isEqualTo("已创建任务");
        List<AssistantMessage> toolAssistants = this.codec.deserializeAll(done.getMessageJson()).stream()
                .filter(AssistantMessage.class::isInstance).map(AssistantMessage.class::cast)
                .filter(AssistantMessage::hasToolCalls).toList();
        assertThat(AiContext.fromMap(done.getContext()).getExtra())
                .doesNotContainKeys("createEntryCorrectionUsed", "exportCorrectionUsed", "createEntryCorrectionPrefix",
                        CorrectionPrefixes.EXPORT_CORRECTION_PREFIX_KEY, CorrectionPrefixes.PARKED_FULL_TEXT_KEY,
                        CorrectionPrefixes.PENDING_SEGMENT_KEY);
        assertThat(toolAssistants).singleElement().satisfies(assistant -> {
            assertThat(assistant.getText()).isEqualTo("当前正文");
            assertThat(assistant.getToolCalls()).singleElement().satisfies(call ->
                    assertThat(call.arguments()).isEqualTo(ARGUMENTS));
        });
        org.mockito.Mockito.verify(this.taskService).createIdempotent(Task.TaskType.EXPORT, "raw title", currentRun);
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(3))
                .chatCompletionStream(any(ChatCompletionRequest.class), any());
        @SuppressWarnings({ "unchecked", "rawtypes" })
        ArgumentCaptor<List<TranscriptEntry>> appended = ArgumentCaptor.forClass((Class) List.class);
        org.mockito.Mockito.verify(this.transcript, org.mockito.Mockito.atLeastOnce()).append(anyString(),
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), appended.capture(),
                org.mockito.ArgumentMatchers.anyLong());
        for (List<TranscriptEntry> batch : appended.getAllValues()) {
            assertThat(batch).extracting(TranscriptEntry::entryId).doesNotHaveDuplicates();
        }
        List<TranscriptEntry> currentEntries = appended.getAllValues().stream().flatMap(List::stream)
                .filter(entry -> currentRun.equals(entry.runId())).toList();
        List<TranscriptEntry> finalEntries = appended.getAllValues().getLast().stream()
                .filter(entry -> currentRun.equals(entry.runId())).toList();
        assertThat(currentEntries).anyMatch(entry -> "assistant".equals(entry.kind()) && !entry.toolCalls().isEmpty()
                && "当前正文".equals(entry.text()));
        assertThat(finalEntries).filteredOn(entry -> "assistant".equals(entry.kind()) && !entry.toolCalls().isEmpty())
                .singleElement().satisfies(entry -> assertThat(entry.toolCalls()).singleElement().satisfies(call ->
                        assertThat(call.arguments()).isEqualTo(ARGUMENTS)));
        assertThat(currentEntries).allSatisfy(entry -> assertThat(String.valueOf(entry.text())).doesNotContain("前驱正文"));
    }

    private void assertArchivedToolResult(String toolCallId, String code, String userText) {
        Map<String, Object> frame = FrameWire.normalize(this.store.events(RUN_ID)).stream()
                .filter(item -> "tool_result".equals(item.get("type"))
                        && toolCallId.equals(String.valueOf(item.get("toolCallId"))))
                .findFirst().orElseThrow();
        assertThat(frame).containsEntry("userTextCode", code);
        assertThat(frame.get("result")).isEqualTo(userText);
    }

    private void assertHistoryToolResult(List<Message> history, String toolCallId, String outcome, String code,
                                         String userText, String modelText) throws Exception {
        ToolResponseMessage.ToolResponse response = history.stream()
                .filter(ToolResponseMessage.class::isInstance)
                .map(ToolResponseMessage.class::cast)
                .flatMap(message -> message.getResponses().stream())
                .filter(item -> toolCallId.equals(item.id()))
                .findFirst().orElseThrow();
        ToolResultEnvelope envelope = this.mapper.readValue(response.responseData(), ToolResultEnvelope.class);
        assertThat(envelope.outcome()).isEqualTo(outcome);
        assertThat(envelope.code()).isEqualTo(code);
        if (modelText != null) {
            assertThat(envelope.message()).isEqualTo(modelText);
        }
        assertThat(ToolResultUserText.userTextCode(response.name(), envelope.code(), envelope.target())).isEqualTo(code);
        assertThat(ToolResultUserText.forUser(response.name(), envelope.code(), envelope.message(), envelope.target()))
                .isEqualTo(userText);
    }

    private void seedCompletedReadForCorrection(String toolCallId, String name) {
        long now = System.currentTimeMillis();
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(toolCallId);
        pending.setName(name);
        pending.setKind(PendingToolCall.KIND_BACKEND);
        pending.setStatus(PendingToolCall.EXECUTED);
        pending.setOutcome(ToolOutcome.OK.wire());
        pending.setExecuted(true);
        pending.setArguments("{}");
        pending.setResultText("{\"ok\":true}");
        pending.setRequestedAtMs(now);
        pending.setResolvedAtMs(now);
        pending.setExecutedAtMs(now);
        this.store.putPending(RUN_ID, pending);
        try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
                     com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
            this.store.appendLedger(RUN_ID, pending, pending.getResultText());
        }
    }

    private void unresolvedThenCorrected(String name, String arguments) {
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, UNRESOLVED_ARGUMENTS)),
                        Flux.just(toolCallChunk(CORRECTED_CALL_ID, name, arguments)));
    }

    private void assertOriginalUnresolved() {
        PendingToolCall original = this.store.pending(RUN_ID, CALL_ID);
        assertThat(original.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
        assertThat(original.getCode()).isEqualTo(CreateTaskReferenceResolver.UNRESOLVED_CODE);
        assertThat(original.isExecuted()).isFalse();
        assertThat(original.isTranscriptSegmentRequired()).isFalse();
    }

    private void assertTemporaryMarkerAbsent(RunSnapshot snapshot) throws Exception {
        assertThat(AiContext.fromMap(snapshot.getContext()).getExtra()).doesNotContainKey("createEntryCorrection");
        assertThat(snapshot.getMessageJson()).doesNotContain("\"createEntryCorrection\":true");
    }

    private void assertTemporaryMarkerAbsent(RunSnapshot snapshot, FrameWire wire) throws Exception {
        assertTemporaryMarkerAbsent(snapshot);
        assertThat(this.mapper.writeValueAsString(wire.frames())).doesNotContain("\"createEntryCorrection\":true");
    }

    private void assertFailedWithoutFollowUp() {
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.FAILED);
        assertThat(this.store.archivedTypes(RUN_ID)).doesNotContain("confirm_request")
                .allMatch(type -> !type.contains("form"));
        verifyNoInteractions(this.taskService);
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(2))
                .chatCompletionStream(any(ChatCompletionRequest.class), any());
    }

    private void useRealChatClient() {
        ProviderRuntime runtime = new ProviderRuntime(7L, "openai", "test-model", "http://placeholder",
                "/chat/completions", "7|fp|u|p", OpenAiChatOptions.builder().model("test-model").build(), this.api,
                this.model, ChatClient.builder(this.model).build());
        when(this.providerRegistry.current()).thenReturn(runtime);
        when(this.providerRegistry.tryCurrent()).thenReturn(Optional.of(runtime));
        when(this.providerRegistry.forRequest(any(), any(), any())).thenReturn(runtime);
        when(this.providerRegistry.forFrozenRequest(any(), any(), any(), any(),
                org.mockito.ArgumentMatchers.anyBoolean(), any(), any())).thenReturn(runtime);
    }

    private void chat() {
        chat(RUN_ID, Map.of());
    }

    private void chatWithMessage(String message) {
        AiChatRequest request = new AiChatRequest(SESSION_ID, message,
                new AiChatRequest.Context("tasks", null, null, null, Map.of()), null, null);
        try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
                com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
            this.service.chat(RUN_ID, request, this.registry.of(RUN_ID));
        }
    }

    private void chat(String runId, Map<String, Object> extra) {
        AiChatRequest request = new AiChatRequest(SESSION_ID, "Create an export task",
                new AiChatRequest.Context("tasks", null, null, null, extra), null, null);
        try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
                com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
            this.service.chat(runId, request, this.registry.of(runId));
        }
    }

    private ConfirmGate.Submission submitDecision(boolean approved) {
        return submitDecision(RUN_ID, approved);
    }

    private ConfirmGate.Submission submitDecision(String runId, boolean approved) {
        return submitDecision(runId, CALL_ID, approved);
    }

    private ConfirmGate.Submission submitDecision(String runId, String callId, boolean approved) {
        try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
                com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
            return this.gate.submitDecision(runId, callId, approved, approved ? "approved" : "rejected");
        }
    }

    private void stubCreatedTask() {
        stubCreatedTask(RUN_ID);
    }

    private void stubCreatedTask(String runId) {
        Task created = new Task();
        created.setId(42L);
        created.setType(Task.TaskType.EXPORT);
        created.setTitle("raw title");
        created.setCurrentStep("SELECT_DEFS");
        created.setStatus(Task.TaskStatus.ACTIVE);
        created.setItems(List.of());
        when(this.taskService.createIdempotent(Task.TaskType.EXPORT, "raw title", runId))
                .thenReturn(new TaskService.CreateOutcome(created, false));
        when(this.taskService.findById(42L)).thenReturn(created);
        when(this.taskService.findByIdRaw(42L)).thenReturn(Optional.of(created));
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

    private static ChatResponse response(String text) {
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content(text).build(),
                org.springframework.ai.chat.metadata.ChatGenerationMetadata.builder().finishReason("stop").build())));
    }

    private static ChatCompletionChunk textChunk(String text) {
        ChatCompletionMessage delta = new ChatCompletionMessage(text, ChatCompletionMessage.Role.ASSISTANT, null,
                null, null, null, null, null, null);
        ChatCompletionChunk.ChunkChoice choice = new ChatCompletionChunk.ChunkChoice(ChatCompletionFinishReason.STOP,
                0, delta, null);
        return new ChatCompletionChunk("cmpl-create-entry-done", List.of(choice), 1750000000L, "test-model", null,
                null, "chat.completion.chunk", null);
    }

    private static ChatCompletionChunk reasoningOnlyChunk(String reasoning) {
        ChatCompletionMessage delta = new ChatCompletionMessage("", ChatCompletionMessage.Role.ASSISTANT, null,
                null, null, null, null, null, reasoning);
        ChatCompletionChunk.ChunkChoice choice = new ChatCompletionChunk.ChunkChoice(ChatCompletionFinishReason.STOP,
                0, delta, null);
        return new ChatCompletionChunk("cmpl-create-entry-reasoning-only", List.of(choice), 1750000000L, "test-model",
                null, null, "chat.completion.chunk", null);
    }

    private static ChatCompletionChunk contentFilteredChunk() {
        ChatCompletionMessage delta = new ChatCompletionMessage("", ChatCompletionMessage.Role.ASSISTANT, null,
                null, null, null, null, null, null);
        ChatCompletionChunk.ChunkChoice choice = new ChatCompletionChunk.ChunkChoice(
                ChatCompletionFinishReason.CONTENT_FILTER, 0, delta, null);
        return new ChatCompletionChunk("cmpl-create-entry-content-filter", List.of(choice), 1750000000L, "test-model",
                null, null, "chat.completion.chunk", null);
    }

    private static ChatCompletionChunk toolCallChunkWithReasoning(String callId, String name, String arguments,
                                                                  String reasoning) {
        ChatCompletionMessage.ToolCall toolCall = new ChatCompletionMessage.ToolCall(callId, "function",
                new ChatCompletionMessage.ChatCompletionFunction(name, arguments));
        ChatCompletionMessage delta = new ChatCompletionMessage("", ChatCompletionMessage.Role.ASSISTANT, null,
                null, List.of(toolCall), null, null, null, reasoning);
        ChatCompletionChunk.ChunkChoice choice = new ChatCompletionChunk.ChunkChoice(
                ChatCompletionFinishReason.TOOL_CALLS, 0, delta, null);
        return new ChatCompletionChunk("cmpl-create-entry-reasoning", List.of(choice), 1750000000L, "test-model",
                null, null, "chat.completion.chunk", null);
    }

    private static ChatCompletionChunk toolCallChunkWithText(String callId, String name, String arguments, String text) {
        ChatCompletionMessage.ToolCall toolCall = new ChatCompletionMessage.ToolCall(callId, "function",
                new ChatCompletionMessage.ChatCompletionFunction(name, arguments));
        ChatCompletionMessage delta = new ChatCompletionMessage(text, ChatCompletionMessage.Role.ASSISTANT, null,
                null, List.of(toolCall), null, null, null, null);
        ChatCompletionChunk.ChunkChoice choice = new ChatCompletionChunk.ChunkChoice(
                ChatCompletionFinishReason.TOOL_CALLS, 0, delta, null);
        return new ChatCompletionChunk("cmpl-create-entry", List.of(choice), 1750000000L, "test-model", null,
                null, "chat.completion.chunk", null);
    }

    private static ChatCompletionChunk toolCallChunk(String callId, String name, String arguments) {
        return toolCallChunkWithText(callId, name, arguments, "");
    }

    private static ChatCompletionChunk toolCallChunk(List<ChatCompletionMessage.ToolCall> toolCalls) {
        ChatCompletionMessage delta = new ChatCompletionMessage("", ChatCompletionMessage.Role.ASSISTANT, null,
                null, toolCalls, null, null, null, null);
        ChatCompletionChunk.ChunkChoice choice = new ChatCompletionChunk.ChunkChoice(
                ChatCompletionFinishReason.TOOL_CALLS, 0, delta, null);
        return new ChatCompletionChunk("cmpl-create-entry-batch", List.of(choice), 1750000000L, "test-model",
                null, null, "chat.completion.chunk", null);
    }
}
