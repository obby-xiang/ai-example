package com.example.configmgr.ai.run;

import org.apache.commons.lang3.StringUtils;

import java.util.Objects;

/**
 * 显式执行恢复命令：卡 id、决策与期望卡版本。只读恢复只校验它，不执行副作用。
 */
public record ResumeCommand(String cardId, ResumeDecision decision, int expectedVersion) {

    public ResumeCommand {
        if (StringUtils.isBlank(cardId)) {
            throw new IllegalArgumentException("cardId is required");
        }
        Objects.requireNonNull(decision, "decision is required");
        if (expectedVersion <= 0) {
            throw new IllegalArgumentException("expectedVersion must be positive");
        }
    }
}
