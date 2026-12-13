package com.example.configmgr.ai.projection;

/**
 * 工具结果投影输入：fullText 用于最近一轮，summaryText 用于更早轮次。
 */
public record ToolResultView(String turnId, String toolCallId, String fullText, String summaryText) {
}
