package com.example.configmgr.ai.projection;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一条模型投影消息。toolCallId 仅用于成对工具消息，普通消息为 null；
 * toolCalls 只承载已完成的 assistant tool_call；metadata 原样承载 assistant 的
 * reasoning/stopped/errorCode 等协议字段，供转换口逐字恢复。
 */
public record ProjectionMessage(String role, String content, String toolCallId,
                                List<ProjectionToolCall> toolCalls, Map<String, Object> metadata) {

    public ProjectionMessage {
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
        metadata = metadata == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }

    public ProjectionMessage(String role, String content, String toolCallId, List<ProjectionToolCall> toolCalls) {
        this(role, content, toolCallId, toolCalls, Map.of());
    }

    public ProjectionMessage(String role, String content, String toolCallId) {
        this(role, content, toolCallId, List.of(), Map.of());
    }

    public ProjectionMessage(String role, String content) {
        this(role, content, null, List.of(), Map.of());
    }
}
