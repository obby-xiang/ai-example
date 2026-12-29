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
import com.example.configmgr.ai.gate.SpToolCallingManagerTestFactory;
import com.example.configmgr.ai.gate.ToolPreflightServiceTestFactory;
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
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CreateEntryHitlProtectionTest {

    private static final String RUN_ID = "run-create-entry-hitl";

    private static final String SESSION_ID = "s-create-entry-hitl";

    private static final String CALL_ID = "call-create-entry";

    private static final String READ_CALL_ID = "call-list-config-defs";


    private static final String DEF_040 = "MERP_HTAX_SS_040";

    private static final String DEF_050 = "MERP_HTAX_SS_050";

    private static final String DEF_140 = "MERP_HTAX_SS_140";


    private static final String ARGUMENTS = "{\"type\":\"EXPORT\",\"title\":\"raw title\",\"defCodes\":[\"CURRENCY\"],"
            + "\"conditions\":{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"CNY\"}]}}";

    private final InMemoryRunStore store = new InMemoryRunStore(true) {
        @Override
        public java.util.Set<String> sessionRunIds(String sessionId) {
            return java.util.Set.of();
        }
    };

    private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

    private final MessageJsonCodec codec = new MessageJsonCodec();

    private final RunRegistry registry = TestRunRegistryFactory.create(this.store, null);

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

    private final ExportFilterOptionService exportOptionService = mock(ExportFilterOptionService.class);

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
                                new SlotDefinition.SlotOption("N", "无效")),
                        enumField("taxType", "税种类型",
                                new SlotDefinition.SlotOption("VAT", "增值税"),
                                new SlotDefinition.SlotOption("PURCHASE", "采购")))),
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
        this.preflight = org.mockito.Mockito.spy(ToolPreflightServiceTestFactory.create(this.jobService,
                mock(TaskFileRepository.class), this.definitionService));
        this.preflight.setExportFilterSchemaService(this.exportSchemaService);
        this.preflight.setExportFilterConditionValidator(new ExportFilterConditionValidator(
                this.exportSchemaService, this.exportOptionService));
        when(this.exportSchemaService.schemaFor(any(), eq("CURRENCY"))).thenReturn(List.of(
                new ExportFilterDefinition("code", "货币代码", ExportFilterControl.EXACT_TEXT, null, false)));
        when(this.exportSchemaService.schemaFor(any(), eq(DEF_040))).thenReturn(List.of(
                new ExportFilterDefinition("taxCalcCommunityCode", "计税单元", ExportFilterControl.MULTI_SELECT,
                        null, false),
                new ExportFilterDefinition("taxSystemType", "税务体系类型", ExportFilterControl.EXACT_TEXT,
                        null, false),
                new ExportFilterDefinition("enableFlag", "有效标识", ExportFilterControl.EXACT_TEXT,
                        null, false),
                new ExportFilterDefinition("taxType", "税种类型", ExportFilterControl.MULTI_SELECT,
                        "static:MERP_HTAX_SS_040.taxType", false)));
        when(this.exportSchemaService.schemaFor(any(), eq(DEF_050))).thenReturn(List.of(
                new ExportFilterDefinition("enableFlag", "有效标识", ExportFilterControl.EXACT_TEXT,
                        null, false),
                new ExportFilterDefinition("taxCategoryType", "税种类型", ExportFilterControl.EXACT_TEXT,
                        null, false)));
        when(this.exportOptionService.options("static:MERP_HTAX_SS_040.taxType")).thenReturn(List.of(
                Map.of("value", "VAT", "label", "增值税"),
                Map.of("value", "PURCHASE", "label", "采购")));
        when(this.exportSchemaService.schemaFor(any(), eq(DEF_140))).thenReturn(List.of(
                new ExportFilterDefinition("taxCalcCommunityCode", "计税单元", ExportFilterControl.MULTI_SELECT,
                        null, false),
                new ExportFilterDefinition("taxRuleCode", "税则编码", ExportFilterControl.EXACT_TEXT, null, false)));
        this.preflight.setExportFilterOptionService(mock(ExportFilterOptionService.class));
        this.preflight.setExportFilterDraftStore(this.exportDraftStore);
        this.manager = SpToolCallingManagerTestFactory.create(this.store, this.registry, this.gate, toolRegistry,
                this.codec, this.beacon, this.cancellations, new ToolResultLimiter(this.properties), List.of(),
                preflight, null, null, null, this.properties);
        this.manager.setExportFilterDraftStore(this.exportDraftStore);
        CreateTaskReferenceResolver referenceResolver = new CreateTaskReferenceResolver(definitionCatalog(),
                this.definitionService, this.dataRows, new com.example.configmgr.export.filter.TaxUnitCatalog(),
                new ExportFilterConditionValidator(this.exportSchemaService, this.exportOptionService));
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
        when(this.definitionService.findAll()).thenReturn(List.of(currency, regime));
        ConfigDataRow cny = new ConfigDataRow();
        cny.setRowKey("CNY");
        when(this.dataRows.findRow("CURRENCY", "GLOBAL", null, "CNY")).thenReturn(Optional.of(cny));
        manager.setContextRefresher(new RunContextRefresher(this.taskService));
        ReflectionTestUtils.setField(manager, "transcript", this.transcript);
        this.model = new ReasoningAwareOpenAiChatModel(this.api,
                OpenAiChatOptions.builder().model("test-model").build(), manager, RetryTemplate.defaultInstance(),
                ObservationRegistry.NOOP, 7L);
        this.service = new ResilientChatService(this.providerRegistry, this.chatMemory, this.codec, this.store,
                this.registry, toolRegistry, mock(ContextBuilder.class), this.sessionService, this.properties,
                this.cancellations, this.beacon, this.watchdogExecutor);
        when(this.transcript.isAppended(anyString(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyLong(), any(), org.mockito.ArgumentMatchers.anyLong()))
                .thenReturn(true);
        when(this.transcript.readPage(anyString(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyLong(), any(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(ConversationTranscriptStore.ReadPage.EMPTY);
        ReflectionTestUtils.setField(this.service, "transcript", this.transcript);
        this.service.setTaskSlotResolver(new TaskSlotResolver());
        ThreadPoolTaskExecutor suspendExecutor = mock(ThreadPoolTaskExecutor.class);
        org.mockito.Mockito.doAnswer(invocation -> {
            invocation.getArgument(0, Runnable.class).run();
            return null;
        }).when(suspendExecutor).execute(any(Runnable.class));
        this.resumeService = new ResumeService(this.store, this.registry, this.codec, this.service, manager,
                suspendExecutor, this.properties, this.cancellations,
                new ToolResultLimiter(this.properties));
        this.resumeService.setContextRefresher(new RunContextRefresher(this.taskService));
        this.resumeService.setTaskSlotResolver(new TaskSlotResolver());
        stubFluentChain();
        when(this.cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.cancellations.onCancel(anyString(), any())).thenReturn(() -> {
        });
        when(this.chatMemory.get(anyString())).thenReturn(List.of());
        when(this.sessionService.hasExistingSession(anyString())).thenReturn(true);
        when(this.providerRegistry.target(org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn(Optional.of(new AiConfigService.ChatTarget(
                        new AiConfigService.ResolvedProvider(7L, "openai", "http://placeholder",
                                "/chat/completions", "test-model", "sk-test-0123456789", "fp", false),
                        "test-model")));
        when(this.providerRegistry.isUserParamsAllowed()).thenReturn(true);
        ProviderRuntime runtime = new ProviderRuntime(7L, "openai", "test-model", "http://placeholder",
                "/chat/completions", "7|fp|u|p", OpenAiChatOptions.builder().model("test-model").build(),
                this.api, model, this.chatClient);
        when(this.providerRegistry.current()).thenReturn(runtime);
        when(this.providerRegistry.tryCurrent()).thenReturn(Optional.of(runtime));
        when(this.providerRegistry.forRequest(any(), any(), any())).thenReturn(runtime);
        when(this.providerRegistry.target(any(), anyString())).thenReturn(Optional.of(new AiConfigService.ChatTarget(
                new AiConfigService.ResolvedProvider(7L, "openai", "http://placeholder", "/chat/completions",
                        "test-model", "sk-test-0123456789", "fp", false), "test-model")));
        when(this.providerRegistry.forFrozenRequest(any(), any(), any(), any(),
                org.mockito.ArgumentMatchers.anyBoolean(), any())).thenReturn(runtime);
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
    void unknownTaxUnitValueIsDiscardedAndParksWithoutCorrection() {
        useRealChatClient();
        String arguments = "{\"type\":\"EXPORT\",\"title\":\"raw title\",\"defCodes\":[\"税制配置\"],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\","
                + "\"value\":[\"Synthetic Tax Unit 000\"]}]}}";
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, arguments)),
                        Flux.just(textChunk("已创建任务")));

        chat();

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getArguments()).contains("\"defCodes\":[\"MERP_HTAX_SS_040\"]")
                .contains("\"conditions\":{}").doesNotContain("Synthetic Tax Unit 000");
        assertThat(pending.getConditionPrefillAudit().get("originalConditions")).asString()
                .contains("Synthetic Tax Unit 000");
        assertThat(pending.getConditionPrefillAudit().get("discarded")).asString()
                .contains("TAX_UNIT_VALUE", "AMBIGUOUS");
        assertThat(this.store.archivedTypes(RUN_ID)).containsOnlyOnce("confirm_request");
        verifyNoInteractions(this.taskService);
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(1))
                .chatCompletionStream(any(ChatCompletionRequest.class), any());

        stubCreatedTask();
        ConfirmGate.Submission submission = submitDecision(RUN_ID, CALL_ID, true);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        org.mockito.Mockito.verify(this.taskService).createIdempotent(Task.TaskType.EXPORT, "raw title", RUN_ID);
    }

    @Test
    void toolHopReasoningIsRestoredWhenAggregatedMetadataIsEmpty() {
        useRealChatClient();
        String arguments = "{\"type\":\"EXPORT\",\"title\":\"raw title\",\"defCodes\":[\"税制配置\"],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\","
                + "\"value\":[\"Synthetic Tax Unit 000\"]}]}}";
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(reasoningDeltaChunk("DIAG-REASONING-B"),
                                toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, arguments)),
                        Flux.just(textChunk("已创建任务")));

        chat();

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(snapshot.getAssistantMetadata()).as("聚合 metadata 为空时用当前捕获的 B 恢复")
                .containsEntry("reasoningContent", "DIAG-REASONING-B");

        stubCreatedTask();
        submitDecision(RUN_ID, CALL_ID, true);
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(2))
                .chatCompletionStream(any(ChatCompletionRequest.class), any());
    }

    @Test
    void normalSettledToolHopDoesNotRestorePreviousReasoningIntoSecondParkedResponse() {
        useRealChatClient();
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(reasoningDeltaChunk("第一响应思考"),
                                toolCallChunk(READ_CALL_ID, AiToolNames.LIST_CONFIG_DEFS, "{}")),
                        Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, ARGUMENTS)));

        chat();

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(reasoningMetadata(snapshot)).as("第二响应没有 reasoning，A2 不得继承第一响应内容")
                .isIn(null, "");
        List<Message> history = this.codec.deserializeAll(snapshot.getMessageJson());
        assertThat(history).as("第一响应的读取工具已正常 settle 并进入历史")
                .anyMatch(message -> message instanceof AssistantMessage assistant
                        && assistant.getToolCalls().stream().anyMatch(call -> READ_CALL_ID.equals(call.id())));
    }

    @Test
    void lateReasoningAfterSettledToolHopIsNotRestoredIntoSecondParkedResponse() {
        useRealChatClient();
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(reasoningDeltaChunk("第一响应思考头"),
                                toolCallChunk(READ_CALL_ID, AiToolNames.LIST_CONFIG_DEFS, "{}"),
                                reasoningDeltaChunk("第一响应思考尾")),
                        Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, ARGUMENTS)));

        chat();

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(reasoningMetadata(snapshot)).as("settle 后到达的上一响应 reasoning 不得进入第二响应")
                .isIn(null, "");
    }

    @Test
    void settledToolHopKeepsExistingMetadataWhenOldReasoningSharesExistingPrefix() {
        useRealChatClient();
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(reasoningDeltaChunk("R-head-old"),
                                toolCallChunk(READ_CALL_ID, AiToolNames.LIST_CONFIG_DEFS, "{}")),
                        Flux.just(toolCallChunkWithReasoning(CALL_ID, AiToolNames.CREATE_TASK, ARGUMENTS,
                                "R-head")));

        chat();

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(reasoningMetadata(snapshot))
                .as("settle 后不写；已存在的聚合 metadata 即使与旧响应同前缀也必须原样保留")
                .isEqualTo("R-head");
    }

    @Test
    void retrySeededOldReasoningAfterSettledToolHopIsNotRestoredIntoLaterPark() {
        useRealChatClient();
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(reasoningDeltaChunk("R1-OLD-REASONING"),
                                toolCallChunk(READ_CALL_ID, AiToolNames.LIST_CONFIG_DEFS, "{}")),
                        Flux.just(textChunk("")),
                        Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, ARGUMENTS)));

        chat();

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(reasoningMetadata(snapshot))
                .as("上一 attempt 已正常 settle，retry seed 的旧全文不得回填到后续 park")
                .isIn(null, "");
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(3))
                .chatCompletionStream(any(ChatCompletionRequest.class), any());
    }

    private static Object reasoningMetadata(RunSnapshot snapshot) {
        return snapshot.getAssistantMetadata() == null ? null
                : snapshot.getAssistantMetadata().get("reasoningContent");
    }

    private static ChatCompletionChunk reasoningDeltaChunk(String reasoning) {
        ChatCompletionMessage delta = new ChatCompletionMessage("", ChatCompletionMessage.Role.ASSISTANT, null,
                null, null, null, null, null, reasoning);
        ChatCompletionChunk.ChunkChoice choice = new ChatCompletionChunk.ChunkChoice(null, 0, delta, null);
        return new ChatCompletionChunk("cmpl-diagnostic-reasoning", List.of(choice), 1750000000L, "test-model",
                null, null, "chat.completion.chunk", null);
    }

    @Test
    void enumLabelsCanonicalizeAcrossBothConfigurationsWithoutCorrection() {
        useRealChatClient();
        String arguments = "{\"type\":\"EXPORT\",\"title\":\"raw title\","
                + "\"defCodes\":[\"MERP_HTAX_SS_040\",\"MERP_HTAX_SS_050\"],"
                + "\"conditions\":{\"fields\":["
                + "{\"defCode\":\"MERP_HTAX_SS_040\",\"fieldCode\":\"taxSystemType\","
                + "\"operator\":\"EQ\",\"value\":\"间接税\"},"
                + "{\"defCode\":\"MERP_HTAX_SS_040\",\"fieldCode\":\"enableFlag\",\"operator\":\"EQ\",\"value\":\"有效\"},"
                + "{\"defCode\":\"MERP_HTAX_SS_050\",\"fieldCode\":\"enableFlag\",\"operator\":\"EQ\",\"value\":\"有效\"},"
                + "{\"defCode\":\"MERP_HTAX_SS_050\",\"fieldCode\":\"taxCategoryType\","
                + "\"operator\":\"EQ\",\"value\":\"增值税\"}]}}";
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, arguments)),
                        Flux.just(textChunk("已创建任务")));

        chat();

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getArguments())
                .contains("\"value\":\"ITX\"").contains("\"value\":\"VAT\"")
                .contains("\"defCode\":\"MERP_HTAX_SS_040\"")
                .contains("\"defCode\":\"MERP_HTAX_SS_050\"")
                .doesNotContain("间接税", "增值税", "有效");
        assertThat(pending.getArguments())
                .contains("\"fieldCode\":\"enableFlag\",\"operator\":\"EQ\",\"value\":\"Y\"");
        verifyNoInteractions(this.taskService);
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(1))
                .chatCompletionStream(any(ChatCompletionRequest.class), any());

        stubCreatedTask();
        ConfirmGate.Submission submission = submitDecision(RUN_ID, CALL_ID, true);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        org.mockito.Mockito.verify(this.taskService).createIdempotent(Task.TaskType.EXPORT, "raw title", RUN_ID);
    }

    @Test
    void knownDefinitionWithInvalidFieldStillParksAndCreatesWithoutPrefill() {
        useRealChatClient();
        String arguments = "{\"type\":\"EXPORT\",\"title\":\"raw title\",\"defCodes\":[\"MERP_HTAX_SS_040\"],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"taxUnitCode\",\"operator\":\"IN\","
                + "\"value\":[\"TU0001\",\"TU0002\"]}]}}";
        ArgumentCaptor<ChatCompletionRequest> requests = ArgumentCaptor.forClass(ChatCompletionRequest.class);
        when(this.api.chatCompletionStream(requests.capture(), any()))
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
        assertThat(audit.get("discarded")).asString().contains("EXPORT_FILTER", "NOT_IN_FIXED_SCHEMA");
        assertThat(audit).containsEntry("hasDroppedConditions", true);
        assertThat(pending.getPreflight().get("conditionSummary")).isEqualTo("未识别到有效的筛选条件");

        stubCreatedTask();
        ConfirmGate.Submission submission = submitDecision(RUN_ID, CALL_ID, true);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        org.mockito.Mockito.verify(this.taskService).createIdempotent(Task.TaskType.EXPORT, "raw title", RUN_ID);
        ToolResultEnvelope modelEnvelope = modelToolEnvelope(requests, 1, CALL_ID);
        assertThat(modelEnvelope.target())
                .containsEntry("taskId", "42")
                .containsEntry("conditionSummary", "未识别到有效的筛选条件");
        assertThat(modelEnvelope.toJson()).doesNotContain("taxUnitCode", "TU0001", "TU0002");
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
        assertThat(pending.getConditionPrefillAudit()).containsEntry("hasDroppedConditions", false);
        assertThat(pending.getPreflight().get("conditionSummary"))
                .isEqualTo("计税单元：0021");
        assertThat(this.store.archivedTypes(RUN_ID)).containsOnlyOnce("confirm_request");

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
        assertThat(pending.getConditionPrefillAudit()).containsEntry("hasDroppedConditions", false);
        assertThat(pending.getPreflight().get("conditionSummary"))
                .isEqualTo("税则编码：RULE001");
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
        assertThat(pending.getConditionPrefillAudit()).containsEntry("hasDroppedConditions", false);
        assertThat(pending.getPreflight().get("conditionSummary"))
                .isEqualTo("计税单元：0001");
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
        ArgumentCaptor<ChatCompletionRequest> requests = ArgumentCaptor.forClass(ChatCompletionRequest.class);
        when(this.api.chatCompletionStream(requests.capture(), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, ARGUMENTS)),
                        Flux.just(textChunk("已创建任务")));

        chat();

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getConditionPrefillAudit()).isEmpty();
        assertThat(pending.getPreflight().get("conditionSummary"))
                .isEqualTo("货币代码：CNY");
        assertThat(this.store.archivedTypes(RUN_ID)).contains("confirm_request");
        verifyNoInteractions(this.taskService);

        stubCreatedTask();
        ConfirmGate.Submission submission = submitDecision(RUN_ID, CALL_ID, true);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        org.mockito.Mockito.verify(this.taskService).createIdempotent(Task.TaskType.EXPORT, "raw title", RUN_ID);
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(2))
                .chatCompletionStream(any(ChatCompletionRequest.class), any());
        ToolResultEnvelope modelEnvelope = modelToolEnvelope(requests, 1, CALL_ID);
        assertThat(modelEnvelope.target())
                .containsEntry("taskId", "42")
                .containsEntry("conditionSummary", "货币代码：CNY");
    }

    @Test
    void mixedValidAndDroppedConditionsProducePartialSummaryAndDroppedAuditFlag() {
        useRealChatClient();
        String arguments = "{\"type\":\"EXPORT\",\"title\":\"raw title\",\"defCodes\":[\"MERP_HTAX_SS_040\"],"
                + "\"conditions\":{\"fields\":["
                + "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]},"
                + "{\"fieldCode\":\"taxUnitCode\",\"operator\":\"IN\",\"value\":[\"TU0001\"]}]}}";
        ArgumentCaptor<ChatCompletionRequest> requests = ArgumentCaptor.forClass(ChatCompletionRequest.class);
        when(this.api.chatCompletionStream(requests.capture(), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, arguments)),
                        Flux.just(textChunk("已创建任务")));

        chat();

        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getArguments()).contains("\"fieldCode\":\"taxCalcCommunityCode\"")
                .contains("\"value\":[\"0021\"]").doesNotContain("taxUnitCode", "TU0001");
        assertThat(pending.getConditionPrefillAudit()).containsEntry("hasDroppedConditions", true);
        String conditionSummary = "计税单元：0021；部分条件不合法，未予采纳";
        assertThat(pending.getPreflight().get("conditionSummary")).isEqualTo(conditionSummary);
        assertThat(this.store.archivedTypes(RUN_ID)).contains("confirm_request");

        stubCreatedTask();
        ConfirmGate.Submission submission = submitDecision(RUN_ID, CALL_ID, true);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        org.mockito.Mockito.verify(this.taskService).createIdempotent(Task.TaskType.EXPORT, "raw title", RUN_ID);
        org.mockito.Mockito.verify(this.preflight, org.mockito.Mockito.times(2))
                .inspect(org.mockito.ArgumentMatchers.eq(AiToolNames.CREATE_TASK), anyString(),
                        any(AiContext.class), any(), any(), org.mockito.ArgumentMatchers.eq(true));
        ToolResultEnvelope modelEnvelope = modelToolEnvelope(requests, 1, CALL_ID);
        assertThat(modelEnvelope.target())
                .containsEntry("taskId", "42")
                .containsEntry("conditionSummary", conditionSummary);
        assertThat(modelEnvelope.target().get("conditionSummary").toString())
                .doesNotContain("taxUnitCode", "TU0001");
        assertThat(modelEnvelope.toJson()).doesNotContain("taxUnitCode", "TU0001");
    }

    @Test
    void partialTaxUnitArrayKeepsValidSubsetWithPartialSummaryAndDroppedAuditFlag() {
        useRealChatClient();
        String arguments = "{\"type\":\"EXPORT\",\"title\":\"raw title\",\"defCodes\":[\"MERP_HTAX_SS_040\"],"
                + "\"conditions\":{\"fields\":["
                + "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\","
                + "\"value\":[\"0021\",\"0031\",\"8848\",\"0041\"]}]}}";
        ArgumentCaptor<ChatCompletionRequest> requests = ArgumentCaptor.forClass(ChatCompletionRequest.class);
        when(this.api.chatCompletionStream(requests.capture(), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, arguments)),
                        Flux.just(textChunk("已创建任务")));

        chat();

        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getArguments())
                .contains("\"fieldCode\":\"taxCalcCommunityCode\"", "\"operator\":\"IN\"",
                        "\"value\":[\"0021\",\"0031\",\"0041\"]")
                .doesNotContain("8848");
        assertThat(pending.getConditionPrefillAudit()).containsEntry("hasDroppedConditions", true);
        assertThat(pending.getConditionPrefillAudit().get("originalConditions")).asString().contains("8848");
        assertThat(pending.getConditionPrefillAudit().get("discarded")).asString()
                .contains("TAX_UNIT_VALUE", "NOT_FOUND", "8848");
        String conditionSummary = "计税单元：0021、0031、0041；部分条件不合法，未予采纳";
        assertThat(pending.getPreflight().get("conditionSummary")).isEqualTo(conditionSummary);
        assertThat(this.store.archivedTypes(RUN_ID)).contains("confirm_request");

        stubCreatedTask();
        ConfirmGate.Submission submission = submitDecision(RUN_ID, CALL_ID, true);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        org.mockito.Mockito.verify(this.taskService).createIdempotent(Task.TaskType.EXPORT, "raw title", RUN_ID);
        org.mockito.Mockito.verify(this.preflight, org.mockito.Mockito.times(2))
                .inspect(org.mockito.ArgumentMatchers.eq(AiToolNames.CREATE_TASK), anyString(),
                        any(AiContext.class), any(), any(), org.mockito.ArgumentMatchers.eq(true));
        ToolResultEnvelope modelEnvelope = modelToolEnvelope(requests, 1, CALL_ID);
        assertThat(modelEnvelope.target())
                .containsEntry("taskId", "42")
                .containsEntry("conditionSummary", conditionSummary);
        assertThat(modelEnvelope.toJson()).doesNotContain("8848");
    }

    @Test
    void genericMultiSelectMixedOptionsKeepsCanonicalSubsetWithPartialSummaryAndDroppedAuditFlag() {
        useRealChatClient();
        String arguments = "{\"type\":\"EXPORT\",\"title\":\"raw title\",\"defCodes\":[\"MERP_HTAX_SS_040\"],"
                + "\"conditions\":{\"fields\":["
                + "{\"fieldCode\":\"taxType\",\"operator\":\"IN\","
                + "\"value\":[\"增值税\",\"BAD\",\"VAT\",\"采购\"]}]}}";
        ArgumentCaptor<ChatCompletionRequest> requests = ArgumentCaptor.forClass(ChatCompletionRequest.class);
        when(this.api.chatCompletionStream(requests.capture(), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, arguments)),
                        Flux.just(textChunk("已创建任务")));

        chat();

        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getArguments())
                .contains("\"fieldCode\":\"taxType\"", "\"operator\":\"IN\"",
                        "\"value\":[\"VAT\",\"PURCHASE\"]")
                .doesNotContain("BAD", "增值税");
        assertThat(pending.getConditionPrefillAudit()).containsEntry("hasDroppedConditions", true);
        assertThat(pending.getConditionPrefillAudit().get("originalConditions")).asString().contains("BAD");
        assertThat(pending.getConditionPrefillAudit().get("discarded")).asString()
                .contains("ENUM_VALUE", "BAD");
        String conditionSummary = "税种类型：VAT、PURCHASE；部分条件不合法，未予采纳";
        assertThat(pending.getPreflight().get("conditionSummary")).isEqualTo(conditionSummary);
        assertThat(this.store.archivedTypes(RUN_ID)).contains("confirm_request");

        stubCreatedTask();
        ConfirmGate.Submission submission = submitDecision(RUN_ID, CALL_ID, true);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        org.mockito.Mockito.verify(this.taskService).createIdempotent(Task.TaskType.EXPORT, "raw title", RUN_ID);
        ToolResultEnvelope modelEnvelope = modelToolEnvelope(requests, 1, CALL_ID);
        assertThat(modelEnvelope.target())
                .containsEntry("taskId", "42")
                .containsEntry("conditionSummary", conditionSummary);
        assertThat(modelEnvelope.toJson()).doesNotContain("BAD", "增值税");
    }

    @Test
    void genericMultiSelectAllInvalidOptionsOmitsFieldAndReportsNoValidFilters() {
        useRealChatClient();
        String arguments = "{\"type\":\"EXPORT\",\"title\":\"raw title\",\"defCodes\":[\"MERP_HTAX_SS_040\"],"
                + "\"conditions\":{\"fields\":["
                + "{\"fieldCode\":\"taxType\",\"operator\":\"IN\",\"value\":[\"BAD\",\"NOPE\"]}]}}";
        ArgumentCaptor<ChatCompletionRequest> requests = ArgumentCaptor.forClass(ChatCompletionRequest.class);
        when(this.api.chatCompletionStream(requests.capture(), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, arguments)),
                        Flux.just(textChunk("已创建任务")));

        chat();

        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getArguments()).contains("\"conditions\":{}")
                .doesNotContain("taxType", "BAD", "NOPE");
        assertThat(pending.getConditionPrefillAudit()).containsEntry("hasDroppedConditions", true);
        assertThat(pending.getConditionPrefillAudit().get("originalConditions")).asString()
                .contains("BAD", "NOPE");
        assertThat(pending.getPreflight().get("conditionSummary")).isEqualTo("未识别到有效的筛选条件");
        assertThat(this.store.archivedTypes(RUN_ID)).contains("confirm_request");

        stubCreatedTask();
        ConfirmGate.Submission submission = submitDecision(RUN_ID, CALL_ID, true);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        org.mockito.Mockito.verify(this.taskService).createIdempotent(Task.TaskType.EXPORT, "raw title", RUN_ID);
        ToolResultEnvelope modelEnvelope = modelToolEnvelope(requests, 1, CALL_ID);
        assertThat(modelEnvelope.target())
                .containsEntry("taskId", "42")
                .containsEntry("conditionSummary", "未识别到有效的筛选条件");
        assertThat(modelEnvelope.toJson()).doesNotContain("taxType", "BAD", "NOPE");
    }

    @Test
    void duplicateEquivalentCanonicalEntriesAreDeduplicatedWithPartialSummarySuffixOnce() throws Exception {
        useRealChatClient();
        String entry = "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\","
                + "\"value\":[\"0021\",\"0031\",\"8848\",\"0041\"]}";
        String arguments = "{\"type\":\"EXPORT\",\"title\":\"raw title\",\"defCodes\":[\"MERP_HTAX_SS_040\"],"
                + "\"conditions\":{\"fields\":[" + entry + "," + entry + "]}}";
        ArgumentCaptor<ChatCompletionRequest> requests = ArgumentCaptor.forClass(ChatCompletionRequest.class);
        when(this.api.chatCompletionStream(requests.capture(), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, arguments)),
                        Flux.just(textChunk("已创建任务")));

        chat();

        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        JsonNode canonical = this.mapper.readTree(pending.getArguments());
        JsonNode fields = canonical.path("conditions").path("fields");
        assertThat(fields).hasSize(1);
        assertThat(fields.get(0).path("fieldCode").asText()).isEqualTo("taxCalcCommunityCode");
        assertThat(fields.get(0).path("operator").asText()).isEqualTo("IN");
        assertThat(fields.get(0).path("value").toString()).isEqualTo("[\"0021\",\"0031\",\"0041\"]");
        assertThat(pending.getArguments()).doesNotContain("8848");
        assertThat(pending.getConditionPrefillAudit()).containsEntry("hasDroppedConditions", true);
        assertThat(pending.getConditionPrefillAudit().get("originalConditions")).asString()
                .contains("\"value\":[\"0021\",\"0031\",\"8848\",\"0041\"]");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> discarded = (List<Map<String, Object>>) pending.getConditionPrefillAudit()
                .get("discarded");
        assertThat(discarded).hasSize(2);
        assertThat(discarded).extracting(item -> item.get("fieldIndex")).containsExactly(0, 1);
        assertThat(discarded).extracting(item -> item.get("kind")).containsOnly("TAX_UNIT_VALUE");
        assertThat(discarded).extracting(item -> item.get("reason")).containsOnly("NOT_FOUND");
        assertThat(discarded).extracting(item -> String.valueOf(item.get("originalCondition")))
                .allMatch(value -> value.contains("8848"));
        String conditionSummary = "计税单元：0021、0031、0041；部分条件不合法，未予采纳";
        assertThat(pending.getPreflight().get("conditionSummary")).isEqualTo(conditionSummary);
        assertThat(conditionSummary).containsOnlyOnce("计税单元").containsOnlyOnce("部分条件不合法");
        ToolPreflightService.PreflightReport canonicalReplay = this.preflight.inspect(AiToolNames.CREATE_TASK,
                pending.getArguments(), AiContext.empty(), ToolPreflightService.ExportStepPolicy.EXPORT_ONLY,
                this.preflight.newSchemaSnapshotContext(), true);
        assertThat(canonicalReplay.conditionSummary()).isEqualTo(conditionSummary);
        assertThat(pending.getPreflight().get("reportHash")).isEqualTo(canonicalReplay.reportHash());
        ObjectNode duplicateArguments = (ObjectNode) canonical.deepCopy();
        ArrayNode duplicateFields = (ArrayNode) duplicateArguments.path("conditions").path("fields");
        duplicateFields.add(duplicateFields.get(0).deepCopy());
        ToolPreflightService.PreflightReport duplicateReplay = this.preflight.inspect(AiToolNames.CREATE_TASK,
                duplicateArguments.toString(), AiContext.empty(),
                ToolPreflightService.ExportStepPolicy.EXPORT_ONLY, this.preflight.newSchemaSnapshotContext(), true);
        assertThat(duplicateReplay.conditionSummary())
                .isEqualTo("计税单元：0021、0031、0041；计税单元：0021、0031、0041；部分条件不合法，未予采纳");
        assertThat(duplicateReplay.reportHash()).isNotEqualTo(canonicalReplay.reportHash());
        assertThat(this.store.archivedTypes(RUN_ID)).contains("confirm_request");

        stubCreatedTask();
        ConfirmGate.Submission submission = submitDecision(RUN_ID, CALL_ID, true);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        org.mockito.Mockito.verify(this.taskService).createIdempotent(Task.TaskType.EXPORT, "raw title", RUN_ID);
        ToolResultEnvelope modelEnvelope = modelToolEnvelope(requests, 1, CALL_ID);
        assertThat(modelEnvelope.target())
                .containsEntry("taskId", "42")
                .containsEntry("conditionSummary", conditionSummary);
        assertThat(modelEnvelope.toJson()).doesNotContain("8848");
    }

    @Test
    void fullyValidDuplicateEntriesAreDeduplicatedWithoutDroppedSuffix() throws Exception {
        useRealChatClient();
        String entry = "{\"fieldCode\":\"taxType\",\"operator\":\"IN\",\"value\":[\"VAT\"]}";
        String arguments = "{\"type\":\"EXPORT\",\"title\":\"raw title\",\"defCodes\":[\"MERP_HTAX_SS_040\"],"
                + "\"conditions\":{\"fields\":[" + entry + "," + entry + "]}}";
        ArgumentCaptor<ChatCompletionRequest> requests = ArgumentCaptor.forClass(ChatCompletionRequest.class);
        when(this.api.chatCompletionStream(requests.capture(), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, arguments)),
                        Flux.just(textChunk("已创建任务")));

        chat();

        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        JsonNode fields = this.mapper.readTree(pending.getArguments()).path("conditions").path("fields");
        assertThat(fields).hasSize(1);
        assertThat(fields.get(0).path("fieldCode").asText()).isEqualTo("taxType");
        assertThat(fields.get(0).path("value").toString()).isEqualTo("[\"VAT\"]");
        assertThat(pending.getConditionPrefillAudit()).isEmpty();
        String conditionSummary = "税种类型：VAT";
        assertThat(pending.getPreflight().get("conditionSummary")).isEqualTo(conditionSummary);
        ToolPreflightService.PreflightReport canonicalReplay = this.preflight.inspect(AiToolNames.CREATE_TASK,
                pending.getArguments(), AiContext.empty(), ToolPreflightService.ExportStepPolicy.EXPORT_ONLY,
                this.preflight.newSchemaSnapshotContext(), false);
        assertThat(canonicalReplay.conditionSummary()).isEqualTo(conditionSummary);
        assertThat(pending.getPreflight().get("reportHash")).isEqualTo(canonicalReplay.reportHash());

        stubCreatedTask();
        ConfirmGate.Submission submission = submitDecision(RUN_ID, CALL_ID, true);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        org.mockito.Mockito.verify(this.taskService).createIdempotent(Task.TaskType.EXPORT, "raw title", RUN_ID);
        ToolResultEnvelope modelEnvelope = modelToolEnvelope(requests, 1, CALL_ID);
        assertThat(modelEnvelope.target())
                .containsEntry("taskId", "42")
                .containsEntry("conditionSummary", conditionSummary);
    }

    @Test
    void allInvalidDuplicateEntriesStillClearConditionsAndKeepDiscardedAudit() throws Exception {
        useRealChatClient();
        String entry = "{\"fieldCode\":\"taxType\",\"operator\":\"IN\",\"value\":[\"BAD\"]}";
        String arguments = "{\"type\":\"EXPORT\",\"title\":\"raw title\",\"defCodes\":[\"MERP_HTAX_SS_040\"],"
                + "\"conditions\":{\"fields\":[" + entry + "," + entry + "]}}";
        ArgumentCaptor<ChatCompletionRequest> requests = ArgumentCaptor.forClass(ChatCompletionRequest.class);
        when(this.api.chatCompletionStream(requests.capture(), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, arguments)),
                        Flux.just(textChunk("已创建任务")));

        chat();

        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getArguments()).contains("\"conditions\":{}").doesNotContain("taxType", "BAD");
        assertThat(pending.getConditionPrefillAudit()).containsEntry("hasDroppedConditions", true);
        assertThat(pending.getConditionPrefillAudit().get("originalConditions")).asString().contains("BAD");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> discarded = (List<Map<String, Object>>) pending.getConditionPrefillAudit()
                .get("discarded");
        assertThat(discarded).hasSize(2);
        assertThat(discarded).extracting(item -> item.get("fieldIndex")).containsExactly(0, 1);
        assertThat(discarded).extracting(item -> item.get("kind")).containsOnly("ENUM_VALUE");
        assertThat(discarded).extracting(item -> item.get("reason")).containsOnly("NOT_FOUND");
        assertThat(pending.getPreflight().get("conditionSummary")).isEqualTo("未识别到有效的筛选条件");
        assertThat(this.store.archivedTypes(RUN_ID)).contains("confirm_request");

        stubCreatedTask();
        ConfirmGate.Submission submission = submitDecision(RUN_ID, CALL_ID, true);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        org.mockito.Mockito.verify(this.taskService).createIdempotent(Task.TaskType.EXPORT, "raw title", RUN_ID);
        ToolResultEnvelope modelEnvelope = modelToolEnvelope(requests, 1, CALL_ID);
        assertThat(modelEnvelope.target())
                .containsEntry("taskId", "42")
                .containsEntry("conditionSummary", "未识别到有效的筛选条件");
    }

    @Test
    void importCreateTaskLeavesDuplicateConditionsUnchangedAndHasNoSummary() throws Exception {
        useRealChatClient();
        String entry = "{\"fieldCode\":\"taxType\",\"operator\":\"IN\",\"value\":[\"BAD\"]}";
        String arguments = "{\"taskType\":\"IMPORT\",\"title\":\"raw title\",\"defCodes\":[\"MERP_HTAX_SS_040\"],"
                + "\"conditions\":{\"fields\":[" + entry + "," + entry + "]}}";
        ArgumentCaptor<ChatCompletionRequest> requests = ArgumentCaptor.forClass(ChatCompletionRequest.class);
        when(this.api.chatCompletionStream(requests.capture(), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, arguments)),
                        Flux.just(textChunk("已创建任务")));

        chat();

        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        JsonNode fields = this.mapper.readTree(pending.getArguments()).path("conditions").path("fields");
        assertThat(fields).hasSize(2);
        assertThat(pending.getConditionPrefillAudit()).isEmpty();
        assertThat(pending.getPreflight().get("conditionSummary")).isNull();
        Task created = new Task();
        created.setId(43L);
        created.setType(Task.TaskType.IMPORT);
        created.setTitle("raw title");
        created.setCurrentStep("UPLOAD");
        created.setStatus(Task.TaskStatus.ACTIVE);
        created.setItems(List.of());
        when(this.taskService.createIdempotent(Task.TaskType.IMPORT, "raw title", RUN_ID))
                .thenReturn(new TaskService.CreateOutcome(created, false));
        when(this.taskService.findById(43L)).thenReturn(created);
        when(this.taskService.findByIdRaw(43L)).thenReturn(Optional.of(created));

        ConfirmGate.Submission submission = submitDecision(RUN_ID, CALL_ID, true);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        org.mockito.Mockito.verify(this.taskService).createIdempotent(Task.TaskType.IMPORT, "raw title", RUN_ID);
        ToolResultEnvelope modelEnvelope = modelToolEnvelope(requests, 1, CALL_ID);
        assertThat(modelEnvelope.target()).doesNotContainKey("conditionSummary");
    }

    @Test
    void importCreateTaskModelEnvelopeDoesNotAddConditionSummary() {
        useRealChatClient();
        String arguments = "{\"taskType\":\"IMPORT\",\"title\":\"raw title\",\"defCodes\":[]}";
        ArgumentCaptor<ChatCompletionRequest> requests = ArgumentCaptor.forClass(ChatCompletionRequest.class);
        when(this.api.chatCompletionStream(requests.capture(), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, arguments)),
                        Flux.just(textChunk("已创建任务")));

        chat();

        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getConditionPrefillAudit()).isEmpty();
        assertThat(pending.getPreflight().get("conditionSummary")).isNull();
        Task created = new Task();
        created.setId(43L);
        created.setType(Task.TaskType.IMPORT);
        created.setTitle("raw title");
        created.setCurrentStep("UPLOAD");
        created.setStatus(Task.TaskStatus.ACTIVE);
        created.setItems(List.of());
        when(this.taskService.createIdempotent(Task.TaskType.IMPORT, "raw title", RUN_ID))
                .thenReturn(new TaskService.CreateOutcome(created, false));
        when(this.taskService.findById(43L)).thenReturn(created);
        when(this.taskService.findByIdRaw(43L)).thenReturn(Optional.of(created));

        ConfirmGate.Submission submission = submitDecision(RUN_ID, CALL_ID, true);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        org.mockito.Mockito.verify(this.taskService).createIdempotent(Task.TaskType.IMPORT, "raw title", RUN_ID);
        ToolResultEnvelope modelEnvelope = modelToolEnvelope(requests, 1, CALL_ID);
        assertThat(modelEnvelope.target()).doesNotContainKey("conditionSummary");
        assertThat(modelEnvelope.toJson()).doesNotContain("conditionSummary");
    }

    @Test
    void modelEnvelopeOmitsBlankConditionSummary() {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(CALL_ID);
        pending.setName(AiToolNames.CREATE_TASK);
        pending.setArguments("{\"taskType\":\"EXPORT\"}");
        pending.setStatus(PendingToolCall.PENDING);
        pending.setOutcome(ToolOutcome.OK.wire());
        pending.setPreflight(Map.of("conditionSummary", "   "));

        String modelJson = ReflectionTestUtils.invokeMethod(this.manager, "modelData", pending, "已创建导出任务");

        ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(modelJson);
        assertThat(envelope.target()).doesNotContainKey("conditionSummary");
        assertThat(envelope.toJson()).doesNotContain("conditionSummary");
    }

    @Test
    void emptyDefinitionAndConditionStillParkForSelectionWithoutClarification() {
        useRealChatClient();
        String arguments = "{\"type\":\"EXPORT\",\"title\":\"未确定配置\",\"defCodes\":[],\"conditions\":{}}";
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, arguments)));

        chat();

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(snapshot.getError()).isNull();
        assertThat(this.store.archivedTypes(RUN_ID)).contains("confirm_request");
        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getArguments()).contains("\"defCodes\":[]");
        verifyNoInteractions(this.taskService);
    }

    @Test
    void pureTaxUnitReferenceCreatesDraftWithoutClarificationFailure() {
        useRealChatClient();
        String arguments = "{\"type\":\"EXPORT\",\"title\":\"0021导出\",\"defCodes\":[\"0021\"],\"conditions\":{}}";
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, arguments)));

        chat();

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(snapshot.getError()).isNull();
        assertThat(snapshot.getFinalText()).isNullOrEmpty();
        assertThat(this.store.archivedTypes(RUN_ID)).contains("confirm_request");
        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getCode()).isNull();
        assertThat(pending.getArguments()).contains("\"defCodes\":[]")
                .contains("taxCalcCommunityCode").contains("0021");
        verifyNoInteractions(this.taskService);
        org.mockito.Mockito.verify(this.api).chatCompletionStream(any(ChatCompletionRequest.class), any());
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
    void userTextDoesNotManufactureReferencesOrConditions() {
        this.properties.getResilience().setTotalBudget(java.time.Duration.ofSeconds(2));
        useRealChatClient();
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, ARGUMENTS)));

        chatWithMessage("cny货币字典");

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getArguments()).isEqualTo(ARGUMENTS);
        verifyNoInteractions(this.taskService);
        org.mockito.Mockito.verify(this.api).chatCompletionStream(any(ChatCompletionRequest.class), any());
    }

    @Test
    void rejectedCreateTaskDoesNotExecute() throws Exception {
        useRealChatClient();
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, ARGUMENTS)));
        chat();
        assertThat(this.store.pending(RUN_ID, CALL_ID).getStatus()).isEqualTo(PendingToolCall.PENDING);

        ConfirmGate.Submission submission = submitDecision(RUN_ID, CALL_ID, false);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        org.mockito.Mockito.verify(this.api).chatCompletionStream(any(ChatCompletionRequest.class), any());
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.CANCELLED);
        assertThat(this.store.pending(RUN_ID, CALL_ID).getStatus()).isEqualTo(PendingToolCall.REJECTED);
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
                && responses.getResponses().stream().anyMatch(response -> CALL_ID.equals(response.id())));
        assertHistoryToolResult(settledHistory, CALL_ID, "rejected", "REJECTED", "已拒绝，本次未执行。",
                this.store.pending(RUN_ID, CALL_ID).getResultText());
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
    void cancelledCreateTaskDoesNotExecute() throws Exception {
        useRealChatClient();
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, ARGUMENTS)));
        chat();
        assertThat(this.store.pending(RUN_ID, CALL_ID).getStatus()).isEqualTo(PendingToolCall.PENDING);

        try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
                com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
            this.service.cancelParked(RUN_ID);
        }

        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.CANCELLED);
        assertThat(this.store.pending(RUN_ID, CALL_ID).getStatus()).isEqualTo(PendingToolCall.CANCELLED);
        List<Message> settledHistory = this.codec.deserializeAll(this.store.get(RUN_ID).getMessageJson());
        assertThat(settledHistory).anyMatch(message -> message instanceof AssistantMessage assistant
                && Boolean.TRUE.equals(assistant.getMetadata().get(ResilientChatService.STOPPED_KEY)));
        assertHistoryToolResult(settledHistory, CALL_ID, "cancelled", "RUN_CANCELLED",
                "本轮已停止，该操作未执行。", this.store.pending(RUN_ID, CALL_ID).getResultText());
        assertThat(this.store.archivedTypes(RUN_ID)).containsOnlyOnce("confirm_request");
        verifyNoInteractions(this.taskService);
        verifyNoInteractions(this.jobService);
        org.mockito.Mockito.verify(this.api).chatCompletionStream(any(ChatCompletionRequest.class), any());
    }

    @Test
    void frontendCancelledToolKeepsFrontendCancellationInHistory() throws Exception {
        useRealChatClient();
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, ARGUMENTS)));
        chat();
        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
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
        assertHistoryToolResult(settledHistory, CALL_ID, "cancelled", "FRONTEND_CANCELLED",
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
                        "TASK_EXISTS", "forced preflight failure", false, "ordinary preflight failure may continue", Map.of())),
                "forced", null, "", null, "forced-report");
        org.mockito.Mockito.doReturn(failure).when(this.preflight)
                .inspect(org.mockito.ArgumentMatchers.eq(AiToolNames.CREATE_TASK),
                        org.mockito.ArgumentMatchers.eq(invalid), any(AiContext.class), any(), any(), anyBoolean());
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
        org.mockito.Mockito.verify(this.transcript, org.mockito.Mockito.atLeastOnce()).isAppended(anyString(),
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
        org.mockito.Mockito.verify(this.transcript, org.mockito.Mockito.never()).isRemoved(anyString(),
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
        AiController controller = new AiController(mock(AiAvailability.class), null, null, null, null, null,
                controllerGate, controllerStore, this.registry, this.cancellations, null, null,
                this.properties, null, null);
        ReflectionTestUtils.setField(controller, "inputSanitizer", new InputSanitizer());
        MockMvc mockMvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller).build();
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
                .doesNotContainKeys("exportCorrectionUsed",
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
        org.mockito.Mockito.verify(this.transcript, org.mockito.Mockito.atLeastOnce()).isAppended(anyString(),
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

    private static ToolResultEnvelope modelToolEnvelope(ArgumentCaptor<ChatCompletionRequest> requests,
                                                        int requestIndex, String toolCallId) {
        List<ChatCompletionRequest> captured = requests.getAllValues();
        assertThat(captured).hasSizeGreaterThan(requestIndex);
        ChatCompletionMessage toolMessage = captured.get(requestIndex).messages().stream()
                .filter(message -> message.role() == ChatCompletionMessage.Role.TOOL
                        && toolCallId.equals(message.toolCallId()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("请求中缺少工具回执消息：" + toolCallId));
        return ToolResultEnvelope.fromJson(toolMessage.content());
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
        ToolOutcome envelopeOutcome = ToolOutcome.fromWire(envelope.outcome());
        assertThat(ToolResultUserText.userTextCode(envelopeOutcome, response.name(), envelope.code(),
                envelope.target())).isEqualTo(code);
        assertThat(ToolResultUserText.forUser(envelopeOutcome, response.name(), envelope.code(),
                envelope.message(), envelope.target())).isEqualTo(userText);
    }

    private void useRealChatClient() {
        ProviderRuntime runtime = new ProviderRuntime(7L, "openai", "test-model", "http://placeholder",
                "/chat/completions", "7|fp|u|p", OpenAiChatOptions.builder().model("test-model").build(), this.api,
                this.model, ChatClient.builder(this.model).build());
        when(this.providerRegistry.current()).thenReturn(runtime);
        when(this.providerRegistry.tryCurrent()).thenReturn(Optional.of(runtime));
        when(this.providerRegistry.forRequest(any(), any(), any())).thenReturn(runtime);
        when(this.providerRegistry.forFrozenRequest(any(), any(), any(), any(),
                org.mockito.ArgumentMatchers.anyBoolean(), any())).thenReturn(runtime);
    }

    private void chat() {
        chat(RUN_ID, Map.of());
    }

    private void chatWithMessage(String message) {
        AiChatRequest request = new AiChatRequest(SESSION_ID, message,
                new AiChatRequest.Context("tasks", null, null, null, null, Map.of()), null, null, null, null, null, null);
        try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
                com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
            this.service.chat(RUN_ID, request, this.registry.of(RUN_ID));
        }
    }

    private void chat(String runId, Map<String, Object> extra) {
        AiChatRequest request = new AiChatRequest(SESSION_ID, "Create an export task",
                new AiChatRequest.Context("tasks", null, null, null, null, extra), null, null, null, null, null, null);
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

    @Test
    void plainAnswerFinishesDoneWithoutPendingOrSecondRequest() {
        useRealChatClient();
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(textChunk("首次原文")));

        chatWithMessage("Create an export task");

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.DONE);
        assertThat(snapshot.getFinalText()).isEqualTo("首次原文");
        assertThat(this.store.pendingsLenient(RUN_ID)).isEmpty();
        assertThat(this.store.archivedTypes(RUN_ID)).doesNotContain("confirm_request");
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(1))
                .chatCompletionStream(any(ChatCompletionRequest.class), any());
    }

    @Test
    void pureQuestionFinishesDoneWithoutCreationCardOrSecondRequest() {
        useRealChatClient();
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(textChunk("首次原文")));

        chatWithMessage("How do I create a task?");

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.DONE);
        assertThat(snapshot.getFinalText()).isEqualTo("首次原文");
        assertThat(this.store.pendingsLenient(RUN_ID)).isEmpty();
        assertThat(this.store.archivedTypes(RUN_ID)).doesNotContain("confirm_request");
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(1))
                .chatCompletionStream(any(ChatCompletionRequest.class), any());
    }

    @Test
    void lengthOnlyAnswerFailsTruncatedWithoutPendingOrCreateCorrection() {
        this.properties.getResilience().setMaxAttempts(1);
        useRealChatClient();
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(lengthChunk("截断")));

        chatWithMessage("Create an export task");

        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.FAILED);
        assertThat(snapshot.getFinalText()).isEqualTo("截断");
        assertThat(this.store.pendingsLenient(RUN_ID)).isEmpty();
        assertThat(this.store.archivedTypes(RUN_ID)).doesNotContain("confirm_request");
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(1))
                .chatCompletionStream(any(ChatCompletionRequest.class), any());
    }

    @Test
    void cancelledFirstTurnDoesNotRequestModel() {
        useRealChatClient();
        when(this.cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.CANCELLED);

        chatWithMessage("Create an export task");

        org.mockito.Mockito.verifyNoInteractions(this.api);
        assertThat(this.store.pendingsLenient(RUN_ID)).isEmpty();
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

    private static ChatCompletionChunk lengthChunk(String text) {
        ChatCompletionMessage delta = new ChatCompletionMessage(text, ChatCompletionMessage.Role.ASSISTANT, null,
                null, null, null, null, null, null);
        ChatCompletionChunk.ChunkChoice choice = new ChatCompletionChunk.ChunkChoice(ChatCompletionFinishReason.LENGTH,
                0, delta, null);
        return new ChatCompletionChunk("cmpl-create-entry-length", List.of(choice), 1750000000L, "test-model", null,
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
