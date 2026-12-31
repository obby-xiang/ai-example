package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.export.filter.ExportFilterConditionValidator;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportFilterOptionService;
import com.example.configmgr.export.filter.ExportFilterSchemaService;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConfirmGateExportRejectionTest {

    private static final String RUN_ID = "run-export-rejection";
    private static final String SESSION_ID = "session-export-rejection";
    private static final String TOOL_CALL_ID = "call-export-rejection";
    private static final long TASK_ID = 7L;

    private final RequestContextUtils.SafeCloseable identity = RequestContextUtils.useContext(1L, 101L);
    private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;
    private final ToggleRunStore store = new ToggleRunStore();
    private final RunRegistry registry = mock(RunRegistry.class);
    private final SseChatEmitter emitter = mock(SseChatEmitter.class);
    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);
    private final ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
    private final ToolPreflightService preflight = mock(ToolPreflightService.class);
    private final ConfirmGate gate = new ConfirmGate(this.store, this.registry, new AiProperties(),
            this.cancellations, mock(ToolActivityBeacon.class), List.of());

    private ExportFilterDraftStore.Draft current;

    @BeforeEach
    void setUp() throws Exception {
        this.current = new ExportFilterDraftStore.Draft(List.of(new ExportJobInput.Item("CURRENCY",
                Map.of("code", "CNY", "name", "旧名称"))), 4L);
        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setLanguage("ZH");
        snapshot.setStatus(RunSnapshot.RUNNING);
        this.store.save(snapshot);
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(TOOL_CALL_ID);
        pending.setName(AiToolNames.START_EXPORT);
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setStatus(PendingToolCall.PENDING);
        pending.setArguments(arguments(this.current.items(), this.current.revision()));
        this.store.seedPending(RUN_ID, pending);
        when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
        when(this.cancellations.cancelState(anyString()))
                .thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.draftStore.read(SESSION_ID, RUN_ID)).thenReturn(this.current);
        when(this.preflight.inspect(anyString(), anyString(), any(), any())).thenReturn(
                new ToolPreflightService.PreflightReport(true, Map.of(), List.of(), "valid", null, "", null, "valid"));
        doAnswer(invocation -> {
            PendingToolCall target = invocation.getArgument(0);
            ExportFilterDraftStore.Draft draft = invocation.getArgument(2);
            target.setArguments(ToolPreflightService.confirmedExportArguments(target.getArguments(), draft));
            target.setPreflight(Map.of("target", Map.of("taskId", TASK_ID)));
            return null;
        }).when(this.preflight).refreshConfirmedExport(any(PendingToolCall.class), any(), any(), any());
        this.gate.setExportFilterDraftStore(this.draftStore);
        this.gate.setPreflight(this.preflight);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void bothEmptyDraftAndSubmissionAreAcceptedAsExplicitNoFilter() throws Exception {
        this.current = new ExportFilterDraftStore.Draft(List.of(), 4L);
        when(this.draftStore.read(SESSION_ID, RUN_ID)).thenReturn(this.current);
        PendingToolCall pending = this.store.pending(RUN_ID, TOOL_CALL_ID);
        pending.setArguments(arguments(List.of(), 4L));
        this.store.putPending(RUN_ID, pending);
        when(this.preflight.inspect(anyString(), anyString(), any(), any())).thenReturn(
                new ToolPreflightService.PreflightReport(true, Map.of(), List.of(), "valid", null, "", null, "valid"));
        ExportJobInput empty = new ExportJobInput(TASK_ID, List.of(), 4L,
                ToolPreflightService.exportFingerprint(TASK_ID, List.of()));

        ConfirmGate.Submission submission = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "批准", empty);

        assertThat(submission.outcome()).as("双方空表 ⇒ 合法明确不筛选").isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        assertNoDraftStoreWrite();
        assertThat(this.store.lastExportDraft).isEqualTo(new ExportFilterDraftStore.Draft(List.of(), 5L));
        assertNoEarlyConfirmInvocation();
        assertThat(this.store.exportDecisionCalls).as("EXPORT 批准必须走五键原子决策").isEqualTo(1);
        assertThat(this.store.genericDecisionCalls).isZero();
    }

    @Test
    void singleSideEmptySubmissionAgainstEmptyDraftIsRejected() throws Exception {
        this.current = new ExportFilterDraftStore.Draft(List.of(), 4L);
        when(this.draftStore.read(SESSION_ID, RUN_ID)).thenReturn(this.current);
        PendingToolCall pending = this.store.pending(RUN_ID, TOOL_CALL_ID);
        pending.setArguments(arguments(List.of(), 4L));
        this.store.putPending(RUN_ID, pending);
        List<ExportJobInput.Item> currency = List.of(new ExportJobInput.Item("CURRENCY",
                Map.of("code", "CNY", "name", "旧名称")));
        ExportJobInput input = new ExportJobInput(TASK_ID, currency, 4L,
                ToolPreflightService.exportFingerprint(TASK_ID, currency));

        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "批准", input))
                .as("草稿与挂起为空、提交非空 ⇒ 定义不一致")
                .isInstanceOf(RunContextRefresher.ExportFilterDraftWriteException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class);
        verify(this.draftStore, never()).write(anyString(), anyString(), anyList());
        assertNoEarlyConfirmInvocation();
        assertThat(this.store.exportDecisionCalls).isZero();
    }

    @Test
    void singleSideEmptySubmissionAgainstNonEmptyDraftIsRejected() throws Exception {
        ExportJobInput empty = new ExportJobInput(TASK_ID, List.of(), 4L,
                ToolPreflightService.exportFingerprint(TASK_ID, List.of()));

        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "批准", empty))
                .as("草稿与挂起非空、提交为空 ⇒ 定义不一致")
                .isInstanceOf(RunContextRefresher.ExportFilterDraftWriteException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class);
        verify(this.draftStore, never()).write(anyString(), anyString(), anyList());
        assertNoEarlyConfirmInvocation();
        assertThat(this.store.exportDecisionCalls).isZero();
    }

    @Test
    void definitionComparisonRejectsSizeAndCodeMismatches() throws Exception {
        List<ExportJobInput.Item> currency = this.current.items();
        ExportJobInput twoItems = new ExportJobInput(TASK_ID,
                List.of(currency.getFirst(), new ExportJobInput.Item("ROLE", Map.of("roleCode", "R"))), 4L,
                ToolPreflightService.exportFingerprint(TASK_ID, List.of(currency.getFirst(),
                        new ExportJobInput.Item("ROLE", Map.of("roleCode", "R")))));
        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "批准", twoItems))
                .as("条数不同 ⇒ 定义不一致")
                .isInstanceOf(RunContextRefresher.ExportFilterDraftWriteException.class);

        List<ExportJobInput.Item> role = List.of(new ExportJobInput.Item("ROLE", Map.of("roleCode", "R")));
        ExportJobInput otherCode = new ExportJobInput(TASK_ID, role, 4L,
                ToolPreflightService.exportFingerprint(TASK_ID, role));
        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "批准", otherCode))
                .as("同长不同 defCode ⇒ 定义不一致")
                .isInstanceOf(RunContextRefresher.ExportFilterDraftWriteException.class);

        ExportJobInput same = new ExportJobInput(TASK_ID, currency, 4L,
                ToolPreflightService.exportFingerprint(TASK_ID, currency));
        when(this.preflight.inspect(anyString(), anyString(), any(), any())).thenReturn(
                new ToolPreflightService.PreflightReport(true, Map.of(), List.of(), "valid", null, "", null, "valid"));
        assertThat(this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "批准", same).outcome())
                .as("同长同 defCode ⇒ 正常进入批准路径")
                .isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        assertThat(this.store.exportDecisionCalls).isEqualTo(1);
    }

    @Test
    void approvalValidatesAndRefreshesWithSingleDirectoryRead() throws Exception {
        this.current = new ExportFilterDraftStore.Draft(List.of(
                new ExportJobInput.Item("CURRENCY", Map.of())), 4L);
        when(this.draftStore.read(SESSION_ID, RUN_ID)).thenReturn(this.current);
        PendingToolCall pending = this.store.pending(RUN_ID, TOOL_CALL_ID);
        pending.setArguments(arguments(this.current.items(), this.current.revision()));
        this.store.putPending(RUN_ID, pending);
        AtomicInteger reads = new AtomicInteger();
        DefinitionCatalog catalog = () -> {
            reads.incrementAndGet();
            return List.of(new SlotDefinition("CURRENCY", "货币字典", "GLOBAL", List.of()));
        };
        ExportFilterSchemaService schemaService = new ExportFilterSchemaService(catalog);
        ExportFilterOptionService optionService = mock(ExportFilterOptionService.class);
        JobService jobService = mock(JobService.class);
        Task task = new Task();
        task.setId(TASK_ID);
        task.setType(Task.TaskType.EXPORT);
        task.setTitle("Export");
        task.setCurrentStep("EXPORT");
        task.setStatus(Task.TaskStatus.ACTIVE);
        var item = new com.example.configmgr.task.entity.TaskItem();
        item.setDefCode("CURRENCY");
        task.setItems(List.of(item));
        when(jobService.findTask(TASK_ID)).thenReturn(java.util.Optional.of(task));
        when(jobService.finalizedConflict(any(Task.class), any())).thenReturn(null);
        when(jobService.inFlightConflict(eq(TASK_ID), any())).thenReturn(null);
        when(jobService.latestPrecheck(TASK_ID)).thenReturn(java.util.Optional.empty());
        TaskFileRepository taskFileRepository = mock(TaskFileRepository.class);
        when(taskFileRepository.findByTaskId(TASK_ID)).thenReturn(List.of());
        ToolPreflightService real = new ToolPreflightService(jobService, taskFileRepository,
                mock(DefinitionService.class));
        real.setExportFilterSchemaService(schemaService);
        real.setExportFilterConditionValidator(new ExportFilterConditionValidator(schemaService, optionService));
        real.setExportFilterOptionService(optionService);
        real.setExportFilterDraftStore(this.draftStore);
        this.gate.setPreflight(real);
        ExportJobInput input = new ExportJobInput(TASK_ID, this.current.items(), this.current.revision(),
                ToolPreflightService.exportFingerprint(TASK_ID, this.current.items()));

        ConfirmGate.Submission submission = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "批准", input);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        assertThat(reads).hasValue(1);
    }

    @Test
    void rejectionDoesNotPersistEditedValuesOrTouchDraft() throws Exception {
        List<ExportJobInput.Item> edited = List.of(new ExportJobInput.Item("CURRENCY",
                Map.of("code", "EUR", "name", "欧元")));
        ExportJobInput input = new ExportJobInput(TASK_ID, edited, this.current.revision(),
                ToolPreflightService.exportFingerprint(TASK_ID, this.current.items()));
        String original = this.store.pending(RUN_ID, TOOL_CALL_ID).getArguments();

        ConfirmGate.Submission submission = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, false, "用户取消", input);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        assertThat(submission.resumeTrigger().triggered()).isFalse();
        PendingToolCall rejected = this.store.pending(RUN_ID, TOOL_CALL_ID);
        assertThat(rejected.getStatus()).isEqualTo(PendingToolCall.REJECTED);
        assertThat(rejected.getCode()).as("合法拒绝路径必须显式写 REJECTED code").isEqualTo(ToolOutcome.CODE_REJECTED);
        assertThat(rejected.isExecuted()).isFalse();
        assertThat(rejected.getArguments()).isEqualTo(original);
        verify(this.draftStore, never()).read(anyString(), anyString());
        verify(this.draftStore, never()).write(anyString(), anyString(), anyList());
        assertNoEarlyConfirmInvocation();
        assertThat(this.store.exportDecisionCalls).isZero();
        assertThat(this.store.genericDecisionCalls).isEqualTo(1);
    }

    @Test
    void rejectionWithoutInputKeepsLegacyArgumentsAndSkipsDraftWrites() {
        String original = this.store.pending(RUN_ID, TOOL_CALL_ID).getArguments();

        ConfirmGate.Submission submission = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, false, "用户拒绝");

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        PendingToolCall rejected = this.store.pending(RUN_ID, TOOL_CALL_ID);
        assertThat(rejected.getStatus()).isEqualTo(PendingToolCall.REJECTED);
        assertThat(rejected.getCode()).as("合法拒绝路径必须显式写 REJECTED code").isEqualTo(ToolOutcome.CODE_REJECTED);
        assertThat(rejected.getArguments()).isEqualTo(original);
        verify(this.draftStore, never()).read(anyString(), anyString());
        verify(this.draftStore, never()).write(anyString(), anyString(), anyList());
        assertNoEarlyConfirmInvocation();
    }

    @Test
    void invalidRejectionInputStillRejectsWithoutDraftAccess() {
        String original = this.store.pending(RUN_ID, TOOL_CALL_ID).getArguments();
        List<ExportJobInput.Item> edited = List.of(new ExportJobInput.Item("CURRENCY",
                Map.of("code", "EUR", "name", "欧元")));
        ExportJobInput invalid = new ExportJobInput(TASK_ID, edited, this.current.revision() - 1L,
                ToolPreflightService.exportFingerprint(TASK_ID, this.current.items()));

        ConfirmGate.Submission submission = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, false, "用户取消", invalid);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        PendingToolCall rejected = this.store.pending(RUN_ID, TOOL_CALL_ID);
        assertThat(rejected.getStatus()).isEqualTo(PendingToolCall.REJECTED);
        assertThat(rejected.getCode()).as("合法拒绝路径必须显式写 REJECTED code").isEqualTo(ToolOutcome.CODE_REJECTED);
        assertThat(rejected.getArguments()).isEqualTo(original);
        verify(this.draftStore, never()).read(anyString(), anyString());
        verify(this.draftStore, never()).write(anyString(), anyString(), anyList());
        assertNoEarlyConfirmInvocation();
    }

    @Test
    void approvalWritesDraftAndPassesValidatedPayloadToAtomicDecision() throws Exception {
        List<ExportJobInput.Item> edited = List.of(new ExportJobInput.Item("CURRENCY",
                Map.of("code", "EUR", "name", "欧元")));
        ExportJobInput input = new ExportJobInput(TASK_ID, edited, this.current.revision(),
                ToolPreflightService.exportFingerprint(TASK_ID, this.current.items()));
        when(this.preflight.inspect(anyString(), anyString(), any(), any())).thenReturn(
                new ToolPreflightService.PreflightReport(true, Map.of(), List.of(), "valid", null, "", null, "valid"));

        ConfirmGate.Submission submission = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "用户批准", input);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        PendingToolCall approved = this.store.pending(RUN_ID, TOOL_CALL_ID);
        assertThat(approved.getStatus()).isEqualTo(PendingToolCall.APPROVED);
        assertThat(this.mapper.readTree(approved.getArguments()).path("revision").asLong()).isEqualTo(5L);
        assertNoDraftStoreWrite();
        assertThat(this.store.lastExportDraft).isEqualTo(new ExportFilterDraftStore.Draft(edited, 5L));
        assertNoEarlyConfirmInvocation();
        assertThat(this.store.exportDecisionCalls).isEqualTo(1);
        assertThat(this.store.genericDecisionCalls).isZero();
    }

    @Test
    void failedApprovalPreflightKeepsDraftAndPendingRetryable() throws Exception {
        List<ExportJobInput.Item> edited = List.of(new ExportJobInput.Item("CURRENCY",
                Map.of("code", "EUR", "name", "欧元")));
        ExportJobInput input = new ExportJobInput(TASK_ID, edited, this.current.revision(),
                ToolPreflightService.exportFingerprint(TASK_ID, this.current.items()));
        PendingToolCall pending = this.store.pending(RUN_ID, TOOL_CALL_ID);
        String originalArguments = pending.getArguments();
        ToolPreflightService.PreflightReport invalid = new ToolPreflightService.PreflightReport(false, Map.of(),
                List.of(), "invalid", null, "", null, "invalid");
        ToolPreflightService.PreflightReport valid = new ToolPreflightService.PreflightReport(true, Map.of(),
                List.of(), "valid", null, "", null, "valid");
        when(this.draftStore.read(SESSION_ID, RUN_ID)).thenAnswer(invocation -> this.current);
        when(this.preflight.inspect(anyString(), anyString(), any(), any())).thenReturn(invalid);
        doAnswer(invocation -> {
            PendingToolCall target = invocation.getArgument(0);
            ExportFilterDraftStore.Draft draft = invocation.getArgument(2);
            target.setArguments(ToolPreflightService.confirmedExportArguments(target.getArguments(), draft));
            ToolPreflightService.PreflightReport report = this.preflight.inspect(target.getName(),
                    target.getArguments(), invocation.getArgument(1), ToolPreflightService.ExportStepPolicy.EXPORT_ONLY);
            if (!report.pass()) {
                throw new IllegalStateException("Confirmed export preflight failed");
            }
            target.setPreflight(report.asMap());
            return null;
        }).when(this.preflight).refreshConfirmedExport(any(PendingToolCall.class), any(), any(), any());

        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "用户批准", input))
                .isInstanceOf(RunContextRefresher.ExportFilterDraftWriteException.class);

        assertThat(this.current.revision()).isEqualTo(4L);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getArguments()).isEqualTo(originalArguments);
        assertThat(this.store.exportDecisionCalls).isZero();
        assertNoEarlyConfirmInvocation();
        assertNoDraftStoreWrite();

        when(this.preflight.inspect(anyString(), anyString(), any(), any())).thenReturn(valid);
        ConfirmGate.Submission retry = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "用户批准", input);

        assertThat(retry.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        assertThat(this.current.revision()).isEqualTo(4L);
        PendingToolCall approved = this.store.pending(RUN_ID, TOOL_CALL_ID);
        assertThat(approved.getStatus()).isEqualTo(PendingToolCall.APPROVED);
        assertThat(this.mapper.readTree(approved.getArguments()).path("revision").asLong()).isEqualTo(5L);
        assertThat(this.store.lastExportDraft).isEqualTo(new ExportFilterDraftStore.Draft(edited, 5L));
        assertNoEarlyConfirmInvocation();
        assertNoDraftStoreWrite();
        assertThat(this.store.exportDecisionCalls).isEqualTo(1);
    }

    @Test
    void failedApprovalWithAdvancedSnapshotKeepsOriginalExceptionWithoutBlockedContext() throws Exception {
        List<ExportJobInput.Item> edited = List.of(new ExportJobInput.Item("CURRENCY",
                Map.of("code", "EUR", "name", "欧元")));
        ExportJobInput input = new ExportJobInput(TASK_ID, edited, this.current.revision(),
                ToolPreflightService.exportFingerprint(TASK_ID, this.current.items()));
        doThrow(new IllegalStateException("Confirmed export preflight failed"))
                .when(this.preflight).refreshConfirmedExport(any(PendingToolCall.class), any(), any(), any());

        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "用户批准", input))
                .isInstanceOf(RunContextRefresher.ExportFilterDraftWriteException.class);

        RunSnapshot stored = this.store.get(RUN_ID);
        assertThat(AiContext.fromMap(stored.getContext()).getExtra())
                .as("快照已非 SUSPENDED ⇒ blocked context 不得写回")
                .doesNotContainKey(RunContextRefresher.EXTRA_EXPORT_FILTER_DRAFT_WRITE_FAILED);
    }

    @Test
    void claimNullTestDoubleStillAcceptsWithoutExportPublish() throws Exception {
        ExportJobInput input = new ExportJobInput(TASK_ID, this.current.items(), this.current.revision(),
                ToolPreflightService.exportFingerprint(TASK_ID, this.current.items()));
        this.store.returnNullClaim = true;

        ConfirmGate.Submission submission = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "批准", input);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        assertThat(this.store.exportDecisionCalls).isEqualTo(1);
        verify(this.emitter).confirmDecision(any(PendingToolCall.class), anyString(), any(), anyLong());
    }

    @Test
    void guardLostConvergesToRecordedDecisionWithoutReceipt() throws Exception {
        ExportJobInput input = new ExportJobInput(TASK_ID, this.current.items(), this.current.revision(),
                ToolPreflightService.exportFingerprint(TASK_ID, this.current.items()));
        this.store.tryRecordDecision(RUN_ID, TOOL_CALL_ID, PendingToolCall.REJECTED);

        ConfirmGate.Submission submission = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "批准", input);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.DUPLICATE);
        assertNoEarlyConfirmInvocation();
        assertThat(this.store.exportDecisionCalls).isEqualTo(1);
        assertThat(this.store.genericDecisionCalls).isZero();
        PendingToolCall converged = this.store.pendingRaw(RUN_ID, TOOL_CALL_ID);
        assertThat(converged.getStatus()).as("按既有已决 guard 收敛，批准不得覆盖").isEqualTo(PendingToolCall.REJECTED);
        assertThat(converged.isExecuted()).isFalse();
        verify(this.emitter, never()).confirmDecision(any(PendingToolCall.class), anyString(), any(), anyLong());
    }

    @Test
    void guardExceptionDoesNotSendReceiptOrReturnAccepted() throws Exception {
        ExportJobInput input = new ExportJobInput(TASK_ID, this.current.items(), this.current.revision(),
                ToolPreflightService.exportFingerprint(TASK_ID, this.current.items()));
        this.store.decisionFailure = new AiStateUnavailableException("decision guard unavailable");

        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "批准", input))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(this.store.exportDecisionCalls).isEqualTo(1);
        assertThat(this.store.pending(RUN_ID, TOOL_CALL_ID).getStatus()).isEqualTo(PendingToolCall.PENDING);
        verify(this.emitter, never()).confirmDecision(any(PendingToolCall.class), anyString(), any(), anyLong());
    }

    @Test
    void exportDecisionUnavailableDoesNotSendReceiptOrWritePartialPending() throws Exception {
        ExportJobInput input = new ExportJobInput(TASK_ID, this.current.items(), this.current.revision(),
                ToolPreflightService.exportFingerprint(TASK_ID, this.current.items()));
        this.store.decisionFailure = new AiStateUnavailableException("redis unavailable");

        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "批准", input))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(this.store.pending(RUN_ID, TOOL_CALL_ID).getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(this.store.pending(RUN_ID, TOOL_CALL_ID).isExecuted()).isFalse();
        assertThat(this.store.exportDecisionCalls).isEqualTo(1);
        verify(this.emitter, never()).confirmDecision(any(PendingToolCall.class), anyString(), any(), anyLong());
    }

    @Test
    void refreshPhaseValidationFailureDoesNotWriteConfirmedOrLatest() throws Exception {
        List<ExportJobInput.Item> edited = List.of(new ExportJobInput.Item("CURRENCY",
                Map.of("code", "EUR", "name", "欧元")));
        ExportJobInput input = new ExportJobInput(TASK_ID, edited, this.current.revision(),
                ToolPreflightService.exportFingerprint(TASK_ID, this.current.items()));
        doThrow(new IllegalStateException("Confirmed export preflight failed"))
                .when(this.preflight).refreshConfirmedExport(any(PendingToolCall.class), any(), any(), any());

        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "用户批准", input))
                .isInstanceOf(RunContextRefresher.ExportFilterDraftWriteException.class)
                .hasCauseInstanceOf(IllegalStateException.class);

        assertThat(this.store.pending(RUN_ID, TOOL_CALL_ID).getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(this.store.exportDecisionCalls).isZero();
        assertThat(this.store.genericDecisionCalls).isZero();
        assertNoEarlyConfirmInvocation();
        assertNoDraftStoreWrite();
        assertThat(this.current.revision()).isEqualTo(4L);
    }

    @Test
    void approvalUsesInMemoryDraftWithoutWritingDraftBeforeDecision() throws Exception {
        List<ExportJobInput.Item> edited = List.of(new ExportJobInput.Item("CURRENCY",
                Map.of("code", "EUR", "name", "欧元")));
        ExportJobInput input = new ExportJobInput(TASK_ID, edited, this.current.revision(),
                ToolPreflightService.exportFingerprint(TASK_ID, this.current.items()));

        ConfirmGate.Submission submission = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "用户批准", input);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        assertThat(this.store.lastExportDraft).isEqualTo(new ExportFilterDraftStore.Draft(edited, 5L));
        assertNoDraftStoreWrite();
    }

    @Test
    void guardLostDoesNotWriteDraftAndPreservesDraftRevision() throws Exception {
        ExportJobInput input = new ExportJobInput(TASK_ID, this.current.items(), this.current.revision(),
                ToolPreflightService.exportFingerprint(TASK_ID, this.current.items()));
        this.store.tryRecordDecision(RUN_ID, TOOL_CALL_ID, PendingToolCall.REJECTED);

        ConfirmGate.Submission submission = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "用户批准", input);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.DUPLICATE);
        assertNoDraftStoreWrite();
        assertThat(this.current.revision()).isEqualTo(4L);
    }

    @Test
    void decisionFailureLeavesDraftUnchangedAndSameRevisionRetrySucceeds() throws Exception {
        List<ExportJobInput.Item> edited = List.of(new ExportJobInput.Item("CURRENCY",
                Map.of("code", "EUR", "name", "欧元")));
        ExportJobInput input = new ExportJobInput(TASK_ID, edited, this.current.revision(),
                ToolPreflightService.exportFingerprint(TASK_ID, this.current.items()));
        this.store.decisionFailure = new AiStateUnavailableException("redis unavailable");

        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "用户批准", input))
                .isInstanceOf(AiStateUnavailableException.class);
        assertNoDraftStoreWrite();
        assertThat(this.current).isEqualTo(new ExportFilterDraftStore.Draft(this.current.items(), 4L));

        this.store.decisionFailure = null;
        ConfirmGate.Submission retry = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "用户批准", input);

        assertThat(retry.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        assertNoDraftStoreWrite();
        assertThat(this.current.revision()).isEqualTo(4L);
        assertThat(this.store.lastExportDraft).isEqualTo(new ExportFilterDraftStore.Draft(edited, 5L));
        PendingToolCall approved = this.store.pending(RUN_ID, TOOL_CALL_ID);
        assertThat(approved.getStatus()).isEqualTo(PendingToolCall.APPROVED);
        assertThat(this.mapper.readTree(approved.getArguments()).path("revision").asLong()).isEqualTo(5L);
    }

    @Test
    void decisionFailureThenCancelOrStopLeavesDraftUnchanged() throws Exception {
        ExportJobInput input = new ExportJobInput(TASK_ID, this.current.items(), this.current.revision(),
                ToolPreflightService.exportFingerprint(TASK_ID, this.current.items()));
        this.store.decisionFailure = new AiStateUnavailableException("redis unavailable");
        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "用户批准", input))
                .isInstanceOf(AiStateUnavailableException.class);
        this.store.cancelPendings(RUN_ID);

        assertThat(this.store.pending(RUN_ID, TOOL_CALL_ID).getStatus()).isEqualTo(PendingToolCall.CANCELLED);
        assertNoDraftStoreWrite();
        assertThat(this.current.revision()).isEqualTo(4L);
    }

    @Test
    void decisionFailureDoesNotWriteConfirmedOrLatest() throws Exception {
        ExportJobInput input = new ExportJobInput(TASK_ID, this.current.items(), this.current.revision(),
                ToolPreflightService.exportFingerprint(TASK_ID, this.current.items()));
        this.store.decisionFailure = new AiStateUnavailableException("redis unavailable");

        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "用户批准", input))
                .isInstanceOf(AiStateUnavailableException.class);

        assertThat(this.store.exportDecisionCalls).isEqualTo(1);
        assertThat(this.store.pending(RUN_ID, TOOL_CALL_ID).getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(this.store.pending(RUN_ID, TOOL_CALL_ID).isExecuted()).isFalse();
        assertNoEarlyConfirmInvocation();
    }

    @Test
    void guardLostDuplicateDoesNotWriteConfirmedOrLatest() throws Exception {
        ExportJobInput input = new ExportJobInput(TASK_ID, this.current.items(), this.current.revision(),
                ToolPreflightService.exportFingerprint(TASK_ID, this.current.items()));
        this.store.tryRecordDecision(RUN_ID, TOOL_CALL_ID, PendingToolCall.REJECTED);

        ConfirmGate.Submission submission = this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "用户批准", input);

        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.DUPLICATE);
        assertThat(this.store.exportDecisionCalls).isEqualTo(1);
        assertThat(this.store.genericDecisionCalls).isZero();
        assertNoEarlyConfirmInvocation();
    }

    @Test
    void decisionFailureThenCancelOrStopLeavesNoConfirmedOrLatest() throws Exception {
        ExportJobInput input = new ExportJobInput(TASK_ID, this.current.items(), this.current.revision(),
                ToolPreflightService.exportFingerprint(TASK_ID, this.current.items()));
        this.store.decisionFailure = new AiStateUnavailableException("redis unavailable");

        assertThatThrownBy(() -> this.gate.submitDecision(RUN_ID, TOOL_CALL_ID, true, "用户批准", input))
                .isInstanceOf(AiStateUnavailableException.class);
        this.store.cancelPendings(RUN_ID);

        assertThat(this.store.pending(RUN_ID, TOOL_CALL_ID).getStatus()).isEqualTo(PendingToolCall.CANCELLED);
        assertNoEarlyConfirmInvocation();
    }

    private void assertNoEarlyConfirmInvocation() {
        assertThat(mockingDetails(this.draftStore).getInvocations())
                .as("confirmed/latest 必须与批准决策同脚本原子写，校验/冲突/失败路径不得提前 confirm")
                .noneMatch(invocation -> "confirm".equals(invocation.getMethod().getName()));
    }

    private void assertNoDraftStoreWrite() {
        assertThat(mockingDetails(this.draftStore).getInvocations())
                .as("draft 必须由批准决策脚本原子写，guard-lost/失败路径不得提前推进 draft revision")
                .noneMatch(invocation -> "write".equals(invocation.getMethod().getName()));
    }

    private String arguments(List<ExportJobInput.Item> items, long revision) throws Exception {
        return """
                {"taskId":7,"items":%s,"currentValues":%s,"schema":[{"defCode":"CURRENCY","defName":"货币字典","fields":[{"key":"code","label":"编码","control":"EXACT_TEXT","required":false},{"key":"name","label":"名称","control":"FUZZY_TEXT","required":false}]}],"revision":%s,"fingerprint":%s}
                """.formatted(this.mapper.writeValueAsString(items), this.mapper.writeValueAsString(items),
                revision, this.mapper.writeValueAsString(ToolPreflightService.exportFingerprint(TASK_ID, items)));
    }

    private static final class ToggleRunStore extends InMemoryRunStore {

        private volatile RuntimeException decisionFailure;

        private volatile boolean returnNullClaim;

        private int genericDecisionCalls;

        private int exportDecisionCalls;

        private ExportFilterDraftStore.Draft lastExportDraft;

        private ToggleRunStore() {
            super(true);
        }

        @Override
        public DecisionClaim tryApplyDecision(String runId, PendingToolCall pending) {
            this.genericDecisionCalls++;
            if (this.returnNullClaim) {
                return null;
            }
            if (this.decisionFailure != null) {
                throw this.decisionFailure;
            }
            return super.tryApplyDecision(runId, pending);
        }

        @Override
        public DecisionClaim tryApplyExportDecision(String runId, PendingToolCall pending,
                ExportFilterDraftStore.Draft draft, String draftKey, String confirmedKey, String latestKey) {
            this.exportDecisionCalls++;
            this.lastExportDraft = draft;
            if (this.returnNullClaim) {
                return null;
            }
            if (this.decisionFailure != null) {
                throw this.decisionFailure;
            }
            return super.tryApplyExportDecision(runId, pending, draft, draftKey, confirmedKey, latestKey);
        }
    }
}
