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
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.export.filter.ExportLaunchService;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.service.JobService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.LongConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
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
            return job;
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
        when(this.preflight.exportAppliedConditionSummary(any())).thenReturn("计税单元：0001");
        PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

        String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

        assertThat(text).contains("经用户确认后", "#" + JOB_ID, "MERP_HTAX_SS_140", "计税单元：0001");
        assertThat(settled(pending).effectiveOutcome()).isEqualTo(ToolOutcome.OK);
        assertThat(settled(pending).isExecuted()).isTrue();
    }

    @Test
    void hostApprovedLaunchResultUsesConfirmationCardForBlankConditions() {
        stubConfirmedDraft(new ExportJobInput.Item("MERP_HTAX_SS_140", Map.of()));
        when(this.preflight.exportAppliedConditionSummary(any())).thenReturn("");
        PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

        String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

        assertThat(text).contains("；筛选：筛选条件以本次启动确认卡为准；配置项取最终任务条目，筛选取最终确认条目的结构化汇总；进度由页面展示。本轮收尾，不自动查询进度或下载，不就预检和启动确认已处理的筛选条件追问或再次请求确认，也不追问或建议补回未采用值。");
        assertThat(text).doesNotContain("暂未确定", "不筛选（全部数据）", "已设置筛选条件");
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
    void timeoutExactJobReconciliationCarriesConfirmedFacts() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            SpToolCallingManager bounded = manager(Duration.ofMillis(50), executor);
            stubConfirmedDraft(new ExportJobInput.Item("MERP_HTAX_SS_140",
                    Map.of("taxCalcCommunityCode", List.of("0001"))));
            when(this.preflight.exportAppliedConditionSummary(any())).thenReturn("计税单元：0001");
            when(this.launchService.launch(any(ExportJobInput.class), any())).thenAnswer(invocation -> {
                invocation.getArgument(1, LongConsumer.class).accept(JOB_ID);
                Thread.sleep(300);
                return job();
            });
            when(this.jobService.findById(JOB_ID)).thenReturn(job());
            PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

            String text = bounded.resolvePending(RUN_ID, prompt(), pending);

            assertThat(text).contains("经用户确认后", "#" + JOB_ID, "MERP_HTAX_SS_140", "计税单元：0001");
            assertThat(settled(pending).effectiveOutcome()).isEqualTo(ToolOutcome.OK);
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
                return job();
            });
            when(this.jobService.findByTaskId(TASK_ID)).thenReturn(List.of());
            PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

            String text = bounded.resolvePending(RUN_ID, prompt(), pending);

            assertThat(text).contains("结局未知");
            assertThat(text).doesNotContain("经用户确认后", "已启动", "暂未确定");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void emptyItemsKeepBaselineTextWithoutConditionSummary() {
        stubConfirmedDraft(new ExportJobInput.Item("MERP_HTAX_SS_140", Map.of()));
        PendingToolCall pending = hostPending(PendingToolCall.APPROVED,
                "{\"taskId\":\"7\",\"items\":[],\"revision\":\"2\",\"fingerprint\":\"sha256:abc\"}");

        String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

        assertThat(text).contains("#" + JOB_ID);
        assertThat(text).doesNotContain("暂未确定", "经用户确认后", "配置项");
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
        String conditions = PendingToolCall.REJECTED.equals(status)
                ? "{}" : "{\"taxCalcCommunityCode\":[\"0001\"]}";
        return "{\"taskId\":\"7\",\"items\":[{\"defCode\":\"MERP_HTAX_SS_140\",\"conditions\":" + conditions + "}],"
                + "\"revision\":\"2\",\"fingerprint\":\"sha256:abc\"}";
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
