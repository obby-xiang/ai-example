package com.example.configmgr.ai.memory;

/**
 * 当前请求确实需要同源 reasoning 回放，但历史 assistant 自身缺少可回放的非空值。
 *
 * <p>
 * 本地确定性失败：在发 HTTP 之前抛出，不属于上游故障，也不可重试。异常消息只含定位序号，
 * 不带推理正文；用户面文案由 {@code AI_REASONING_REPLAY_MISSING} 的错误码映射提供。
 */
public class ReasoningReplayMissingException extends IllegalStateException {

    public ReasoningReplayMissingException(String message) {
        super(message);
    }

}
