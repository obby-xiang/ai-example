package com.example.configmgr.ai.tool;

import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.history.TranscriptEntries;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.TestRunRegistryFactory;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tools.AiTools;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CheckJobStatusStructuredStatusTest {

    private static final String RUN_ID = "run-check-job-structured";

    private static final String SESSION_ID = "session-check-job-structured";

    private static final String JOB_ID = "41";

    private final InMemoryRunStore store = new InMemoryRunStore();

    private final AiProperties properties = new AiProperties();

    private final RunRegistry registry = TestRunRegistryFactory.create(this.store, this.properties);

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setModelId("test-model");
        this.store.save(snapshot);
    }

    @AfterEach
    void tearDown() {
        if (this.identity != null) {
            this.identity.close();
        }
    }

    @ParameterizedTest
    @EnumSource(Job.JobStatus.class)
    void checkJobStatusCallbackWritesRealJobStatusToExecutionContext(Job.JobStatus jobStatus) {
        JobService jobService = mock(JobService.class);
        Job job = job(jobStatus);
        when(jobService.findById(Long.parseLong(JOB_ID))).thenReturn(job);
        AiTools aiTools = new AiTools(mock(DefinitionService.class), mock(TaskService.class), jobService);
        ToolCallback callback = checkJobStatusCallback(aiTools);
        AtomicReference<Job.JobStatus> holder = new AtomicReference<>();

        String text = callback.call("{\"jobId\":" + JOB_ID + "}",
                new ToolContext(Map.of("jobStatus", holder)));

        assertThat(text).isEqualTo(canonicalText(jobStatus, 2, 4, 1));
        assertThat(holder.get()).as("真实 Job 枚举直接回填执行上下文，不依赖展示文本解析")
                .isEqualTo(jobStatus);
    }

    @Test
    void displayTextAloneOrUnknownStructuredValueNeverFabricatesStatus() throws Exception {
        for (String text : List.of(
                canonicalText(Job.JobStatus.FAILED, 4, 4, 1),
                "导出作业 状态:FAILED 完成",
                "作业 #41 [EXPORT] 状态:UNKNOWN 进度:4/4 错误:1",
                "作业 #41 [EXPORT] 状态:FAILED 进度:4/4 错误:未知")) {
            PendingToolCall pending = checkJobPending("ok");
            pending.setResultText(text);

            this.registry.of(RUN_ID).toolResult(pending, false, text);

            assertThat(targetOf(lastFrame()))
                    .as("没有结构化 jobStatus 时不得从展示文本反解: " + text)
                    .containsEntry("jobId", JOB_ID)
                    .doesNotContainKey("jobStatus");
            assertThat(targetOfState(TranscriptEntries.toolCallState(pending, PendingToolCall.EXECUTED)))
                    .as("历史投影同样不得从展示文本反解: " + text)
                    .containsEntry("jobId", JOB_ID)
                    .doesNotContainKey("jobStatus");
        }

        PendingToolCall invalid = checkJobPending("ok");
        invalid.setResultText(canonicalText(Job.JobStatus.FAILED, 4, 4, 1));
        withStructuredJobStatus(invalid, "UNKNOWN");
        this.registry.of(RUN_ID).toolResult(invalid, false, invalid.getResultText());

        assertThat(targetOf(lastFrame()))
                .as("未知/非法结构化值不得被猜成真实状态")
                .containsEntry("jobId", JOB_ID)
                .doesNotContainKey("jobStatus");
    }

    @Test
    void structuredJobStatusOverridesConflictingDisplayTextInSseAndHistory() throws Exception {
        PendingToolCall pending = checkJobPending("ok");
        pending.setResultText(canonicalText(Job.JobStatus.RUNNING, 1, 4, 0));
        withStructuredJobStatus(pending, Job.JobStatus.FAILED.name());

        this.registry.of(RUN_ID).toolResult(pending, false, pending.getResultText());

        assertThat(targetOf(lastFrame()))
                .containsEntry("jobId", JOB_ID)
                .containsEntry("jobStatus", Job.JobStatus.FAILED.name());
        assertThat(targetOfState(TranscriptEntries.toolCallState(pending, PendingToolCall.EXECUTED)))
                .containsEntry("jobId", JOB_ID)
                .containsEntry("jobStatus", Job.JobStatus.FAILED.name());
    }

    @Test
    void nonOkOutcomeHidesStructuredJobStatusInSseAndHistory() throws Exception {
        for (String outcome : List.of("failed", "unknown")) {
            PendingToolCall pending = checkJobPending(outcome);
            pending.setResultText(canonicalText(Job.JobStatus.FAILED, 4, 4, 1));
            withStructuredJobStatus(pending, Job.JobStatus.FAILED.name());

            this.registry.of(RUN_ID).toolResult(pending, false, pending.getResultText());

            assertThat(targetOf(lastFrame()))
                    .as("非 OK 结局不得暴露失败状态 outcome=" + outcome)
                    .containsEntry("jobId", JOB_ID)
                    .doesNotContainKey("jobStatus");
            assertThat(targetOfState(TranscriptEntries.toolCallState(pending, PendingToolCall.EXECUTED)))
                    .containsEntry("jobId", JOB_ID)
                    .doesNotContainKey("jobStatus");
        }
    }

    @Test
    void startLaunchProjectsStatusWhileCheckJobStatusKeepsJobStatusKey() {
        PendingToolCall launch = new PendingToolCall();
        launch.setToolCallId("host-start-export-run-7-7");
        launch.setName("start_export");
        launch.setKind(PendingToolCall.KIND_CONFIRM);
        launch.setArguments("{\"taskId\":\"7\"}");
        launch.setStatus(PendingToolCall.EXECUTED);
        launch.setOutcome(ToolOutcome.OK.wire());
        launch.setCreatedTaskId(7L);
        launch.setCreatedJobId(501L);
        launch.setJobStatus("RUNNING");
        String message = "经用户确认，导出作业已创建（作业 #501），启动返回时状态：RUNNING。";
        launch.setResultText(message);
        Map<String, Object> target = new java.util.LinkedHashMap<>();
        target.put("taskId", "7");
        target.put("jobId", "501");
        target.put("defCodes", List.of("MERP_HTAX_SS_140"));
        target.put("configSummary", "MERP_HTAX_SS_140（配置甲）");
        target.put("conditions", Map.of("fields", List.of()));
        target.put("conditionSummary", "不筛选（全部数据）");
        launch.setPreflight(Map.of("finalFact", Map.of("target", target, "message", message)));

        ToolResultEnvelope launchEnvelope = ToolResultEnvelope.fromPending(launch, launch.getArguments(), message);
        assertThat(launchEnvelope.target()).containsEntry("status", "RUNNING")
                .doesNotContainKey("jobStatus");

        PendingToolCall check = checkJobPending("ok");
        check.setJobStatus("FAILED");
        ToolResultEnvelope checkEnvelope = ToolResultEnvelope.fromPending(check, check.getArguments(),
                check.getResultText());
        assertThat(checkEnvelope.target()).containsEntry("jobStatus", "FAILED")
                .doesNotContainKey("status");
    }

    @Test
    void pendingJsonRoundTripPersistsStructuredJobStatus() throws Exception {
        PendingToolCall pending = checkJobPending("ok");
        pending.setResultText(canonicalText(Job.JobStatus.RUNNING, 1, 4, 0));
        withStructuredJobStatus(pending, Job.JobStatus.FAILED.name());

        String json = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(pending);
        PendingToolCall restored = AiJsonUtils.OBJECT_MAPPER.readValue(json, PendingToolCall.class);

        assertThat(AiJsonUtils.OBJECT_MAPPER.readTree(json).path("jobStatus").asText())
                .isEqualTo(Job.JobStatus.FAILED.name());
        assertThat(restored.asMap()).containsEntry("jobStatus", Job.JobStatus.FAILED.name());
    }

    private static Job job(Job.JobStatus jobStatus) {
        Job job = new Job();
        job.setId(Long.parseLong(JOB_ID));
        job.setJobType(Job.JobType.EXPORT);
        job.setStatus(jobStatus);
        job.setProgress(2);
        job.setTotal(4);
        job.setErrorCount(1);
        return job;
    }

    private static ToolCallback checkJobStatusCallback(AiTools aiTools) {
        return Arrays.stream(MethodToolCallbackProvider.builder().toolObjects(aiTools).build().getToolCallbacks())
                .filter(callback -> "check_job_status".equals(callback.getToolDefinition().name()))
                .findFirst()
                .orElseThrow();
    }

    private static PendingToolCall checkJobPending(String outcome) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-check-job-1");
        pending.setName("check_job_status");
        pending.setKind(PendingToolCall.KIND_BACKEND);
        pending.setArguments("{\"jobId\":" + JOB_ID + "}");
        pending.setStatus(PendingToolCall.EXECUTED);
        pending.setExecuted(true);
        pending.setExecutedBy("instance-test");
        pending.setOutcome(outcome);
        return pending;
    }

    private static PendingToolCall withStructuredJobStatus(PendingToolCall pending, String status) throws Exception {
        AiJsonUtils.OBJECT_MAPPER.readerForUpdating(pending)
                .readValue(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(Map.of("jobStatus", status)));
        return pending;
    }

    private static String canonicalText(Job.JobStatus status, int progress, int total, int errors) {
        return String.format("作业 #%d [EXPORT] 状态:%s 进度:%d/%d 错误:%d",
                Long.parseLong(JOB_ID), status, progress, total, errors);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> targetOf(Map<String, Object> frame) {
        Object target = frame.get("target");
        return target instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> targetOfState(Map<String, Object> state) {
        Object target = state.get("target");
        return target instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private Map<String, Object> lastFrame() {
        List<Map<String, Object>> frames = FrameWire.normalize(this.store.events(RUN_ID)).stream()
                .filter(frame -> "tool_result".equals(String.valueOf(frame.get("type"))))
                .toList();
        assertThat(frames).isNotEmpty();
        return frames.getLast();
    }
}
