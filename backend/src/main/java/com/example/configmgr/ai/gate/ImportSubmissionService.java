package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.form.ImportPrepareSubmission;
import com.example.configmgr.ai.run.ImportAcceptanceRecovery;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.RunStore.ImportCommitLease;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.file.FileUploadService;
import com.example.configmgr.file.ImportUploadCandidateStore;
import com.example.configmgr.file.ImportUploadCandidateStore.ImportUploadCandidate;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * AI 导入临时上传受理边界：只读校验先于任何正式写入；事务内消费临时引用、写正式 TaskFile 并复核
 * 实际行/原始字节；Redis 原子写 guarded undo + APPROVED/COMMITTING + decided guard；DB commit 是唯一
 * 对外受理点。提交租约覆盖 prepare→commit/finalize；失败/替换/取消/拒绝/停止安全清理临时文件。
 */
@Slf4j
@Component("importSubmissionService")
public class ImportSubmissionService implements ImportAcceptanceRecovery {

    private static final String UPLOAD = "UPLOAD";

    private static final Pattern ATTEMPT_PATTERN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,127}");

    private final TransactionTemplate transactionTemplate;

    private final TaskService taskService;

    private final TaskFileRepository taskFileRepository;

    private final FileUploadService fileUploadService;

    private final FileStorageService fileStorageService;

    private final ImportUploadCandidateStore candidateStore;

    private final RunStore store;

    private final ImportCommitVerifier commitVerifier;

    private final ToolPreflightService preflight;

    public ImportSubmissionService(PlatformTransactionManager transactionManager, TaskService taskService,
                                   TaskFileRepository taskFileRepository, FileUploadService fileUploadService,
                                   FileStorageService fileStorageService,
                                   ImportUploadCandidateStore candidateStore, RunStore store,
                                   ImportCommitVerifier commitVerifier, ToolPreflightService preflight) {
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.taskService = taskService;
        this.taskFileRepository = taskFileRepository;
        this.fileUploadService = fileUploadService;
        this.fileStorageService = fileStorageService;
        this.candidateStore = candidateStore;
        this.store = store;
        this.commitVerifier = commitVerifier;
        this.preflight = preflight;
    }

    public enum Outcome {
        COMMITTED, IDEMPOTENT, PENDING_COMMITTING, ATTEMPT_MISMATCH
    }

    public record AcceptResult(Outcome outcome, PendingToolCall pending, String attempt) {
    }

    private record PreparedInput(long taskId, List<String> selected, FileUploadService.TempImportPlan plan,
                                 String attempt, String batchId, ImportUploadCandidate previous) {
    }

    private static final class AcceptanceHolder {
        private List<FileUploadService.ConsumedTemp> consumed = List.of();
        private String batchId;
        private boolean decisionApplied;
        private PendingToolCall pending;
    }

    static final class ImportDecisionConflictException extends RuntimeException {
        private ImportDecisionConflictException(String message) {
            super(message);
        }
    }

    /**
     * 批准导入卡片：提交租约覆盖 prepare→commit/finalize；返回 COMMITTED/IDEMPOTENT/PENDING。
     */
    public AcceptResult accept(String runId, PendingToolCall pending, ImportPrepareSubmission candidate) {
        TenantUser identity = RequestContextUtils.require();
        String toolCallId = pending.getToolCallId();
        PendingToolCall raw = this.store.pendingRaw(runId, toolCallId);
        if (raw == null) {
            throw new IllegalArgumentException("Import confirmation pending entry is unavailable");
        }
        if (raw.isCommitting()) {
            return handleExistingCommitting(identity, runId, raw, candidate);
        }
        if (!PendingToolCall.PENDING.equals(raw.getStatus())) {
            return handleNonPendingDuplicate(identity, runId, raw, candidate);
        }
        if (candidate == null) {
            throw new IllegalArgumentException("Import submission is required when approving start_precheck");
        }
        String attempt = deriveOrRejectAttempt(identity, runId, toolCallId, candidate);
        String token = UUID.randomUUID().toString();
        ImportCommitLease lease = this.store.tryAcquireImportCommitLease(runId, toolCallId, attempt,
                rawFileIds(candidate), token);
        if (!lease.acquired()) {
            return handleLeaseConflict(identity, runId, toolCallId, candidate, attempt, lease);
        }
        try {
            PreparedInput input = prepare(identity, runId, pending, candidate, attempt);
            return executeAcceptance(identity, runId, pending, input, attempt);
        } finally {
            this.store.releaseImportCommitLease(runId, toolCallId, token);
        }
    }

    private String deriveOrRejectAttempt(TenantUser identity, String runId, String toolCallId,
                                         ImportPrepareSubmission candidate) {
        try {
            return deriveAttempt(candidate);
        } catch (RuntimeException ex) {
            log.warn("Import attempt rejected runId={} toolCallId={}", runId, toolCallId, ex);
            cleanupRejectedSubmission(runId, toolCallId, candidate);
            throw ex;
        }
    }

    private AcceptResult handleLeaseConflict(TenantUser identity, String runId, String toolCallId,
                                             ImportPrepareSubmission candidate, String attempt,
                                             ImportCommitLease lease) {
        Set<String> protectedKeys = new LinkedHashSet<>(lease.fileIds());
        boolean ok = this.candidateStore.cleanupFiles(identity, runId, toolCallId, attempt, rawFileIds(candidate),
                List.of(), protectedKeys);
        if (!ok) {
            log.warn("Import losing concurrent candidate cleanup incomplete runId={} toolCallId={} attempt={}",
                    runId, toolCallId, attempt);
        }
        PendingToolCall view = this.store.pending(runId, toolCallId);
        return new AcceptResult(Outcome.ATTEMPT_MISMATCH, view, attempt);
    }

    private AcceptResult handleNonPendingDuplicate(TenantUser identity, String runId, PendingToolCall raw,
                                                   ImportPrepareSubmission candidate) {
        String toolCallId = raw.getToolCallId();
        if (candidate == null || !this.commitVerifier.isCommitted(raw)) {
            return new AcceptResult(Outcome.ATTEMPT_MISMATCH, viewOrRaw(runId, toolCallId, raw), null);
        }
        String requestedAttempt = deriveAttempt(candidate);
        if (!Objects.equals(requestedAttempt, raw.getAcceptanceAttempt())) {
            this.candidateStore.cleanupFiles(identity, runId, toolCallId, requestedAttempt,
                    rawFileIds(candidate), List.of(), Set.of());
            return new AcceptResult(Outcome.ATTEMPT_MISMATCH, viewOrRaw(runId, toolCallId, raw),
                    requestedAttempt);
        }
        return new AcceptResult(Outcome.IDEMPOTENT, viewOrRaw(runId, toolCallId, raw), requestedAttempt);
    }

    private AcceptResult handleExistingCommitting(TenantUser identity, String runId, PendingToolCall raw,
                                                  ImportPrepareSubmission candidate) {
        String toolCallId = raw.getToolCallId();
        String currentAttempt = raw.getAcceptanceAttempt();
        if (!this.commitVerifier.isCommitted(raw)) {
            handleUncommittedLease(runId, toolCallId, identity);
            return new AcceptResult(Outcome.PENDING_COMMITTING, viewOrRaw(runId, toolCallId, raw),
                    currentAttempt);
        }
        String requested = candidate == null ? currentAttempt : requestedAttempt(candidate);
        if (candidate != null && !Objects.equals(requested, currentAttempt)) {
            this.candidateStore.cleanupFiles(identity, runId, toolCallId, requested, rawFileIds(candidate),
                    List.of(), Set.of());
            return new AcceptResult(Outcome.ATTEMPT_MISMATCH, viewOrRaw(runId, toolCallId, raw), requested);
        }
        finalizeCommitted(identity, runId, toolCallId, currentAttempt);
        return new AcceptResult(Outcome.IDEMPOTENT, viewOrRaw(runId, toolCallId, raw), currentAttempt);
    }

    private void handleUncommittedLease(String runId, String toolCallId, TenantUser identity) {
        try {
            if (!this.store.hasActiveImportCommitLease(runId, toolCallId)) {
                scheduleRecoveryDue(runId, identity);
            }
        } catch (RuntimeException ex) {
            log.warn("Import commit lease read failed; treating as active runId={} toolCallId={}", runId,
                    toolCallId, ex);
        }
    }

    private String requestedAttempt(ImportPrepareSubmission candidate) {
        try {
            return deriveAttempt(candidate);
        } catch (RuntimeException ex) {
            log.warn("Import duplicate candidate attempt invalid", ex);
            return null;
        }
    }

    private PendingToolCall viewOrRaw(String runId, String toolCallId, PendingToolCall raw) {
        PendingToolCall view = this.store.pending(runId, toolCallId);
        return view == null ? raw : view;
    }

    /**
     * 400/基线变化等失败路径：仅清理本次未绑定候选的临时引用，不触碰其他 attempt/已受理文件。
     */
    public void cleanupRejectedSubmission(String runId, String toolCallId, ImportPrepareSubmission candidate) {
        TenantUser identity = RequestContextUtils.currentOrNull();
        if (identity == null || candidate == null) {
            return;
        }
        try {
            if (this.store.hasActiveImportCommitLease(runId, toolCallId)) {
                log.warn("Import rejected candidate cleanup skipped during active commit lease runId={} toolCallId={}",
                        runId, toolCallId);
                return;
            }
        } catch (RuntimeException ex) {
            log.warn("Import commit lease read failed; skip rejected cleanup fail-closed runId={} toolCallId={}",
                    runId, toolCallId, ex);
            return;
        }
        boolean ok = this.candidateStore.cleanupFiles(identity, runId, toolCallId, cleanupAttemptLabel(candidate),
                rawFileIds(candidate), List.of());
        if (!ok) {
            log.warn("Import rejected candidate cleanup incomplete runId={} toolCallId={}", runId, toolCallId);
            scheduleRecoveryDue(runId, identity);
        }
    }

    /**
     * 拒绝/取消/停止：委托 store 单一清理实现。
     */
    public void cleanupToolCandidates(String runId, String toolCallId) {
        TenantUser identity = RequestContextUtils.currentOrNull();
        if (identity == null) {
            log.warn("Import candidate cleanup skipped without identity runId={} toolCallId={}", runId, toolCallId);
            return;
        }
        if (!this.candidateStore.cleanupToolCandidates(identity, runId, toolCallId)) {
            log.warn("Import candidate cleanup incomplete runId={} toolCallId={}", runId, toolCallId);
            scheduleRecoveryDue(runId, identity);
        }
    }

    private PreparedInput prepare(TenantUser identity, String runId, PendingToolCall pending,
                                  ImportPrepareSubmission candidate, String attempt) {
        ImportUploadCandidate previous = null;
        FileUploadService.TempImportPlan plan = null;
        try {
            validateCandidateShape(candidate);
            Long taskId = taskIdOf(pending.getArguments());
            if (taskId == null) {
                throw reject("Import confirmation target task is missing");
            }
            Task task = this.taskService.findById(taskId);
            validateImportTask(task);
            List<String> selected = ImportPrecheckFacts.sortedSelection(task);
            if (!normalizedCodes(candidate.getDefCodes()).equals(selected)) {
                throw reject("Submitted defCodes do not match the task selection");
            }
            String batchId = UUID.randomUUID().toString();
            previous = this.candidateStore.findAttempt(identity, runId, pending.getToolCallId(), attempt);
            plan = this.fileUploadService.validateTempImport(identity, candidate.getMode(), selected,
                    candidate.getFiles());
            this.candidateStore.bind(new ImportUploadCandidate(identity.tenantId(), identity.userId(), runId,
                    pending.getToolCallId(), attempt, plan.mode(), plan.defCodes(), plan.originalFileIds(),
                    plan.derivedKeys(), taskId, batchId));
            return new PreparedInput(taskId, selected, plan, attempt, batchId, previous);
        } catch (RuntimeException ex) {
            log.warn("Import candidate rejected runId={} toolCallId={} attempt={}", runId,
                    pending.getToolCallId(), attempt, ex);
            cleanupFailedPrepared(identity, runId, pending.getToolCallId(), attempt, candidate,
                    plan == null ? List.of() : plan.derivedKeys());
            throw ex;
        } catch (java.io.IOException ex) {
            log.warn("Import temporary upload could not be read runId={} toolCallId={} attempt={}", runId,
                    pending.getToolCallId(), attempt, ex);
            cleanupFailedPrepared(identity, runId, pending.getToolCallId(), attempt, candidate,
                    plan == null ? List.of() : plan.derivedKeys());
            throw reject("Import temporary upload could not be read");
        }
    }

    private void validateCandidateShape(ImportPrepareSubmission candidate) {
        if (candidate.hasUnknownFields()) {
            throw reject("Import submission contains forbidden fields");
        }
        if (CollectionUtils.isNotEmpty(candidate.getServerFiles())) {
            throw reject("Import submission must use temporary upload references only");
        }
    }

    private void validateImportTask(Task task) {
        if (task == null || task.getType() != Task.TaskType.IMPORT) {
            throw reject("Import precheck requires an existing IMPORT task");
        }
        if (!"UPLOAD".equals(task.getCurrentStep())) {
            throw reject("Import task is not at the UPLOAD step");
        }
    }

    private void cleanupOtherAttempts(TenantUser identity, String runId, String toolCallId, String attempt,
                                      FileUploadService.TempImportPlan plan) {
        Set<String> protectedKeys = new LinkedHashSet<>(plan.originalFileIds());
        protectedKeys.addAll(plan.derivedKeys());
        for (ImportUploadCandidate candidate : this.candidateStore.list(identity, runId, toolCallId)) {
            if (Objects.equals(attempt, candidate.attempt())) {
                continue;
            }
            if (this.candidateStore.cleanup(candidate, protectedKeys)) {
                this.candidateStore.dropAttempt(identity, runId, toolCallId, candidate.attempt());
            } else {
                log.warn("Import replaced candidate cleanup failed runId={} toolCallId={} attempt={}", runId,
                        toolCallId, candidate.attempt());
            }
        }
    }

    private void cleanupSupersededPrevious(TenantUser identity, String runId, String toolCallId, String attempt,
                                           ImportUploadCandidate previous, FileUploadService.TempImportPlan plan) {
        if (previous == null) {
            return;
        }
        Set<String> protectedKeys = new LinkedHashSet<>(plan.originalFileIds());
        protectedKeys.addAll(plan.derivedKeys());
        List<String> oldOriginals = previous.originalFileIds().stream()
                .filter(fileId -> !protectedKeys.contains(fileId)).toList();
        List<String> oldDerived = previous.derivedKeys().stream()
                .filter(key -> !protectedKeys.contains(key)).toList();
        if (oldOriginals.isEmpty() && oldDerived.isEmpty()) {
            return;
        }
        this.candidateStore.removeOwnerMembers(identity, runId, toolCallId, attempt, oldOriginals);
        if (!this.candidateStore.cleanupFiles(identity, runId, toolCallId, attempt, oldOriginals, oldDerived,
                protectedKeys)) {
            log.warn("Superseded import attempt cleanup incomplete runId={} toolCallId={} attempt={}", runId,
                    toolCallId, attempt);
        }
    }

    private void cleanupFailedPrepared(TenantUser identity, String runId, String toolCallId, String attempt,
                                       ImportPrepareSubmission candidate, List<String> derivedKeys) {
        ImportUploadCandidate existing = this.candidateStore.findAttempt(identity, runId, toolCallId, attempt);
        Set<String> mergedDerived = new LinkedHashSet<>(CollectionUtils.emptyIfNull(derivedKeys));
        boolean ok = true;
        boolean dropped = false;
        if (existing != null) {
            mergedDerived.addAll(existing.derivedKeys());
            if (this.candidateStore.cleanup(existing)) {
                this.candidateStore.dropAttempt(identity, runId, toolCallId, attempt);
                dropped = true;
            } else {
                ok = false;
            }
        }
        if (!this.candidateStore.cleanupFiles(identity, runId, toolCallId, attempt, rawFileIds(candidate),
                new ArrayList<>(mergedDerived))) {
            ok = false;
        }
        if (ok && existing != null && !dropped) {
            this.candidateStore.dropAttempt(identity, runId, toolCallId, attempt);
        }
        if (!ok) {
            log.warn("Import failed attempt cleanup incomplete runId={} toolCallId={} attempt={}", runId,
                    toolCallId, attempt);
            scheduleRecoveryDue(runId, identity);
        }
    }

    private AcceptResult executeAcceptance(TenantUser identity, String runId, PendingToolCall pending,
                                           PreparedInput input, String attempt) {
        AcceptanceHolder holder = new AcceptanceHolder();
        try {
            this.transactionTemplate.executeWithoutResult(status ->
                    runAcceptanceTransaction(identity, runId, pending, input, attempt, holder));
        } catch (RuntimeException ex) {
            log.warn("Import acceptance failed runId={} toolCallId={} attempt={} decisionApplied={}", runId,
                    pending.getToolCallId(), attempt, holder.decisionApplied, ex);
            handleAcceptanceFailure(identity, runId, pending.getToolCallId(), input, attempt, holder);
            throw ex;
        }
        finalizeCommitted(identity, runId, pending.getToolCallId(), attempt);
        return new AcceptResult(Outcome.COMMITTED, holder.pending, attempt);
    }

    private void runAcceptanceTransaction(TenantUser identity, String runId, PendingToolCall pending,
                                          PreparedInput input, String attempt, AcceptanceHolder holder) {
        String toolCallId = pending.getToolCallId();
        Task locked = this.taskService.lockForUpdate(input.taskId());
        PendingToolCall raw = this.store.pendingRaw(runId, toolCallId);
        if (raw == null || !PendingToolCall.PENDING.equals(raw.getStatus())) {
            throw new ImportDecisionConflictException("Import pending entry is no longer PENDING");
        }
        validateImportTask(locked);
        this.taskService.assertReviewInputUnlocked(locked);
        if (!ImportPrecheckFacts.sortedSelection(locked).equals(input.selected())) {
            throw reject("Import task selection changed before approval");
        }
        cleanupOtherAttempts(identity, runId, toolCallId, attempt, input.plan());
        cleanupSupersededPrevious(identity, runId, toolCallId, attempt, input.previous(), input.plan());
        String originalJson = json(raw);
        holder.batchId = input.batchId();
        holder.consumed = this.fileUploadService.consumeTempImport(identity, input.plan(), input.taskId(),
                input.batchId());
        this.fileUploadService.writeTempTaskFiles(input.plan(), input.taskId());
        Map<String, Object> preflight = verifyFormalRows(runId, raw, input);
        mutateCommittingPending(raw, preflight, attempt);
        RunStore.DecisionClaim claim = this.store.tryApplyImportCommittingDecision(runId, raw, attempt,
                originalJson);
        if (claim == null || !claim.won()) {
            throw new ImportDecisionConflictException("Import decision guard conflict");
        }
        holder.decisionApplied = true;
        holder.pending = raw;
        this.fileUploadService.registerTempSettlement(input.plan(), holder.consumed, input.taskId(),
                input.batchId());
    }

    private static void mutateCommittingPending(PendingToolCall raw, Map<String, Object> preflight, String attempt) {
        raw.setStatus(PendingToolCall.APPROVED);
        raw.setAcceptance(PendingToolCall.ACCEPTANCE_COMMITTING);
        raw.setAcceptanceAttempt(attempt);
        raw.setReason("用户在确认门中批准");
        raw.setExecuted(false);
        raw.setExecutedBy(null);
        raw.setResolvedAtMs(System.currentTimeMillis());
        raw.setOutcome(null);
        raw.setCode(null);
        raw.setPreflight(preflight);
    }

    private Map<String, Object> verifyFormalRows(String runId, PendingToolCall pending, PreparedInput input) {
        List<TaskFile> rows = this.taskFileRepository.findByTaskIdAndFileType(input.taskId(), UPLOAD);
        verifyPlanRows(rows, input.plan());
        ImportPrecheckFacts.LaunchSnapshot launch = ImportPrecheckFacts.launch(input.taskId(),
                input.selected(), rows, this.fileStorageService);
        if (!launch.isComplete()) {
            throw new IllegalStateException("Formal import rows are incomplete after persistence");
        }
        String launchHash = ImportPrecheckFacts.launchFactsHash(launch);
        RunSnapshot snapshot = this.store.get(runId);
        AiContext context = snapshot == null ? AiContext.empty() : AiContext.fromMap(snapshot.getContext());
        ToolPreflightService.PreflightReport report = this.preflight.inspectStartPrecheckLaunch(
                pending.getArguments(), context);
        if (report == null || !report.pass() || !Objects.equals(launchHash, report.reportHash())) {
            throw new IllegalStateException("Formal import launch facts verification failed");
        }
        Map<String, Object> stored = new java.util.LinkedHashMap<>(report.asMap());
        stored.put("submission", input.plan().submission().toWhitelistMap());
        return stored;
    }

    private void verifyPlanRows(List<TaskFile> rows, FileUploadService.TempImportPlan plan) {
        Map<String, TaskFile> byCode = new java.util.LinkedHashMap<>();
        for (TaskFile row : CollectionUtils.emptyIfNull(rows)) {
            if (row != null && Strings.CS.equals(UPLOAD, row.getFileType())) {
                byCode.put(row.getDefCode(), row);
            }
        }
        for (FileUploadService.TempImportFile file : plan.files()) {
            TaskFile row = byCode.get(file.defCode());
            if (row == null
                    || !Objects.equals(file.storageKey(), StringUtils.trim(row.getStoragePath()))
                    || !Objects.equals(file.originalPath(), StringUtils.trim(row.getOriginalPath()))
                    || !Objects.equals(file.fileName(), StringUtils.trim(row.getFileName()))) {
                throw new IllegalStateException("Formal import row does not match the temporary candidate");
            }
        }
    }

    private void handleAcceptanceFailure(TenantUser identity, String runId, String toolCallId, PreparedInput input,
                                         String attempt, AcceptanceHolder holder) {
        if (holder.decisionApplied) {
            boolean undone = this.store.undoImportCommitting(runId, toolCallId, attempt);
            if (!undone) {
                log.warn("Import acceptance undo failed; recovery queued runId={} toolCallId={} attempt={}", runId,
                        toolCallId, attempt);
                scheduleRecoveryDue(runId, identity);
                return;
            }
            releaseConsumed(holder, input, toolCallId);
            cleanupCandidateAttempt(identity, runId, toolCallId, attempt);
            return;
        }
        if (isConcurrentCommitting(runId, toolCallId, attempt)) {
            scheduleRecoveryDue(runId, identity);
            return;
        }
        releaseConsumed(holder, input, toolCallId);
        cleanupCandidateAttempt(identity, runId, toolCallId, attempt);
    }

    private void releaseConsumed(AcceptanceHolder holder, PreparedInput input, String toolCallId) {
        if (CollectionUtils.isEmpty(holder.consumed) || holder.batchId == null) {
            return;
        }
        try {
            this.fileUploadService.releaseTempConsumed(holder.consumed, input.taskId(), holder.batchId);
        } catch (RuntimeException ex) {
            log.warn("Import consumed metadata release failed runId/batch={} toolCallId={}", holder.batchId,
                    toolCallId, ex);
        }
    }

    private boolean isConcurrentCommitting(String runId, String toolCallId, String attempt) {
        PendingToolCall current = this.store.pendingRaw(runId, toolCallId);
        return current != null && current.isCommitting() && Objects.equals(attempt, current.getAcceptanceAttempt());
    }

    private void cleanupCandidateAttempt(TenantUser identity, String runId, String toolCallId, String attempt) {
        ImportUploadCandidate candidate = this.candidateStore.findAttempt(identity, runId, toolCallId, attempt);
        if (candidate == null) {
            return;
        }
        if (this.candidateStore.cleanup(candidate)) {
            this.candidateStore.dropAttempt(identity, runId, toolCallId, attempt);
            return;
        }
        log.warn("Import temporary cleanup incomplete; recovery queued runId={} toolCallId={} attempt={}", runId,
                toolCallId, attempt);
        scheduleRecoveryDue(runId, identity);
    }

    private void finalizeCommitted(TenantUser identity, String runId, String toolCallId, String attempt) {
        try {
            if (!this.store.clearImportCommittingUndo(runId, toolCallId, attempt)) {
                log.warn("Import guarded undo marker clear mismatch; recovery queued runId={} toolCallId={} attempt={}",
                        runId, toolCallId, attempt);
                scheduleRecoveryDue(runId, identity);
            }
        } catch (RuntimeException ex) {
            log.warn("Import guarded undo marker clear failed; recovery queued runId={} toolCallId={} attempt={}",
                    runId, toolCallId, attempt, ex);
            scheduleRecoveryDue(runId, identity);
        }
        try {
            this.candidateStore.dropAttempt(identity, runId, toolCallId, attempt);
        } catch (RuntimeException ex) {
            log.warn("Import candidate record drop failed after commit runId={} toolCallId={} attempt={}", runId,
                    toolCallId, attempt, ex);
        }
    }

    @Override
    public void recoverRun(String runId, long tenantId, long userId) {
        TenantUser identity = new TenantUser(tenantId, userId);
        List<PendingToolCall> rawPendings;
        try {
            rawPendings = this.store.pendingRawEntries(runId);
        } catch (RuntimeException ex) {
            log.warn("Import recovery raw pending read failed runId={}", runId, ex);
            return;
        }
        for (PendingToolCall raw : rawPendings) {
            if (!AiToolNames.START_PRECHECK.equals(raw.getName())) {
                continue;
            }
            try {
                recoverPending(identity, runId, raw);
            } catch (RuntimeException ex) {
                log.warn("Import recovery failed for one pending runId={} toolCallId={}", runId,
                        raw.getToolCallId(), ex);
                scheduleRecoveryDue(runId, identity);
            }
        }
    }

    private void recoverPending(TenantUser identity, String runId, PendingToolCall raw) {
        String toolCallId = raw.getToolCallId();
        if (raw.isCommitting()) {
            recoverCommitting(identity, runId, raw);
            return;
        }
        String undoRaw = this.store.importUndoRaw(runId, toolCallId);
        if (undoRaw != null && PendingToolCall.PENDING.equals(raw.getStatus())) {
            String attempt = attemptOfUndo(undoRaw);
            if (attempt != null && this.store.clearImportCommittingUndo(runId, toolCallId, attempt)) {
                log.warn("Stale import undo marker cleared after PENDING restore runId={} toolCallId={}", runId,
                        toolCallId);
            }
        }
    }

    private void recoverCommitting(TenantUser identity, String runId, PendingToolCall raw) {
        String toolCallId = raw.getToolCallId();
        String attempt = raw.getAcceptanceAttempt();
        ImportCommitVerifier.CommitState state = this.commitVerifier.verifyStrict(raw);
        if (state == ImportCommitVerifier.CommitState.COMMITTED) {
            cleanupCommittedAttempt(identity, runId, toolCallId, attempt);
            return;
        }
        if (state == ImportCommitVerifier.CommitState.UNAVAILABLE) {
            log.warn("Import COMMITTING recovery verification unavailable; keep COMMITTING and schedule bounded recovery "
                    + "runId={} toolCallId={}", runId, toolCallId);
            scheduleRecoveryDue(runId, identity);
            return;
        }
        if (!canRecoverUncommitted(runId, toolCallId)) {
            return;
        }
        String token = UUID.randomUUID().toString();
        ImportCommitLease lease = this.store.tryAcquireImportCommitLease(runId, toolCallId,
                StringUtils.defaultString(attempt) + ":recover", List.of(), token);
        if (!lease.acquired()) {
            log.info("Import recovery lost commit lease race runId={} toolCallId={}", runId, toolCallId);
            return;
        }
        try {
            this.transactionTemplate.executeWithoutResult(status ->
                    recoverCommittingLocked(identity, runId, raw));
        } finally {
            this.store.releaseImportCommitLease(runId, toolCallId, token);
        }
    }

    private void recoverCommittingLocked(TenantUser identity, String runId, PendingToolCall raw) {
        String toolCallId = raw.getToolCallId();
        String attempt = raw.getAcceptanceAttempt();
        Long taskId = taskIdOf(raw.getArguments());
        if (taskId == null) {
            log.warn("Import COMMITTING recovery cannot lock task runId={} toolCallId={}", runId, toolCallId);
            scheduleRecoveryDue(runId, identity);
            return;
        }
        this.taskService.lockForUpdate(taskId);
        PendingToolCall current = this.store.pendingRaw(runId, toolCallId);
        if (current == null || !current.isCommitting()
                || !Objects.equals(attempt, current.getAcceptanceAttempt())) {
            return;
        }
        ImportCommitVerifier.CommitState state = this.commitVerifier.verifyStrict(current);
        if (state == ImportCommitVerifier.CommitState.COMMITTED) {
            cleanupCommittedAttempt(identity, runId, toolCallId, attempt);
            return;
        }
        if (state == ImportCommitVerifier.CommitState.UNAVAILABLE) {
            log.warn("Import COMMITTING locked recovery verification unavailable; fail-closed keep state runId={} "
                    + "toolCallId={}", runId, toolCallId);
            scheduleRecoveryDue(runId, identity);
            return;
        }
        undoRecoveredCommitting(identity, runId, toolCallId, attempt);
    }

    private void cleanupCommittedAttempt(TenantUser identity, String runId, String toolCallId, String attempt) {
        if (!this.store.clearImportCommittingUndo(runId, toolCallId, attempt)) {
            scheduleRecoveryDue(runId, identity);
        }
        this.candidateStore.dropAttempt(identity, runId, toolCallId, attempt);
    }

    private boolean canRecoverUncommitted(String runId, String toolCallId) {
        try {
            if (this.store.hasActiveImportCommitLease(runId, toolCallId)) {
                log.info("Import COMMITTING has active commit lease; keep PENDING projection runId={} toolCallId={}",
                        runId, toolCallId);
                return false;
            }
        } catch (RuntimeException ex) {
            log.warn("Import commit lease read failed; fail-closed skip undo runId={} toolCallId={}", runId,
                    toolCallId, ex);
            return false;
        }
        return true;
    }

    private void undoRecoveredCommitting(TenantUser identity, String runId, String toolCallId, String attempt) {
        String undoRaw = this.store.importUndoRaw(runId, toolCallId);
        if (undoRaw == null) {
            log.warn("Import COMMITTING without guarded undo cannot be rolled back runId={} toolCallId={}",
                    runId, toolCallId);
            return;
        }
        if (!this.store.undoImportCommitting(runId, toolCallId, attempt)) {
            scheduleRecoveryDue(runId, identity);
            return;
        }
        ImportUploadCandidate candidate = this.candidateStore.findAttempt(identity, runId, toolCallId, attempt);
        if (candidate != null && !this.candidateStore.cleanup(candidate)) {
            scheduleRecoveryDue(runId, identity);
            return;
        }
        this.candidateStore.dropAttempt(identity, runId, toolCallId, attempt);
        log.info("Import COMMITTING rolled back by recovery runId={} toolCallId={} attempt={}", runId, toolCallId,
                attempt);
    }

    private String attemptOfUndo(String undoRaw) {
        try {
            JsonNode node = AiJsonUtils.OBJECT_MAPPER.readTree(undoRaw);
            return StringUtils.trimToNull(node == null ? null : node.path("attempt").asText(null));
        } catch (Exception ex) {
            log.warn("Import undo marker unreadable", ex);
            return null;
        }
    }

    private void scheduleRecoveryDue(String runId, TenantUser identity) {
        try {
            this.store.advanceSuspendedRecoveryDueBestEffort(runId, identity.tenantId(), identity.userId());
        } catch (RuntimeException ex) {
            log.warn("Import recovery due scheduling failed runId={}", runId, ex);
        }
    }

    private String deriveAttempt(ImportPrepareSubmission candidate) {
        String explicit = StringUtils.trimToNull(candidate.getAttempt());
        if (explicit == null) {
            return UUID.randomUUID().toString();
        }
        if (!ATTEMPT_PATTERN.matcher(explicit).matches()) {
            throw reject("attempt must be 1-128 characters of letters, digits, underscore or hyphen");
        }
        return explicit;
    }

    private static String cleanupAttemptLabel(ImportPrepareSubmission candidate) {
        String explicit = StringUtils.trimToNull(candidate.getAttempt());
        if (explicit == null) {
            return "cleanup";
        }
        return ATTEMPT_PATTERN.matcher(explicit).matches() ? explicit : "invalid-attempt";
    }

    private static List<String> normalizedCodes(List<String> raw) {
        Set<String> codes = new LinkedHashSet<>();
        for (String item : CollectionUtils.emptyIfNull(raw)) {
            String code = StringUtils.trimToNull(item);
            if (code != null) {
                codes.add(code);
            }
        }
        List<String> out = new ArrayList<>(codes);
        out.sort(String::compareTo);
        return out;
    }

    private static List<String> rawFileIds(ImportPrepareSubmission candidate) {
        List<String> ids = new ArrayList<>();
        for (ImportPrepareSubmission.File file : candidate.getFiles()) {
            if (file == null) {
                continue;
            }
            String id = StringUtils.trimToNull(file.getFileId());
            if (id == null) {
                id = StringUtils.trimToNull(file.getUploadFileId());
            }
            if (id != null && !ids.contains(id)) {
                ids.add(id);
            }
        }
        return ids;
    }

    private static Long taskIdOf(String arguments) {
        if (StringUtils.isBlank(arguments)) {
            return null;
        }
        try {
            JsonNode root = AiJsonUtils.OBJECT_MAPPER.readTree(arguments);
            return com.example.configmgr.common.jackson.JsonValues.longValueExact(
                    root == null ? null : root.get("taskId"));
        } catch (Exception ex) {
            log.warn("Import pending arguments unreadable", ex);
            return null;
        }
    }

    private static String json(PendingToolCall pending) {
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(pending);
        } catch (Exception ex) {
            log.warn("Failed to serialize import pending entry toolCallId={}", pending.getToolCallId(), ex);
            throw new IllegalStateException("Failed to serialize import pending entry", ex);
        }
    }

    private static CodedIllegalArgumentException reject(String message) {
        return new CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST, message);
    }
}
