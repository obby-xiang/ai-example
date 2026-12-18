package com.example.configmgr.ai.recovery;

/**
 * 某类恢复逻辑链的 work handler；由共享 scanner 在 claim 内调用。
 */
@FunctionalInterface
public interface RecoveryWorkHandler {

    void handle(RecoveryWorkContext context) throws Exception;

}
