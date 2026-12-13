package com.example.configmgr.ai.run;

/**
 * 显式执行入口的决策种类；{@code CANCEL} 与 {@code REJECT} 是不同结局。
 */
public enum ResumeDecision {
    APPROVE,
    REJECT,
    CANCEL
}
