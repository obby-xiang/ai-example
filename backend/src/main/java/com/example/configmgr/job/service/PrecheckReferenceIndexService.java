package com.example.configmgr.job.service;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.common.ManagedEntityReleaser;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.entity.ConfigStagingRow;
import com.example.configmgr.data.entity.PrecheckReferenceValue;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.data.repo.PrecheckReferenceValueRepository;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 每轮 PRECHECK 临时引用索引的构建与有界清理。
 *
 * <p>正式表按引用目标 pair 使用 id keyset 每页 500 读取一次；暂存行保存后按已分配 id 写入
 * 同事务索引。正常收尾按 job 每批最多 1000 清理至无残余；新预检先检查本 task 全部其他作业
 * 均为终态且 runner 已退出（不可确认时失败关闭），再按 id keyset 清理本 task 旧索引；
 * 启动对账按候选页清理其他作业陈旧索引。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PrecheckReferenceIndexService {

    private static final int PUBLISHED_PAGE_SIZE = 500;

    private static final int CLEANUP_PAGE_SIZE = 1000;

    private static final int TASK_JOB_CHECK_PAGE_SIZE = 200;

    private static final int STALE_MAX_INSPECTED = 10_000;

    private final ConfigDataRowRepository dataRowRepository;
    private final PrecheckReferenceValueRepository referenceValueRepository;
    private final JobRepository jobRepository;
    private final JobHeartbeatRegistry heartbeatRegistry;
    private final ManagedEntityReleaser entityReleaser;

    /**
     * 为引用目标配置项与目标字段构建本轮正式行索引；每轮每个 pair 仅调用一次。
     */
    @Transactional
    public int indexPublishedPair(Long jobId, Long taskId, String refDefCode, String refFieldCode)
            throws Exception {
        long afterId = 0L;
        int indexed = 0;
        while (true) {
            List<ConfigDataRow> page = this.dataRowRepository.findByDefCodeAndIdGreaterThanOrderByIdAsc(
                    refDefCode, afterId, PageRequest.of(0, PUBLISHED_PAGE_SIZE));
            if (CollectionUtils.isEmpty(page)) {
                break;
            }
            List<PrecheckReferenceValue> values = new ArrayList<>();
            for (ConfigDataRow row : page) {
                Map<String, Object> data = parseRow(row.getDataJson());
                if (data == null) {
                    log.warn("Stored row JSON is literal null; skipping published index row jobId={} rowId={}",
                            jobId, row.getId());
                    continue;
                }
                String scalar = scalarValue(data.get(refFieldCode));
                if (scalar != null) {
                    values.add(indexValue(jobId, taskId, PrecheckReferenceValue.SOURCE_PUBLISHED,
                            row.getId(), refDefCode, refFieldCode, scalar));
                }
            }
            if (CollectionUtils.isNotEmpty(values)) {
                this.referenceValueRepository.saveAll(values);
                this.entityReleaser.flush();
                this.entityReleaser.detachAll(values);
            }
            this.entityReleaser.detachAll(page);
            indexed += values.size();
            afterId = page.getLast().getId();
            if (CollectionUtils.size(page) < PUBLISHED_PAGE_SIZE) {
                break;
            }
        }
        return indexed;
    }

    /**
     * 暂存行保存后按已分配 id 写入本轮 STAGED 索引；空值/非标量跳过，失败直接抛出。
     */
    @Transactional
    public int indexStagedRows(Long jobId, Long taskId, List<ConfigStagingRow> savedRows) throws Exception {
        if (CollectionUtils.isEmpty(savedRows)) {
            return 0;
        }
        List<PrecheckReferenceValue> values = new ArrayList<>();
        for (ConfigStagingRow row : savedRows) {
            if (row == null || row.getId() == null) {
                throw new IllegalStateException("Staged row id is not assigned before reference indexing");
            }
            Map<String, Object> data = parseRow(row.getDataJson());
            if (data == null) {
                log.warn("Stored row JSON is literal null; skipping staged index row jobId={} rowId={}",
                        jobId, row.getId());
                continue;
            }
            for (Map.Entry<String, Object> entry : data.entrySet()) {
                String scalar = scalarValue(entry.getValue());
                if (scalar != null) {
                    values.add(indexValue(jobId, taskId, PrecheckReferenceValue.SOURCE_STAGED,
                            row.getId(), row.getDefCode(), entry.getKey(), scalar));
                }
            }
        }
        if (CollectionUtils.isNotEmpty(values)) {
            this.referenceValueRepository.saveAll(values);
        }
        this.entityReleaser.flush();
        this.entityReleaser.detachAll(values);
        this.entityReleaser.detachAll(savedRows);
        return values.size();
    }

    /**
     * 新预检开始先检查本 task 全部其他作业均可清理，再按 task 分批删除旧索引；禁止单条无界 DELETE。
     */
    @Transactional(noRollbackFor = TaskCleanupBlockedException.class)
    public int clearTaskIndexes(Long taskId, Long currentJobId) {
        ensureOtherTaskJobsClearable(taskId, currentJobId);
        int deleted = 0;
        long afterId = 0L;
        while (true) {
            List<Long> ids = this.referenceValueRepository.findIdsByTaskIdAfter(
                    taskId, afterId, PageRequest.of(0, CLEANUP_PAGE_SIZE));
            if (CollectionUtils.isEmpty(ids)) {
                break;
            }
            deleted += this.referenceValueRepository.deleteByIds(ids);
            afterId = ids.getLast();
        }
        long remaining = this.referenceValueRepository.countByTaskId(taskId);
        if (remaining > 0) {
            log.warn("Precheck reference index cleanup left residual rows taskId={} remaining={}",
                    taskId, remaining);
        }
        return deleted;
    }

    private void ensureOtherTaskJobsClearable(Long taskId, Long currentJobId) {
        long afterId = 0L;
        while (true) {
            List<Long> jobIds = findTaskJobIdsAfter(taskId, afterId, currentJobId);
            if (CollectionUtils.isEmpty(jobIds)) {
                return;
            }
            for (Long jobId : jobIds) {
                afterId = Math.max(afterId, jobId);
                if (Objects.equals(jobId, currentJobId)) {
                    continue;
                }
                if (!isJobIndexClearable(jobId)) {
                    log.warn("Precheck task cleanup blocked by another task job taskId={} currentJobId={} blockingJobId={}",
                            taskId, currentJobId, jobId);
                    throw new TaskCleanupBlockedException(taskId, jobId);
                }
            }
        }
    }

    private List<Long> findTaskJobIdsAfter(Long taskId, long afterId, Long currentJobId) {
        try {
            return this.jobRepository.findJobIdsByTaskIdAfter(
                    taskId, afterId, PageRequest.of(0, TASK_JOB_CHECK_PAGE_SIZE));
        } catch (RuntimeException e) {
            log.warn("Precheck task cleanup blocked; task job state unavailable taskId={} currentJobId={}",
                    taskId, currentJobId, e);
            throw new TaskCleanupBlockedException(taskId, e);
        }
    }

    /**
     * 正常收尾按 job 分批清理至无残余；残余必须 WARN 且不得包装成完成清理。
     */
    @Transactional
    public int clearJobIndexes(Long jobId) {
        int deleted = 0;
        long afterId = 0L;
        while (true) {
            List<Long> ids = this.referenceValueRepository.findIdsByJobIdAfter(
                    jobId, afterId, PageRequest.of(0, CLEANUP_PAGE_SIZE));
            if (CollectionUtils.isEmpty(ids)) {
                break;
            }
            deleted += this.referenceValueRepository.deleteByIds(ids);
            afterId = ids.getLast();
        }
        long remaining = this.referenceValueRepository.countByJobId(jobId);
        if (remaining > 0) {
            log.warn("Precheck reference index cleanup left residual rows jobId={} remaining={}",
                    jobId, remaining);
        }
        return deleted;
    }

    /**
     * 启动对账：只清理作业不存在，或终态且 runner 已退出的候选；每页 1000，单次最多检视 10000。
     */
    @Transactional
    public int clearStaleJobIndexes() {
        long afterId = 0L;
        int inspected = 0;
        int deleted = 0;
        Map<Long, Boolean> clearableByJob = new HashMap<>();
        while (inspected < STALE_MAX_INSPECTED) {
            int pageSize = Math.min(CLEANUP_PAGE_SIZE, STALE_MAX_INSPECTED - inspected);
            List<PrecheckReferenceValueRepository.Candidate> page = this.referenceValueRepository
                    .findCandidatesAfterId(afterId, PageRequest.of(0, pageSize));
            if (CollectionUtils.isEmpty(page)) {
                break;
            }
            List<Long> deletableIds = new ArrayList<>();
            for (PrecheckReferenceValueRepository.Candidate candidate : page) {
                afterId = candidate.getId();
                inspected++;
                if (clearableByJob.computeIfAbsent(candidate.getJobId(), this::isJobIndexClearable)) {
                    deletableIds.add(candidate.getId());
                }
            }
            if (CollectionUtils.isNotEmpty(deletableIds)) {
                deleted += this.referenceValueRepository.deleteByIds(deletableIds);
            }
        }
        if (inspected >= STALE_MAX_INSPECTED) {
            logResidualAfterBound(afterId, inspected, deleted);
        }
        return deleted;
    }

    private void logResidualAfterBound(long afterId, int inspected, int deleted) {
        List<PrecheckReferenceValueRepository.Candidate> remaining = this.referenceValueRepository
                .findCandidatesAfterId(afterId, PageRequest.of(0, 1));
        if (CollectionUtils.isEmpty(remaining)) {
            return;
        }
        PrecheckReferenceValueRepository.Candidate next = remaining.getFirst();
        log.warn("Precheck reference index stale cleanup reached inspection bound inspected={} deleted={} "
                + "residualJobId={} residualEntryId={}", inspected, deleted, next.getJobId(), next.getId());
    }

    private boolean isJobIndexClearable(Long jobId) {
        if (jobId == null) {
            log.warn("Precheck reference index cleanup skipped entry without jobId");
            return false;
        }
        try {
            Optional<JobRepository.CancelState> state = this.jobRepository.findCancelStateById(jobId);
            if (state.isEmpty()) {
                return true;
            }
            Job.JobStatus status = state.get().getStatus();
            if (status != Job.JobStatus.COMPLETED && status != Job.JobStatus.FAILED
                    && status != Job.JobStatus.CANCELLED) {
                return false;
            }
            return !this.heartbeatRegistry.isRunnerAlive(jobId);
        } catch (RuntimeException e) {
            log.warn("Precheck reference index cleanup skipped job; job state or runner liveness unavailable jobId={}",
                    jobId, e);
            return false;
        }
    }

    private PrecheckReferenceValue indexValue(Long jobId, Long taskId, String sourceType, Long sourceRowId,
                                              String defCode, String fieldCode, String fieldValue) {
        if (sourceRowId == null) {
            throw new IllegalStateException("Index source row id is not assigned defCode=" + defCode);
        }
        PrecheckReferenceValue value = new PrecheckReferenceValue();
        value.setJobId(jobId);
        value.setTaskId(taskId);
        value.setSourceType(sourceType);
        value.setSourceRowId(sourceRowId);
        value.setDefCode(defCode);
        value.setFieldCode(fieldCode);
        value.setFieldValue(fieldValue);
        return value;
    }

    private Map<String, Object> parseRow(String dataJson) throws Exception {
        return AiJsonUtils.OBJECT_MAPPER.readValue(dataJson, new TypeReference<Map<String, Object>>() {
        });
    }

    private String scalarValue(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Map<?, ?> || raw instanceof Collection<?> || raw.getClass().isArray()) {
            return null;
        }
        String text = String.valueOf(raw);
        return StringUtils.isBlank(text) ? null : text;
    }

    /**
     * 新预检发现本 task 存在不可安全清理的其他作业；不触发外层事务回滚，交由调用方收敛 FAILED。
     */
    public static class TaskCleanupBlockedException extends RuntimeException {

        public TaskCleanupBlockedException(Long taskId, Long blockingJobId) {
            super("Task #" + taskId + " has another job not safe to clean jobId=" + blockingJobId);
        }

        public TaskCleanupBlockedException(Long taskId, Throwable cause) {
            super("Task #" + taskId + " job state unavailable; precheck cleanup fails closed", cause);
        }
    }
}
