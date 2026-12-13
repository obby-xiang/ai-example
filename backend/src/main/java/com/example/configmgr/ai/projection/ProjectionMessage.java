package com.example.configmgr.ai.projection;

import java.util.List;

/**
 * 一条模型投影消息。toolCallId 仅用于成对工具消息，普通消息为 null；
 * toolCalls 只承载已完成的 assistant tool_call。
 */
public record ProjectionMessage(String role, String content, String toolCallId,
                                List<ProjectionToolCall> toolCalls) {

    public ProjectionMessage {
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
    }

    public ProjectionMessage(String role, String content, String toolCallId) {
        this(role, content, toolCallId, List.of());
    }

    public ProjectionMessage(String role, String content) {
        this(role, content, null, List.of());
    }
}
