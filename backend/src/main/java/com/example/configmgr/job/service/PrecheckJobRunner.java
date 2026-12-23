package com.example.configmgr.job.service;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.common.ManagedEntityReleaser;
import com.example.configmgr.config.AppProperties;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.entity.ConfigStagingRow;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.data.repo.ReferenceValueRepository;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.service.ConfigRowIdentity;
import com.example.configmgr.definition.service.ConfigScope;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.definition.service.DependencyResolver;
import com.example.configmgr.excel.ExcelReader;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.entity.ValidationIssue;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.job.repo.ValidationIssueRepository;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.core.type.TypeReference;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 预检查作业执行器：事件式读取 Excel，在同一遍回调里完成必填/重复主键校验、暂存行组装与
 * 有界批写；引用完整性使用本轮临时索引做定向存在性查询。
 *
 * <p>新预检先检查本任务全部其他作业均为终态且 runner 已退出（任一在途、存活或状态不可确认
 * 均失败关闭），随后才按 id keyset 清理本任务旧索引与其他作业陈旧候选；IMPORT 任务在预检
 * 开始时清空旧暂存。进入任何清理前先按权威状态轻量读取本作业，记录不存在或不在
 * PENDING/RUNNING 时直接返回，重复触发已终态作业不产生副作用。全部校验成功且未取消后由
 * {@link PrecheckStagingConsumer} 在同一 PRECHECK 仅消费本轮实际 staged 的 item（EXPORT 任务
 * 与 EXPORT 回退/未写暂存的 item 不调用消费，保留校验进度），消费期间父作业进度保留
 * non-staged 校验行数基线并使用全任务校验总行数。
 * 每个引用目标 pair 每轮最多读取一次正式表，暂存行保存后同事务写入本轮
 * 索引。正常退出（COMPLETED/FAILED/CANCELLED）在当前事务内按 id keyset 清理本作业全部临时
 * 索引。EXPORT（以及 EXPORT 回退文件）不写入暂存，引用校验只使用本轮正式索引。
 * 失败/取消只保留本轮已写入的新暂存。状态/进度落库口径见 {@link JobProgressService}（⑤）；
 * 终态与任务态联动见 {@link JobTerminalWriter}（⑥）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PrecheckJobRunner {

    private static final List<Job.JobStatus> IN_FLIGHT =
            List.of(Job.JobStatus.PENDING, Job.JobStatus.RUNNING);
    private static final String UPLOAD = "UPLOAD";
    private static final String EXPORT = "EXPORT";
    private static final int REFERENCE_BATCH_SIZE = 100;

    private final DefinitionService definitionService;
    private final DependencyResolver dependencyResolver;
    private final ConfigDataRowRepository dataRowRepository;
    private final ConfigStagingRowRepository stagingRowRepository;
    private final TaskItemRepository taskItemRepository;
    private final TaskFileRepository taskFileRepository;
    private final ValidationIssueRepository issueRepository;
    private final ExcelReader excelReader;
    private final FileStorageService fileStorage;
    private final AppProperties appProperties;
    private final JobCancellationRegistry cancellationRegistry;
    private final TaskService taskService;
    private final JobProgressService progressService;
    private final JobTerminalWriter terminalWriter;
    private final JobRepository jobRepository;
    private final ReferenceValueRepository referenceValueRepository;
    private final PrecheckReferenceIndexService referenceIndexService;
    private final ManagedEntityReleaser entityReleaser;
    private final PrecheckStagingConsumer stagingConsumer;

    @Transactional
    public void run(Job job) {
        final Long jobId = job.getId();
        if (!isInFlight(jobId)) {
            return;
        }
        final Long taskId = job.getTaskId();
        registerRollbackConvergence(job);
        RunState state = new RunState();
        issueRepository.deleteByJobId(jobId);
        Map<String, Map<String, Map<String, Object>>> fingerprintSummary = new LinkedHashMap<>();
        boolean importTask = isImportTask(taskId);
        var items = taskItemRepository.findByTaskIdOrderBySortOrder(taskId);
        try {
            referenceIndexService.clearTaskIndexes(taskId, jobId);
            if (importTask) {
                stagingRowRepository.deleteByTaskId(taskId);
            }
            referenceIndexService.clearStaleJobIndexes();
            if (CollectionUtils.isEmpty(items)) {
                issueRepository.save(jobLevelIssue(jobId, taskId));
                referenceIndexService.clearJobIndexes(jobId);
                terminalWriter.complete(job, Job.JobStatus.FAILED, 1, 0, 0, 0);
                return;
            }
            List<String> defCodes = items.stream().map(TaskItem::getDefCode).toList();
            List<String> sorted = dependencyResolver.sort(defCodes);
            if (importTask) {
                requireWritableAll(sorted);
            }
            state.totalRows = JobProgressTotals.denominator(0, 0, CollectionUtils.size(sorted));
            progressService.markRunning(jobId, state.totalRows);
            processItems(job, sorted, importTask, fingerprintSummary, state);
        } catch (Exception e) {
            log.error("Precheck job failed", e);
            state.totalErrors++;
            finishOrConvergeOpenItems(job, state);
            referenceIndexService.clearJobIndexes(jobId);
            terminalWriter.complete(job, Job.JobStatus.FAILED, state.totalErrors, state.totalWarnings,
                    state.processedRows, state.totalRows);
            return;
        }
        state.totalRows = JobProgressTotals.denominator(0, state.discoveredRows, 0);
        maybeConsumeStaging(job, state, importTask);
        finishOrConvergeOpenItems(job, state);
        Job.JobStatus status = statusOf(state);
        writeFingerprintSummary(jobId, fingerprintSummary);
        referenceIndexService.clearJobIndexes(jobId);
        terminalWriter.complete(job, status, state.totalErrors, state.totalWarnings,
                state.processedRows, state.totalRows);
    }

    private void maybeConsumeStaging(Job job, RunState state, boolean importTask) {
        if (importTask && !state.cancelled && state.totalErrors == 0) {
            consumeStaging(job, state);
        }
    }

    private Job.JobStatus statusOf(RunState state) {
        if (state.cancelled) {
            return Job.JobStatus.CANCELLED;
        }
        return state.totalErrors > 0 ? Job.JobStatus.FAILED : Job.JobStatus.COMPLETED;
    }

    private void consumeStaging(Job job, RunState state) {
        List<OpenItem> stagedItems = state.openItems.values().stream()
                .filter(open -> open.staged)
                .toList();
        if (CollectionUtils.isEmpty(stagedItems)) {
            return;
        }
        int stagedValidationRows = stagedItems.stream().mapToInt(open -> open.total).sum();
        int nonStagedRows = Math.max(0, state.processedRows - stagedValidationRows);
        List<PrecheckStagingConsumer.PrecheckItemRef> refs = stagedItems.stream()
                .map(open -> new PrecheckStagingConsumer.PrecheckItemRef(open.defCode, open.itemId))
                .toList();
        PrecheckStagingConsumer.ConsumeResult result;
        try {
            result = stagingConsumer.consume(job, refs, nonStagedRows, state.totalRows);
        } catch (RuntimeException ex) {
            log.error("Precheck staging consumption failed jobId={}", job.getId(), ex);
            state.consumeFailed = true;
            state.totalErrors++;
            return;
        }
        if (result == null) {
            log.error("Precheck staging consumption returned no result jobId={}", job.getId());
            state.consumeFailed = true;
            state.totalErrors++;
            return;
        }
        applyConsumedProgress(state, result.progress());
        state.processedRows = result.processedRows();
        if (result.outcome() == PrecheckStagingConsumer.Outcome.CANCELLED) {
            state.cancelled = true;
            return;
        }
        if (result.outcome() == PrecheckStagingConsumer.Outcome.FAILED) {
            state.consumeFailed = true;
            state.totalErrors++;
            saveRowIssue(job, StringUtils.defaultIfBlank(result.failedDefCode(), "-"), null, null, null,
                    "导入过程出错，请查看服务日志或稍后重试");
        }
    }

    private void applyConsumedProgress(RunState state, List<PrecheckStagingConsumer.ItemProgress> progress) {
        for (PrecheckStagingConsumer.ItemProgress item : progress) {
            OpenItem open = state.openItems.get(item.itemId());
            if (open != null) {
                open.processed = item.processed();
                open.total = item.total();
            }
        }
    }

    private void finishOrConvergeOpenItems(Job job, RunState state) {
        if (MapUtils.isEmpty(state.openItems)) {
            return;
        }
        boolean completed = !state.cancelled && !state.consumeFailed && state.totalErrors == 0;
        for (OpenItem open : state.openItems.values()) {
            if (state.cancelled) {
                progressService.isItemFinished(open.itemId, "CANCELLED", open.processed, open.total);
            } else if (completed) {
                progressService.isItemFinished(open.itemId, "COMPLETED", open.processed, open.total);
            } else {
                progressService.isItemFinished(open.itemId, "FAILED", open.processed, open.total);
                taskService.updateItemStatus(job.getTaskId(), open.defCode, "FAILED");
            }
        }
        state.openItems.clear();
    }

    private boolean isInFlight(Long jobId) {
        Optional<JobRepository.CancelState> current = jobRepository.findCancelStateById(jobId);
        if (current.isEmpty() || !IN_FLIGHT.contains(current.get().getStatus())) {
            if (log.isDebugEnabled()) {
                log.debug("Precheck job skipped before cleanup; not in flight jobId={} status={}", jobId,
                        current.isPresent() ? current.get().getStatus() : null);
            }
            return false;
        }
        return true;
    }

    private boolean isImportTask(Long taskId) {
        return taskService.findByIdRaw(taskId)
                .map(task -> task.getType() == Task.TaskType.IMPORT)
                .orElse(false);
    }

    private void requireWritableAll(List<String> sorted) {
        for (String defCode : sorted) {
            ConfigRowIdentity.requireWritable(definitionService.findByCode(defCode));
        }
    }

    private void processItems(Job job, List<String> sorted, boolean importTask,
                              Map<String, Map<String, Map<String, Object>>> fingerprintSummary, RunState state) {
        for (String defCode : sorted) {
            if (cancellationRegistry.isCancelled(job.getId())) {
                state.cancelled = true;
                break;
            }
            Long itemId = progressService.startItem(job.getId(), defCode);
            if (itemId == null) {
                state.cancelled = true;
                break;
            }
            state.startedItems++;
            state.openItems.put(itemId, new OpenItem(defCode, itemId));
            processItem(job, defCode, itemId, CollectionUtils.size(sorted), importTask, fingerprintSummary, state);
            if (state.cancelled) {
                break;
            }
        }
    }

    private void processItem(Job job, String defCode, Long itemId, int itemCount, boolean importTask,
                             Map<String, Map<String, Map<String, Object>>> fingerprintSummary, RunState state) {
        ItemState item = new ItemState();
        try {
            precheckItem(job, defCode, itemId, itemCount, importTask, fingerprintSummary, state, item);
        } catch (Exception e) {
            handleItemFailure(job, defCode, itemId, itemCount, state, item, e);
        }
    }

    private void precheckItem(Job job, String defCode, Long itemId, int itemCount, boolean importTask,
                              Map<String, Map<String, Map<String, Object>>> fingerprintSummary,
                              RunState state, ItemState item) throws Exception {
        ConfigDefinition def = definitionService.findByCode(defCode);
        List<ConfigField> keyFields = def.getFields().stream().filter(ConfigField::isKey).toList();
        if (CollectionUtils.isEmpty(keyFields)) {
            failItem(job, defCode, itemId, state,
                    "配置定义未声明主键字段，暂不支持数据写入；请先定义行身份策略");
            return;
        }
        TaskFile file = resolveFile(job.getTaskId(), defCode);
        if (file == null) {
            failItem(job, defCode, itemId, state, "未找到上传文件，请先上传配置数据文件");
            return;
        }
        String usedFileType = file.getFileType();
        Map<String, Object> fingerprintEntry = digestOf(file);
        fingerprintSummary.computeIfAbsent(defCode, key -> new LinkedHashMap<>())
                .put(usedFileType, fingerprintEntry);
        ItemContext ctx = new ItemContext(job, def, defCode, keyFields, itemId, itemCount, importTask,
                importTask && UPLOAD.equals(usedFileType), fingerprintEntry, state, item);
        try {
            readRows(file, ctx);
        } catch (CancellationSignal cancelled) {
            state.cancelled = true;
            return;
        } catch (Exception e) {
            flushQuietly(ctx);
            throw e;
        }
        if (state.cancelled) {
            return;
        }
        finishItem(ctx, file);
    }

    private TaskFile resolveFile(Long taskId, String defCode) {
        Optional<TaskFile> upload = taskFileRepository
                .findByTaskIdAndDefCodeAndFileType(taskId, defCode, UPLOAD);
        if (upload.isPresent()) {
            return upload.get();
        }
        return taskFileRepository.findByTaskIdAndDefCodeAndFileType(taskId, defCode, EXPORT).orElse(null);
    }

    private void readRows(TaskFile file, ItemContext ctx) throws Exception {
        if (ctx.stage) {
            excelReader.read(ctx.def, fileStorage.resolve(file.getStoragePath()),
                    (sourceRowIndex, row) -> handleRow(ctx, sourceRowIndex, row));
        } else {
            excelReader.read(ctx.def, fileStorage.resolve(file.getStoragePath()),
                    (sourceRowIndex, row) -> handleNonStagedRow(ctx, sourceRowIndex, row));
        }
    }

    private void handleRow(ItemContext ctx, int sourceRowIndex, Map<String, Object> row) throws Exception {
        ItemState item = ctx.item;
        beginRow(ctx);
        item.rowErrors += validateRequiredFields(ctx.job, ctx.def, ctx.defCode, row, sourceRowIndex);
        validateDuplicateKey(ctx, row, sourceRowIndex);
        ConfigStagingRow staged = stagingRow(ctx.job, ctx.def, ctx.defCode,
                ConfigScope.scopeType(ctx.def), ctx.keyFields, row);
        staged.setSourceRowIndex(sourceRowIndex);
        item.pendingBatch.add(staged);
        if (item.pendingBatch.size() >= batchSize()) {
            flushPendingBatch(ctx, false);
        }
        afterRow(ctx, true);
    }

    private void handleNonStagedRow(ItemContext ctx, int sourceRowIndex, Map<String, Object> row)
            throws Exception {
        ItemState item = ctx.item;
        beginRow(ctx);
        item.rowErrors += validateRequiredFields(ctx.job, ctx.def, ctx.defCode, row, sourceRowIndex);
        validateDuplicateKey(ctx, row, sourceRowIndex);
        if (hasReferenceFields(ctx.def)) {
            item.referenceBuffer.add(new BufferedRow(sourceRowIndex, row));
            if (item.referenceBuffer.size() >= REFERENCE_BATCH_SIZE) {
                flushReferenceBuffer(ctx);
            }
        }
        afterRow(ctx, false);
    }

    private void beginRow(ItemContext ctx) {
        ItemState item = ctx.item;
        item.rowsSeen++;
        item.defTotal = item.rowsSeen;
        ctx.state.discoveredRows++;
        ctx.state.processedRows = ctx.state.finishedDefRows + item.rowsSeen;
        ctx.state.totalRows = JobProgressTotals.denominator(0, ctx.state.discoveredRows,
                ctx.itemCount - ctx.state.startedItems);
    }

    private void afterRow(ItemContext ctx, boolean staged) throws Exception {
        ItemState item = ctx.item;
        OpenItem open = ctx.state.openItems.get(ctx.itemId);
        if (open != null) {
            open.processed = item.rowsSeen;
            open.total = item.defTotal;
        }
        if (item.rowsSeen == 1 || item.rowsSeen % batchSize() == 0) {
            Thread.sleep(appProperties.getJob().getDemoBatchDelayMs());
            progressService.isItemUpdated(ctx.itemId, item.rowsSeen, item.defTotal);
            progressService.snapshot(ctx.job.getId(), ctx.state.processedRows, ctx.state.totalRows);
        }
        if (cancellationRegistry.isCancelled(ctx.job.getId())) {
            if (staged) {
                flushPendingBatch(ctx, false);
            } else if (hasReferenceFields(ctx.def)) {
                flushReferenceBuffer(ctx);
            }
            throw new CancellationSignal();
        }
    }

    private void flushPendingBatch(ItemContext ctx, boolean reportProgress) throws Exception {
        ItemState item = ctx.item;
        if (CollectionUtils.isEmpty(item.pendingBatch)) {
            return;
        }
        List<ConfigStagingRow> saved = stagingRowRepository.saveAll(item.pendingBatch);
        referenceIndexService.indexStagedRows(ctx.job.getId(), ctx.job.getTaskId(), saved);
        item.pendingBatch.clear();
        item.batchFirstByKey.clear();
        if (reportProgress) {
            Thread.sleep(appProperties.getJob().getDemoBatchDelayMs());
            progressService.isItemUpdated(ctx.itemId, item.rowsSeen, item.defTotal);
            progressService.snapshot(ctx.job.getId(), ctx.state.processedRows, ctx.state.totalRows);
        }
    }

    private void flushQuietly(ItemContext ctx) {
        try {
            if (ctx.stage) {
                flushPendingBatch(ctx, false);
            } else if (hasReferenceFields(ctx.def)) {
                flushReferenceBuffer(ctx);
            }
        } catch (Exception e) {
            log.warn("Failed to flush partial precheck staging rows defCode={}", ctx.defCode, e);
        }
    }

    private void validateDuplicateKey(ItemContext ctx, Map<String, Object> row, int sourceRowIndex) {
        ItemState item = ctx.item;
        String rowKey = buildRowKey(row, ctx.keyFields);
        Integer first = ctx.stage
                ? item.batchFirstByKey.get(rowKey)
                : item.fallbackFirstByKey.get(rowKey);
        if (first == null && ctx.stage) {
            Optional<ConfigStagingRow> existing = stagingRowRepository
                    .findFirstByTaskIdAndDefCodeAndRowKeyOrderByIdAsc(ctx.job.getTaskId(), ctx.defCode, rowKey);
            first = existing.map(ConfigStagingRow::getSourceRowIndex).orElse(null);
            existing.ifPresent(entityReleaser::detach);
        }
        if (first != null) {
            saveRowIssue(ctx.job, ctx.defCode, null, rowKey, sourceRowIndex,
                    "主键重复: " + rowKey + " (第 " + first + " 行已存在)");
            item.rowErrors++;
            return;
        }
        if (ctx.stage) {
            item.batchFirstByKey.put(rowKey, sourceRowIndex);
        } else {
            item.fallbackFirstByKey.put(rowKey, sourceRowIndex);
        }
    }

    private int validateRequiredFields(Job job, ConfigDefinition def, String defCode,
                                       Map<String, Object> row, int sourceRowIndex) {
        int errors = 0;
        for (ConfigField f : def.getFields()) {
            if (f.isRequired()) {
                Object val = row.get(f.getCode());
                if (StringUtils.isBlank(Objects.toString(val, null))) {
                    saveRowIssue(job, defCode, f.getCode(), null, sourceRowIndex,
                            "必填字段 [" + f.getLabel() + "] 不能为空");
                    errors++;
                }
            }
        }
        return errors;
    }

    private boolean hasReferenceFields(ConfigDefinition def) {
        return def.getFields().stream()
                .anyMatch(f -> f.getFieldType() == ConfigField.FieldType.REFERENCE && f.getRefDefCode() != null);
    }

    private void flushReferenceBuffer(ItemContext ctx) throws Exception {
        if (CollectionUtils.isEmpty(ctx.item.referenceBuffer)) {
            return;
        }
        List<BufferedRow> buffered = List.copyOf(ctx.item.referenceBuffer);
        ctx.item.referenceBuffer.clear();
        for (ConfigField field : ctx.def.getFields()) {
            if (field.getFieldType() != ConfigField.FieldType.REFERENCE || field.getRefDefCode() == null) {
                continue;
            }
            ctx.item.rowErrors += validateBufferedReferenceField(ctx, field, buffered);
        }
    }

    private int validateBufferedReferenceField(ItemContext ctx, ConfigField field, List<BufferedRow> rows)
            throws Exception {
        List<String> values = rows.stream()
                .map(r -> Objects.toString(r.row().get(field.getCode()), null))
                .filter(StringUtils::isNotBlank)
                .toList();
        Set<String> existing = findExisting(ctx, field, values);
        int errors = 0;
        for (BufferedRow buffered : rows) {
            Object v = buffered.row().get(field.getCode());
            if (StringUtils.isBlank(Objects.toString(v, null))) {
                continue;
            }
            if (!existing.contains(v.toString())) {
                saveRowIssue(ctx.job, ctx.defCode, field.getCode(), null, buffered.sourceRowIndex(),
                        "引用字段 [" + field.getLabel() + "] 的值 " + v
                                + " 在配置 " + field.getRefDefCode() + " 中不存在");
                errors++;
            }
        }
        return errors;
    }

    private void validateStagedReferences(ItemContext ctx) throws Exception {
        if (!hasReferenceFields(ctx.def)) {
            return;
        }
        for (ConfigField field : ctx.def.getFields()) {
            if (field.getFieldType() != ConfigField.FieldType.REFERENCE || field.getRefDefCode() == null) {
                continue;
            }
            ctx.item.rowErrors += validatePagedReferenceField(ctx, field);
        }
    }

    private int validatePagedReferenceField(ItemContext ctx, ConfigField field) throws Exception {
        int errors = 0;
        long afterId = 0L;
        while (true) {
            List<ConfigStagingRow> page = stagingRowRepository
                    .findByTaskIdAndDefCodeAndIdGreaterThanOrderByIdAsc(ctx.job.getTaskId(), ctx.defCode,
                            afterId, PageRequest.of(0, REFERENCE_BATCH_SIZE));
            if (CollectionUtils.isEmpty(page)) {
                break;
            }
            errors += validateReferencePage(ctx, field, page);
            afterId = page.getLast().getId();
            entityReleaser.detachAll(page);
        }
        return errors;
    }

    private int validateReferencePage(ItemContext ctx, ConfigField field, List<ConfigStagingRow> page)
            throws Exception {
        List<StagedReference> refs = new ArrayList<>();
        for (ConfigStagingRow sr : page) {
            Map<String, Object> data = AiJsonUtils.OBJECT_MAPPER.readValue(sr.getDataJson(),
                    new TypeReference<Map<String, Object>>() {
                    });
            refs.add(new StagedReference(sr.getSourceRowIndex(), data.get(field.getCode())));
        }
        List<String> values = refs.stream()
                .map(ref -> Objects.toString(ref.value(), null))
                .filter(StringUtils::isNotBlank)
                .toList();
        Set<String> existing = findExisting(ctx, field, values);
        int errors = 0;
        for (StagedReference ref : refs) {
            if (StringUtils.isBlank(Objects.toString(ref.value(), null))) {
                continue;
            }
            if (!existing.contains(ref.value().toString())) {
                saveRowIssue(ctx.job, ctx.defCode, field.getCode(), null, ref.sourceRowIndex(),
                        "引用字段 [" + field.getLabel() + "] 的值 " + ref.value()
                                + " 在配置 " + field.getRefDefCode() + " 中不存在");
                errors++;
            }
        }
        return errors;
    }

    private Set<String> findExisting(ItemContext ctx, ConfigField field, List<String> values) throws Exception {
        if (CollectionUtils.isEmpty(values)) {
            return Set.of();
        }
        ensurePublishedReferenceIndexed(ctx, field);
        return referenceValueRepository.findExisting(ctx.stage, ctx.job.getId(),
                field.getRefDefCode(), field.getRefFieldCode(), values);
    }

    private void ensurePublishedReferenceIndexed(ItemContext ctx, ConfigField field) throws Exception {
        ReferencePair pair = new ReferencePair(field.getRefDefCode(), field.getRefFieldCode());
        if (ctx.state.indexedReferencePairs.contains(pair)) {
            return;
        }
        referenceIndexService.indexPublishedPair(ctx.job.getId(), ctx.job.getTaskId(),
                pair.refDefCode(), pair.refFieldCode());
        ctx.state.indexedReferencePairs.add(pair);
    }

    private void finishItem(ItemContext ctx, TaskFile file) throws Exception {
        ItemState item = ctx.item;
        if (ctx.stage) {
            flushPendingBatch(ctx, false);
            ctx.fingerprintEntry.put("stagingRowCount",
                    stagingRowRepository.countByTaskIdAndDefCode(ctx.job.getTaskId(), ctx.defCode));
            validateStagedReferences(ctx);
        } else if (hasReferenceFields(ctx.def)) {
            flushReferenceBuffer(ctx);
        }
        if (ctx.state.cancelled) {
            return;
        }
        ctx.state.totalErrors += item.rowErrors;
        ctx.state.totalWarnings += item.rowWarnings;
        ctx.state.finishedDefRows += item.rowsSeen;
        ctx.state.processedRows = ctx.state.finishedDefRows;
        if (item.rowErrors > 0) {
            ctx.state.openItems.remove(ctx.itemId);
            progressService.isItemFinished(ctx.itemId, "FAILED", item.rowsSeen, item.rowsSeen);
            taskService.updateItemStatus(ctx.job.getTaskId(), ctx.defCode, "FAILED");
        } else {
            OpenItem open = ctx.state.openItems.get(ctx.itemId);
            if (open != null) {
                open.processed = item.rowsSeen;
                open.total = item.rowsSeen;
                open.staged = ctx.stage;
            }
            taskService.updateItemStatus(ctx.job.getTaskId(), ctx.defCode, "CHECKED");
        }
        progressService.snapshot(ctx.job.getId(), ctx.state.processedRows, ctx.state.totalRows);
        log.debug("Precheck item finished defCode={} fileType={} rows={}",
                ctx.defCode, file.getFileType(), item.rowsSeen);
    }

    private void failItem(Job job, String defCode, Long itemId, RunState state, String message) {
        saveRowIssue(job, defCode, null, null, null, message);
        state.totalErrors++;
        state.openItems.remove(itemId);
        progressService.isItemFinished(itemId, "FAILED", 0, 0);
        taskService.updateItemStatus(job.getTaskId(), defCode, "FAILED");
    }

    private int batchSize() {
        return Math.max(1, appProperties.getJob().getBatchSize());
    }

    private void saveRowIssue(Job job, String defCode, String fieldCode, String rowKey,
                              Integer rowIndex, String message) {
        ValidationIssue issue = new ValidationIssue();
        issue.setJobId(job.getId());
        issue.setDefCode(defCode);
        issue.setFieldCode(fieldCode);
        issue.setRowKey(rowKey);
        issue.setRowIndex(rowIndex);
        issue.setSeverity(ValidationIssue.Severity.ERROR);
        issue.setMessage(message);
        issueRepository.save(issue);
    }

    private void handleItemFailure(Job job, String defCode, Long itemId, int itemCount,
                                   RunState state, ItemState item, Exception e) {
        log.error("Precheck item failed defCode={}", defCode, e);
        saveRowIssue(job, defCode, null, null, null, "检查过程出错，请查看服务日志或稍后重试");
        state.totalErrors++;
        state.finishedDefRows += item.rowsSeen;
        state.processedRows = state.finishedDefRows;
        state.totalRows = JobProgressTotals.denominator(0, state.discoveredRows,
                itemCount - state.startedItems);
        state.openItems.remove(itemId);
        progressService.isItemFailureCompensated(itemId,
                Math.max(item.defTotal, item.rowsSeen), item.rowsSeen);
        taskService.updateItemStatus(job.getTaskId(), defCode, "FAILED");
    }

    private static final class RunState {
        private boolean cancelled;
        private boolean consumeFailed;
        private int totalErrors;
        private int totalWarnings;
        private int processedRows;
        private int discoveredRows;
        private int startedItems;
        private int finishedDefRows;
        private int totalRows;
        private final Set<ReferencePair> indexedReferencePairs = new HashSet<>();
        private final Map<Long, OpenItem> openItems = new LinkedHashMap<>();
    }

    private static final class OpenItem {
        private final String defCode;
        private final Long itemId;
        private int processed;
        private int total;
        private boolean staged;

        private OpenItem(String defCode, Long itemId) {
            this.defCode = defCode;
            this.itemId = itemId;
        }
    }

    private static final class ItemState {
        private int defTotal;
        private int rowsSeen;
        private int rowErrors;
        private int rowWarnings;
        private final List<ConfigStagingRow> pendingBatch = new ArrayList<>();
        private final Map<String, Integer> batchFirstByKey = new HashMap<>();
        private final Map<String, Integer> fallbackFirstByKey = new HashMap<>();
        private final List<BufferedRow> referenceBuffer = new ArrayList<>();
    }

    private static final class ItemContext {
        private final Job job;
        private final ConfigDefinition def;
        private final String defCode;
        private final List<ConfigField> keyFields;
        private final Long itemId;
        private final int itemCount;
        private final boolean importTask;
        private final boolean stage;
        private final Map<String, Object> fingerprintEntry;
        private final RunState state;
        private final ItemState item;

        private ItemContext(Job job, ConfigDefinition def, String defCode, List<ConfigField> keyFields,
                            Long itemId, int itemCount, boolean importTask, boolean stage,
                            Map<String, Object> fingerprintEntry, RunState state, ItemState item) {
            this.job = job;
            this.def = def;
            this.defCode = defCode;
            this.keyFields = keyFields;
            this.itemId = itemId;
            this.itemCount = itemCount;
            this.importTask = importTask;
            this.stage = stage;
            this.fingerprintEntry = fingerprintEntry;
            this.state = state;
            this.item = item;
        }
    }

    private record BufferedRow(int sourceRowIndex, Map<String, Object> row) {
    }

    private record StagedReference(Integer sourceRowIndex, Object value) {
    }

    private record ReferencePair(String refDefCode, String refFieldCode) {
    }

    private static final class CancellationSignal extends RuntimeException {
        private CancellationSignal() {
            super(null, null, false, false);
        }
    }

    /**
     * 单个文件类型的指纹：sha256 + size + @Version + 不可变存储键 storageKey。
     * 读盘失败记 WARN 并写 null，随后在门禁侧 fail-closed。
     */
    private Map<String, Object> digestOf(TaskFile file) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("version", file.getVersion());
        entry.put("storageKey", file.getStoragePath());
        try {
            FileStorageService.FileDigest digest = fileStorage.digest(file.getStoragePath());
            entry.put("sha256", digest.sha256());
            entry.put("size", digest.size());
        } catch (Exception e) {
            log.warn("Failed to compute precheck file digest path={}", file.getStoragePath(), e);
            entry.put("sha256", null);
            entry.put("size", null);
        }
        return entry;
    }

    /**
     * 把指纹摘要写进作业的 {@code result_json}（定向条件写，不覆盖已提交终态）。
     */
    void writeFingerprintSummary(Long jobId, Map<String, Map<String, Map<String, Object>>> summary) {
        final String json;
        try {
            json = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(summary);
        } catch (Exception e) {
            log.warn("Failed to serialize precheck fingerprint summary jobId={}", jobId, e);
            return;
        }
        int updated = jobRepository.writeResultJsonIfInFlight(jobId, json, IN_FLIGHT);
        if (updated == 0 && log.isDebugEnabled()) {
            log.debug("Job already terminal, fingerprint summary not written jobId={}", jobId);
        }
    }

    private ValidationIssue jobLevelIssue(Long jobId, Long taskId) {
        ValidationIssue issue = new ValidationIssue();
        issue.setJobId(jobId);
        issue.setDefCode("-");
        issue.setSeverity(ValidationIssue.Severity.ERROR);
        issue.setMessage("任务 #" + taskId + " 没有任何配置项（0 条目），预检查没有可校验的数据，作业未成功");
        return issue;
    }

    private void registerRollbackConvergence(Job job) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == TransactionSynchronization.STATUS_COMMITTED) {
                    return;
                }
                log.warn("Precheck job data transaction rolled back or commit failed, terminal FAILED written jobId={}",
                        job.getId());
                terminalWriter.completeNow(job, Job.JobStatus.FAILED, 1, 0, 0, 0);
            }
        });
    }

    private String buildRowKey(Map<String, Object> row, List<ConfigField> keyFields) {
        StringBuilder sb = new StringBuilder();
        for (ConfigField f : keyFields) {
            if (sb.length() > 0) {
                sb.append("|");
            }
            Object v = row.get(f.getCode());
            sb.append(Objects.toString(v, ""));
        }
        return sb.toString();
    }

    /**
     * 预检暂存行组装：供生产流式行回调（IMPORT + UPLOAD）使用；baseVersion 在预检暂存时
     * 按 defCode/scopeType/scopeKey/rowKey 读取正式表版本，null 仍表示快照时新增。
     */
    private ConfigStagingRow stagingRow(Job job, ConfigDefinition def, String defCode, String scopeType,
                                        List<ConfigField> keyFields, Map<String, Object> row) throws Exception {
        ConfigRowIdentity.requireWritable(def);
        String rowKey = buildRowKey(row, keyFields);
        String scopeKey = ConfigScope.scopeKey(def, row);
        ConfigStagingRow sr = new ConfigStagingRow();
        sr.setTaskId(job.getTaskId());
        sr.setDefCode(defCode);
        sr.setRowKey(rowKey);
        sr.setScopeType(scopeType);
        sr.setScopeKey(scopeKey);
        sr.setDataJson(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(row));
        sr.setStatus("STAGED");
        Optional<ConfigDataRow> existing = dataRowRepository.findRow(defCode, scopeType, scopeKey, rowKey);
        sr.setBaseVersion(existing.map(ConfigDataRow::getVersion).orElse(null));
        existing.ifPresent(entityReleaser::detach);
        return sr;
    }
}
