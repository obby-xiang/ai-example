package com.example.configmgr.job.service;

import com.example.configmgr.common.ManagedEntityReleaser;
import com.example.configmgr.config.AppProperties;
import com.example.configmgr.data.entity.ConfigStagingRow;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.job.entity.Job;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * 预检成功后的静默暂存消费阶段：只更新 {@link PrecheckJobRunner} 已创建的同一批 job_item
 * 消费进度与暂存读取结果，不拥有作业生命周期、不创建第二 item、不调用 markRunning/startItem/
 * terminalWriter，也不注册第二终态回调。父作业进度以 non-staged 校验行数为基线，分母使用
 * 全任务校验总行数；staged item 行数只用于 item 进度。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PrecheckStagingConsumer {

    private final ConfigStagingRowRepository stagingRowRepository;
    private final AppProperties appProperties;
    private final JobProgressService progressService;
    private final JobCancellationRegistry cancellationRegistry;
    private final ManagedEntityReleaser entityReleaser;

    public enum Outcome {COMPLETED, FAILED, CANCELLED}

    public record PrecheckItemRef(String defCode, Long itemId) {
    }

    public record ItemProgress(String defCode, Long itemId, int processed, int total) {
    }

    public record ConsumeResult(Outcome outcome, List<ItemProgress> progress, int processedRows,
                                String failedDefCode) {
    }

    public ConsumeResult consume(Job job, List<PrecheckItemRef> items, int nonStagedRows, int taskTotalRows) {
        if (CollectionUtils.isEmpty(items)) {
            return new ConsumeResult(Outcome.COMPLETED, List.of(), nonStagedRows, null);
        }
        List<Integer> totals = itemTotals(job, items);
        List<ItemProgress> progress = new ArrayList<>();
        int processedRows = nonStagedRows;
        for (int index = 0; index < CollectionUtils.size(items); index++) {
            PrecheckItemRef ref = items.get(index);
            int itemTotal = totals.get(index);
            if (cancellationRegistry.isCancelled(job.getId())) {
                progress.add(new ItemProgress(ref.defCode(), ref.itemId(), 0, itemTotal));
                return new ConsumeResult(Outcome.CANCELLED, progress, processedRows, null);
            }
            ItemOutcome outcome = consumeItem(job, ref, itemTotal, taskTotalRows, processedRows);
            processedRows = outcome.processedRows();
            progress.add(new ItemProgress(ref.defCode(), ref.itemId(), outcome.itemProcessed(), itemTotal));
            if (outcome.outcome() == Outcome.CANCELLED) {
                return new ConsumeResult(Outcome.CANCELLED, progress, processedRows, null);
            }
            if (outcome.outcome() == Outcome.FAILED) {
                return new ConsumeResult(Outcome.FAILED, progress, processedRows, ref.defCode());
            }
        }
        return new ConsumeResult(Outcome.COMPLETED, progress, processedRows, null);
    }

    private List<Integer> itemTotals(Job job, List<PrecheckItemRef> items) {
        List<Integer> totals = new ArrayList<>(CollectionUtils.size(items));
        for (PrecheckItemRef ref : items) {
            long count = stagingRowRepository.countByTaskIdAndDefCode(job.getTaskId(), ref.defCode());
            totals.add((int) Math.min(Integer.MAX_VALUE, count));
        }
        return totals;
    }

    private ItemOutcome consumeItem(Job job, PrecheckItemRef ref, int itemTotal, int taskTotalRows,
                                    int processedBefore) {
        int itemProcessed = 0;
        int processedRows = processedBefore;
        try {
            int pageSize = Math.max(1, appProperties.getJob().getBatchSize());
            long afterId = 0L;
            while (true) {
                List<ConfigStagingRow> page = stagingRowRepository
                        .findByTaskIdAndDefCodeAndIdGreaterThanOrderByIdAsc(job.getTaskId(), ref.defCode(), afterId,
                                PageRequest.of(0, pageSize));
                if (CollectionUtils.isEmpty(page)) {
                    return new ItemOutcome(itemProcessed, processedRows, Outcome.COMPLETED);
                }
                itemProcessed += CollectionUtils.size(page);
                processedRows += CollectionUtils.size(page);
                afterId = page.getLast().getId();
                entityReleaser.detachAll(page);
                Thread.sleep(appProperties.getJob().getDemoBatchDelayMs());
                progressService.isItemUpdated(ref.itemId(), itemProcessed, itemTotal);
                progressService.snapshot(job.getId(), processedRows,
                        JobProgressTotals.denominator(taskTotalRows, processedRows, 0));
                if (cancellationRegistry.isCancelled(job.getId())) {
                    return new ItemOutcome(itemProcessed, processedRows, Outcome.CANCELLED);
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.error("Precheck staging consumption interrupted defCode={}", ref.defCode(), ex);
            return new ItemOutcome(itemProcessed, processedRows, Outcome.FAILED);
        } catch (RuntimeException ex) {
            log.error("Precheck staging consumption failed defCode={}", ref.defCode(), ex);
            return new ItemOutcome(itemProcessed, processedRows, Outcome.FAILED);
        }
    }

    private record ItemOutcome(int itemProcessed, int processedRows, Outcome outcome) {
    }
}
