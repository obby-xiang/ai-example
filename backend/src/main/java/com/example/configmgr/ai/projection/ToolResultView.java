package com.example.configmgr.ai.projection;

import com.example.configmgr.ai.fact.ArtifactRef;

/**
 * 工具结果投影输入：fullText 用于最近一轮，summaryText 用于更早轮次；
 * {@code artifactRef} 非空时只渲染八字段信封，不回退 fullText。
 */
public record ToolResultView(String turnId, String toolCallId, String fullText,
                             String summaryText, ArtifactRef artifactRef) {

    /**
     * 普通 tool_result（无 artifact 信封）的既有构造口径。
     */
    public ToolResultView(String turnId, String toolCallId, String fullText, String summaryText) {
        this(turnId, toolCallId, fullText, summaryText, null);
    }

}
