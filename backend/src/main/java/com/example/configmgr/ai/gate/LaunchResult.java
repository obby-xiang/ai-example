package com.example.configmgr.ai.gate;

import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.job.entity.Job;

/**
 * 导出启动结果：真实作业、本次冻结输入与持久化的条件丢弃标记。
 */
public record LaunchResult(Job job, ExportJobInput frozenInput, boolean conditionsDropped) {
}
