package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.form.ImportPrepareForm;
import com.example.configmgr.ai.form.ImportPrepareSubmission;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConfirmGateImportPrecheckTest {

    private static final String RUN_ID = "run-confirm-import";

    private static final String SESSION_ID = "session-confirm-import";

    private static final long TASK_ID = 7L;

    private static final String TOOL_CALL_ID = ImportPrepareForm.toolCallId(RUN_ID, TASK_ID);

    private final InMemoryRunStore store = new InMemoryRunStore(true);

    private final RunRegistry registry = mock(RunRegistry.class);

    private final ToolPreflightService preflight = mock(ToolPreflightService.class);

    private ConfirmGate gate;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        when(this.registry.of(RUN_ID)).thenReturn(mock(SseChatEmitter.class));
        this.gate = new ConfirmGate(this.store, this.registry, new AiProperties(),
                mock(CancellationRegistry.class), mock(ToolActivityBeacon.class), List.of(), null, null);
        this.gate.setPreflight(this.preflight);
        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setLanguage("ZH");
        snapshot.setContext(AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, "ACTIVE", Map.of()).toMap());
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        this.store.save(snapshot);
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(TOOL_CALL_ID);
        pending.setName(AiToolNames.START_PRECHECK);
        pending.setType("function");
        pending.setArguments("{\"taskId\":" + TASK_ID + "}");
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setStatus(PendingToolCall.PENDING);
        pending.setHostIssued(true);
        pending.setPreflight(report("prep-old", true).asMap());
        this.store.putPending(RUN_ID, pending);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void approvalWithoutImportSubmissionIsRejectedWithZeroDecision() {
        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, null))
                .isInstanceOf(IllegalArgumentException.class);

        PendingToolCall pending = this.store.pending(RUN_ID, TOOL_CALL_ID);
        assertThat(pending.getStatus()).as("无候选必须拒绝、零决策").isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getPreflight()).containsEntry("reportHash", "prep-old")
                .doesNotContainKey("submission");
        assertThat(this.store.decisionOf(RUN_ID, TOOL_CALL_ID)).as("未写决策 guard").isNull();
        verify(this.preflight, never()).inspectStartPrecheckPreparation(anyString(), any(AiContext.class));
        verify(this.preflight, never()).inspectStartPrecheckLaunch(anyString(), any(AiContext.class));
        verify(this.preflight, never()).inspectStartPrecheckLaunch(anyString(), any(AiContext.class),
                any(ImportPrepareSubmission.class));
    }

    @Test
    void approvalIsRefusedWhenImportPreparationBaselineChanged() {
        when(this.preflight.inspectStartPrecheckPreparation(anyString(), any(AiContext.class)))
                .thenReturn(report("prep-new", true));

        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, null, null,
                submission("upload-1", "COUNTRY.xlsx")))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(this.store.pending(RUN_ID, TOOL_CALL_ID).getStatus()).isEqualTo(PendingToolCall.PENDING);
        verify(this.preflight, never()).inspectStartPrecheckLaunch(anyString(), any(AiContext.class),
                any(ImportPrepareSubmission.class));
    }

    @Test
    void approvalIsRefusedWhenImportLaunchPrecheckFails() {
        when(this.preflight.inspectStartPrecheckPreparation(anyString(), any(AiContext.class)))
                .thenReturn(report("prep-old", true));
        when(this.preflight.inspectStartPrecheckLaunch(anyString(), any(AiContext.class), any(ImportPrepareSubmission.class)))
                .thenReturn(new ToolPreflightService.ImportLaunchInspection(report("launch-fail", false), null));

        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, null, null,
                submission("upload-1", "COUNTRY.xlsx")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(this.store.pending(RUN_ID, TOOL_CALL_ID).getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(this.store.pending(RUN_ID, TOOL_CALL_ID).getPreflight())
                .containsEntry("reportHash", "prep-old").doesNotContainKey("submission");
    }

    @Test
    void approvalRecordsLaunchFactsHashAndCompleteSubmissionOnSamePending() {
        when(this.preflight.inspectStartPrecheckPreparation(anyString(), any(AiContext.class)))
                .thenReturn(report("prep-old", true));
        ImportPrepareSubmission normalized = submission("upload-1", "COUNTRY.xlsx");
        when(this.preflight.inspectStartPrecheckLaunch(anyString(), any(AiContext.class), any(ImportPrepareSubmission.class)))
                .thenReturn(new ToolPreflightService.ImportLaunchInspection(report("launch-new", true), normalized));

        ConfirmGate.Submission submission = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, null, null,
                normalized);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        PendingToolCall approved = this.store.pending(RUN_ID, TOOL_CALL_ID);
        assertThat(approved.getStatus()).isEqualTo(PendingToolCall.APPROVED);
        assertThat(approved.getPreflight())
                .as("批准时把完整启动报告/launchFactsHash 与规范化 submission 写入同一 pending.preflight")
                .containsEntry("reportHash", "launch-new")
                .containsEntry("submission", normalized.toWhitelistMap());
    }

    @Test
    void approvalPersistsNormalizedSubmissionOnPendingPreflightAndKeepsLaunchHash() {
        when(this.preflight.inspectStartPrecheckPreparation(anyString(), any(AiContext.class)))
                .thenReturn(report("prep-old", true));
        ImportPrepareSubmission candidate = submission("upload-1", "COUNTRY.xlsx");
        when(this.preflight.inspectStartPrecheckLaunch(anyString(), any(AiContext.class), any(ImportPrepareSubmission.class)))
                .thenReturn(new ToolPreflightService.ImportLaunchInspection(report("launch-new", true),
                        submission("upload-1", "COUNTRY.xlsx")));

        ConfirmGate.Submission submission = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, null, null,
                candidate);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        PendingToolCall approved = this.store.pending(RUN_ID, TOOL_CALL_ID);
        assertThat(approved.getStatus()).isEqualTo(PendingToolCall.APPROVED);
        assertThat(approved.getPreflight())
                .as("报告指纹仍取本次 launch facts（展示型提交值不参与哈希）")
                .containsEntry("reportHash", "launch-new");
        Object stored = approved.getPreflight().get("submission");
        assertThat(stored).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> submissionMap = (Map<String, Object>) stored;
        assertThat(submissionMap.keySet()).containsExactly("mode", "defCodes", "files", "serverFiles");
        assertThat(submissionMap).containsEntry("mode", "EXCEL");
        assertThat(submissionMap.get("defCodes")).isEqualTo(List.of("COUNTRY"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> files = (List<Map<String, Object>>) submissionMap.get("files");
        assertThat(files).hasSize(1);
        assertThat(files.getFirst()).containsEntry("uploadFileId", "upload-1")
                .containsEntry("fileName", "COUNTRY.xlsx")
                .containsEntry("type", "xlsx");
        assertThat(files.getFirst().get("size")).as("展示型大小保持数值类型").isEqualTo(12);
        assertThat(files.getFirst().get("coveredDefCodes")).isEqualTo(List.of("COUNTRY"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> serverFiles = (List<Map<String, Object>>) submissionMap.get("serverFiles");
        assertThat(serverFiles).hasSize(1);
        assertThat(serverFiles.getFirst()).containsEntry("defCode", "COUNTRY")
                .containsEntry("fileName", "COUNTRY.xlsx")
                .containsEntry("fileType", "UPLOAD")
                .containsEntry("storageKey", "storage-country");
    }

    @Test
    void failedPreparationWritesNoSubmissionAndKeepsPendingUntouched() {
        when(this.preflight.inspectStartPrecheckPreparation(anyString(), any(AiContext.class)))
                .thenReturn(report("prep-new", true));

        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, null, null,
                submission("upload-1", "COUNTRY.xlsx")))
                .isInstanceOf(IllegalArgumentException.class);

        PendingToolCall pending = this.store.pending(RUN_ID, TOOL_CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getPreflight()).as("失败不改写原 preflight").containsEntry("reportHash", "prep-old")
                .doesNotContainKey("submission");
        assertThat(this.store.decisionOf(RUN_ID, TOOL_CALL_ID)).as("未写决策 guard").isNull();
        verify(this.preflight, never()).inspectStartPrecheckLaunch(anyString(), any(AiContext.class));
    }

    @Test
    void failedSubmissionCheckWritesNoApprovalOrSubmission() {
        when(this.preflight.inspectStartPrecheckPreparation(anyString(), any(AiContext.class)))
                .thenReturn(report("prep-old", true));
        when(this.preflight.inspectStartPrecheckLaunch(anyString(), any(AiContext.class), any(ImportPrepareSubmission.class)))
                .thenReturn(new ToolPreflightService.ImportLaunchInspection(report("launch-fail", false), null));

        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, null, null,
                submission("upload-1", "COUNTRY.xlsx")))
                .isInstanceOf(IllegalArgumentException.class);

        PendingToolCall pending = this.store.pending(RUN_ID, TOOL_CALL_ID);
        assertThat(pending.getStatus()).as("失败不出现“批准已写但快照缺失”").isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getPreflight()).containsEntry("reportHash", "prep-old")
                .doesNotContainKey("submission");
        assertThat(this.store.decisionOf(RUN_ID, TOOL_CALL_ID)).isNull();
    }

    @Test
    void rejectionAndOtherToolsCannotCarryOrConsumeImportSubmission() {
        when(this.preflight.inspectStartPrecheckPreparation(anyString(), any(AiContext.class)))
                .thenReturn(report("prep-old", true));

        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, false, "不要了", null,
                submission("upload-1", "COUNTRY.xlsx")))
                .as("拒绝不得携带 importSubmission").isInstanceOf(IllegalArgumentException.class);
        PendingToolCall afterReject = this.store.pending(RUN_ID, TOOL_CALL_ID);
        assertThat(afterReject.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(afterReject.getPreflight()).doesNotContainKey("submission");

        String otherCallId = "call-create-task";
        PendingToolCall other = new PendingToolCall();
        other.setToolCallId(otherCallId);
        other.setName(AiToolNames.CREATE_TASK);
        other.setType("function");
        other.setArguments("{\"taskType\":\"IMPORT\"}");
        other.setKind(PendingToolCall.KIND_CONFIRM);
        other.setStatus(PendingToolCall.PENDING);
        other.setHostIssued(true);
        other.setPreflight(report("create-hash", true).asMap());
        this.store.putPending(RUN_ID, other);

        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, otherCallId, true, null, null,
                submission("upload-1", "COUNTRY.xlsx")))
                .as("其它工具不得消费 importSubmission").isInstanceOf(IllegalArgumentException.class);
        PendingToolCall untouched = this.store.pending(RUN_ID, otherCallId);
        assertThat(untouched.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(untouched.getPreflight()).doesNotContainKey("submission");
    }

    @Test
    void concurrentApprovalsWithSameSubmissionKeepSingleWinnerAndFirstValue() throws Exception {
        when(this.preflight.inspectStartPrecheckPreparation(anyString(), any(AiContext.class)))
                .thenReturn(report("prep-old", true));
        when(this.preflight.inspectStartPrecheckLaunch(anyString(), any(AiContext.class), any(ImportPrepareSubmission.class)))
                .thenReturn(new ToolPreflightService.ImportLaunchInspection(report("launch-new", true),
                        submission("upload-1", "COUNTRY.xlsx")));

        List<ConfirmGate.Submission> outcomes = runConcurrently(
                submission("upload-1", "COUNTRY.xlsx"), submission("upload-1", "COUNTRY.xlsx"));

        assertThat(outcomes).extracting(ConfirmGate.Submission::outcome)
                .containsExactlyInAnyOrder(ConfirmGate.Outcome.ACCEPTED, ConfirmGate.Outcome.DUPLICATE);
        PendingToolCall approved = this.store.pending(RUN_ID, TOOL_CALL_ID);
        assertThat(approved.getStatus()).isEqualTo(PendingToolCall.APPROVED);
        assertThat(storedUploadFileId(approved)).isEqualTo("upload-1");
    }

    @Test
    void concurrentApprovalsWithDifferentSubmissionsKeepSingleWinnerAndWinnerContent() throws Exception {
        when(this.preflight.inspectStartPrecheckPreparation(anyString(), any(AiContext.class)))
                .thenReturn(report("prep-old", true));
        when(this.preflight.inspectStartPrecheckLaunch(anyString(), any(AiContext.class), any(ImportPrepareSubmission.class)))
                .thenAnswer(invocation -> {
                    ImportPrepareSubmission candidate = invocation.getArgument(2);
                    return new ToolPreflightService.ImportLaunchInspection(report("launch-new", true), candidate);
                });

        List<ConfirmGate.Submission> outcomes = runConcurrently(
                submission("upload-1", "COUNTRY.xlsx"), submission("upload-2", "OTHER.xlsx"));

        ConfirmGate.Submission winner = outcomes.stream()
                .filter(item -> item.outcome() == ConfirmGate.Outcome.ACCEPTED).findFirst().orElseThrow();
        ConfirmGate.Submission loser = outcomes.stream()
                .filter(item -> item.outcome() != ConfirmGate.Outcome.ACCEPTED).findFirst().orElseThrow();
        assertThat(winner.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        assertThat(loser.outcome()).as("后到（异内容）不得覆盖首个 PENDING 决策").isEqualTo(ConfirmGate.Outcome.DUPLICATE);
        PendingToolCall approved = this.store.pending(RUN_ID, TOOL_CALL_ID);
        assertThat(approved.getStatus()).isEqualTo(PendingToolCall.APPROVED);
        String storedId = storedUploadFileId(approved);
        assertThat(storedId).isIn("upload-1", "upload-2");
        String winnerFile = outcomes.indexOf(winner) == 0 ? "COUNTRY.xlsx" : "OTHER.xlsx";
        assertThat(storedId).as("落库提交值必须来自抢到首写的那个请求").isEqualTo(
                "COUNTRY.xlsx".equals(winnerFile) ? "upload-1" : "upload-2");
    }

    private List<ConfirmGate.Submission> runConcurrently(ImportPrepareSubmission first,
                                                         ImportPrepareSubmission second) throws Exception {
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
            List<java.util.concurrent.Future<ConfirmGate.Submission>> futures = new java.util.ArrayList<>();
            for (ImportPrepareSubmission candidate : List.of(first, second)) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, null, null, candidate);
                }));
            }
            start.countDown();
            List<ConfirmGate.Submission> results = new java.util.ArrayList<>();
            for (java.util.concurrent.Future<ConfirmGate.Submission> future : futures) {
                results.add(future.get(10, java.util.concurrent.TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private static String storedUploadFileId(PendingToolCall pending) {
        Object submission = pending.getPreflight().get("submission");
        if (!(submission instanceof Map<?, ?> map)) {
            return null;
        }
        Object files = map.get("files");
        if (!(files instanceof List<?> list) || list.isEmpty() || !(list.getFirst() instanceof Map<?, ?> file)) {
            return null;
        }
        Object uploadFileId = file.get("uploadFileId");
        return uploadFileId == null ? null : String.valueOf(uploadFileId);
    }

    private static ImportPrepareSubmission submission(String uploadFileId, String fileName) {
        return new ImportPrepareSubmission("EXCEL", List.of("COUNTRY"),
                List.of(new ImportPrepareSubmission.File(uploadFileId, fileName, 12L, "xlsx", List.of("COUNTRY"))),
                List.of(new ImportPrepareSubmission.ServerFile("COUNTRY", fileName, "UPLOAD", "storage-country")));
    }

    private static ToolPreflightService.PreflightReport report(String hash, boolean pass) {
        return new ToolPreflightService.PreflightReport(pass, Map.of("taskId", String.valueOf(TASK_ID)),
                List.of(), "将启动预检", "A", null, null, hash);
    }
}
