package com.example.configmgr.ai.context;

import com.example.configmgr.common.CodedIllegalStateException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.observe.AiTrace;
import com.example.configmgr.ai.run.UsageDetails;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunIdentityScope;
import com.example.configmgr.ai.tenant.TenantUser;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 摘要模型客户端。
 *
 * <h2>只用本轮 runtime</h2>
 * 摘要与对话轮次同一供应商、同一模型、同一 options 快照；只使用调用方传入的本轮
 * {@link ProviderRuntime#chatModel()}，不读取全局默认、不挂 memory advisor。
 *
 * <h2>请求与产物</h2>
 * 请求使用 {@link SummaryRequest} 的稳定 system + 完整 tools schema/options（关闭内部工具执行）+
 * 当前业务/投影前缀 + 旧 ACTIVE 摘要 + 新增非 reasoning delta + 末尾五段指令。工具调用、空正文、
 * 截断或非五段正文一律失败。
 *
 * <h2>超时与共享资源</h2>
 * {@code summary-timeout} 是单次摘要的硬上限；摘要与主对话共享同一个有界、可停止的模型调用执行器，
 * 不设摘要私有线程池、队列或配额。共享执行器饱和或关闭时如实失败为 {@code AI_SUMMARY_UNAVAILABLE}。
 * 超时、取消或中断都取消本次提交的任务并恢复中断标记；客户端关闭只取消自身在飞任务，不关闭共享执行器。
 */
public final class ContextSummaryClient {

    private final AiProperties properties;

    private static final Logger log = LoggerFactory.getLogger(ContextSummaryClient.class);

    private static final List<String> SECTION_TITLES = List.of(
            "目标与约束", "已完成动作", "未完成与 pending", "关键事实与数字", "下一步建议");

    private final Executor executor;

    private final Set<Future<?>> inFlight = ConcurrentHashMap.newKeySet();

    private final AtomicBoolean closed = new AtomicBoolean(false);

    public ContextSummaryClient(AiProperties properties, Executor executor) {
        this.properties = properties;
        this.executor = Objects.requireNonNull(executor, "shared model-call executor is required");
    }

    /**
     * 生产装配：摘要只使用调用方传入的本轮 runtime（provider/model/options），并复用与主对话共享的
     * 有界模型调用执行器；不持有注册表、也不读取全局默认。
     */
    public static ContextSummaryClient production(AiProperties properties, Executor executor) {
        return new ContextSummaryClient(properties, executor);
    }

    /**
     * B7 摘要调用：复用主请求快照的稳定 system + 有序完整 tools schema/options（关闭内部工具执行，
     * 不清空 tools）+ 当前业务/投影前缀 + 旧 ACTIVE 摘要 + 新增非 reasoning delta + 末尾五段指令。
     */
    public SummaryResult summarize(SummaryRequest request, ProviderRuntime runtime) {
        long timeoutMs = this.properties.getContext().getSummaryTimeout().toMillis();
        return runTimed(timeoutMs, () -> callFiveSectionSummary(request, runtime));
    }

    private SummaryResult callFiveSectionSummary(SummaryRequest request, ProviderRuntime runtime) {
        if (runtime == null || runtime.chatModel() == null) {
            throw unavailable("turn provider runtime unavailable: summary uses only the current turn's model");
        }
        if (request == null) {
            throw unavailable("summary request is required");
        }
        Prompt prompt = buildSummaryPrompt(request, runtime);
        ChatResponse response = runtime.chatModel().call(prompt);
        SummaryResult result = parseSummaryResponse(response, runtime.modelId());
        log.info("summary_call outcome=SUCCESS reasonCode={} model={} inputTokens={} outputTokens={} cachedTokens={} cacheHit={}",
                result.reasonCode(), result.model(), result.inputTokens(), result.outputTokens(),
                result.cachedTokens(), result.cacheHit());
        return result;
    }

    private Prompt buildSummaryPrompt(SummaryRequest request, ProviderRuntime runtime) {
        ToolSchemaSnapshot snapshot = request.tools();
        OpenAiChatOptions options = snapshot.optionsCopy();
        if (StringUtils.isBlank(options.getModel())) {
            options.setModel(runtime.modelId());
        }
        options.setInternalToolExecutionEnabled(false);
        List<Message> instructions = new ArrayList<>();
        instructions.add(new SystemMessage(StringUtils.defaultString(request.systemRules())));
        if (StringUtils.isNotBlank(request.businessPrefix())) {
            instructions.add(new SystemMessage(request.businessPrefix()));
        }
        instructions.add(new UserMessage(summaryUserContent(request)));
        return new Prompt(instructions, options);
    }

    private static String summaryUserContent(SummaryRequest request) {
        StringBuilder content = new StringBuilder();
        if (StringUtils.isNotBlank(request.previousSummary())) {
            content.append("旧 ACTIVE 摘要：\n").append(request.previousSummary()).append("\n\n");
        }
        content.append("本次新增非 reasoning 材料：\n");
        content.append(StringUtils.join(request.deltaSegments(), "\n\n"));
        if (StringUtils.isNotBlank(request.tailInstruction())) {
            content.append("\n\n").append(request.tailInstruction());
        }
        return content.toString();
    }

    private static SummaryResult parseSummaryResponse(ChatResponse response, String fallbackModel) {
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
            throw unavailable("summary model returned an empty response");
        }
        var output = response.getResult().getOutput();
        if (output.hasToolCalls() || CollectionUtils.isNotEmpty(output.getToolCalls())) {
            throw unavailable("summary model returned tool calls; summary must be plain five-section text");
        }
        if (response.hasFinishReasons(Set.of("length"))) {
            throw unavailable("summary truncated (finishReason=length): incomplete summary is not used");
        }
        String raw = output.getText();
        if (StringUtils.isBlank(raw)) {
            throw unavailable("summary model returned blank text");
        }
        String content = requireFiveSections(raw);
        String model = response.getMetadata() != null && StringUtils.isNotBlank(response.getMetadata().getModel())
                ? response.getMetadata().getModel() : fallbackModel;
        Usage usage = response.getMetadata() == null ? null : response.getMetadata().getUsage();
        long inputTokens = usage == null || usage.getPromptTokens() == null ? 0L : usage.getPromptTokens();
        long outputTokens = usage == null || usage.getCompletionTokens() == null ? 0L : usage.getCompletionTokens();
        long cachedTokens = cachedTokensOf(usage);
        return new SummaryResult(content, model, inputTokens, outputTokens, cachedTokens,
                cachedTokens > 0L, "OK");
    }

    private static long cachedTokensOf(Usage usage) {
        if (usage == null || usage.getNativeUsage() == null) {
            return 0L;
        }
        Map<String, Object> details = new LinkedHashMap<>();
        UsageDetails.enrich(details, usage.getNativeUsage());
        Object cached = details.get(UsageDetails.CACHED_TOKENS);
        if (cached instanceof Number number) {
            return Math.max(0L, number.longValue());
        }
        return 0L;
    }

    static String requireFiveSections(String raw) {
        String text = StringUtils.trimToEmpty(raw);
        if (StringUtils.isEmpty(text)) {
            throw unavailable("summary output is empty");
        }
        String[] lines = text.split("\\R", -1);
        boolean[] sectionHasBody = new boolean[SECTION_TITLES.size()];
        int currentSection = -1;
        for (String rawLine : lines) {
            HeadingLine heading = headingOf(rawLine);
            if (heading.extra()) {
                throw unavailable("summary output contains an unexpected heading line");
            }
            if (heading.index() >= 0) {
                int index = heading.index();
                if (index != currentSection + 1) {
                    throw unavailable("summary output must contain exactly five ordered sections: "
                            + SECTION_TITLES.get(index));
                }
                currentSection = index;
                if (StringUtils.isNotEmpty(heading.inlineBody())) {
                    sectionHasBody[index] = true;
                }
                continue;
            }
            if (StringUtils.isNotBlank(rawLine)) {
                if (currentSection < 0) {
                    throw unavailable("summary output must start with section heading: "
                            + SECTION_TITLES.getFirst());
                }
                sectionHasBody[currentSection] = true;
            }
        }
        for (int index = 0; index < SECTION_TITLES.size(); index++) {
            if (currentSection < index) {
                throw unavailable("summary output must contain exactly five ordered sections: missing "
                        + SECTION_TITLES.get(index));
            }
            if (!sectionHasBody[index]) {
                throw unavailable("summary output section body is empty: " + SECTION_TITLES.get(index));
            }
        }
        return text;
    }

    private record HeadingLine(int index, boolean extra, String inlineBody) {
        private static final HeadingLine NONE = new HeadingLine(-1, false, "");
        private static final HeadingLine EXTRA = new HeadingLine(-1, true, "");
    }

    private static HeadingLine headingOf(String rawLine) {
        String line = StringUtils.trim(rawLine);
        if (StringUtils.isEmpty(line)) {
            return HeadingLine.NONE;
        }
        boolean markdown = false;
        String content = line;
        int hashes = 0;
        while (hashes < StringUtils.length(content) && content.charAt(hashes) == '#') {
            hashes++;
        }
        if (hashes >= 1 && hashes <= 6) {
            if (hashes == StringUtils.length(content)) {
                return HeadingLine.EXTRA;
            }
            if (!Character.isWhitespace(content.charAt(hashes))) {
                return HeadingLine.EXTRA;
            }
            markdown = true;
            content = StringUtils.trim(StringUtils.substring(content, hashes));
        }
        if (Strings.CS.startsWith(content, "**") || Strings.CS.startsWith(content, "__")) {
            String marker = StringUtils.substring(content, 0, 2);
            String inner = StringUtils.substring(content, 2);
            if (Strings.CS.endsWith(inner, marker)) {
                String bare = StringUtils.trim(StringUtils.substring(inner, 0,
                        StringUtils.length(inner) - StringUtils.length(marker)));
                HeadingLine matched = matchTitle(bare, markdown, true);
                return matched.index() >= 0 ? matched : HeadingLine.EXTRA;
            }
            HeadingLine matched = matchTitle(inner, markdown, true);
            return matched.index() >= 0 ? matched : HeadingLine.NONE;
        }
        HeadingLine matched = matchTitle(content, markdown, false);
        if (matched.index() >= 0) {
            return matched;
        }
        return markdown ? HeadingLine.EXTRA : HeadingLine.NONE;
    }

    private static HeadingLine matchTitle(String text, boolean markdown, boolean boldTitle) {
        for (int index = 0; index < SECTION_TITLES.size(); index++) {
            String title = SECTION_TITLES.get(index);
            if (!Strings.CS.startsWith(text, title)) {
                continue;
            }
            int cut = StringUtils.length(title);
            if (cut + 2 <= StringUtils.length(text)) {
                String maybeMarker = StringUtils.substring(text, cut, cut + 2);
                if ("**".equals(maybeMarker) || "__".equals(maybeMarker)) {
                    cut += 2;
                }
            }
            String rest = StringUtils.substring(text, cut);
            if (StringUtils.isEmpty(rest)) {
                return new HeadingLine(index, false, "");
            }
            if (Strings.CS.startsWith(rest, "：") || Strings.CS.startsWith(rest, ":")) {
                return new HeadingLine(index, false, StringUtils.trim(StringUtils.substring(rest, 1)));
            }
            if ((markdown || boldTitle) && Character.isWhitespace(rest.charAt(0))) {
                return new HeadingLine(index, false, StringUtils.trim(rest));
            }
            return HeadingLine.NONE;
        }
        return HeadingLine.NONE;
    }

    private <T> T runTimed(long timeoutMs, Callable<T> task) {
        FutureTask<T> future = submitShared(task);
        try {
            return awaitShared(future, timeoutMs);
        } finally {
            this.inFlight.remove(future);
        }
    }

    private <T> FutureTask<T> submitShared(Callable<T> task) {
        if (this.closed.get()) {
            throw unavailable("summary model-call resource is closed");
        }
        TenantUser identity = RequestContextUtils.currentOrNull();
        FutureTask<T> future = new FutureTask<>(AiTrace.wrapCallable(() -> {
            try (RunIdentityScope.Scope ignored = RunIdentityScope.open(identity)) {
                return task.call();
            }
        }));
        try {
            this.executor.execute(future);
        } catch (RejectedExecutionException ex) {
            throw new CodedIllegalStateException(ErrorCodes.AI_SUMMARY_UNAVAILABLE,
                    "summary model-call executor rejected task (shared resource saturated or closed)", ex);
        }
        return registerInFlight(future);
    }

    private <T> FutureTask<T> registerInFlight(FutureTask<T> future) {
        this.inFlight.add(future);
        if (this.closed.get()) {
            future.cancel(true);
            this.inFlight.remove(future);
            throw unavailable("summary model-call resource is closed");
        }
        return future;
    }

    private <T> T awaitShared(FutureTask<T> future, long timeoutMs) {
        Duration timeout = Duration.ofMillis(timeoutMs);
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            future.cancel(true);
            log.warn("summary_call outcome=FAILED reasonCode=SUMMARY_TIMEOUT timeoutMs={}", timeoutMs);
            throw new CodedIllegalStateException(ErrorCodes.AI_SUMMARY_UNAVAILABLE,
                    "summary request timed out (summary-timeout=" + timeout + ")", ex);
        } catch (CancellationException ex) {
            log.warn("summary_call outcome=FAILED reasonCode=SUMMARY_CANCELLED");
            throw new CodedIllegalStateException(ErrorCodes.AI_SUMMARY_UNAVAILABLE, "summary request cancelled", ex);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof RuntimeException failure) {
                throw failure;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new CodedIllegalStateException(ErrorCodes.AI_SUMMARY_UNAVAILABLE, "summary request failed", ex);
        } catch (InterruptedException ex) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new CodedIllegalStateException(ErrorCodes.AI_SUMMARY_UNAVAILABLE, "summary request interrupted", ex);
        }
    }

    private static CodedIllegalStateException unavailable(String message) {
        return new CodedIllegalStateException(ErrorCodes.AI_SUMMARY_UNAVAILABLE, message);
    }

    /**
     * 由 Spring 在容器关闭时调用（{@code @Bean} 的推断销毁方法）。本客户端不拥有共享执行器：
     * 只停止接收新摘要并取消本客户端在飞的任务，不关闭或中断共享执行器上的主对话任务。
     */
    public void close() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        int cancelled = 0;
        for (Future<?> future : new ArrayList<>(this.inFlight)) {
            if (future.cancel(true)) {
                cancelled++;
            }
        }
        this.inFlight.clear();
        if (cancelled > 0) {
            log.warn("summary model-call tasks cancelled on close count={}", cancelled);
        }
    }

}
