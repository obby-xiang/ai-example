package com.example.configmgr.ai.projection;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.List;

/**
 * 模型投影消息到 Spring AI 消息的唯一转换口；保留已完成 assistant toolCalls 与
 * assistant 的 reasoning/stopped/errorCode 等 metadata。
 */
public final class ProjectionMessages {

    private ProjectionMessages() {
    }

    public static List<Message> toSpringMessages(List<ProjectionMessage> messages) {
        List<Message> out = new ArrayList<>(messages == null ? 0 : messages.size());
        if (messages == null) {
            return out;
        }
        for (ProjectionMessage message : messages) {
            switch (message.role()) {
                case "system" -> out.add(new SystemMessage(message.content()));
                case "assistant" -> {
                    AssistantMessage.Builder builder = AssistantMessage.builder().content(message.content());
                    if (!message.metadata().isEmpty()) {
                        builder.properties(message.metadata());
                    }
                    if (!message.toolCalls().isEmpty()) {
                        builder.toolCalls(message.toolCalls().stream()
                                .map(call -> new AssistantMessage.ToolCall(call.id(), "function",
                                        call.name(), call.arguments()))
                                .toList());
                    }
                    out.add(builder.build());
                }
                case "tool" -> out.add(ToolResponseMessage.builder()
                        .responses(List.of(new ToolResponseMessage.ToolResponse(
                                message.toolCallId(), "tool", message.content())))
                        .build());
                default -> out.add(new UserMessage(message.content()));
            }
        }
        return out;
    }
}
