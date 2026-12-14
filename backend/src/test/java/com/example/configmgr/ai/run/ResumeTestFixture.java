package com.example.configmgr.ai.run;

import com.example.configmgr.ai.projection.ModelProjection;
import com.example.configmgr.ai.projection.ProjectionMessage;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.web.AiChatRequest;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 测试的 B1/RCS 统一替身：mock RCS 的 projection/prompt/terminal 入口。
 */
public final class ResumeTestFixture {

    private static final String DEFAULT_SYSTEM = "SYSTEM";

    private final B1TestFactStore facts = new B1TestFactStore();

    private final Map<String, List<Message>> histories = new ConcurrentHashMap<>();

    private final ResilientChatService chatService = mock(ResilientChatService.class);

    public ResumeTestFixture() {
        when(chatService.buildProjection(anyString(), any(AiContext.class), anyBoolean(), any()))
                .thenAnswer(invocation -> projection(invocation.getArgument(0),
                        invocation.getArgument(3)));
        when(chatService.isToolCallingAllowed(anyString())).thenReturn(false);
        when(chatService.systemPromptText(any(AiContext.class), anyBoolean())).thenReturn(DEFAULT_SYSTEM);
        when(chatService.systemPromptText(any(AiContext.class), anyBoolean(), any()))
                .thenAnswer(invocation -> chatService.systemPromptText(invocation.getArgument(0),
                        invocation.getArgument(1)));
        when(chatService.workspaceStateText(any(AiContext.class))).thenReturn("");
        when(chatService.workspaceStateText(any(AiContext.class), any())).thenReturn("");
        when(chatService.capabilityRulesText(any(AiContext.class), anyBoolean())).thenReturn("");
        when(chatService.buildResumedPrompt(anyString(), anyString(), any(AiContext.class), anyList()))
                .thenAnswer(invocation -> new Prompt(new ArrayList<>(invocation.getArgument(3))));
        when(chatService.relayTerminalOutbox(anyString()))
                .thenReturn(new ResilientChatService.TerminalTranscriptRecovery(false, false));
    }

    public ResilientChatService chatService() {
        return this.chatService;
    }

    /**
     * 为外部包（如 ai.web）的 RecoveryCoordinator/ResilientChatService 测试补 B1 投影替身；{@code buildProjection} 是
     * {@code ai.run} 包内可见，只有本夹具能直接 stub。
     */
    public static void stubProjection(ResilientChatService chatService) {
        when(chatService.buildProjection(anyString(), any(AiContext.class), anyBoolean(), any()))
                .thenReturn(new ModelProjection(DEFAULT_SYSTEM,
                        List.of(new ProjectionMessage("system", DEFAULT_SYSTEM)), List.of()));
    }

    public void seedHistory(String sessionId, List<Message> history) {
        this.histories.put(sessionId, List.copyOf(history));
        this.facts.seedHistory(sessionId, "fixture-" + sessionId, history);
    }

    public B1TestFactStore facts() {
        return this.facts;
    }

    private ModelProjection projection(String sessionId, String currentUserMessage) {
        List<Message> history = new ArrayList<>(this.histories.getOrDefault(sessionId, List.of()));
        List<ProjectionMessage> messages = new ArrayList<>();
        for (Message message : history) {
            if (message instanceof SystemMessage system) {
                messages.add(new ProjectionMessage("system", system.getText()));
            } else if (message instanceof UserMessage user) {
                messages.add(new ProjectionMessage("user", user.getText()));
            } else if (message instanceof AssistantMessage assistant) {
                messages.add(new ProjectionMessage("assistant", assistant.getText()));
            } else if (message instanceof ToolResponseMessage tool && !tool.getResponses().isEmpty()) {
                ToolResponseMessage.ToolResponse response = tool.getResponses().getFirst();
                messages.add(new ProjectionMessage("tool", response.responseData(), response.id()));
            }
        }
        if (currentUserMessage != null) {
            messages.add(new ProjectionMessage("user", currentUserMessage));
        }
        return new ModelProjection(DEFAULT_SYSTEM, messages, List.of());
    }
}
