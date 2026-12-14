package com.example.configmgr.ai.context;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.CodedIllegalStateException;
import com.example.configmgr.common.ErrorCodes;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ContextSummaryClientB7Test {

    private static final String FIVE = "目标与约束：A\n已完成动作：B\n未完成与 pending：C\n关键事实与数字：D\n下一步建议：E";

    private static ProviderRuntime runtime(ChatModel model) {
        return new ProviderRuntime(1L, "test", "model-a", "http://localhost", "/chat/completions", "rk",
                OpenAiChatOptions.builder().model("model-a").build(), null, model, null);
    }

    private static ChatResponse response(String text, boolean toolCall, String finishReason, Usage usage) {
        AssistantMessage.Builder builder = AssistantMessage.builder().content(text);
        if (toolCall) {
            builder.toolCalls(List.of(new AssistantMessage.ToolCall("call-1", "function", "tool", "{}")));
        }
        Generation generation = new Generation(builder.build(),
                ChatGenerationMetadata.builder().finishReason(finishReason).build());
        ChatResponseMetadata.Builder metadata = ChatResponseMetadata.builder().model("model-a");
        if (usage != null) {
            metadata.usage(usage);
        }
        return new ChatResponse(List.of(generation), metadata.build());
    }

    private static ToolCallback callback() {
        ToolCallback callback = mock(ToolCallback.class);
        when(callback.getToolDefinition()).thenReturn(new DefaultToolDefinition("tool-a", "desc-a", "{\"type\":\"object\"}"));
        return callback;
    }

    private static SummaryRequest request(ToolCallback callback) {
        ToolSchemaSnapshot snapshot = new ToolSchemaSnapshot(
                List.of(new ToolSchemaSnapshot.ToolSchema("tool-a", "desc-a", "{\"type\":\"object\"}")),
                List.of(callback), "model-a", 0.2d, 0.3d, 8_192, Map.of("thinking", "x"), "high", true,
                Set.of("tool-a"));
        return new SummaryRequest("STABLE-RULES", snapshot, "TASK-VIEW\n[pending] c1|CONFIRM|PENDING",
                "OLD-ACTIVE-SUMMARY", List.of("NEW-DELTA-1", "NEW-DELTA-2"),
                "请输出五段摘要：目标与约束、已完成动作、未完成与 pending、关键事实与数字、下一步建议");
    }

    @Test
    void summaryRequestReusesToolsSchemaOptionsPrefixAndDisablesInternalToolExec() {
        ToolCallback callback = callback();
        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenReturn(response(FIVE, false, "stop", new DefaultUsage(100, 20, 120)));
        ContextSummaryClient client = new ContextSummaryClient(new AiProperties());
        SummaryResult result;
        try {
            result = client.summarize(request(callback), runtime(model));
        } finally {
            client.close();
        }

        assertThat(result.content()).isEqualTo(FIVE);
        assertThat(result.model()).isEqualTo("model-a");
        assertThat(result.inputTokens()).isEqualTo(100L);
        assertThat(result.outputTokens()).isEqualTo(20L);
        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(captor.capture());
        Prompt prompt = captor.getValue();
        assertThat(prompt.getInstructions().getFirst().getText()).isEqualTo("STABLE-RULES");
        assertThat(prompt.getInstructions().get(1).getText()).contains("TASK-VIEW", "[pending] c1|CONFIRM|PENDING");
        assertThat(prompt.getInstructions().getLast().getText())
                .contains("OLD-ACTIVE-SUMMARY", "NEW-DELTA-1", "NEW-DELTA-2", "五段摘要");
        OpenAiChatOptions options = (OpenAiChatOptions) prompt.getOptions();
        assertThat(options.getModel()).isEqualTo("model-a");
        assertThat(options.getTemperature()).isEqualTo(0.2d);
        assertThat(options.getTopP()).isEqualTo(0.3d);
        assertThat(options.getMaxTokens()).isEqualTo(8_192);
        assertThat(options.getExtraBody()).containsEntry("thinking", "x");
        assertThat(options.getReasoningEffort()).isEqualTo("high");
        assertThat(options.getToolCallbacks()).containsExactly(callback);
        assertThat(options.getInternalToolExecutionEnabled()).isFalse();
    }

    @Test
    void cachedTokensAndCacheHitAreExtractedFromNativeUsage() {
        Usage usage = mock(Usage.class);
        when(usage.getPromptTokens()).thenReturn(100);
        when(usage.getCompletionTokens()).thenReturn(20);
        when(usage.getNativeUsage()).thenReturn(Map.of("prompt_cache_hit_tokens", 30));
        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenReturn(response(FIVE, false, "stop", usage));
        ContextSummaryClient client = new ContextSummaryClient(new AiProperties());
        try {
            SummaryResult result = client.summarize(request(callback()), runtime(model));
            assertThat(result.cachedTokens()).isEqualTo(30L);
            assertThat(result.cacheHit()).isTrue();
        } finally {
            client.close();
        }
    }

    @Test
    void emptyTruncatedToolCallOrNonFiveSectionFails() {
        for (ChatResponse bad : List.of(
                response("", false, "stop", null),
                response(FIVE, false, "length", null),
                response(FIVE, true, "stop", null),
                response("not five sections", false, "stop", null))) {
            ChatModel model = mock(ChatModel.class);
            when(model.call(any(Prompt.class))).thenReturn(bad);
            ContextSummaryClient client = new ContextSummaryClient(new AiProperties());
            try {
                assertThatThrownBy(() -> client.summarize(request(callback()), runtime(model)))
                        .isInstanceOf(CodedIllegalStateException.class)
                        .satisfies(ex -> assertThat(((CodedIllegalStateException) ex).getCode())
                                .isEqualTo(ErrorCodes.AI_SUMMARY_UNAVAILABLE));
            } finally {
                client.close();
            }
        }
    }

    @Test
    void timeoutCancelsCallAndFailsWithSummaryUnavailable() {
        AiProperties properties = new AiProperties();
        properties.getContext().setSummaryTimeout(Duration.ofMillis(80));
        AtomicBoolean interrupted = new AtomicBoolean(false);
        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenAnswer(invocation -> {
            try {
                Thread.sleep(2_000);
            } catch (InterruptedException ex) {
                interrupted.set(true);
                throw ex;
            }
            return response(FIVE, false, "stop", null);
        });
        ContextSummaryClient client = new ContextSummaryClient(properties);
        try {
            assertThatThrownBy(() -> client.summarize(request(callback()), runtime(model)))
                    .isInstanceOf(CodedIllegalStateException.class)
                    .satisfies(ex -> assertThat(((CodedIllegalStateException) ex).getCode())
                            .isEqualTo(ErrorCodes.AI_SUMMARY_UNAVAILABLE))
                    .hasMessageContaining("timed out");
            long deadline = System.currentTimeMillis() + 2_000L;
            while (!interrupted.get() && System.currentTimeMillis() < deadline) {
                Thread.onSpinWait();
            }
            assertThat(interrupted.get()).isTrue();
        } finally {
            client.close();
        }
    }

    @Test
    void summaryRunsWithCallerIdentityScope() {
        TenantUser identity = new TenantUser(1L, 101L);
        ChatModel model = mock(ChatModel.class);
        AtomicReference<TenantUser> seen = new AtomicReference<>();
        when(model.call(any(Prompt.class))).thenAnswer(invocation -> {
            seen.set(RequestContextUtils.currentOrNull());
            return response(FIVE, false, "stop", null);
        });
        ContextSummaryClient client = new ContextSummaryClient(new AiProperties());
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            client.summarize(request(callback()), runtime(model));
            assertThat(seen.get()).as("摘要模型调用线程必须带上提交方身份").isEqualTo(identity);
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(identity);
        } finally {
            client.close();
        }
    }

    @Test
    void usesBoundedPlatformExecutor() throws Exception {
        ContextSummaryClient client = new ContextSummaryClient(new AiProperties());
        try {
            ExecutorService raw = client.executor();
            assertThat(raw).isInstanceOf(ThreadPoolExecutor.class);
            ThreadPoolExecutor pool = (ThreadPoolExecutor) raw;
            assertThat(pool.getMaximumPoolSize()).isEqualTo(4);
            assertThat(pool.getCorePoolSize()).isEqualTo(4);
            assertThat(pool.getQueue().remainingCapacity()).isEqualTo(8);
            assertThat(pool.getRejectedExecutionHandler()).isInstanceOf(ThreadPoolExecutor.AbortPolicy.class);
            AtomicBoolean virtual = new AtomicBoolean(true);
            pool.submit((Runnable) () -> virtual.set(Thread.currentThread().isVirtual()))
                    .get(5, TimeUnit.SECONDS);
            assertThat(virtual).as("摘要池是平台线程而非虚拟线程").isFalse();
        } finally {
            client.close();
        }
    }

    @Test
    void fatalErrorFromModelIsRethrown() {
        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenThrow(new AssertionError("fatal-summary"));
        ContextSummaryClient client = new ContextSummaryClient(new AiProperties());
        try {
            assertThatThrownBy(() -> client.summarize(request(callback()), runtime(model)))
                    .isInstanceOf(AssertionError.class)
                    .hasMessage("fatal-summary");
        } finally {
            client.close();
        }
    }

    @Test
    void closeRejectsFurtherSummariesWithSummaryUnavailable() {
        ContextSummaryClient client = new ContextSummaryClient(new AiProperties());
        client.close();

        assertThatThrownBy(() -> client.summarize(request(callback()), runtime(mock(ChatModel.class))))
                .isInstanceOf(CodedIllegalStateException.class)
                .satisfies(ex -> assertThat(((CodedIllegalStateException) ex).getCode())
                        .isEqualTo(ErrorCodes.AI_SUMMARY_UNAVAILABLE))
                .hasMessageContaining("saturated or closed");
    }
}
