package com.example.configmgr.ai.gate;

import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.repo.TaskFileRepository;

/**
 * 测试侧统一构造入口：两参形态显式传 {@code null} 定义校验器。
 */
public final class ToolPreflightServiceTestFactory {

    private ToolPreflightServiceTestFactory() {
    }

    public static ToolPreflightService create(JobService jobService, TaskFileRepository taskFileRepository) {
        return new ToolPreflightService(jobService, taskFileRepository, null);
    }

    public static ToolPreflightService create(JobService jobService, TaskFileRepository taskFileRepository,
                                              DefinitionService definitionService) {
        return new ToolPreflightService(jobService, taskFileRepository, definitionService);
    }
}
