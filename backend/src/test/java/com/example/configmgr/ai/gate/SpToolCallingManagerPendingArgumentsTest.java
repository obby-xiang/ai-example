package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.history.TranscriptEntry;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SpToolCallingManagerPendingArgumentsTest {

    private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

    private SpToolCallingManager manager;

    private ToolPreflightService preflight;

    private ToolPreflightService preflightProbe;

    private RunStore store;

    private RunRegistry registry;

    private ConfirmGate gate;

    private ToolRegistry toolRegistry;

    private MessageJsonCodec codec;

    private SseChatEmitter emitter;

    @BeforeEach
    void setUp() {
        this.store = mock(RunStore.class);
        this.registry = mock(RunRegistry.class);
        this.emitter = mock(SseChatEmitter.class);
        this.gate = mock(ConfirmGate.class);
        this.toolRegistry = mock(ToolRegistry.class);
        this.codec = mock(MessageJsonCodec.class);
        this.preflightProbe = mock(ToolPreflightService.class);
        this.manager = SpToolCallingManagerTestFactory.create(this.store, this.registry, this.gate, this.toolRegistry,
                this.codec, mock(ToolActivityBeacon.class), mock(CancellationRegistry.class),
                new ToolResultLimiter(new AiProperties()), List.of(), this.preflightProbe);
        DefinitionService definitionService = mock(DefinitionService.class);
        when(definitionService.findAll()).thenReturn(List.of(currencyDefinition()));
        this.preflight = ToolPreflightServiceTestFactory.create(mock(JobService.class), mock(TaskFileRepository.class),
                definitionService);
    }

    @Test
    void argumentsAreByteIdenticalAcrossUserTexts() {
        String original = "{\"taskType\":\"EXPORT\",\"defCodes\":[],\"openWizard\":false,\"conditions\":{}}";
        String empty = bind(original, "").getArguments();
        assertThat(read(empty).has("taskType")).isTrue();
        assertThat(read(empty).has("type")).isFalse();
        assertThat(bind(original, "只创建").getArguments()).isEqualTo(empty);
        assertThat(bind(original, "仅创建").getArguments()).isEqualTo(empty);
        assertThat(bind(original, "不要创建").getArguments()).isEqualTo(empty);
        assertThat(bind(original, "导出CONFIG_CODE").getArguments()).isEqualTo(empty);
        assertThat(bind(original, "create an export task").getArguments()).isEqualTo(empty);
        assertThat(bind(original, "今天天气如何").getArguments()).isEqualTo(empty);
    }

    @Test
    void canonicalArgumentsPreserveExactDecimalScaleLongAndJsonNull() {
        String original = "{\"taskType\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"CNY\"}]},"
                + "\"free\":{\"amount\":1.2300,\"big\":9007199254740993,\"nil\":null}}";

        PendingToolCall pending = bind(original, "普通问答");

        assertThat(pending.getArguments()).contains("\"amount\":1.2300");
        assertThat(pending.getArguments()).contains("\"big\":9007199254740993");
        assertThat(pending.getArguments()).contains("\"nil\":null");
        assertThat(pending.getArguments()).doesNotContain("\"big\":\"9007199254740993\"");
    }

    @Test
    void missingTypeIsFixedToExportAndReferencesResolve() {
        PendingToolCall pending = bind("{\"defCodes\":[\"货币字典\"],\"conditions\":{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"CNY\"}]}}",
                "导出cny货币字典");

        assertThat(read(pending.getArguments()).path("taskType").asText()).isEqualTo("EXPORT");
        assertThat(read(pending.getArguments()).has("type")).isFalse();
        assertThat(read(pending.getArguments()).path("defCodes").get(0).asText()).isEqualTo("CURRENCY");
        assertThat(read(pending.getArguments()).path("conditions").path("fields").get(0).path("fieldCode").asText())
                .isEqualTo("code");
        assertThat(read(pending.getArguments()).path("conditions").path("fields").get(0).path("value").asText())
                .isEqualTo("CNY");
    }

    @Test
    void explicitImportTaskTypeIsPreservedForImportCreation() {
        PendingToolCall pending = bind("{\"taskType\":\"IMPORT\",\"defCodes\":[]}", "导入货币字典");

        assertThat(read(pending.getArguments()).path("taskType").asText()).isEqualTo("IMPORT");
        assertThat(read(pending.getArguments()).has("type")).isFalse();
        assertThat(pending.getConditionPrefillAudit()).isEmpty();
        assertThat(pending.getCode()).isNull();
    }

    @Test
    void explicitEmptyDefCodesStayForPostCreateCollection() {
        installResolver(List::of);
        PendingToolCall pending = bind("{\"taskType\":\"EXPORT\",\"defCodes\":[],\"conditions\":{}}", "普通问答");
        assertThat(read(pending.getArguments()).path("defCodes").isArray()).isTrue();
        assertThat(read(pending.getArguments()).path("defCodes").isEmpty()).isTrue();
        assertThat(pending.getCode()).isNull();
    }

    @Test
    void knownDefCodesPassPreflight() {
        PendingToolCall pending = bind("{\"taskType\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],\"conditions\":{}}", "普通问答");
        assertThat(this.preflight.inspect("create_task", pending.getArguments(), AiContext.empty()).pass()).isTrue();
    }

    @Test
    void unknownDefCodesFailPreflight() {
        PendingToolCall pending = bind("{\"taskType\":\"EXPORT\",\"defCodes\":[\"NOT_REAL\"],\"conditions\":{}}", "普通问答");
        assertThat(this.preflight.inspect("create_task", pending.getArguments(), AiContext.empty()).pass()).isFalse();
    }

    @Test
    void exportWithoutConditionsIsRejectedEvenWhenTextCouldSupplyThem() {
        PendingToolCall pending = bind("{\"taskType\":\"EXPORT\",\"defCodes\":[]}", "导出CNY货币字典");
        assertThat(this.preflight.inspect("create_task", pending.getArguments(), AiContext.empty()).pass()).isFalse();
    }

    @Test
    void referencesAreCanonicalBeforePreflight() {
        installResolver(() -> List.of(currencySlot()));
        AtomicReference<String> preflightArguments = new AtomicReference<>();
        when(this.preflightProbe.inspect(eq("create_task"), anyString(), any(AiContext.class), any(), any(), anyBoolean()))
                .thenAnswer(invocation -> {
                    preflightArguments.set(invocation.getArgument(1));
                    return failingReport();
                });
        execute("{\"taskType\":\"EXPORT\",\"defCodes\":[\"货币字典\"],\"conditions\":{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"CNY\"}]}}");

        JsonNode canonical = read(preflightArguments.get());
        assertThat(canonical.path("defCodes").get(0).asText()).isEqualTo("CURRENCY");
        assertThat(canonical.path("conditions").path("fields").get(0).path("fieldCode").asText()).isEqualTo("code");
        assertThat(canonical.path("conditions").path("fields").get(0).path("value").asText()).isEqualTo("CNY");
        verify(this.preflightProbe).inspect(eq("create_task"), anyString(), any(AiContext.class), any(), any(), anyBoolean());
        verify(this.gate, never()).awaitDecision(anyString(), any(PendingToolCall.class));
    }

    @Test
    void unknownDefinitionReferencesAreDroppedAndReachPreflight() {
        installResolver(() -> List.of(currencySlot()));
        AtomicReference<String> preflightArguments = new AtomicReference<>();
        when(this.preflightProbe.inspect(eq("create_task"), anyString(), any(AiContext.class), any(), any(), anyBoolean()))
                .thenAnswer(invocation -> {
                    preflightArguments.set(invocation.getArgument(1));
                    return failingReport();
                });

        execute("{\"taskType\":\"EXPORT\",\"defCodes\":[\"未知字典\"],\"conditions\":{}}");

        JsonNode canonical = read(preflightArguments.get());
        assertThat(canonical.path("defCodes")).isEmpty();
        assertThat(canonical.path("conditions")).isEmpty();
        PendingToolCall pending = capturedPending();
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
        assertThat(pending.isExecuted()).isFalse();
        verify(this.gate, never()).awaitDecision(anyString(), any(PendingToolCall.class));
    }

    @Test
    void droppedDefinitionReferencesInMultiToolBatchStillReachPreflight() {
        installResolver(() -> List.of(currencySlot()));
        when(this.preflightProbe.inspect(eq("create_task"), anyString(), any(AiContext.class), any(), any(), anyBoolean()))
                .thenReturn(failingReport());
        String original = "{\"taskType\":\"EXPORT\",\"defCodes\":[\"未知字典\"],\"conditions\":{}}";

        executeCalls(
                new AssistantMessage.ToolCall("call-create", "function", "create_task", original),
                new AssistantMessage.ToolCall("call-create-2", "function", "create_task", original));

        verify(this.preflightProbe, org.mockito.Mockito.times(2))
                .inspect(eq("create_task"), anyString(), any(AiContext.class), any(), any(), anyBoolean());
        verify(this.gate, never()).awaitDecision(anyString(), any(PendingToolCall.class));
        ArgumentCaptor<PendingToolCall> captor = ArgumentCaptor.forClass(PendingToolCall.class);
        verify(this.store, atLeastOnce()).putPending(eq("run-pending-arguments"), captor.capture());
        assertThat(captor.getAllValues()).filteredOn(entry -> "create_task".equals(entry.getName()))
                .hasSize(2)
                .extracting(PendingToolCall::getToolCallId)
                .containsExactly("call-create", "call-create-2");
        assertThat(captor.getAllValues()).filteredOn(entry -> "create_task".equals(entry.getName()))
                .allSatisfy(entry -> {
                    assertThat(entry.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
                    assertThat(entry.isExecuted()).isFalse();
                });
    }

    @Test
    void resolutionFailureIsBlockedWithoutCompensationForm() throws Exception {
        CreateTaskReferenceResolver resolver = mock(CreateTaskReferenceResolver.class);
        String original = "{\"taskType\":\"EXPORT\",\"defCodes\":[\"未知字典\"],\"conditions\":{}}";
        CreateTaskReferenceResolver.Resolution failed = new CreateTaskReferenceResolver.Resolution(
                CreateTaskReferenceResolver.Status.FAILED, original,
                CreateTaskReferenceResolver.FAILED_CODE);
        when(resolver.resolve(original)).thenReturn(failed);
        ReflectionTestUtils.setField(this.manager, "createTaskReferenceResolver", resolver);
        AtomicReference<String> persistedJson = new AtomicReference<>();
        org.mockito.Mockito.doAnswer(invocation -> {
            persistedJson.set(this.mapper.writeValueAsString(invocation.getArgument(1)));
            return null;
        }).when(this.store).putPending(eq("run-pending-arguments"), any(PendingToolCall.class));

        ToolExecutionResult result = execute(original);

        verify(resolver).resolve(original);
        verifyNoInteractions(this.preflightProbe);
        PendingToolCall persisted = this.mapper.readValue(persistedJson.get(), PendingToolCall.class);
        assertThat(persisted.getCode()).isEqualTo(CreateTaskReferenceResolver.FAILED_CODE);
        assertThat(persisted.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
        assertThat(persisted.isTranscriptSegmentRequired()).isTrue();
        assertThat(result.conversationHistory().toString()).contains(CreateTaskReferenceResolver.FAILED_CODE);
        verify(this.gate, never()).awaitDecision(anyString(), any(PendingToolCall.class));
    }

    @Test
    void catalogFailureDoesNotReachPreflightOrHitl() {
        installResolver(() -> {
            throw new IllegalStateException("catalog unavailable");
        });
        String original = "{\"taskType\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],\"conditions\":{}}";
        execute(original);

        verifyNoInteractions(this.preflightProbe);
        verify(this.gate, never()).awaitDecision(anyString(), any(PendingToolCall.class));
        PendingToolCall pending = capturedPending();
        assertThat(pending.getCode()).isEqualTo(CreateTaskReferenceResolver.FAILED_CODE);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
        assertThat(pending.getArguments()).isEqualTo(original);
        assertThat(pending.isExecuted()).isFalse();
    }

    @Test
    void missingResolverFailsClosedBeforePreflightOrHitl() {
        when(this.preflightProbe.inspect(eq("create_task"), anyString(), any(AiContext.class), any(), any(), anyBoolean()))
                .thenReturn(failingReport());
        String original = "{\"taskType\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],\"conditions\":{}}";
        execute(original);

        verify(this.preflightProbe, never()).inspect(anyString(), anyString(), any(AiContext.class), any(), any(), anyBoolean());
        verify(this.gate, never()).awaitDecision(anyString(), any(PendingToolCall.class));
        PendingToolCall pending = capturedPending();
        assertThat(pending.getCode()).isEqualTo(CreateTaskReferenceResolver.FAILED_CODE);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
        assertThat(pending.getArguments()).isEqualTo(original);
        assertThat(pending.isExecuted()).isFalse();
    }

    @Test
    void missingDefCodesFailClosedBeforePreflightOrHitl() {
        installResolver(List::of);
        assertDefCodesOmissionBlocked("{\"taskType\":\"EXPORT\",\"conditions\":{}}");
    }

    @Test
    void nullDefCodesFailClosedBeforePreflightOrHitl() {
        installResolver(List::of);
        assertDefCodesOmissionBlocked("{\"taskType\":\"EXPORT\",\"defCodes\":null,\"conditions\":{}}");
    }

    @Test
    void explicitEmptyDefCodesRetainPostCreateCollectionPath() {
        installResolver(List::of);
        when(this.preflightProbe.inspect(eq("create_task"), anyString(), any(AiContext.class), any(), any(), anyBoolean()))
                .thenReturn(failingReport());
        String original = "{\"taskType\":\"EXPORT\",\"defCodes\":[],\"conditions\":{}}";
        execute(original);

        ArgumentCaptor<String> arguments = ArgumentCaptor.forClass(String.class);
        verify(this.preflightProbe).inspect(eq("create_task"), arguments.capture(), any(AiContext.class), any(), any(), anyBoolean());
        assertThat(arguments.getValue()).isEqualTo(original);
        assertThat(read(arguments.getValue()).path("defCodes").isArray()).isTrue();
        assertThat(read(arguments.getValue()).path("defCodes").isEmpty()).isTrue();
        verify(this.gate, never()).awaitDecision(anyString(), any(PendingToolCall.class));
    }

    @Test
    void exportNonEmptyConditionsPassUnchanged() {
        String original = "{\"taskType\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],\"conditions\":{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"CNY\"}]}}";
        PendingToolCall pending = bind(original, "普通问答");
        assertThat(pending.getArguments()).isEqualTo(original);
        assertThat(read(pending.getArguments()).has("type")).isFalse();
        assertThat(this.preflight.inspect("create_task", pending.getArguments(), AiContext.empty()).pass()).isTrue();
    }

    @Test
    void explicitImportTaskTypeIsCreatedAsImport() {
        installResolver(List::of);
        PendingToolCall pending = bind("{\"taskType\":\"IMPORT\",\"defCodes\":[],\"conditions\":{}}", "普通问答");

        assertThat(read(pending.getArguments()).path("taskType").asText()).isEqualTo("IMPORT");
        assertThat(read(pending.getArguments()).has("type")).isFalse();
        assertThat(this.preflight.inspect("create_task", pending.getArguments(), AiContext.empty()).pass()).isTrue();
    }

    @Test
    void openWizardDefaultsToTrue() {
        PendingToolCall pending = bind("{\"taskType\":\"EXPORT\",\"defCodes\":[],\"conditions\":{}}", "普通问答");
        assertThat(RunContextRefresher.isOpenWizard(pending.getArguments())).isTrue();
    }

    @Test
    void openWizardTrueStaysTrue() {
        PendingToolCall pending = bind("{\"taskType\":\"EXPORT\",\"defCodes\":[],\"openWizard\":true,\"conditions\":{}}", "普通问答");
        assertThat(read(pending.getArguments()).has("type")).isFalse();
        assertThat(RunContextRefresher.isOpenWizard(pending.getArguments())).isTrue();
    }

    @Test
    void openWizardFalseStaysFalse() {
        String original = "{\"taskType\":\"EXPORT\",\"defCodes\":[],\"openWizard\":false,\"conditions\":{}}";
        PendingToolCall pending = bind(original, "普通问答");
        assertThat(pending.getArguments()).isEqualTo(original);
        assertThat(read(pending.getArguments()).path("taskType").asText()).isEqualTo("EXPORT");
        assertThat(read(pending.getArguments()).has("type")).isFalse();
        assertThat(RunContextRefresher.isOpenWizard(pending.getArguments())).isFalse();
    }

    @Test
    void openWizardNonBooleanStaysFalse() {
        PendingToolCall pending = bind("{\"taskType\":\"EXPORT\",\"defCodes\":[],\"openWizard\":\"yes\",\"conditions\":{}}", "普通问答");
        assertThat(read(pending.getArguments()).has("type")).isFalse();
        assertThat(RunContextRefresher.isOpenWizard(pending.getArguments())).isFalse();
    }

    @Test
    void toolCallViewsProjectNumericTaskIdForFrontendTranscript() throws Exception {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-view");
        pending.setName("start_export");
        pending.setArguments("{\"taskId\":123,\"free\":1.2300}");
        java.lang.reflect.Method method = SpToolCallingManager.class.getDeclaredMethod("toolCallViews", List.class);
        method.setAccessible(true);

        @SuppressWarnings("unchecked")
        List<TranscriptEntry.ToolCallView> views = (List<TranscriptEntry.ToolCallView>) method.invoke(null,
                List.of(pending));

        assertThat(views).singleElement()
                .satisfies(view -> assertThat(view.arguments()).isEqualTo("{\"taskId\":\"123\",\"free\":1.2300}"));
        assertThat(pending.getArguments()).isEqualTo("{\"taskId\":123,\"free\":1.2300}");
    }

    private PendingToolCall bind(String arguments, String userText) {
        return bind(arguments, userText, AiContext.empty());
    }

    private PendingToolCall bind(String arguments, String userText, AiContext context) {
        installResolver(() -> List.of(currencySlot()));
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-create");
        pending.setName("create_task");
        pending.setArguments(arguments);
        ReflectionTestUtils.invokeMethod(this.manager, "bindPendingArguments", "run-pending-arguments", context,
                List.of(pending));
        return pending;
    }

    private void installResolver(DefinitionCatalog catalog) {
        ReflectionTestUtils.setField(this.manager, "createTaskReferenceResolver",
                new CreateTaskReferenceResolver(catalog));
    }

    private ToolExecutionResult execute(String arguments) {
        return executeCalls(new AssistantMessage.ToolCall("call-create", "function", "create_task", arguments));
    }

    private ToolExecutionResult executeCalls(AssistantMessage.ToolCall... calls) {
        return executeCallsForUser("structured arguments only", calls);
    }

    private ToolExecutionResult executeCallsForUser(String userText, AssistantMessage.ToolCall... calls) {
        String runId = "run-pending-arguments";
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(runId);
        snapshot.setSessionId("session-pending-arguments");
        snapshot.setStatus(RunSnapshot.RUNNING);
        snapshot.setContext(AiContext.empty().toMap());
        when(this.store.get(runId)).thenReturn(snapshot);
        when(this.registry.of(runId)).thenReturn(this.emitter);
        when(this.codec.serializeAll(anyList())).thenReturn(List.of("[]"));
        when(this.toolRegistry.channelOf("create_task")).thenReturn(ToolMeta.Channel.BACKEND);
        when(this.toolRegistry.riskOf("create_task")).thenReturn(ToolMeta.RiskLevel.DANGER);
        when(this.toolRegistry.isContextMatched(eq("create_task"), any(AiContext.class))).thenReturn(true);
        ToolCallingChatOptions options = ToolCallingChatOptions.builder().toolContext(Map.of("runId", runId)).build();
        Prompt prompt = new Prompt(List.of(new UserMessage(userText)), options);
        AssistantMessage assistant = AssistantMessage.builder().toolCalls(List.of(calls)).build();
        return this.manager.executeToolCalls(prompt, new ChatResponse(List.of(new Generation(assistant))));
    }

    private PendingToolCall capturedPending() {
        ArgumentCaptor<PendingToolCall> captor = ArgumentCaptor.forClass(PendingToolCall.class);
        verify(this.store).putPending(eq("run-pending-arguments"), captor.capture());
        return captor.getValue();
    }

    private void assertDefCodesOmissionBlocked(String original) {
        when(this.preflightProbe.inspect(eq("create_task"), anyString(), any(AiContext.class), any(), any(), anyBoolean()))
                .thenReturn(failingReport());
        execute(original);

        verify(this.preflightProbe, never()).inspect(anyString(), anyString(), any(AiContext.class), any(), any(), anyBoolean());
        verify(this.gate, never()).awaitDecision(anyString(), any(PendingToolCall.class));
        PendingToolCall pending = capturedPending();
        assertThat(pending.getCode()).isEqualTo(CreateTaskReferenceResolver.FAILED_CODE);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
        assertThat(pending.getArguments()).isEqualTo(original);
        assertThat(pending.isExecuted()).isFalse();
    }

    private static ToolPreflightService.PreflightReport failingReport() {
        return new ToolPreflightService.PreflightReport(false, Map.of("type", "EXPORT"), List.of(
                new ToolPreflightService.PreflightReport.Check("CREATE_DEF_CODES", "configuration references", false, "stop after capture", Map.of())),
                "stop after capture", null, "", null, "reference-test");
    }

    private static SlotDefinition currencySlot() {
        return new SlotDefinition("CURRENCY", "货币字典", List.of(
                new SlotDefinition.SlotField("code", "货币代码", true, List.of("CNY", "USD"))));
    }

    private com.fasterxml.jackson.databind.JsonNode read(String arguments) {
        try {
            return this.mapper.readTree(arguments);
        }
        catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static ConfigDefinition currencyDefinition() {
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode("CURRENCY");
        definition.setName("货币字典");
        definition.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
        ConfigField field = new ConfigField();
        field.setDefCode("CURRENCY");
        field.setCode("code");
        field.setLabel("货币代码");
        field.setKey(true);
        field.setFieldType(ConfigField.FieldType.STRING);
        definition.getFields().add(field);
        return definition;
    }
}
