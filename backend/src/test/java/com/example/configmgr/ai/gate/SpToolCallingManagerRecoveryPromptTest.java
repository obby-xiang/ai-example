package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 恢复链 Prompt 入口契约：裸 {@code new Prompt(user)} 没有任何工具回调/toolContext，
 * 官方工具委托会报 {@code No ToolCallback found}。
 */
class SpToolCallingManagerRecoveryPromptTest {

    private final RunStore store = mock(RunStore.class);

    private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

    @Test
    void recoveryPromptCarriesRegisteredCallbacksAndRunIdForToolExecution() {
        ToolCallback callback = mock(ToolCallback.class);
        when(this.toolRegistry.allCallbacks()).thenReturn(List.of(callback));
        SpToolCallingManager manager = SpToolCallingManagerTestFactory.create(this.store, mock(RunRegistry.class),
                mock(ConfirmGate.class), this.toolRegistry, new MessageJsonCodec(), new ToolActivityBeacon(),
                mock(CancellationRegistry.class), new ToolResultLimiter(new AiProperties()), List.of());

        Prompt bare = new Prompt(List.of(new UserMessage("帮我创建任务")));
        assertThat(bare.getOptions()).as("裸 Prompt 不携带任何工具 options（缺陷根因）").isNull();

        Prompt prompt = manager.recoveryPrompt("run-recovery-1", null);

        assertThat(prompt.getInstructions()).singleElement().isInstanceOf(UserMessage.class);
        assertThat(((UserMessage) prompt.getInstructions().getFirst()).getText()).isEmpty();
        assertThat(prompt.getOptions()).isInstanceOf(ToolCallingChatOptions.class);
        ToolCallingChatOptions options = (ToolCallingChatOptions) prompt.getOptions();
        assertThat(options.getToolCallbacks()).containsExactly(callback);
        assertThat(options.getToolContext()).containsEntry("runId", "run-recovery-1");
        assertThat(manager.recoveryPrompt("run-recovery-1", "请求正文").getContents()).isEqualTo("请求正文");
    }
}
