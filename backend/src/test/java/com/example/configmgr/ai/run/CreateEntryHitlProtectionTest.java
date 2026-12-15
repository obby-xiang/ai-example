package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.RedisAvailability;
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
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.PendingCardFact;
import com.example.configmgr.ai.fact.PendingStatus;
import com.example.configmgr.ai.fact.TurnFact;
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
import com.example.configmgr.job.service.JobWatchdog;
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
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.ReasoningAwareOpenAiChatModel;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionChunk;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionFinishReason;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import reactor.core.publisher.Flux;

import java.time.Instant;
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
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CreateEntryHitlProtectionTest {

    private static final String SESSION_ID = "s-create-entry-hitl";

    private static final String RUN_ID = TestRunIds.of(SESSION_ID, "create-entry-hitl");

    private static final String CALL_ID = "call-create-entry";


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

        @Override
        public boolean isWritePermitted(String runId, String action) {
            return true;
        }

        @Override
        public boolean isWritePermitted(String runId, ClaimToken claim, String action) {
            return true;
        }

        @Override
        public DecisionClaim tryApplyDecision(String runId, PendingToolCall pending, ClaimToken claim) {
            // 生产新链走 3 参口：必须落进程内的 decided guard + 完整 pending（REJECT 后读回不能仍是 PENDING）。
            return super.tryApplyDecision(runId, pending);
        }

        @Override
        public boolean save(RunSnapshot snapshot, ClaimToken claim) {
            save(snapshot);
            return true;
        }

        @Override
        public ClaimResult tryClaimExecution(String runId, String toolCallId, String executedBy,
                ClaimToken claim) {
            return super.tryClaimExecution(runId, toolCallId, executedBy);
        }

        @Override
        public ClaimResult tryClaimExecution(String runId, String toolCallId, String executedBy) {
            return super.tryClaimExecution(runId, toolCallId, executedBy);
        }

        @Override
        public boolean isExecutionCompletedWithLedger(String runId, PendingToolCall pending, String resultText,
                long claimedEpoch, String claimedBy, boolean respectCancel, ClaimToken claim) {
            // 生产新链带 claim：内存替身与无 claim 口径一致（认领证据已在 tryClaimExecution 落表）。
            return super.isExecutionCompletedWithLedger(runId, pending, resultText, claimedEpoch, claimedBy,
                    respectCancel);
        }

        @Override
        public RunSnapshot createWithTurnId(String turnId, String runId, String sessionId, AiContext context,
                List<Message> history, MessageJsonCodec codec, Long providerId, String modelId,
                RunSnapshot.FrozenParams frozen, Map<String, Object> requestExtraBody, String clientRequestId,
                String requestText, long turnStartedAtMs, String reasoningEffort, boolean reasoningReplayEnabled) {
            RunSnapshot snapshot = create(runId, sessionId, context, history, codec, providerId, modelId, frozen);
            if (turnId != null) {
                snapshot.setTurnId(turnId);
            }
            snapshot.setClientRequestId(clientRequestId);
            snapshot.setRequestText(requestText);
            snapshot.setRequestExtraBody(requestExtraBody);
            snapshot.setReasoningEffort(reasoningEffort);
            snapshot.setReasoningReplayEnabled(reasoningReplayEnabled);
            snapshot.setCreatedAtMs(turnStartedAtMs);
            snapshot.setTurnStartedAtMs(turnStartedAtMs);
            save(snapshot);
            return snapshot;
        }

        @Override
        public RunSnapshot createWithTurnId(String turnId, String runId, String sessionId, AiContext context,
                List<Message> history, MessageJsonCodec codec, Long providerId, String modelId,
                RunSnapshot.FrozenParams frozen, String clientRequestId, String requestText,
                long turnStartedAtMs) {
            return createWithTurnId(turnId, runId, sessionId, context, history, codec, providerId, modelId, frozen,
                    null, clientRequestId, requestText, turnStartedAtMs, null, false);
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

    private final DefinitionService definitionService = mock(DefinitionService.class);

    private final ConfigDataRowRepository dataRows = mock(ConfigDataRowRepository.class);

    private final OpenAiApi api = mock(OpenAiApi.class);

    private final ToolActivityBeacon beacon = new ToolActivityBeacon();

    private final ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);

    private AnnotationConfigApplicationContext toolContext;

    private ScheduledExecutorService watchdogExecutor;

    private ResilientChatService service;

    private SpToolCallingManager manager;

    private ToolRegistry toolRegistry;

    private ToolPreflightService preflight;

    private ConfirmGate gate;

    private ClaimCoordinator claims;

    private B1TestFactStore facts;

    private RecoveryCoordinator coordinator;

    private final Map<String, FrameWire> frameWires = new java.util.concurrent.ConcurrentHashMap<>();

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
        this.toolContext.registerBean(com.example.configmgr.ai.slot.DefinitionSlotCatalog.class);
        this.toolContext.registerBean(AiTools.class);
        this.toolContext.registerBean(ToolRegistry.class);
        this.toolContext.refresh();
        ToolRegistry toolRegistry = this.toolContext.getBean(ToolRegistry.class);
        this.gate = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations,
                this.beacon, List.of());
        this.gate.setExportFilterDraftStore(this.exportDraftStore);
        this.preflight = org.mockito.Mockito.spy(ToolPreflightServiceTestFactory.create(this.jobService, mock(TaskFileRepository.class),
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
        this.manager = SpToolCallingManagerTestFactory.create(this.store, this.registry, this.gate, toolRegistry,
                this.codec, this.beacon, this.cancellations, new ToolResultLimiter(this.properties), List.of(),
                preflight, null, null, null, this.properties);
        this.toolRegistry = toolRegistry;
        // 恢复链用裸 Prompt（无 ToolCallingChatOptions）调用 resolvePending，官方 delegate 因此拿不到
        // create_task 的 callback；夹具在测试侧把注册表回调注入执行 prompt，保持真实执行链不变。
        SpToolCallingManager realManager = this.manager;
        this.manager = spy(realManager);
        doAnswer(invocation -> {
            String runId = invocation.getArgument(0);
            Prompt original = invocation.getArgument(1);
            PendingToolCall pending = invocation.getArgument(2);
            ExportJobInput input = invocation.getArgument(3);
            return realManager.resolvePending(runId, recoveryPrompt(runId, original), pending, input);
        }).when(this.manager).resolvePending(anyString(), any(Prompt.class), any(PendingToolCall.class), any());
        doAnswer(invocation -> {
            String runId = invocation.getArgument(0);
            Prompt original = invocation.getArgument(1);
            PendingToolCall pending = invocation.getArgument(2);
            return realManager.resolvePending(runId, recoveryPrompt(runId, original), pending);
        }).when(this.manager).resolvePending(anyString(), any(Prompt.class), any(PendingToolCall.class));
        this.manager.setExportFilterDraftStore(this.exportDraftStore);
        CreateTaskReferenceResolver referenceResolver = new CreateTaskReferenceResolver(definitionCatalog(),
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
        this.model = new ReasoningAwareOpenAiChatModel(this.api,
                OpenAiChatOptions.builder().model("test-model").build(), manager, RetryTemplate.defaultInstance(),
                ObservationRegistry.NOOP, 7L, true);
        this.service = com.example.configmgr.ai.run.TestChatServices.create(this.providerRegistry, this.chatMemory, this.codec, this.store,
                this.registry, toolRegistry, mock(ContextBuilder.class), this.sessionService, this.properties,
                this.cancellations, this.beacon, this.watchdogExecutor);
        when(this.transcript.append(anyString(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyLong(), any(), org.mockito.ArgumentMatchers.anyLong()))
                .thenReturn(true);
        when(this.transcript.readPage(anyString(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyLong(), any(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(ConversationTranscriptStore.ReadPage.EMPTY);
        this.service.setTaskSlotResolver(new TaskSlotResolver());
        this.facts = spy(com.example.configmgr.ai.run.TestChatServices.factsOf(this.service));
        doReturn(1L).when(this.facts).currentEpoch(anyString());
        doReturn(1L).when(this.facts).closeCard(anyString(), anyString(), any(PendingStatus.class), anyLong(),
                anyInt());
        doReturn(1L).when(this.facts).closeCard(anyString(), anyString(), any(PendingStatus.class), anyLong(),
                any(ClaimToken.class));
        doReturn(1L).when(this.facts).closeCard(anyString(), anyString(), any(PendingStatus.class), anyLong(),
                anyInt(), any(ClaimToken.class));
        doAnswer(invocation -> this.facts.appendedPending()).when(this.facts).listPendingFacts(anyString());
        this.claims = mock(ClaimCoordinator.class);
        when(this.claims.tryClaim(any(ClaimRequest.class))).thenReturn(Optional.of(
                new ClaimToken("owner-1", 1L, Instant.now().plusSeconds(60))));
        when(this.claims.release(anyString(), any(ClaimToken.class))).thenReturn(true);
        this.coordinator = new RecoveryCoordinator(this.facts, this.store, new RecoveryViewMapper(),
                RecoveryViewMapper.NO_RESULT_VIEW, this.claims, this.manager, this.service);
        this.coordinator.setDriveExecutor(Runnable::run);
        ReflectionTestUtils.setField(this.coordinator, "terminalKernel",
                ReflectionTestUtils.getField(this.service, "terminalKernel"));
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
        assertThat(frameTypes(RUN_ID)).containsOnlyOnce("confirm_request");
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
        assertThat(frameTypes(RUN_ID)).containsOnlyOnce("confirm_request");
        @SuppressWarnings("unchecked")
        Map<String, Object> audit = (Map<String, Object>) ReflectionTestUtils.getField(pending,
                "conditionPrefillAudit");
        assertThat(audit).isNotNull();
        assertThat(audit.get("originalConditions")).asString().contains("taxUnitCode", "TU0001", "TU0002");
        assertThat(audit.get("discarded")).asString().contains("EXPORT_FILTER", "NOT_IN_FIXED_SCHEMA");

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
        assertThat(frameTypes(RUN_ID)).containsOnlyOnce("confirm_request");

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
        assertThat(frameTypes(RUN_ID)).containsOnlyOnce("confirm_request");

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
        assertThat(frameTypes(RUN_ID)).containsOnlyOnce("confirm_request");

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
        assertThat(this.store.pending(RUN_ID, CALL_ID).getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(frameTypes(RUN_ID)).contains("confirm_request");
        verifyNoInteractions(this.taskService);
        org.mockito.Mockito.verify(this.api).chatCompletionStream(any(ChatCompletionRequest.class), any());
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
        assertThat(frameTypes(RUN_ID)).contains("confirm_request");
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
        assertThat(frameTypes(RUN_ID)).contains("confirm_request");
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
        assertThat(frameTypes(RUN_ID)).containsOnlyOnce("confirm_request");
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
        FrameWire parkWire = requireFrameWire(RUN_ID);
        assertThat(parkWire.types()).containsOnlyOnce("confirm_request");
        FrameWire decisionWire;
        try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
                com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
            decisionWire = FrameWire.attachTo(this.registry.of(RUN_ID));
        }
        this.frameWires.put(RUN_ID, decisionWire);

        ConfirmGate.Submission submission = submitDecision(RUN_ID, CALL_ID, false);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        org.mockito.Mockito.verify(this.api).chatCompletionStream(any(ChatCompletionRequest.class), any());
        assertThat(this.store.get(RUN_ID).getStatus()).as("新链 REJECT：旧 run 落 DONE，不执行工具")
                .isEqualTo(RunSnapshot.DONE);
        assertThat(this.store.pending(RUN_ID, CALL_ID).getStatus()).isEqualTo(PendingToolCall.REJECTED);
        assertThat(parkWire.types()).containsOnlyOnce("confirm_request");
        verifyNoInteractions(this.taskService);
        verifyNoInteractions(this.jobService);
        assertThat(this.store.ledger(RUN_ID)).noneMatch(record -> AiToolNames.CREATE_TASK.equals(record.get("name"))
                && Boolean.TRUE.equals(record.get("executed")));
        List<Message> settledHistory = persistedHistory(RUN_ID);
        assertThat(settledHistory).filteredOn(AssistantMessage.class::isInstance)
                .map(AssistantMessage.class::cast)
                .allSatisfy(assistant -> assertThat(assistant.getMetadata())
                        .doesNotContainEntry(ResilientChatService.STOPPED_KEY, true));
        assertThat(settledHistory).anyMatch(message -> message instanceof ToolResponseMessage responses
                && responses.getResponses().stream().anyMatch(response -> CALL_ID.equals(response.id())));
        assertHistoryToolResult(settledHistory, CALL_ID, "rejected", "REJECTED", "已拒绝，本次未执行。",
                this.store.pending(RUN_ID, CALL_ID).getResultText());
        List<Map<String, Object>> frames = FrameWire.normalize(requireFrameWire(RUN_ID).frames());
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
            wire = frameWireFor(RUN_ID);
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

            assertThat(this.store.get(RUN_ID).getStatus()).as("新链 REJECT：旧 run 落 DONE，不执行工具")
                    .isEqualTo(RunSnapshot.DONE);
            assertThat(this.store.pending(RUN_ID, CALL_ID).getStatus()).isEqualTo(PendingToolCall.REJECTED);
            List<Message> settledHistory = persistedHistory(RUN_ID);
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
        List<Message> settledHistory = persistedHistory(RUN_ID);
        assertThat(settledHistory).anyMatch(message -> message instanceof AssistantMessage assistant
                && Boolean.TRUE.equals(assistant.getMetadata().get(ResilientChatService.STOPPED_KEY)));
        assertHistoryToolResult(settledHistory, CALL_ID, "cancelled", "RUN_CANCELLED",
                "本轮已停止，该操作未执行。", this.store.pending(RUN_ID, CALL_ID).getResultText());
        assertThat(frameTypes(RUN_ID)).containsOnlyOnce("confirm_request");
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

        List<Message> settledHistory = persistedHistory(RUN_ID);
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
                        org.mockito.ArgumentMatchers.eq(invalid), any(AiContext.class));
        when(this.api.chatCompletionStream(any(ChatCompletionRequest.class), any()))
                .thenReturn(Flux.just(toolCallChunk(CALL_ID, AiToolNames.CREATE_TASK, invalid)),
                        Flux.just(textChunk("预检未通过")));

        chat();

        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
        assertThat(pending.getCode()).isEqualTo(com.example.configmgr.ai.tool.ToolOutcome.CODE_PRECHECK_FAILED);
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.DONE);
        assertThat(frameTypes(RUN_ID)).doesNotContain("confirm_request");
        verifyNoInteractions(this.taskService);
        verifyNoInteractions(this.jobService);
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(2))
                .chatCompletionStream(any(ChatCompletionRequest.class), any());
    }

    /**
     * 同 turn 的最终 B1 事实：重复结算不得产生重复条目，assistant 的工具调用与正文必须保留，
     * 且不得出现 synthetic 消息。
     */
    @Test
    void finalTranscriptReconcilesExistingPendingEntriesWithoutDuplicates() {
        useRealChatClient();
        chat();
        stubCreatedTask();

        ConfirmGate.Submission submission = submitDecision(true);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        List<TurnFact> turns = TestChatServices.factsOf(this.service).turns(SESSION_ID);
        assertThat(turns).as("最终 B1 事实不得为空").isNotEmpty();
        assertThat(turns.stream().flatMap(turn -> turn.messages().stream())
                .map(MessageFact::messageId).toList())
                .as("重复结算不得产生重复 messageId").doesNotHaveDuplicates();
        for (TurnFact turn : turns) {
            assertThat(turn.messages()).allSatisfy(message ->
                    assertThat(message.metadata()).doesNotContainEntry(SyntheticMessages.ORIGIN,
                            SyntheticMessages.ORIGIN_SYNTHETIC));
        }
        List<PartFact> parts = turns.stream().flatMap(turn -> turn.messages().stream())
                .flatMap(message -> message.parts().stream()).toList();
        assertThat(parts).filteredOn(part -> "tool_call".equals(part.kind()))
                .as("工具调用必须只保留一条").hasSize(1);
        assertThat(parts).filteredOn(part -> "tool_result".equals(part.kind()))
                .as("工具结果必须只保留一条").hasSize(1);
        assertThat(parts).filteredOn(part -> "text".equals(part.kind()))
                .extracting(part -> String.valueOf(part.payload()))
                .as("最终事实必须保留 assistant 正文")
                .anyMatch(text -> text.contains("请先告诉我要导出的配置"));
        assertThat(this.facts.listPendingFacts(SESSION_ID)).extracting(PendingCardFact::cardId)
                .as("pending 卡不得重复落账").doesNotHaveDuplicates();
    }

    @Test
    void tamperedPendingExportDraftIsRejectedWithoutLaunch() throws Exception {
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

        RecoveryCoordinator controllerCoordinator = mock(RecoveryCoordinator.class);
        when(controllerCoordinator.execute(anyString(), anyString(), any(ResumeCommand.class)))
                .thenReturn(new RecoveryExecutionResult("APPROVED", null, SESSION_ID, RUN_ID, null,
                        "card-start-export", PendingStatus.APPROVED));
        MockMvc mockMvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(
                controller(controllerCoordinator)).build();
        ConfirmRequest request = new ConfirmRequest(SESSION_ID, RUN_ID, "card-start-export",
                ResumeDecision.APPROVE, 1, "approved", null, submitted);

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/ai/confirm")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content(this.mapper.writeValueAsString(request)))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isAccepted());

        ArgumentCaptor<ResumeCommand> command = ArgumentCaptor.forClass(ResumeCommand.class);
        org.mockito.Mockito.verify(controllerCoordinator).execute(
                org.mockito.ArgumentMatchers.eq(SESSION_ID), org.mockito.ArgumentMatchers.eq(RUN_ID),
                command.capture());
        assertThat(forwardedInput(command.getValue()))
                .as("ConfirmRequest.input 必须传入 ResumeCommand/RecoveryCoordinator，篡改 draft 才能被复核")
                .isEqualTo(submitted);
        verifyNoInteractions(this.exportLaunchService);
    }

    @Test
    void confirmRequestPassesCompleteEditedInputToGate() throws Exception {
        ExportJobInput edited = new ExportJobInput(42L, List.of(new ExportJobInput.Item("CURRENCY",
                Map.of("code", "USD"))), 7L, "sha256:edited");
        RecoveryCoordinator controllerCoordinator = mock(RecoveryCoordinator.class);
        when(controllerCoordinator.execute(anyString(), anyString(), any(ResumeCommand.class)))
                .thenReturn(new RecoveryExecutionResult("APPROVED", null, SESSION_ID, RUN_ID, null,
                        "card-start-export", PendingStatus.APPROVED));
        MockMvc mockMvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(
                controller(controllerCoordinator)).build();
        ConfirmRequest request = new ConfirmRequest(SESSION_ID, RUN_ID, "card-start-export",
                ResumeDecision.APPROVE, 1, "approved", null, edited);

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/ai/confirm")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content(this.mapper.writeValueAsString(request)))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isAccepted());

        ArgumentCaptor<ResumeCommand> command = ArgumentCaptor.forClass(ResumeCommand.class);
        org.mockito.Mockito.verify(controllerCoordinator).execute(
                org.mockito.ArgumentMatchers.eq(SESSION_ID), org.mockito.ArgumentMatchers.eq(RUN_ID),
                command.capture());
        ExportJobInput forwarded = (ExportJobInput) forwardedInput(command.getValue());
        assertThat(forwarded).as("ConfirmRequest.input 必须传入 ResumeCommand/RecoveryCoordinator")
                .isNotNull();
        assertThat(forwarded.items()).singleElement().satisfies(item -> {
            assertThat(item.defCode()).isEqualTo("CURRENCY");
            assertThat(item.conditions()).containsEntry("code", "USD");
        });
        assertThat(forwarded.revision()).isEqualTo(7L);
        assertThat(forwarded.fingerprint()).isEqualTo("sha256:edited");
    }

    private void seedOriginalTurnIfMissing(String runId, String callId) {
        this.facts.create(SESSION_ID, Instant.now());
        RunSnapshot run = this.store.get(runId);
        if (run == null || this.facts.load(SESSION_ID).turns().stream()
                .anyMatch(turn -> turn.turnId().equals(run.getTurnId()))) {
            return;
        }
        String assistantMessageId = MessageTurnFactAdapter.messageId(run.getTurnId(), 2);
        TurnFact turn = new TurnFact(run.getTurnId(), 1L, this.facts.currentEpoch(SESSION_ID), "client",
                Instant.now(), RunSnapshot.SUSPENDED, List.of(
                new MessageFact("m-user", 1L, "user", "FINAL",
                        List.of(new PartFact("p-user", 1, "text", "请求"))),
                new MessageFact(assistantMessageId, 2L, "assistant", "FINAL",
                        assistantParts(runId, callId, run.getAssistantContent(), assistantMessageId),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, callId))));
        this.facts.append(SESSION_ID, turn);
    }

    /**
     * 挂起 assistant 的正文与工具调用按生产事实形状同消息落库（text 在前、tool_call 在后，
     * payload 为 {@code name\u0000arguments}），供恢复结算与历史断言使用。
     */
    private List<PartFact> assistantParts(String runId, String callId, String assistantContent,
                                          String assistantMessageId) {
        List<PartFact> parts = new java.util.ArrayList<>(2);
        if (assistantContent != null && !assistantContent.isBlank()) {
            parts.add(new PartFact("p-assistant", 1, "text", assistantContent));
        }
        PendingToolCall pending = this.store.pending(runId, callId);
        String name = pending == null ? "tool" : pending.getName();
        String arguments = pending == null ? callId : pending.getArguments();
        parts.add(new PartFact(MessageTurnFactAdapter.toolPartId(assistantMessageId, 1), parts.size() + 1,
                "tool_call", name + "\u0000" + arguments));
        return parts;
    }

    private AiController controller(RecoveryCoordinator controllerCoordinator) {
        AiController controller = new AiController(mock(AiAvailability.class), mock(ObjectProvider.class),
                mock(ChatMemory.class), mock(ChatMemoryRepository.class), mock(ConfirmGate.class),
                mock(RunStore.class), mock(RunRegistry.class), mock(CancellationRegistry.class),
                mock(RedisAvailability.class), mock(ThreadPoolTaskExecutor.class), new AiProperties(),
                mock(Environment.class), mock(JobWatchdog.class));
        ReflectionTestUtils.setField(controller, "inputSanitizer", new InputSanitizer());
        ReflectionTestUtils.setField(controller, "recoveryCoordinator", controllerCoordinator);
        return controller;
    }

    private static Object forwardedInput(ResumeCommand command) {
        java.lang.reflect.Field field = org.springframework.util.ReflectionUtils.findField(ResumeCommand.class, "input");
        if (field == null) {
            return null;
        }
        org.springframework.util.ReflectionUtils.makeAccessible(field);
        return org.springframework.util.ReflectionUtils.getField(field, command);
    }

    @Test
    void predecessorDoneDoesNotPolluteDirectCreateTaskInNewRun() {
        useRealChatClient();
        ReflectionTestUtils.setField(this.manager, "conversationFactStore",
                TestChatServices.factsOf(this.service));
        String predecessorRun = TestRunIds.of(SESSION_ID, "create-entry-predecessor-done");
        String currentRun = TestRunIds.of(SESSION_ID, "create-entry-current");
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
        RecoveryExecutionResult decision = submitDecisionResult(currentRun, CALL_ID, true);

        assertThat(decision.outcome()).as("决策必须被 RecoveryCoordinator 受理").isEqualTo("APPROVED");
        assertThat(decision.newRunId()).as("APPROVE 必须创建同 turn 新 run").isNotBlank();
        RunSnapshot done = this.store.get(currentRun);
        assertThat(done.getStatus()).as("旧 run 只校验 DONE").isEqualTo(RunSnapshot.DONE);
        // 旧 run 的原始结算事实：assistant 工具调用与正文保留，参数未被前驱/纠正污染。
        List<AssistantMessage> toolAssistants = persistedHistory(currentRun).stream()
                .filter(AssistantMessage.class::isInstance).map(AssistantMessage.class::cast)
                .filter(AssistantMessage::hasToolCalls).toList();
        assertThat(toolAssistants).singleElement().satisfies(assistant -> {
            assertThat(assistant.getText()).isEqualTo("当前正文");
            assertThat(assistant.getToolCalls()).singleElement().satisfies(call ->
                    assertThat(call.arguments()).isEqualTo(ARGUMENTS));
        });
        // R32：最终正文落在 APPROVE 创建的新 run。
        RunSnapshot created = this.store.get(decision.newRunId());
        assertThat(created).as("新 run 必须可读").isNotNull();
        assertThat(created.getStatus()).as("新 run 必须完成").isEqualTo(RunSnapshot.DONE);
        assertThat(created.getFinalText()).as("新 run 正文").isEqualTo("已创建任务");
        assertThat(AiContext.fromMap(created.getContext()).getExtra())
                .as("前驱纠正键不得污染新 run")
                .doesNotContainKeys("exportCorrectionUsed",
                        CorrectionPrefixes.EXPORT_CORRECTION_PREFIX_KEY, CorrectionPrefixes.PARKED_FULL_TEXT_KEY,
                        CorrectionPrefixes.PENDING_SEGMENT_KEY);
        org.mockito.Mockito.verify(this.taskService).createIdempotent(Task.TaskType.EXPORT, "raw title", currentRun);
        org.mockito.Mockito.verify(this.api, org.mockito.Mockito.times(3))
                .chatCompletionStream(any(ChatCompletionRequest.class), any());
        List<TurnFact> appendedTurns = TestChatServices.factsOf(this.service).appendedTurns();
        for (TurnFact turn : appendedTurns) {
            assertThat(turn.messages().stream().map(message -> message.messageId()).toList())
                    .doesNotHaveDuplicates();
        }
        List<TurnFact> currentTurns = appendedTurns.stream()
                .filter(turn -> created.getTurnId().equals(turn.turnId())).toList();
        assertThat(currentTurns).isNotEmpty();
        assertThat(currentTurns).anyMatch(turn -> turn.messages().stream().anyMatch(message ->
                "assistant".equals(message.role())
                        && message.parts().stream().anyMatch(part -> "tool_call".equals(part.kind()))
                        && message.parts().stream().anyMatch(part -> "text".equals(part.kind())
                        && "当前正文".equals(part.payload()))));
        TurnFact finalTurn = currentTurns.getLast();
        assertThat(finalTurn.messages().stream()
                .filter(message -> "assistant".equals(message.role())
                        && message.parts().stream().anyMatch(part -> "tool_call".equals(part.kind())))
                .toList()).singleElement().satisfies(message ->
                assertThat(message.parts().stream().filter(part -> "tool_call".equals(part.kind()))
                        .map(part -> part.payload()).toList())
                        .singleElement().asString().endsWith("\u0000" + ARGUMENTS));
        List<String> assistantTexts = finalTurn.messages().stream()
                .filter(message -> "assistant".equals(message.role()))
                .flatMap(message -> message.parts().stream())
                .filter(part -> "text".equals(part.kind()))
                .map(part -> String.valueOf(part.payload())).toList();
        assertThat(assistantTexts).as("新 run 必须保留最终正文").contains("已创建任务");
        assertThat(assistantTexts.getLast()).as("当前尝试的最终正文不得被前驱纠正文本替代")
                .isEqualTo("已创建任务");
    }

    /**
     * B1 里的工具结果可能是模型侧定界文本（通知 + {@code <tool_result>} + JSON），也可能是裸 JSON；
     * 统一取出 envelope JSON 后按原期望值断言。
     */
    private static String toolResultJson(String responseData) {
        String data = responseData == null ? "" : responseData;
        int open = data.indexOf(ToolResultEnvelope.TOOL_RESULT_OPEN);
        if (open < 0) {
            return data;
        }
        int from = open + ToolResultEnvelope.TOOL_RESULT_OPEN.length();
        int close = data.indexOf(ToolResultEnvelope.TOOL_RESULT_CLOSE, from);
        return close < 0 ? data : data.substring(from, close).trim();
    }

    private void assertHistoryToolResult(List<Message> history, String toolCallId, String outcome, String code,
                                         String userText, String modelText) throws Exception {
        ToolResponseMessage.ToolResponse response = history.stream()
                .filter(ToolResponseMessage.class::isInstance)
                .map(ToolResponseMessage.class::cast)
                .flatMap(message -> message.getResponses().stream())
                .filter(item -> toolCallId.equals(item.id()))
                .findFirst().orElseThrow();
        ToolResultEnvelope envelope = this.mapper.readValue(toolResultJson(response.responseData()),
                ToolResultEnvelope.class);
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

    /**
     * 恢复链的裸 Prompt 补上当前披露面的回调与 runId toolContext，让官方 delegate 能按名解析工具。
     */
    private Prompt recoveryPrompt(String runId, Prompt original) {
        ToolCallingChatOptions options = ToolCallingChatOptions.builder()
                .toolCallbacks(this.toolRegistry.allCallbacks())
                .toolContext(Map.of("runId", runId))
                .build();
        return new Prompt(original.getInstructions(), options);
    }

    private void useRealChatClient() {        ProviderRuntime runtime = new ProviderRuntime(7L, "openai", "test-model", "http://placeholder",
                "/chat/completions", "7|fp|u|p", OpenAiChatOptions.builder().model("test-model").build(), this.api,
                this.model, ChatClient.builder(this.model).build());
        when(this.providerRegistry.current()).thenReturn(runtime);
        when(this.providerRegistry.tryCurrent()).thenReturn(Optional.of(runtime));
        when(this.providerRegistry.forRequest(any(), any(), any())).thenReturn(runtime);
        when(this.providerRegistry.forFrozenRequest(any(), any(), any(), any(),
                org.mockito.ArgumentMatchers.anyBoolean(), any(), any())).thenReturn(runtime);
    }

    private List<Message> persistedHistory(String runId) {
        TurnFact turn = TestChatServices.factsOf(this.service).turns(SESSION_ID).stream()
                .filter(candidate -> runId.equals(candidate.turnId()))
                .reduce((first, second) -> second)
                .orElseThrow(() -> new AssertionError("B1 没有本轮 turn: " + runId));
        List<Message> messages = new java.util.ArrayList<>(B1TestFactStore.messagesOf(turn));
        // 生产 B1 把 tool_result 作为 assistant 消息里的 part 落在 tool_call 之后；
        // messagesOf 只认独立 tool 消息，这里补出对应的 ToolResponseMessage 供断言使用。
        List<ToolResponseMessage.ToolResponse> responses = turn.messages().stream()
                .filter(message -> "assistant".equals(message.role()))
                .flatMap(message -> message.parts().stream())
                .filter(part -> "tool_result".equals(part.kind()))
                .map(part -> new ToolResponseMessage.ToolResponse(part.partId(), "tool", part.payload()))
                .toList();
        if (!responses.isEmpty()) {
            messages.add(ToolResponseMessage.builder().responses(responses).build());
        }
        return messages;
    }

    private void chat() {
        chat(RUN_ID, Map.of());
    }

    private void chatWithMessage(String message) {
        AiChatRequest request = new AiChatRequest(SESSION_ID, message,
                new AiChatRequest.Context("tasks", null, null, null, Map.of()), null, null, null, null, null, null);
        try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
                com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
            SseChatEmitter out = this.registry.of(RUN_ID);
            frameWireFor(RUN_ID);
            this.service.chat(RUN_ID, request, out);
        }
    }

    private void chat(String runId, Map<String, Object> extra) {
        AiChatRequest request = new AiChatRequest(SESSION_ID, "Create an export task",
                new AiChatRequest.Context("tasks", null, null, null, extra), null, null, null, null, null, null);
        try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
                com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
            SseChatEmitter out = this.registry.of(runId);
            frameWireFor(runId);
            this.service.chat(runId, request, out);
        }
    }

    private FrameWire frameWireFor(String runId) {
        return this.frameWires.computeIfAbsent(runId, key -> FrameWire.attachTo(this.registry.of(key)));
    }

    private FrameWire requireFrameWire(String runId) {
        FrameWire wire = this.frameWires.get(runId);
        assertThat(wire).as("测试动作前必须为 runId=%s 挂载 FrameWire", runId).isNotNull();
        return wire;
    }

    private List<String> frameTypes(String runId) {
        return requireFrameWire(runId).types();
    }

    private ConfirmGate.Submission submitDecision(boolean approved) {
        return submitDecision(RUN_ID, approved);
    }

    private ConfirmGate.Submission submitDecision(String runId, boolean approved) {
        return submitDecision(runId, CALL_ID, approved);
    }

    private ConfirmGate.Submission submitDecision(String runId, String callId, boolean approved) {
        RecoveryExecutionResult result = submitDecisionResult(runId, callId, approved);
        assertThat(result.outcome()).as("决策必须被 RecoveryCoordinator 受理")
                .isIn("APPROVED", "REJECTED", "CANCELLED");
        return new ConfirmGate.Submission(ConfirmGate.Outcome.ACCEPTED,
                this.store.pending(runId, callId), false, null);
    }

    /**
     * 提交一次卡决策并返回协调器结果（APPROVE 的 newRunId 由调用方按 R32 读取）。
     */
    private RecoveryExecutionResult submitDecisionResult(String runId, String callId, boolean approved) {
        try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
                com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
            PendingCardFact card = this.facts.listPendingFacts(SESSION_ID).stream()
                    .filter(candidate -> callId.equals(candidate.toolCallId()))
                    .findFirst()
                    .orElseGet(() -> {
                        RunSnapshot run = this.store.get(runId);
                        PendingCardFact seeded = new PendingCardFact("card-" + callId, "create_task", runId,
                                run == null ? null : run.getTurnId(), 1, 1, PendingStatus.PENDING, null, callId,
                                Instant.now().toEpochMilli());
                        this.facts.putPending(SESSION_ID, seeded, this.facts.currentEpoch(SESSION_ID), null);
                        return seeded;
                    });
            seedOriginalTurnIfMissing(runId, callId);
            return this.coordinator.execute(SESSION_ID, runId,
                    new ResumeCommand(card.cardId(), approved ? ResumeDecision.APPROVE : ResumeDecision.REJECT,
                            card.version()));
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
        assertThat(frameTypes(RUN_ID)).doesNotContain("confirm_request");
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
        assertThat(frameTypes(RUN_ID)).doesNotContain("confirm_request");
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
        assertThat(frameTypes(RUN_ID)).doesNotContain("confirm_request");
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
