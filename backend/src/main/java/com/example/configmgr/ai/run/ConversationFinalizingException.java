package com.example.configmgr.ai.run;

import com.example.configmgr.common.AiStateUnavailableException;

/**
 * 读到同槽 {@code terminalAttempt(FINALIZING)} 标记时的统一失败：调用方按 503 + Retry-After
 * 处理，不得把旧 RUNNING 当普通生成中。
 */
public final class ConversationFinalizingException extends AiStateUnavailableException {

    /**
     * {@code Retry-After} 秒数建议值（Batch2A HTTP 映射使用）。
     */
    public static final int RETRY_AFTER_SECONDS = 1;

    public ConversationFinalizingException(String message) {
        super(message);
    }
}
