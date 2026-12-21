package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.resultview.ResultView;
import com.example.configmgr.ai.resultview.ToolResultViewProvider;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SpToolCallingManagerJobExecutionScopeTest {

    @Test
    void nullToolContextStillGetsCreatedJobIdHolder() {
        ToolCallingChatOptions options = mock(ToolCallingChatOptions.class);
        ToolCallingChatOptions copy = mock(ToolCallingChatOptions.class);
        when(options.getToolContext()).thenReturn(null);
        when(options.copy()).thenReturn(copy);
        Prompt prompt = new Prompt(List.of(), options);
        PendingToolCall pending = new PendingToolCall();
        pending.setName(AiToolNames.START_EXPORT);
        SpToolCallingManager manager = SpToolCallingManagerTestFactory.create(mock(RunStore.class),
                mock(RunRegistry.class), mock(ConfirmGate.class), mock(ToolRegistry.class),
                mock(MessageJsonCodec.class), mock(ToolActivityBeacon.class), mock(CancellationRegistry.class),
                mock(ToolResultLimiter.class), List.of());

        assertThatCode(() -> ReflectionTestUtils.invokeMethod(manager, "jobExecutionScope", prompt, pending))
                .doesNotThrowAnyException();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> context = ArgumentCaptor.forClass(Map.class);
        verify(copy).setToolContext(context.capture());
        assertThat(context.getValue().get(PendingToolCall.CREATED_JOB_ID)).isInstanceOf(AtomicReference.class);
    }

    @Test
    void listTasksScopeInjectsResultDataHolderWhenProviderSupports() {
        ToolCallingChatOptions options = mock(ToolCallingChatOptions.class);
        ToolCallingChatOptions copy = mock(ToolCallingChatOptions.class);
        when(options.getToolContext()).thenReturn(Map.of("runId", "run-1"));
        when(options.copy()).thenReturn(copy);
        Prompt prompt = new Prompt(List.of(), options);
        PendingToolCall pending = new PendingToolCall();
        pending.setName(AiToolNames.LIST_TASKS);
        pending.setToolCallId("tc-1");
        ToolResultViewProvider provider = mock(ToolResultViewProvider.class);
        when(provider.canSupport(AiToolNames.LIST_TASKS)).thenReturn(true);
        SpToolCallingManager manager = SpToolCallingManagerTestFactory.create(mock(RunStore.class),
                mock(RunRegistry.class), mock(ConfirmGate.class), mock(ToolRegistry.class),
                mock(MessageJsonCodec.class), mock(ToolActivityBeacon.class), mock(CancellationRegistry.class),
                mock(ToolResultLimiter.class), List.of());
        manager.setResultViewProviders(List.of(provider));

        assertThatCode(() -> ReflectionTestUtils.invokeMethod(manager, "jobExecutionScope", prompt, pending))
                .doesNotThrowAnyException();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> context = ArgumentCaptor.forClass(Map.class);
        verify(copy).setToolContext(context.capture());
        assertThat(context.getValue().get(ToolResultViewProvider.TOOL_CONTEXT_RESULT_DATA_KEY))
                .isInstanceOf(AtomicReference.class);
        assertThat(context.getValue()).doesNotContainKey(PendingToolCall.CREATED_JOB_ID);
    }

    @Test
    void resultViewOfPassesToolResultDataToProvider() {
        ToolResultViewProvider provider = mock(ToolResultViewProvider.class);
        ResultView view = mock(ResultView.class);
        Object resultData = new Object();
        when(provider.canSupport(AiToolNames.LIST_TASKS)).thenReturn(true);
        when(provider.build("tc-1", AiToolNames.LIST_TASKS, "text", resultData)).thenReturn(view);
        SpToolCallingManager manager = SpToolCallingManagerTestFactory.create(mock(RunStore.class),
                mock(RunRegistry.class), mock(ConfirmGate.class), mock(ToolRegistry.class),
                mock(MessageJsonCodec.class), mock(ToolActivityBeacon.class), mock(CancellationRegistry.class),
                mock(ToolResultLimiter.class), List.of());
        manager.setResultViewProviders(List.of(provider));
        PendingToolCall pending = new PendingToolCall();
        pending.setName(AiToolNames.LIST_TASKS);
        pending.setToolCallId("tc-1");

        ResultView built = ReflectionTestUtils.invokeMethod(manager, "resultViewOf",
                pending, "text", true, resultData);

        assertThat(built).isSameAs(view);
        verify(provider).build("tc-1", AiToolNames.LIST_TASKS, "text", resultData);
    }

    @Test
    void missingToolContextResolvesToEmptyMap() {
        ToolCallingChatOptions options = mock(ToolCallingChatOptions.class);
        when(options.getToolContext()).thenReturn(null);
        Prompt nullContextPrompt = new Prompt(List.of(), options);
        org.springframework.ai.chat.prompt.ChatOptions nonToolOptions =
                mock(org.springframework.ai.chat.prompt.ChatOptions.class);
        Prompt nonToolPrompt = new Prompt(List.of(), nonToolOptions);
        SpToolCallingManager manager = SpToolCallingManagerTestFactory.create(mock(RunStore.class),
                mock(RunRegistry.class), mock(ConfirmGate.class), mock(ToolRegistry.class),
                mock(MessageJsonCodec.class), mock(ToolActivityBeacon.class), mock(CancellationRegistry.class),
                mock(ToolResultLimiter.class), List.of());

        Map<String, Object> nullToolContext = ReflectionTestUtils.invokeMethod(
                manager, "toolContextOf", nullContextPrompt);
        Map<String, Object> nonToolContext = ReflectionTestUtils.invokeMethod(
                manager, "toolContextOf", nonToolPrompt);
        assertThat(nullToolContext).isEqualTo(Map.of());
        assertThat(nonToolContext).isEqualTo(Map.of());
    }
}
