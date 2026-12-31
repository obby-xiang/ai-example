package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.run.ImportCandidateCleaner;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.file.ImportUploadCandidateStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 取消/停止时按 runId/toolCallId 清理本次未受理导入临时上传候选（单一清理实现委托 store）。
 */
@Slf4j
@Component("importCandidateCleaner")
public class ImportCandidateCleanerImpl implements ImportCandidateCleaner {

    private final ImportUploadCandidateStore candidateStore;

    public ImportCandidateCleanerImpl(ImportUploadCandidateStore candidateStore) {
        this.candidateStore = candidateStore;
    }

    @Override
    public void cleanupToolCandidates(String runId, PendingToolCall pending) {
        if (pending == null || !AiToolNames.START_PRECHECK.equals(pending.getName())) {
            return;
        }
        var identity = RequestContextUtils.currentOrNull();
        if (identity == null) {
            log.warn("Import candidate cancel cleanup skipped without identity runId={} toolCallId={}", runId,
                    pending.getToolCallId());
            return;
        }
        if (!this.candidateStore.cleanupToolCandidates(identity, runId, pending.getToolCallId())) {
            log.warn("Import candidate cancel cleanup incomplete runId={} toolCallId={}", runId,
                    pending.getToolCallId());
        }
    }
}
