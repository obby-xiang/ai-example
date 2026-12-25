package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.form.ExportStartForm;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.config.AppProperties;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.export.filter.ExportFilterConditionValidator;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportFilterOptionService;
import com.example.configmgr.export.filter.ExportFilterSchemaService;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.export.filter.ExportJobInputStore;
import com.example.configmgr.export.filter.ExportLaunchService;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.repo.TaskFileRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.LongConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 宿主 start_export 成功结果必须携带确认事实、作业号、最终任务条目与最终确认条目的结构化筛选汇总；
 * 空摘要回退指向本次启动确认卡；拒绝的宿主卡不得出现“经用户确认后/已启动”。
 */
class SpToolCallingManagerLaunchFactsTest {

    private static final String RUN_ID = "run-launch-facts";

    private static final String SESSION_ID = "s-launch-facts";

    private static final long TASK_ID = 7L;

    private static final long JOB_ID = 501L;

    private final TestRunStore store = new TestRunStore();

    private final RunRegistry registry = mock(RunRegistry.class);

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final ConfirmGate gate = mock(ConfirmGate.class);

    private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private final ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);

    private final ToolPreflightService preflight = mock(ToolPreflightService.class);

    private final ExportLaunchService launchService = mock(ExportLaunchService.class);

    private final JobService jobService = mock(JobService.class);

    private final AiProperties properties = new AiProperties();

    private final SpToolCallingManager manager = manager(Duration.ZERO, null);

    private RequestContextUtils.SafeCloseable identity;

    private SpToolCallingManager manager(Duration execTimeout, ExecutorService executor) {
        this.properties.getTool().setExecTimeout(execTimeout);
        SpToolCallingManager created = new SpToolCallingManager(this.store, this.registry, this.gate,
                this.toolRegistry, new MessageJsonCodec(), new ToolActivityBeacon(), this.cancellations,
                new ToolResultLimiter(this.properties), List.of(), this.preflight, null, null, null, this.properties,
                executor);
        created.setExportFilterDraftStore(this.draftStore);
        created.setExportLaunchService(this.launchService);
        created.setJobService(this.jobService);
        return created;
    }

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
        snapshot.setContext(AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of()).toMap());
        this.store.save(snapshot);
        when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
        when(this.cancellations.cancelState(RUN_ID)).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.toolRegistry.riskOf(AiToolNames.START_EXPORT)).thenReturn(
                com.example.configmgr.ai.tool.ToolMeta.RiskLevel.READ);
        when(this.launchService.launch(any(ExportJobInput.class), any())).thenAnswer(invocation -> {
            Job job = job();
            invocation.getArgument(1, LongConsumer.class).accept(job.getId());
            return new LaunchResult(job, invocation.getArgument(0), false);
        });
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void hostApprovedLaunchResultCarriesConfirmedJobConfigAndAppliedFilters() {
        stubConfirmedDraft(new ExportJobInput.Item("MERP_HTAX_SS_140",
                Map.of("taxCalcCommunityCode", List.of("0001"))));
        when(this.preflight.exportAppliedConditionSummary(any(), anyBoolean())).thenReturn("计税单元：0001");
        PendingToolCall pending = hostPending(PendingToolCall.APPROVED,
                argumentsWithFields("{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\","
                        + "\"value\":[\"0001\"]}"));

        String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

        PendingToolCall settled = settled(pending);
        assertThat(text).contains("经用户确认，导出作业已创建（作业 #" + JOB_ID + "），启动返回时状态：RUNNING。")
                .contains("MERP_HTAX_SS_140", "计税单元：0001")
                .contains("；筛选：计税单元：0001；进度由页面展示。")
                .doesNotContain("本轮收尾", "不自动查询", "不就预检", "不查询或等待", "不追问");
        assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.OK);
        assertThat(settled.isExecuted()).isTrue();
        assertThat(settled.getJobStatus()).isEqualTo("RUNNING");
        assertThat(settled.getResultText()).isEqualTo(text);
        HostLaunchFinalFact fact = HostLaunchFinalFact.fromMap(settled.getPreflight().get("finalFact"));
        assertThat(fact.message()).isEqualTo(text);
        assertThat(fact.target()).containsEntry("taskId", "7")
                .containsEntry("jobId", String.valueOf(JOB_ID))
                .containsEntry("defCodes", List.of("MERP_HTAX_SS_140"))
                .containsEntry("conditionSummary", "计税单元：0001");
    }

    @Test
    void hostApprovedLaunchResultUsesConfirmationCardForBlankConditions() {
        stubConfirmedDraft(new ExportJobInput.Item("MERP_HTAX_SS_140", Map.of()));
        when(this.preflight.exportAppliedConditionSummary(any(), anyBoolean())).thenReturn("");
        PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

        String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

        assertThat(text).contains("；筛选：不筛选（全部数据）；进度由页面展示。");
        assertThat(text).doesNotContain("暂未确定", "已设置筛选条件", "本轮收尾", "不自动查询", "不就预检",
                "不查询或等待", "不追问", "再次请求确认", "建议补回未采用值");
        HostLaunchFinalFact fact = HostLaunchFinalFact.fromMap(settled(pending).getPreflight().get("finalFact"));
        assertThat(fact.target()).containsEntry("conditionSummary", "不筛选（全部数据）")
                .containsEntry("conditions", Map.of("fields", List.of()));
    }

    @Test
    void rejectedHostLaunchDoesNotClaimApprovalOrLaunch() {
        stubConfirmedDraft(new ExportJobInput.Item("MERP_HTAX_SS_140", Map.of()));
        PendingToolCall pending = hostPending(PendingToolCall.REJECTED);

        String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

        assertThat(text).doesNotContain("经用户确认后", "已启动");
        verify(this.launchService, never()).launch(any(ExportJobInput.class), any());
    }

    @Test
    void timeoutExactJobReconciliationMatchesNormalFourStateSummaryVerbatimWithRealPreflightAndFrozenRecord()
            throws Exception {
        DefinitionCatalog catalog = () -> List.of(
                new SlotDefinition("MERP_HTAX_SS_140", "税则配置", "TAX_UNIT", List.of()),
                new SlotDefinition("MERP_HTAX_SS_180", "税区类型配置", "GLOBAL", List.of()));
        ExportFilterOptionService optionService = mock(ExportFilterOptionService.class);
        ExportLaunchService normalLaunch = mock(ExportLaunchService.class);
        ExportLaunchService timeoutLaunch = mock(ExportLaunchService.class);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            List<SummaryCase> cases = List.of(
                    new SummaryCase("MERP_HTAX_SS_140", Map.of(), false, "不筛选（全部数据）"),
                    new SummaryCase("MERP_HTAX_SS_180", Map.of("taxCalcCommunityCode", List.of("0001")), true,
                            "未识别到有效的筛选条件；本次未应用筛选（全部数据）"),
                    new SummaryCase("MERP_HTAX_SS_140",
                            Map.of("taxCalcCommunityCode", Arrays.asList("0001", " ")), true,
                            "计税单元：0001；部分条件不合法，未予采纳"),
                    new SummaryCase("MERP_HTAX_SS_140",
                            Map.of("taxCalcCommunityCode", List.of("0001", "0002")), false,
                            "计税单元：0001、0002"));
            for (int index = 0; index < cases.size(); index++) {
                SummaryCase summaryCase = cases.get(index);
                String normalRun = RUN_ID + "-normal-" + index;
                String timeoutRun = RUN_ID + "-timeout-" + index;
                TestRunStore runStore = new TestRunStore();
                seedRun(runStore, normalRun);
                seedRun(runStore, timeoutRun);
                RunRegistry runRegistry = mock(RunRegistry.class);
                when(runRegistry.of(anyString())).thenReturn(this.emitter);
                CancellationRegistry runCancellations = mock(CancellationRegistry.class);
                when(runCancellations.cancelState(anyString()))
                        .thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
                ExportFilterDraftStore runDraftStore = mock(ExportFilterDraftStore.class);
                when(runDraftStore.readConfirmed(anyString(), anyString()))
                        .thenReturn(new ExportFilterDraftStore.Draft(List.of(
                                new ExportJobInput.Item(summaryCase.defCode(), summaryCase.inputConditions())), 2L));
                ToolPreflightService realPreflight = realPreflight(catalog, optionService, runDraftStore);
                ExportJobInputStore inputStore = realInputStore(new HashMap<>());
                when(this.jobService.findById(JOB_ID)).thenReturn(job());
                when(normalLaunch.launch(any(ExportJobInput.class), any())).thenAnswer(invocation -> {
                    ExportJobInput submitted = invocation.getArgument(0);
                    LaunchNormalization normalization = realPreflight.normalizeExportLaunchItems(submitted);
                    ExportJobInput frozen = inputStore.freeze(1L, 101L, JOB_ID, submitted.taskId(),
                            new ExportFilterDraftStore.Draft(normalization.items(), submitted.revision()),
                            normalization.conditionsDropped());
                    invocation.getArgument(1, LongConsumer.class).accept(JOB_ID);
                    return new LaunchResult(job(), frozen, normalization.conditionsDropped());
                });
                when(timeoutLaunch.launch(any(ExportJobInput.class), any())).thenAnswer(invocation -> {
                    invocation.getArgument(1, LongConsumer.class).accept(JOB_ID);
                    Thread.sleep(300);
                    return new LaunchResult(job(), invocation.getArgument(0), false);
                });
                SpToolCallingManager normalManager = manager(runStore, runRegistry, runCancellations, Duration.ZERO,
                        null, realPreflight, inputStore, normalLaunch, runDraftStore);
                SpToolCallingManager timeoutManager = manager(runStore, runRegistry, runCancellations,
                        Duration.ofMillis(50), executor, realPreflight, inputStore, timeoutLaunch, runDraftStore);
                PendingToolCall normalPending = localHostPending(runStore, normalRun);
                PendingToolCall timeoutPending = localHostPending(runStore, timeoutRun);

                String normalText = normalManager.resolvePending(normalRun, localPrompt(normalRun), normalPending);
                String timeoutText = timeoutManager.resolvePending(timeoutRun, localPrompt(timeoutRun),
                        timeoutPending);

                PendingToolCall settledNormal = runStore.pending(normalRun, normalPending.getToolCallId());
                PendingToolCall settledTimeout = runStore.pending(timeoutRun, timeoutPending.getToolCallId());
                HostLaunchFinalFact normalFact = HostLaunchFinalFact.fromMap(
                        settledNormal.getPreflight().get("finalFact"));
                HostLaunchFinalFact timeoutFact = HostLaunchFinalFact.fromMap(
                        settledTimeout.getPreflight().get("finalFact"));
                assertThat(normalText).as(summaryCase.expectedSummary())
                        .contains("；筛选：" + summaryCase.expectedSummary())
                        .contains("启动返回时状态：RUNNING")
                        .doesNotContain("对账时状态");
                assertThat(timeoutText).as(summaryCase.expectedSummary())
                        .contains("；筛选：" + summaryCase.expectedSummary())
                        .contains("对账时状态：RUNNING")
                        .doesNotContain("启动返回时状态");
                assertThat(normalFact.target().get("conditionSummary")).isEqualTo(summaryCase.expectedSummary());
                assertThat(timeoutFact.target().get("conditionSummary")).isEqualTo(summaryCase.expectedSummary());
                assertThat(timeoutFact.target()).as("normal and timeout DTO targets must be verbatim equal")
                        .isEqualTo(normalFact.target());
                assertThat(timeoutFact.target().get("conditions")).isEqualTo(normalFact.target().get("conditions"));
                assertThat(settledNormal.effectiveOutcome()).isEqualTo(ToolOutcome.OK);
                assertThat(settledTimeout.effectiveOutcome()).isEqualTo(ToolOutcome.OK);
                assertThat(settledNormal.getResultText()).isEqualTo(normalFact.message());
                assertThat(settledTimeout.getResultText()).isEqualTo(timeoutFact.message());
                assertThat(summaryCase.expectedDropped()).isEqualTo(timeoutText.contains("部分条件不合法")
                        || timeoutText.contains("未识别到有效的筛选条件"));
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void unknownTimeoutDoesNotClaimApprovalOrLaunchFacts() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            SpToolCallingManager bounded = manager(Duration.ofMillis(50), executor);
            stubConfirmedDraft(new ExportJobInput.Item("MERP_HTAX_SS_140", Map.of()));
            when(this.launchService.launch(any(ExportJobInput.class), any())).thenAnswer(invocation -> {
                Thread.sleep(300);
                return new LaunchResult(job(), invocation.getArgument(0), false);
            });
            when(this.jobService.findByTaskId(TASK_ID)).thenReturn(List.of());
            PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

            String text = bounded.resolvePending(RUN_ID, prompt(), pending);

            assertThat(text).contains("结局未知");
            assertThat(text).doesNotContain("经用户确认", "已启动", "暂未确定");
            PendingToolCall settled = settled(pending);
            assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.UNKNOWN);
            assertThat(settled.getPreflight()).doesNotContainKey("finalFact");
            assertThat(settled.getCreatedJobId()).isNull();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void ordinaryLaunchExceptionClearsCandidateJobIdFromPendingFreshAndLedger() {
        stubConfirmedDraft(new ExportJobInput.Item("MERP_HTAX_SS_140", Map.of()));
        when(this.launchService.launch(any(ExportJobInput.class), any())).thenAnswer(invocation -> {
            invocation.getArgument(1, LongConsumer.class).accept(JOB_ID);
            throw new IllegalStateException("launch callback failed after job row creation");
        });
        PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

        this.manager.resolvePending(RUN_ID, prompt(), pending);

        PendingToolCall settled = settled(pending);
        assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.FAILED);
        assertThat(settled.effectiveCode()).isEqualTo(ToolOutcome.CODE_TOOL_EXECUTION_FAILED);
        assertThat(settled.getCreatedJobId()).isNull();
        assertThat(settled.getPreflight()).doesNotContainKey("finalFact");
        assertThat(settled.getJobStatus()).isNull();
        assertThat(this.store.idemFor(RUN_ID, pending.getToolCallId()))
                .containsEntry("outcome", ToolOutcome.FAILED.wire())
                .doesNotContainKey("createdJobId")
                .doesNotContainKey("jobStatus");
    }

    @Test
    void emptyItemsCreateFinalFactWithExplicitNoFilterSummary() {
        stubConfirmedDraft(new ExportJobInput.Item("MERP_HTAX_SS_140", Map.of()));
        PendingToolCall pending = hostPending(PendingToolCall.APPROVED,
                "{\"taskId\":\"7\",\"items\":[],\"revision\":\"2\",\"fingerprint\":\"sha256:abc\"}");

        String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

        assertThat(text).contains("#" + JOB_ID).contains("不筛选（全部数据）");
        assertThat(text).doesNotContain("经用户确认后", "已设置筛选条件");
        HostLaunchFinalFact fact = HostLaunchFinalFact.fromMap(settled(pending).getPreflight().get("finalFact"));
        assertThat(fact.target()).containsEntry("defCodes", List.of())
                .containsEntry("conditionSummary", "不筛选（全部数据）")
                .containsEntry("conditions", Map.of("fields", List.of()));
    }

    private void stubConfirmedDraft(ExportJobInput.Item item) {
        when(this.draftStore.readConfirmed(eq(RUN_ID), anyString()))
                .thenReturn(new ExportFilterDraftStore.Draft(List.of(item), 2L));
    }

    private PendingToolCall hostPending(String status) {
        return hostPending(status, arguments(status));
    }

    private PendingToolCall hostPending(String status, String arguments) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(ExportStartForm.toolCallId(RUN_ID, TASK_ID));
        pending.setName(AiToolNames.START_EXPORT);
        pending.setType("function");
        pending.setArguments(arguments);
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setStatus(status);
        pending.setHostIssued(true);
        this.store.putPending(RUN_ID, pending);
        return pending;
    }

    private static String arguments(String status) {
        String conditions = PendingToolCall.REJECTED.equals(status) ? "{}" : "{\"fields\":[]}";
        return "{\"taskId\":\"7\",\"items\":[{\"defCode\":\"MERP_HTAX_SS_140\",\"conditions\":" + conditions + "}],"
                + "\"revision\":\"2\",\"fingerprint\":\"sha256:abc\"}";
    }

    private static String argumentsWithFields(String fields) {
        return "{\"taskId\":\"7\",\"items\":[{\"defCode\":\"MERP_HTAX_SS_140\",\"conditions\":{\"fields\":["
                + fields + "]}}],\"revision\":\"2\",\"fingerprint\":\"sha256:abc\"}";
    }

    private PendingToolCall settled(PendingToolCall pending) {
        return this.store.pending(RUN_ID, pending.getToolCallId());
    }

    private static Prompt prompt() {
        Map<String, Object> toolContext = new LinkedHashMap<>();
        toolContext.put("runId", RUN_ID);
        toolContext.put("sessionId", SESSION_ID);
        return new Prompt(List.of(new UserMessage("继续启动导出")),
                ToolCallingChatOptions.builder().toolContext(toolContext).build());
    }

    private ToolPreflightService realPreflight(DefinitionCatalog catalog, ExportFilterOptionService optionService,
                                               ExportFilterDraftStore runDraftStore) {
        ExportFilterSchemaService schemas = new ExportFilterSchemaService(catalog);
        ToolPreflightService real = ToolPreflightServiceTestFactory.create(this.jobService,
                mock(TaskFileRepository.class), mock(DefinitionService.class));
        real.setExportFilterSchemaService(schemas);
        real.setExportFilterConditionValidator(new ExportFilterConditionValidator(schemas, optionService));
        real.setExportFilterOptionService(optionService);
        real.setExportFilterDraftStore(runDraftStore);
        return real;
    }

    @SuppressWarnings("unchecked")
    private static ExportJobInputStore realInputStore(Map<String, String> storage) {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenAnswer(invocation -> storage.get(invocation.getArgument(0)));
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenAnswer(invocation -> {
            List<String> keys = invocation.getArgument(1);
            storage.put(keys.getFirst(), invocation.getArgument(2));
            return 1L;
        });
        return new ExportJobInputStore(redis, new AppProperties());
    }

    private SpToolCallingManager manager(TestRunStore runStore, RunRegistry runRegistry,
                                         CancellationRegistry runCancellations, Duration execTimeout,
                                         ExecutorService executor, ToolPreflightService toolPreflight,
                                         ExportJobInputStore inputStore, ExportLaunchService launches,
                                         ExportFilterDraftStore runDraftStore) {
        AiProperties localProperties = new AiProperties();
        localProperties.getTool().setExecTimeout(execTimeout);
        SpToolCallingManager created = new SpToolCallingManager(runStore, runRegistry, this.gate,
                this.toolRegistry, new MessageJsonCodec(), new ToolActivityBeacon(), runCancellations,
                new ToolResultLimiter(localProperties), List.of(), toolPreflight, null, null, null,
                localProperties, executor);
        created.setExportFilterDraftStore(runDraftStore);
        created.setExportLaunchService(launches);
        created.setJobService(this.jobService);
        created.setExportJobInputStore(inputStore);
        return created;
    }

    private static void seedRun(TestRunStore runStore, String runId) {
        RunSnapshot snapshot = runStore.seedRun(runId, SESSION_ID);
        snapshot.setContext(AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of()).toMap());
        runStore.save(snapshot);
    }

    private static PendingToolCall localHostPending(TestRunStore runStore, String runId) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(ExportStartForm.toolCallId(runId, TASK_ID));
        pending.setName(AiToolNames.START_EXPORT);
        pending.setType("function");
        pending.setArguments("{\"taskId\":\"" + TASK_ID + "\"}");
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setStatus(PendingToolCall.APPROVED);
        pending.setHostIssued(true);
        runStore.putPending(runId, pending);
        return pending;
    }

    private static Prompt localPrompt(String runId) {
        Map<String, Object> toolContext = new LinkedHashMap<>();
        toolContext.put("runId", runId);
        toolContext.put("sessionId", SESSION_ID);
        return new Prompt(List.of(new UserMessage("继续启动导出")),
                ToolCallingChatOptions.builder().toolContext(toolContext).build());
    }

    private record SummaryCase(String defCode, Map<String, Object> inputConditions, boolean expectedDropped,
                               String expectedSummary) {
    }

    private static Job job() {
        Job job = new Job();
        job.setId(JOB_ID);
        job.setTaskId(TASK_ID);
        job.setJobType(Job.JobType.EXPORT);
        job.setStatus(Job.JobStatus.RUNNING);
        job.setCreatedAt(LocalDateTime.now());
        return job;
    }

    private static final class TestRunStore extends InMemoryRunStore {

        @Override
        public void completeExecution(String runId, PendingToolCall pending, long claimedEpoch, String claimedBy) {
            putPending(runId, pending);
        }
    }
}
