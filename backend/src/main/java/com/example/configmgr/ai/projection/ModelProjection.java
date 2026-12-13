package com.example.configmgr.ai.projection;

import java.util.List;

/**
 * 一次模型请求的投影：稳定 system、业务现场/待决状态、历史消息与工具 schema。
 */
public record ModelProjection(String system, List<ProjectionMessage> messages, List<String> tools) {

    public ModelProjection {
        messages = messages == null ? List.of() : List.copyOf(messages);
        tools = tools == null ? List.of() : List.copyOf(tools);
    }
}
