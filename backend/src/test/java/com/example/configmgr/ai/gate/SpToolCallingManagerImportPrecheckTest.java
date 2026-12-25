package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.form.ImportPrepareForm;
import com.example.configmgr.ai.form.ImportPrepareSubmission;
import com.example.configmgr.ai.form.ReviewAssignmentForm;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.service.JobService;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 宿主导入准备卡（start_precheck）的 claimed execution 叶与精确对账契约。
 */
class SpToolCallingManagerImportPrecheckTest {

    private static final String RUN_ID = "run-host-precheck";

    private static final String SESSION_ID = "session-host-precheck";

    private static final long TASK_ID = 7L;

    private static final long JOB_ID = 601L;

    private static final String ARGS = "{\"taskId\":7}";

    private final TestRunStore store = new TestRunStore();

    private final RunRegistry registry = mock(RunRegistry.class);

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final ConfirmGate gate = mock(ConfirmGate.class);

    private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private final ToolPreflightService preflight = mock(ToolPreflightService.class);

    private final JobService jobService = mock(JobService.class);

    private ExecutorService timeoutExecutor;

    private SpToolCallingManager manager;

    private SpToolCallingManager boundedManager;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        AiProperties properties = new AiProperties();
        properties.getTool().setExecTimeout(Duration.ZERO);
        this.timeoutExecutor = Executors.newFixedThreadPool(2);
        this.manager = manager(properties, null);
        AiProperties bounded = new AiProperties();
        bounded.getTool().setExecTimeout(Duration.ofMillis(150));
        this.boundedManager = manager(bounded, this.timeoutExecutor);
        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
        snapshot.setContext(AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, "ACTIVE", Map.of()).toMap());
        this.store.save(snapshot);
        when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
        when(this.cancellations.cancelState(RUN_ID)).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        ToolPreflightService.PreflightReport report = report("h1");
        when(this.preflight.inspect(eq(AiToolNames.START_PRECHECK), anyString(), any(AiContext.class), any(), any(), anyBoolean()))
                .thenReturn(report);
        when(this.jobService.createAndStartPrecheck(eq(TASK_ID), anyString(), any(LongConsumer.class)))
                .thenAnswer(invocation -> {
                    Job job = job(JOB_ID, TASK_ID, Job.JobType.PRECHECK);
                    invocation.getArgument(2, LongConsumer.class).accept(job.getId());
                    return job;
                });
        when(this.jobService.findById(JOB_ID)).thenReturn(job(JOB_ID, TASK_ID, Job.JobType.PRECHECK));
    }

    @AfterEach
    void tearDown() {
        this.timeoutExecutor.shutdownNow();
        this.identity.close();
    }

    @Test
    void hostApprovedStartPrecheckCreatesJobAndRecordsFinalFact() throws Exception {
        PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

        String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

        assertThat(text).contains("经用户确认，预检作业已创建（作业 #" + JOB_ID + "），启动返回时状态：RUNNING。")
                .contains("配置项：COUNTRY（配置）；上传方式：EXCEL；进度由页面展示。")
                .contains("COUNTRY（配置）")
                .doesNotContain("对账时状态", "本轮收尾", "不查询或等待", "不自动查询", "不就预检", "不追问");
        verify(this.jobService, times(1)).createAndStartPrecheck(eq(TASK_ID), eq("h1"), any(LongConsumer.class));
        PendingToolCall settled = this.store.pending(RUN_ID, pending.getToolCallId());
        assertThat(settled.isExecuted()).isTrue();
        assertThat(settled.getCreatedJobId()).isEqualTo(JOB_ID);
        assertThat(settled.getJobStatus()).isEqualTo("RUNNING");
        assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.OK);
        assertThat(settled.getResultText()).isEqualTo(text);
        HostLaunchFinalFact fact = HostLaunchFinalFact.fromMap(settled.getPreflight().get("finalFact"));
        assertThat(fact.message()).isEqualTo(text);
        assertThat(fact.target()).containsEntry("mode", "EXCEL")
                .containsEntry("configSummary", "COUNTRY（配置）")
                .containsEntry("defCodes", List.of("COUNTRY"))
                .containsOnlyKeys("taskId", "jobId", "mode", "defCodes", "configSummary", "files",
                        "serverFiles");
        assertThat(this.store.idemFor(RUN_ID, pending.getToolCallId())).isNotNull();
        JsonNode envelope = modelEnvelope(settled, text);
        assertThat(envelope.path("target").path("taskId").asText()).isEqualTo(String.valueOf(TASK_ID));
        assertThat(envelope.path("target").path("jobId").asText()).isEqualTo(String.valueOf(JOB_ID));
        assertThat(envelope.path("target").path("status").asText()).isEqualTo("RUNNING");
        assertThat(envelope.path("target").path("mode").asText()).isEqualTo("EXCEL");
        assertThat(envelope.path("target").path("serverFiles").get(0).has("storageKey")).isFalse();
    }

    @Test
    void modelInitiatedStartPrecheckIsNotExecuted() {
        PendingToolCall pending = pending("call-model-precheck", PendingToolCall.KIND_BACKEND,
                PendingToolCall.PENDING);
        this.store.putPending(RUN_ID, pending);

        String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

        assertThat(text).contains(SpToolCallingManager.NON_HOST_START_PRECHECK_TEXT);
        verify(this.jobService, never()).createAndStartPrecheck(any(Long.class), anyString(), any(LongConsumer.class));
        assertThat(this.store.pending(RUN_ID, pending.getToolCallId()).getStatus())
                .isEqualTo(PendingToolCall.BLOCKED);
        assertThat(this.store.pending(RUN_ID, pending.getToolCallId()).effectiveCode())
                .isEqualTo(ToolOutcome.CODE_SCOPE_NOT_DISCLOSED);
    }

    @Test
    void forgedHostIdentityIsNotExecuted() {
        PendingToolCall pending = pending("host-start-precheck-other-run-7", PendingToolCall.KIND_CONFIRM,
                PendingToolCall.APPROVED);
        pending.setHostIssued(true);
        this.store.putPending(RUN_ID, pending);

        String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

        assertThat(text).contains(SpToolCallingManager.NON_HOST_START_PRECHECK_TEXT);
        verify(this.jobService, never()).createAndStartPrecheck(any(Long.class), anyString(), any(LongConsumer.class));
    }

    @ParameterizedTest
    @ValueSource(strings = { PendingToolCall.PENDING, PendingToolCall.REJECTED, PendingToolCall.CANCELLED })
    void nonApprovedHostStartNeverLaunches(String status) {
        PendingToolCall pending = hostPending(status);

        this.manager.resolvePending(RUN_ID, prompt(), pending);

        verify(this.jobService, never()).createAndStartPrecheck(any(Long.class), anyString(), any(LongConsumer.class));
    }

    @Test
    void ledgerHitDoesNotCreateAgainAndPreservesFinalFact() {
        PendingToolCall pending = hostPending(PendingToolCall.APPROVED);
        PendingToolCall recorded = hostPending(PendingToolCall.APPROVED);
        String message = "经用户确认，预检作业已创建（作业 #900），启动返回时状态：RUNNING。";
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("taskId", String.valueOf(TASK_ID));
        target.put("jobId", "900");
        target.put("mode", "EXCEL");
        target.put("defCodes", List.of("COUNTRY"));
        target.put("configSummary", "COUNTRY（配置）");
        Map<String, Object> file = new LinkedHashMap<>();
        file.put("uploadFileId", "upload-1");
        file.put("fileName", "COUNTRY.xlsx");
        file.put("size", 12);
        file.put("type", "xlsx");
        file.put("coveredDefCodes", List.of("COUNTRY"));
        target.put("files", List.of(file));
        target.put("serverFiles", List.of(Map.of("defCode", "COUNTRY", "fileName", "COUNTRY.xlsx",
                "fileType", "UPLOAD")));
        Map<String, Object> finalFact = Map.of("target", target, "message", message);
        recorded.setOutcome(ToolOutcome.OK.wire());
        recorded.setCreatedJobId(900L);
        recorded.setJobStatus("RUNNING");
        recorded.setExecutedBy("instance-a");
        Map<String, Object> preflight = new LinkedHashMap<>(recorded.getPreflight());
        preflight.put("finalFact", finalFact);
        recorded.setPreflight(preflight);
        this.store.appendLedger(RUN_ID, recorded, message);

        String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

        assertThat(text).isEqualTo(message);
        verify(this.jobService, never()).createAndStartPrecheck(any(Long.class), anyString(), any(LongConsumer.class));
        assertThat(this.store.pending(RUN_ID, pending.getToolCallId()).getCreatedJobId()).isEqualTo(900L);
        assertThat(this.store.pending(RUN_ID, pending.getToolCallId()).getPreflight())
                .containsEntry("finalFact", finalFact);
    }

    @Test
    void hostApprovedStartPrecheckMapsFailedJobWithoutFinalFact() {
        when(this.jobService.createAndStartPrecheck(eq(TASK_ID), anyString(), any(LongConsumer.class)))
                .thenAnswer(invocation -> {
                    Job job = job(JOB_ID, TASK_ID, Job.JobType.PRECHECK);
                    job.setStatus(Job.JobStatus.FAILED);
                    invocation.getArgument(2, LongConsumer.class).accept(job.getId());
                    return job;
                });
        PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

        String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

        PendingToolCall settled = this.store.pending(RUN_ID, pending.getToolCallId());
        assertThat(text).contains("预检作业启动失败（作业 #" + JOB_ID + "），状态：FAILED。");
        assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.FAILED);
        assertThat(settled.effectiveCode()).isEqualTo(ToolOutcome.CODE_TOOL_EXECUTION_FAILED);
        assertThat(settled.getJobStatus()).isEqualTo("FAILED");
        assertThat(settled.getPreflight()).doesNotContainKey("finalFact");
    }

    @Test
    void jobLaunchSurvivesCancellationAfterClaim() {
        PendingToolCall pending = hostPending(PendingToolCall.APPROVED);
        when(this.jobService.createAndStartPrecheck(eq(TASK_ID), anyString(), any(LongConsumer.class)))
                .thenAnswer(invocation -> {
                    RunSnapshot snapshot = this.store.get(RUN_ID);
                    snapshot.setStatus(RunSnapshot.CANCELLED);
                    this.store.save(snapshot);
                    Job job = job(JOB_ID, TASK_ID, Job.JobType.PRECHECK);
                    invocation.getArgument(2, LongConsumer.class).accept(job.getId());
                    return job;
                });

        String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

        assertThat(text).contains("经用户确认，预检作业已创建（作业 #" + JOB_ID + "），启动返回时状态：RUNNING。");
        PendingToolCall settled = this.store.pending(RUN_ID, pending.getToolCallId());
        assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.OK);
        assertThat(settled.getCreatedJobId()).isEqualTo(JOB_ID);
    }

    @Test
    void timeoutReconcilesOnlyByExactCreatedJobId() throws Exception {
        AtomicReference<Long> observed = new AtomicReference<>();
        when(this.jobService.createAndStartPrecheck(eq(TASK_ID), anyString(), any(LongConsumer.class)))
                .thenAnswer(invocation -> {
                    invocation.getArgument(2, LongConsumer.class).accept(JOB_ID);
                    sleep(500L);
                    return null;
                });
        PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

        String text = this.boundedManager.resolvePending(RUN_ID, prompt(), pending);

        assertThat(text).contains("经用户确认，预检作业已创建（作业 #" + JOB_ID + "），对账时状态：RUNNING。")
                .contains("配置项：COUNTRY（配置）；上传方式：EXCEL；进度由页面展示。")
                .doesNotContain("启动返回时状态", "本轮收尾", "不查询或等待", "不自动查询", "不就预检", "不追问");
        PendingToolCall settled = this.store.pending(RUN_ID, pending.getToolCallId());
        assertThat(settled.getCreatedJobId()).isEqualTo(JOB_ID);
        assertThat(settled.getJobStatus()).isEqualTo("RUNNING");
        assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.OK);
        assertThat(settled.getResultText()).isEqualTo(text);
        assertThat(observed.get()).isNull();
        HostLaunchFinalFact fact = HostLaunchFinalFact.fromMap(settled.getPreflight().get("finalFact"));
        assertThat(fact.message()).isEqualTo(text);
        assertThat(fact.target()).containsEntry("mode", "EXCEL")
                .containsEntry("configSummary", "COUNTRY（配置）");
        JsonNode envelope = modelEnvelope(settled, text);
        assertThat(envelope.path("target").path("taskId").asText()).isEqualTo(String.valueOf(TASK_ID));
        assertThat(envelope.path("target").path("jobId").asText()).isEqualTo(String.valueOf(JOB_ID));
        assertThat(envelope.path("target").path("status").asText()).isEqualTo("RUNNING");
    }

    @Test
    void timeoutWithoutCreatedJobIdStaysUnknownEvenWithFreshJob() {
        when(this.jobService.createAndStartPrecheck(eq(TASK_ID), anyString(), any(LongConsumer.class)))
                .thenAnswer(invocation -> {
                    sleep(500L);
                    return null;
                });
        when(this.jobService.findByTaskId(TASK_ID)).thenReturn(List.of(job(777L, TASK_ID, Job.JobType.PRECHECK)));
        PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

        String text = this.boundedManager.resolvePending(RUN_ID, prompt(), pending);

        assertThat(text).contains("TOOL_TIMEOUT");
        PendingToolCall settled = this.store.pending(RUN_ID, pending.getToolCallId());
        assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.UNKNOWN);
        assertThat(settled.getCreatedJobId()).isNull();
    }

    @Test
    void createdJobIdOfOtherTaskOrTypeStaysUnknown() {
        when(this.jobService.findById(JOB_ID)).thenReturn(job(JOB_ID, 99L, Job.JobType.PRECHECK));
        when(this.jobService.createAndStartPrecheck(eq(TASK_ID), anyString(), any(LongConsumer.class)))
                .thenAnswer(invocation -> {
                    invocation.getArgument(2, LongConsumer.class).accept(JOB_ID);
                    sleep(500L);
                    return null;
                });
        PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

        String text = this.boundedManager.resolvePending(RUN_ID, prompt(), pending);

        assertThat(text).contains("TOOL_TIMEOUT");
        PendingToolCall settled = this.store.pending(RUN_ID, pending.getToolCallId());
        assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.UNKNOWN);
    }

    @Test
    void successfulStartReviewPredicateRequiresResolvedOkStartReview() {
        PendingToolCall ok = new PendingToolCall();
        ok.setToolCallId("call-review-ok");
        ok.setName(AiToolNames.START_REVIEW);
        ok.setStatus(PendingToolCall.EXECUTED);
        ok.setOutcome(ToolOutcome.OK.wire());
        assertThat(ReviewAssignmentForm.hasSuccessfulStartReview(List.of(ok))).isTrue();

        PendingToolCall failed = new PendingToolCall();
        failed.setToolCallId("call-review-failed");
        failed.setName(AiToolNames.START_REVIEW);
        failed.setStatus(PendingToolCall.EXECUTED);
        failed.setOutcome(ToolOutcome.FAILED.wire());
        PendingToolCall cancelled = new PendingToolCall();
        cancelled.setToolCallId("call-review-cancelled");
        cancelled.setName(AiToolNames.START_REVIEW);
        cancelled.setStatus(PendingToolCall.CANCELLED);
        cancelled.setOutcome(ToolOutcome.CANCELLED.wire());
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-review-pending");
        pending.setName(AiToolNames.START_REVIEW);
        pending.setStatus(PendingToolCall.PENDING);
        PendingToolCall other = new PendingToolCall();
        other.setToolCallId("call-workspace");
        other.setName(AiToolNames.GET_WORKSPACE_STATE);
        other.setStatus(PendingToolCall.EXECUTED);
        other.setOutcome(ToolOutcome.OK.wire());
        PendingToolCall okNotResolved = new PendingToolCall();
        okNotResolved.setToolCallId("call-review-ok-but-pending");
        okNotResolved.setName(AiToolNames.START_REVIEW);
        okNotResolved.setStatus(PendingToolCall.PENDING);
        okNotResolved.setOutcome(ToolOutcome.OK.wire());

        assertThat(ReviewAssignmentForm.hasSuccessfulStartReview(
                List.of(failed, cancelled, pending, other, okNotResolved))).isFalse();
        assertThat(ReviewAssignmentForm.hasSuccessfulStartReview(List.of(failed, ok))).isTrue();
    }

    private SpToolCallingManager manager(AiProperties properties, ExecutorService toolTimeoutExecutor) {
        SpToolCallingManager created = new SpToolCallingManager(this.store, this.registry, this.gate,
                this.toolRegistry, new MessageJsonCodec(), new ToolActivityBeacon(), this.cancellations,
                new ToolResultLimiter(properties), List.of(), this.preflight, null, null, null, properties,
                toolTimeoutExecutor);
        created.setJobService(this.jobService);
        return created;
    }

    private PendingToolCall hostPending(String status) {
        PendingToolCall pending = pending(ImportPrepareForm.toolCallId(RUN_ID, TASK_ID),
                PendingToolCall.KIND_CONFIRM, status);
        pending.setHostIssued(true);
        pending.setPreflight(launchPreflight());
        this.store.putPending(RUN_ID, pending);
        return pending;
    }

    private static PendingToolCall pending(String toolCallId, String kind, String status) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(toolCallId);
        pending.setName(AiToolNames.START_PRECHECK);
        pending.setType("function");
        pending.setArguments(ARGS);
        pending.setKind(kind);
        pending.setStatus(status);
        pending.setPreflight(launchPreflight());
        return pending;
    }

    private static Map<String, Object> launchPreflight() {
        ImportPrepareSubmission submission = new ImportPrepareSubmission("EXCEL", List.of("COUNTRY"),
                List.of(new ImportPrepareSubmission.File("upload-1", "COUNTRY.xlsx", 12345L, "xlsx",
                        List.of("COUNTRY"))),
                List.of(new ImportPrepareSubmission.ServerFile("COUNTRY", "COUNTRY.xlsx", "UPLOAD",
                        "secret/storage")));
        Map<String, Object> preflight = new LinkedHashMap<>(report("h1").asMap());
        preflight.put("configSummary", "COUNTRY（配置）");
        preflight.put("submission", submission.toWhitelistMap());
        return preflight;
    }

    private static ToolPreflightService.PreflightReport report(String hash) {
        return new ToolPreflightService.PreflightReport(true, Map.of("taskId", String.valueOf(TASK_ID)),
                List.of(), "将启动预检", "COUNTRY（配置）", null, null, hash);
    }

    private static Job job(long id, long taskId, Job.JobType type) {
        Job job = new Job();
        job.setId(id);
        job.setTaskId(taskId);
        job.setJobType(type);
        job.setStatus(Job.JobStatus.RUNNING);
        return job;
    }

    private JsonNode modelEnvelope(PendingToolCall pending, String text) throws Exception {
        String modelJson = ReflectionTestUtils.invokeMethod(this.manager, "modelData", pending, text);
        String raw = ToolResultEnvelope.unwrapModelJson(modelJson);
        return AiJsonUtils.OBJECT_MAPPER.readTree(raw);
    }

    private static Prompt prompt() {
        Map<String, Object> toolContext = new LinkedHashMap<>();
        toolContext.put("runId", RUN_ID);
        toolContext.put("sessionId", SESSION_ID);
        return new Prompt(List.of(new UserMessage("继续预检")),
                ToolCallingChatOptions.builder().toolContext(toolContext).build());
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class TestRunStore extends InMemoryRunStore {

        @Override
        public void completeExecution(String runId, PendingToolCall pending, long claimedEpoch, String claimedBy) {
            putPending(runId, pending);
        }
    }
}
