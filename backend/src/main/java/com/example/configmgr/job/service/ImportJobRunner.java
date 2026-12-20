package com.example.configmgr.job.service;

import com.example.configmgr.common.ManagedEntityReleaser;
import com.example.configmgr.config.AppProperties;
import com.example.configmgr.data.entity.ConfigStagingRow;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.service.ConfigRowIdentity;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.definition.service.DependencyResolver;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.entity.ValidationIssue;
import com.example.configmgr.job.repo.ValidationIssueRepository;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.service.TaskService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;

/**
 * 导入作业执行器：只消费预检阶段已写入的本轮暂存并推进作业/任务项状态，不再读取 Excel、
 * 不再删除或重写暂存（预检是暂存的唯一写入口）。
 *
 * <p>状态/进度落库口径见 {@link JobProgressService}（⑤）：数据面（暂存行、校验问题、任务条目）
 * 仍在本方法的事务里；<b>作业行与作业条目</b>一律经 {@link JobProgressService} 的独立事务写入，
 * 终态经 {@link JobTerminalWriter} 在事务提交后落地并联动作业所属任务状态（⑥）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ImportJobRunner {

    private final DefinitionService definitionService;
    private final DependencyResolver dependencyResolver;
    private final ConfigStagingRowRepository stagingRowRepository;
    private final TaskItemRepository taskItemRepository;
    private final ValidationIssueRepository issueRepository;
    private final AppProperties appProperties;
    private final JobCancellationRegistry cancellationRegistry;
    private final TaskService taskService;
    private final JobProgressService progressService;
    private final JobTerminalWriter terminalWriter;
    private final ManagedEntityReleaser entityReleaser;

    @Transactional
    public void run(Job job) {
        final Long jobId = job.getId();
        final Long taskId = job.getTaskId();
        registerRollbackConvergence(job);
        RunState state = new RunState();
        var items = taskItemRepository.findByTaskIdOrderBySortOrder(taskId);
        if (CollectionUtils.isEmpty(items)) {
            issueRepository.save(jobLevelIssue(jobId, taskId));
            terminalWriter.complete(job, Job.JobStatus.FAILED, 1, 0, 0, 0);
            return;
        }
        List<String> defCodes = items.stream().map(TaskItem::getDefCode).toList();
        try {
            List<String> sorted = dependencyResolver.sort(defCodes);
            state.totalRows = JobProgressTotals.denominator(0, 0, CollectionUtils.size(sorted));
            progressService.markRunning(jobId, state.totalRows);
            processItems(job, sorted, state);
        } catch (Exception e) {
            log.error("Import job failed", e);
            state.errorCount++;
            terminalWriter.complete(job, Job.JobStatus.FAILED, state.errorCount, 0,
                    state.processedRows, state.totalRows);
            return;
        }
        Job.JobStatus status = state.cancelled ? Job.JobStatus.CANCELLED
                : (state.errorCount > 0 ? Job.JobStatus.FAILED : Job.JobStatus.COMPLETED);
        state.totalRows = JobProgressTotals.denominator(0, state.discoveredRows, 0);
        terminalWriter.complete(job, status, state.errorCount, 0, state.processedRows, state.totalRows);
    }

    private void processItems(Job job, List<String> sorted, RunState state) {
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
            processItem(job, defCode, itemId, CollectionUtils.size(sorted), state);
            if (state.cancelled) {
                break;
            }
        }
    }

    private void processItem(Job job, String defCode, Long itemId, int itemCount, RunState state) {
        ItemState item = new ItemState();
        try {
            importItem(job, defCode, itemId, itemCount, state, item);
        } catch (Exception e) {
            handleItemFailure(job, defCode, itemId, state, item, e);
        }
    }

    private void importItem(Job job, String defCode, Long itemId, int itemCount,
                            RunState state, ItemState item) throws Exception {
        ConfigDefinition def = definitionService.findByCode(defCode);
        ConfigRowIdentity.requireWritable(def);
        item.defTotal = (int) Math.min(Integer.MAX_VALUE,
                stagingRowRepository.countByTaskIdAndDefCode(job.getTaskId(), defCode));
        state.discoveredRows += item.defTotal;
        state.totalRows = JobProgressTotals.denominator(0, state.discoveredRows,
                itemCount - state.startedItems);
        progressService.isItemUpdated(itemId, 0, item.defTotal);
        progressService.snapshot(job.getId(), state.processedRows, state.totalRows);
        consumeStaging(job, defCode, itemId, state, item);
        if (state.cancelled) {
            return;
        }
        progressService.isItemFinished(itemId, "COMPLETED", item.defProcessed, item.defTotal);
        taskService.updateItemStatus(job.getTaskId(), defCode, "IMPORTED");
    }

    private void consumeStaging(Job job, String defCode, Long itemId, RunState state, ItemState item)
            throws InterruptedException {
        int pageSize = Math.max(1, appProperties.getJob().getBatchSize());
        long afterId = 0L;
        while (true) {
            List<ConfigStagingRow> page = stagingRowRepository
                    .findByTaskIdAndDefCodeAndIdGreaterThanOrderByIdAsc(job.getTaskId(), defCode, afterId,
                            PageRequest.of(0, pageSize));
            if (CollectionUtils.isEmpty(page)) {
                return;
            }
            item.defProcessed += page.size();
            state.processedRows += page.size();
            afterId = page.getLast().getId();
            entityReleaser.detachAll(page);
            Thread.sleep(appProperties.getJob().getDemoBatchDelayMs());
            progressService.isItemUpdated(itemId, item.defProcessed, item.defTotal);
            progressService.snapshot(job.getId(), state.processedRows, state.totalRows);
            if (cancellationRegistry.isCancelled(job.getId())) {
                state.cancelled = true;
                progressService.isItemFinished(itemId, "CANCELLED", item.defProcessed, item.defTotal);
                return;
            }
        }
    }

    private void handleItemFailure(Job job, String defCode, Long itemId, RunState state,
                                   ItemState item, Exception e) {
        log.error("Import item failed defCode={}", defCode, e);
        ValidationIssue issue = new ValidationIssue();
        issue.setJobId(job.getId());
        issue.setDefCode(defCode);
        issue.setSeverity(ValidationIssue.Severity.ERROR);
        issue.setMessage("导入过程出错，请查看服务日志或稍后重试");
        issueRepository.save(issue);
        state.errorCount++;
        progressService.isItemFailureCompensated(itemId, item.defProcessed, item.defTotal);
        taskService.updateItemStatus(job.getTaskId(), defCode, "FAILED");
    }

    private static final class RunState {
        private boolean cancelled;
        private int errorCount;
        private int processedRows;
        private int discoveredRows;
        private int startedItems;
        private int totalRows;
    }

    private static final class ItemState {
        private int defTotal;
        private int defProcessed;
    }

    private ValidationIssue jobLevelIssue(Long jobId, Long taskId) {
        ValidationIssue issue = new ValidationIssue();
        issue.setJobId(jobId);
        issue.setDefCode("-");
        issue.setSeverity(ValidationIssue.Severity.ERROR);
        issue.setMessage("任务 #" + taskId + " 没有任何配置项（0 条目），导入作业没有可处理的数据，作业未成功");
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
                log.warn("Import job data transaction rolled back or commit failed, terminal FAILED written jobId={}",
                        job.getId());
                terminalWriter.completeNow(job, Job.JobStatus.FAILED, 1, 0, 0, 0);
            }
        });
    }
}
