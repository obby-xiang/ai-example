package com.example.configmgr.export.filter;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskItemRepository;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class ExportLaunchService {

    private final ExportFilterConditionValidator conditionValidator;

    private final ExportJobInputStore inputStore;

    private final TaskItemRepository taskItemRepository;

    private final JobService jobService;

    public Job launch(@NonNull ExportJobInput submitted) {
        ExportFilterDraftStore.Draft confirmed = validate(submitted);
        TenantUser identity = RequestContextUtils.require();
        return this.jobService.createAndStartExport(submitted.taskId(), jobId ->
                this.inputStore.freeze(identity.tenantId(), identity.userId(), jobId, submitted.taskId(), confirmed));
    }

    private ExportFilterDraftStore.Draft validate(ExportJobInput submitted) {
        List<TaskItem> selected = this.taskItemRepository.findByTaskIdOrderBySortOrder(submitted.taskId());
        if (submitted.items().isEmpty() || submitted.items().size() != selected.size()) {
            throw new IllegalArgumentException("Export configuration selection does not match the task");
        }
        Set<String> selectedCodes = new HashSet<>();
        for (TaskItem item : selected) {
            selectedCodes.add(item.getDefCode());
        }
        List<ExportJobInput.Item> normalized = new ArrayList<>();
        Set<String> submittedCodes = new HashSet<>();
        for (ExportJobInput.Item item : submitted.items()) {
            if (!selectedCodes.contains(item.defCode()) || !submittedCodes.add(item.defCode())) {
                throw new IllegalArgumentException("Export configuration selection does not match the task");
            }
            normalized.add(this.conditionValidator.normalizeLaunchItem(item));
        }
        return new ExportFilterDraftStore.Draft(normalized, submitted.revision());
    }

}
