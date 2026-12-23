package com.example.configmgr.export.filter;

import com.example.configmgr.ai.gate.LaunchNormalization;
import com.example.configmgr.ai.gate.LaunchResult;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.service.TaskService;
import lombok.RequiredArgsConstructor;
import org.apache.commons.collections4.CollectionUtils;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongConsumer;

@Service
@RequiredArgsConstructor
public class ExportLaunchService {

    private final ExportFilterConditionValidator conditionValidator;

    private final ExportJobInputStore inputStore;

    private final TaskItemRepository taskItemRepository;

    private final JobService jobService;

    private final TaskService taskService;

    @Transactional
    public LaunchResult launch(@NonNull ExportJobInput submitted) {
        return launch(submitted, jobId -> {
        });
    }

    /**
     * 启动导出，并在作业行创建后（同一事务内）把真实 jobId 交给调用方观察。
     *
     * <p>观察回调只服务"超时后精确归属"：调用方拿到的是本次 {@code createAndStartExport}
     * 创建的那一行 id，而不是按任务/时间猜测的候选。回调不得抛异常（抛了会让作业事务回滚）。
     */
    @Transactional
    public LaunchResult launch(@NonNull ExportJobInput submitted, @NonNull LongConsumer onJobCreated) {
        Objects.requireNonNull(onJobCreated, "onJobCreated");
        LaunchNormalization normalization = validate(submitted);
        ExportFilterDraftStore.Draft confirmed = new ExportFilterDraftStore.Draft(normalization.items(),
                submitted.revision());
        TenantUser identity = RequestContextUtils.require();
        AtomicReference<ExportJobInput> frozen = new AtomicReference<>();
        Job job = this.jobService.createAndStartExport(submitted.taskId(), jobId -> {
            frozen.set(this.inputStore.freeze(identity.tenantId(), identity.userId(), jobId, submitted.taskId(),
                    confirmed, normalization.conditionsDropped()));
            onJobCreated.accept(jobId);
        });
        ExportJobInput frozenInput = frozen.get();
        if (frozenInput == null) {
            throw new IllegalStateException("Export job input was not frozen during launch");
        }
        return new LaunchResult(job, frozenInput, normalization.conditionsDropped());
    }

    private LaunchNormalization validate(ExportJobInput submitted) {
        this.taskService.lockForUpdate(submitted.taskId());
        List<TaskItem> selected = this.taskItemRepository.findByTaskIdOrderBySortOrder(submitted.taskId());
        if (CollectionUtils.isEmpty(submitted.items())
                || CollectionUtils.size(submitted.items()) != CollectionUtils.size(selected)) {
            throw new IllegalArgumentException("Export configuration selection does not match the task");
        }
        Set<String> selectedCodes = new HashSet<>();
        for (TaskItem item : selected) {
            selectedCodes.add(item.getDefCode());
        }
        Set<String> submittedCodes = new HashSet<>();
        for (ExportJobInput.Item item : submitted.items()) {
            if (!selectedCodes.contains(item.defCode()) || !submittedCodes.add(item.defCode())) {
                throw new IllegalArgumentException("Export configuration selection does not match the task");
            }
        }
        return this.conditionValidator.normalizeLaunchItems(submitted.items());
    }

}
