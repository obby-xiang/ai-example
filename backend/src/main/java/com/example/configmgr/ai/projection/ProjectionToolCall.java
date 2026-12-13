package com.example.configmgr.ai.projection;

/**
 * 已完成的 assistant 工具调用投影：id/name/arguments，与同 id 的 tool_result 相邻。
 */
public record ProjectionToolCall(String id, String name, String arguments) {
}
