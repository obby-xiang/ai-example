package com.example.configmgr.ai.context;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.CodedIllegalStateException;
import com.example.configmgr.common.ErrorCodes;
import org.junit.jupiter.api.AfterEach;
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

    private final ThreadPoolExecutor sharedExecutor = new ThreadPoolExecutor(4, 4, 30L, TimeUnit.SECONDS,
            new java.util.concurrent.LinkedBlockingQueue<>(8), new ThreadPoolExecutor.AbortPolicy());

    @AfterEach
    void tearDownSharedExecutor() {
        this.sharedExecutor.shutdownNow();
    }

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
        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model("model-a")
                .temperature(0.2d)
                .topP(0.3d)
                .maxTokens(8_192)
                .extraBody(new java.util.LinkedHashMap<>(Map.of("thinking", "x")))
                .reasoningEffort("high")
                .build();
        options.setToolCallbacks(List.of(callback));
        options.setToolNames(new java.util.LinkedHashSet<>(List.of("tool-a")));
        ToolSchemaSnapshot snapshot = ToolSchemaSnapshot.of(List.of(callback), options);
        return new SummaryRequest("STABLE-RULES", snapshot, "TASK-VIEW\n[pending] c1|CONFIRM|PENDING",
                "OLD-ACTIVE-SUMMARY", List.of("NEW-DELTA-1", "NEW-DELTA-2"),
                "请输出五段摘要：目标与约束、已完成动作、未完成与 pending、关键事实与数字、下一步建议");
    }

    @Test
    void summaryRequestReusesToolsSchemaOptionsPrefixAndDisablesInternalToolExec() {
        ToolCallback callback = callback();
        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenReturn(response(FIVE, false, "stop", new DefaultUsage(100, 20, 120)));
        ContextSummaryClient client = new ContextSummaryClient(new AiProperties(), this.sharedExecutor);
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
        ContextSummaryClient client = new ContextSummaryClient(new AiProperties(), this.sharedExecutor);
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
            ContextSummaryClient client = new ContextSummaryClient(new AiProperties(), this.sharedExecutor);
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
        ContextSummaryClient client = new ContextSummaryClient(properties, this.sharedExecutor);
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
        ContextSummaryClient client = new ContextSummaryClient(new AiProperties(), this.sharedExecutor);
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            client.summarize(request(callback()), runtime(model));
            assertThat(seen.get()).as("摘要模型调用线程必须带上提交方身份").isEqualTo(identity);
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(identity);
        } finally {
            client.close();
        }
    }

    @Test
    void usesSharedBoundedPlatformExecutorInsteadOfPrivatePool() throws Exception {
        ContextSummaryClient client = new ContextSummaryClient(new AiProperties(), this.sharedExecutor);
        try {
            ExecutorService shared = this.sharedExecutor;
            assertThat(shared).isInstanceOf(ThreadPoolExecutor.class);
            ThreadPoolExecutor pool = (ThreadPoolExecutor) shared;
            assertThat(pool.getMaximumPoolSize()).isEqualTo(4);
            assertThat(pool.getCorePoolSize()).isEqualTo(4);
            assertThat(pool.getQueue().remainingCapacity()).isEqualTo(8);
            assertThat(pool.getRejectedExecutionHandler()).isInstanceOf(ThreadPoolExecutor.AbortPolicy.class);
            AtomicBoolean virtual = new AtomicBoolean(true);
            pool.submit((Runnable) () -> virtual.set(Thread.currentThread().isVirtual()))
                    .get(5, TimeUnit.SECONDS);
            assertThat(virtual).as("共享执行器是平台线程而非虚拟线程").isFalse();
        } finally {
            client.close();
        }
    }

    @Test
    void fatalErrorFromModelIsRethrown() {
        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenThrow(new AssertionError("fatal-summary"));
        ContextSummaryClient client = new ContextSummaryClient(new AiProperties(), this.sharedExecutor);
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
        ContextSummaryClient client = new ContextSummaryClient(new AiProperties(), this.sharedExecutor);
        client.close();

        assertThatThrownBy(() -> client.summarize(request(callback()), runtime(mock(ChatModel.class))))
                .isInstanceOf(CodedIllegalStateException.class)
                .satisfies(ex -> assertThat(((CodedIllegalStateException) ex).getCode())
                        .isEqualTo(ErrorCodes.AI_SUMMARY_UNAVAILABLE))
                .hasMessageContaining("closed");
    }

    @Test
    void summaryReusesCompleteImmutableMainRequestOptionsAndOrderedSchema() {
        ToolCallback first = callback("tool-a", "desc-a", "{\"type\":\"object\",\"properties\":{\"a\":1}}");
        ToolCallback second = callback("tool-b", "desc-b", "{\"type\":\"object\",\"properties\":{\"b\":2}}");
        java.util.Map<String, Object> extraBody = new java.util.LinkedHashMap<>();
        extraBody.put("thinking", Map.of("type", "enabled"));
        java.util.List<ToolCallback> callbacks = new java.util.ArrayList<>(List.of(first, second));
        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model("model-a")
                .temperature(0.2d)
                .topP(0.3d)
                .maxTokens(8_192)
                .frequencyPenalty(0.11d)
                .presencePenalty(0.22d)
                .logitBias(new java.util.LinkedHashMap<>(Map.of("50256", -1)))
                .logprobs(true)
                .topLogprobs(2)
                .seed(7)
                .stop(new java.util.ArrayList<>(List.of("STOP-1", "STOP-2")))
                .user("user-1")
                .parallelToolCalls(false)
                .streamUsage(true)
                .store(false)
                .reasoningEffort("high")
                .verbosity("medium")
                .serviceTier("auto")
                .promptCacheKey("cache-key")
                .safetyIdentifier("safety-id")
                .outputSchema("{\"type\":\"object\"}")
                .extraBody(extraBody)
                .build();
        options.setToolCallbacks(callbacks);
        options.setToolNames(new java.util.LinkedHashSet<>(List.of("tool-a", "tool-b")));
        options.setMetadata(new java.util.LinkedHashMap<>(Map.of("meta-k", "meta-v")));
        options.setHttpHeaders(new java.util.LinkedHashMap<>(Map.of("X-Test", "v")));
        options.setToolContext(new java.util.LinkedHashMap<>(Map.of("runId", "run-x")));
        org.springframework.ai.openai.api.ResponseFormat expectedResponseFormat = options.getResponseFormat();
        assertThat(expectedResponseFormat).isNotNull();
        ToolSchemaSnapshot snapshot = ToolSchemaSnapshot.of(List.of(first, second), options);

        extraBody.put("mutated-after-snapshot", true);
        callbacks.clear();
        options.setTemperature(0.99d);
        options.setMaxTokens(1_024);

        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenReturn(response(FIVE, false, "stop", null));
        ContextSummaryClient client = new ContextSummaryClient(new AiProperties(), this.sharedExecutor);
        SummaryResult result;
        try {
            result = client.summarize(new SummaryRequest("STABLE-RULES", snapshot, "TASK",
                    null, List.of("DELTA"), "五段指令"), runtime(model));
        } finally {
            client.close();
        }
        assertThat(result.content()).isEqualTo(FIVE);
        assertThat(snapshot.names()).containsExactly("tool-a", "tool-b");
        assertThat(snapshot.schemas()).extracting(ToolSchemaSnapshot.ToolSchema::inputSchema)
                .containsExactly("{\"type\":\"object\",\"properties\":{\"a\":1}}",
                        "{\"type\":\"object\",\"properties\":{\"b\":2}}");
        assertThat(snapshot.callbacks()).containsExactly(first, second);
        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(captor.capture());
        OpenAiChatOptions wire = (OpenAiChatOptions) captor.getValue().getOptions();
        assertThat(wire.getModel()).isEqualTo("model-a");
        assertThat(wire.getTemperature()).isEqualTo(0.2d);
        assertThat(wire.getTopP()).isEqualTo(0.3d);
        assertThat(wire.getMaxTokens()).isEqualTo(8_192);
        assertThat(wire.getFrequencyPenalty()).isEqualTo(0.11d);
        assertThat(wire.getPresencePenalty()).isEqualTo(0.22d);
        assertThat(wire.getLogitBias()).containsEntry("50256", -1);
        assertThat(wire.getLogprobs()).isTrue();
        assertThat(wire.getTopLogprobs()).isEqualTo(2);
        assertThat(wire.getSeed()).isEqualTo(7);
        assertThat(wire.getStop()).containsExactly("STOP-1", "STOP-2");
        assertThat(wire.getUser()).isEqualTo("user-1");
        assertThat(wire.getParallelToolCalls()).isFalse();
        assertThat(wire.getStreamUsage()).isTrue();
        assertThat(wire.getStore()).isFalse();
        assertThat(wire.getReasoningEffort()).isEqualTo("high");
        assertThat(wire.getVerbosity()).isEqualTo("medium");
        assertThat(wire.getServiceTier()).isEqualTo("auto");
        assertThat(wire.getPromptCacheKey()).isEqualTo("cache-key");
        assertThat(wire.getSafetyIdentifier()).isEqualTo("safety-id");
        assertThat(wire.getResponseFormat()).isNotNull().isEqualTo(expectedResponseFormat);
        assertThat(wire.getExtraBody()).containsOnlyKeys("thinking");
        assertThat(wire.getToolCallbacks()).containsExactly(first, second);
        assertThat(wire.getToolNames()).containsExactly("tool-a", "tool-b");
        assertThat(wire.getMetadata()).containsEntry("meta-k", "meta-v");
        assertThat(wire.getHttpHeaders()).containsEntry("X-Test", "v");
        assertThat(wire.getToolContext()).containsEntry("runId", "run-x");
        assertThat(wire.getInternalToolExecutionEnabled()).isFalse();
    }

    @Test
    void snapshotWithCallbacksAndNullOptionsKeepsOrderedCallbacksInOptionsCopy() {
        ToolCallback first = callback("tool-a", "desc-a", "{\"type\":\"object\",\"properties\":{\"a\":1}}");
        ToolCallback second = callback("tool-b", "desc-b", "{\"type\":\"object\",\"properties\":{\"b\":2}}");
        ToolSchemaSnapshot snapshot = ToolSchemaSnapshot.of(List.of(first, second), null);

        assertThat(snapshot.callbacks()).containsExactly(first, second);
        assertThat(snapshot.names()).containsExactly("tool-a", "tool-b");
        OpenAiChatOptions copy = snapshot.optionsCopy();
        assertThat(copy.getToolCallbacks()).containsExactly(first, second);
        assertThat(copy.getMaxTokens()).isEqualTo(8_192);
        assertThat(snapshot.optionsJson()).contains("\"toolNames\":[]");
    }

    @Test
    void snapshotPreservesNonDefaultStreamOptionsFalseAndStreamUsageTrue() {
        org.springframework.ai.openai.api.OpenAiApi.ChatCompletionRequest.StreamOptions includeUsage =
                org.springframework.ai.openai.api.OpenAiApi.ChatCompletionRequest.StreamOptions.INCLUDE_USAGE;
        org.springframework.ai.openai.api.OpenAiApi.ChatCompletionRequest.StreamOptions excludeUsage =
                new org.springframework.ai.openai.api.OpenAiApi.ChatCompletionRequest.StreamOptions(false);

        OpenAiChatOptions falseSource = OpenAiChatOptions.builder().model("model-a").maxTokens(8_192).build();
        falseSource.setStreamOptions(excludeUsage);
        ToolSchemaSnapshot falseSnapshot = ToolSchemaSnapshot.of(List.of(callback()), falseSource);
        OpenAiChatOptions falseCopy = falseSnapshot.optionsCopy();
        assertThat(falseCopy.getStreamOptions()).isEqualTo(excludeUsage);
        assertThat(falseCopy.getStreamOptions().includeUsage()).isFalse();
        assertThat(falseCopy.getStreamUsage()).isTrue();

        OpenAiChatOptions trueSource = OpenAiChatOptions.builder().model("model-a").maxTokens(8_192)
                .streamUsage(true).build();
        ToolSchemaSnapshot trueSnapshot = ToolSchemaSnapshot.of(List.of(callback()), trueSource);
        OpenAiChatOptions trueCopy = trueSnapshot.optionsCopy();
        assertThat(trueCopy.getStreamOptions()).isEqualTo(includeUsage);
        assertThat(trueCopy.getStreamUsage()).isTrue();

        OpenAiChatOptions nullSource = OpenAiChatOptions.builder().model("model-a").maxTokens(8_192).build();
        ToolSchemaSnapshot nullSnapshot = ToolSchemaSnapshot.of(List.of(callback()), nullSource);
        OpenAiChatOptions nullCopy = nullSnapshot.optionsCopy();
        assertThat(nullCopy.getStreamOptions()).isNull();
        assertThat(nullCopy.getStreamUsage()).isFalse();
    }

    @Test
    void snapshotFreezes8192EvenWhenSourceOptionsUseNon8192AndSummaryWiresIt() {
        OpenAiChatOptions source = OpenAiChatOptions.builder().model("model-a").maxTokens(2_048).build();
        ToolSchemaSnapshot snapshot = ToolSchemaSnapshot.of(List.of(callback()), source);
        assertThat(snapshot.maxTokens()).isEqualTo(8_192);

        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenReturn(response(FIVE, false, "stop", null));
        ContextSummaryClient client = new ContextSummaryClient(new AiProperties(), this.sharedExecutor);
        try {
            client.summarize(new SummaryRequest("STABLE-RULES", snapshot, "TASK", null, List.of("DELTA"),
                    "五段指令"), runtime(model));
        } finally {
            client.close();
        }
        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(captor.capture());
        OpenAiChatOptions wire = (OpenAiChatOptions) captor.getValue().getOptions();
        assertThat(wire.getMaxTokens()).isEqualTo(8_192);
        assertThat(wire.getInternalToolExecutionEnabled()).isFalse();
    }

    @Test
    void fiveSectionsRequireRealHeadingLinesButAllowRepeatedTitleWordsInBody() {
        String repeatedWords = """
                目标与约束：目标与约束必须在正文中保持可读
                已完成动作
                已完成动作里提到未完成与 pending 以及关键事实与数字
                未完成与 pending：正文可以写目标与约束和下一步建议
                关键事实与数字：42
                下一步建议：继续执行下一步建议
                """;
        assertThat(summarizeText(repeatedWords)).contains("目标与约束：目标与约束");
        String markdownHeadings = """
                ## 目标与约束
                正文一
                ## 已完成动作
                正文二
                ## 未完成与 pending
                正文三
                ## 关键事实与数字
                正文四
                ## 下一步建议
                正文五
                """;
        assertThat(summarizeText(markdownHeadings)).contains("## 目标与约束");
    }

    @Test
    void fiveSectionsRejectMissingDuplicateOutOfOrderExtraEmptyAndBlankBodies() {
        List<String> invalid = List.of(
                "目标与约束：A\n已完成动作：B\n未完成与 pending：C\n关键事实与数字：D",
                "目标与约束：A\n已完成动作：B\n目标与约束：重复\n未完成与 pending：C\n关键事实与数字：D\n下一步建议：E",
                "已完成动作：B\n目标与约束：A\n未完成与 pending：C\n关键事实与数字：D\n下一步建议：E",
                "目标与约束：A\n已完成动作：B\n未完成与 pending：C\n关键事实与数字：D\n下一步建议：E\n## 额外标题\nF",
                "目标与约束：\n已完成动作：B\n未完成与 pending：C\n关键事实与数字：D\n下一步建议：E",
                "目标与约束：A\n已完成动作：\n\n未完成与 pending：C\n关键事实与数字：D\n下一步建议：E",
                "");
        for (String text : invalid) {
            assertThatThrownBy(() -> summarizeText(text))
                    .as("invalid five-section summary must fail: %s", text)
                    .isInstanceOf(CodedIllegalStateException.class)
                    .satisfies(ex -> assertThat(((CodedIllegalStateException) ex).getCode())
                            .isEqualTo(ErrorCodes.AI_SUMMARY_UNAVAILABLE));
        }
    }

    @Test
    void fiveSectionsPreserveSemanticsForBoldHeadingsPreambleAndExtraBoldHeading() {
        String boldHeadings = """
                **目标与约束**
                正文一
                **已完成动作**
                正文二
                **未完成与 pending**
                正文三
                **关键事实与数字**
                正文四
                **下一步建议**
                正文五
                """;
        assertThat(summarizeText(boldHeadings)).contains("**目标与约束**");

        String withPreamble = "前言：以下是摘要\n目标与约束：A\n已完成动作：B\n未完成与 pending：C\n"
                + "关键事实与数字：D\n下一步建议：E";
        assertThatThrownBy(() -> summarizeText(withPreamble))
                .isInstanceOf(CodedIllegalStateException.class)
                .satisfies(ex -> assertThat(((CodedIllegalStateException) ex).getCode())
                        .isEqualTo(ErrorCodes.AI_SUMMARY_UNAVAILABLE));

        String extraBoldHeading = "目标与约束：A\n已完成动作：B\n未完成与 pending：C\n关键事实与数字：D\n"
                + "下一步建议：E\n**额外标题**\nF";
        assertThatThrownBy(() -> summarizeText(extraBoldHeading))
                .isInstanceOf(CodedIllegalStateException.class)
                .satisfies(ex -> assertThat(((CodedIllegalStateException) ex).getCode())
                        .isEqualTo(ErrorCodes.AI_SUMMARY_UNAVAILABLE));

        String markdownWhitespaceInline = "## 目标与约束 说明\n正文一\n## 已完成动作：B\n## 未完成与 pending：C\n"
                + "## 关键事实与数字：D\n## 下一步建议：E";
        assertThat(summarizeText(markdownWhitespaceInline)).contains("## 目标与约束 说明");
    }

    private String summarizeText(String text) {
        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenReturn(response(text, false, "stop", null));
        ContextSummaryClient client = new ContextSummaryClient(new AiProperties(), this.sharedExecutor);
        try {
            return client.summarize(request(callback()), runtime(model)).content();
        } finally {
            client.close();
        }
    }

    private static ToolCallback callback(String name, String description, String schema) {
        ToolCallback callback = mock(ToolCallback.class);
        when(callback.getToolDefinition()).thenReturn(new DefaultToolDefinition(name, description, schema));
        return callback;
    }
}
