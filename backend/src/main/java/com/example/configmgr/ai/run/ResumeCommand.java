package com.example.configmgr.ai.run;

import com.example.configmgr.ai.web.AiChatRequest;
import com.example.configmgr.export.filter.ExportJobInput;
import org.apache.commons.lang3.StringUtils;

import java.util.Objects;

/**
 * 显式执行恢复命令：卡 id、决策、期望卡版本，以及可选的拒绝原因/工作区上下文/编辑后的导出配置。
 * 只读恢复只校验前三项，不执行副作用。
 */
public record ResumeCommand(String cardId, ResumeDecision decision, int expectedVersion, String reason,
                            AiChatRequest.Context context, ExportJobInput input) {

    public ResumeCommand {
        if (StringUtils.isBlank(cardId)) {
            throw new IllegalArgumentException("cardId is required");
        }
        Objects.requireNonNull(decision, "decision is required");
        if (expectedVersion <= 0) {
            throw new IllegalArgumentException("expectedVersion must be positive");
        }
    }

    public ResumeCommand(String cardId, ResumeDecision decision, int expectedVersion) {
        this(cardId, decision, expectedVersion, null, null, null);
    }
}
