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
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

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
 * <h2>超时与线程形态</h2>
 * {@code summary-timeout} 是单次摘要的硬上限；摘要跑在有界平台线程池上（{@value #POOL_THREADS} 线程、
 * 有界队列 {@value #QUEUE_CAPACITY}、{@code AbortPolicy}），队满或关闭映射为
 * {@code AI_SUMMARY_UNAVAILABLE}。超时、取消或中断都取消未完成任务并恢复中断标记。
 */
public final class ContextSummaryClient {

    private final AiProperties properties;

    private static final Logger log = LoggerFactory.getLogger(ContextSummaryClient.class);

    /**
     * 有界平台线程池（不是虚拟线程：见类注。守护线程 + 空闲回收）。
     */
    private static final int POOL_THREADS = 4;

    /**
     * 待执行摘要的排队上限；队满即拒绝（宁可判"摘要不可用"，也不无限排队等一个挂住的请求）。
     */
    private static final int QUEUE_CAPACITY = 8;

    /**
     * 停机先停止接收新任务并等待在飞摘要收尾，超过此固定预算才取消。
     */
    private static final long SHUTDOWN_WAIT_SECONDS = 2L;

    private static final AtomicInteger THREAD_NO = new AtomicInteger();

    private final ThreadPoolExecutor executor;

    public ContextSummaryClient(AiProperties properties) {
        this.properties = properties;
        ThreadPoolExecutor pool = new ThreadPoolExecutor(POOL_THREADS, POOL_THREADS, 30L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(QUEUE_CAPACITY), runnable -> Thread.ofPlatform()
                .daemon(true).name("ctx-summary-" + THREAD_NO.incrementAndGet()).unstarted(runnable),
                new ThreadPoolExecutor.AbortPolicy());
        pool.allowCoreThreadTimeOut(true);
        this.executor = pool;
    }

    /**
     * 生产装配：摘要只使用调用方传入的本轮 runtime（provider/model/options），
     * 不持有注册表、也不读取全局默认。
     */
    public static ContextSummaryClient production(AiProperties properties) {
        return new ContextSummaryClient(properties);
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
        String model = StringUtils.isNotBlank(snapshot.model()) ? snapshot.model() : runtime.modelId();
        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model(model)
                .temperature(snapshot.temperature())
                .topP(snapshot.topP())
                .maxTokens(snapshot.maxTokens())
                .extraBody(snapshot.extraBody())
                .reasoningEffort(snapshot.reasoningEffort())
                .build();
        if (CollectionUtils.isNotEmpty(snapshot.callbacks())) {
            options.setToolCallbacks(snapshot.callbacks());
        }
        if (CollectionUtils.isNotEmpty(snapshot.toolNames())) {
            options.setToolNames(snapshot.toolNames());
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
        String[] sections = {"目标与约束", "已完成动作", "未完成", "关键事实与数字", "下一步建议"};
        int position = 0;
        for (String section : sections) {
            int index = Strings.CS.indexOf(text, section, position);
            if (index < 0 || Strings.CS.indexOf(text, section, index + StringUtils.length(section)) >= 0) {
                throw unavailable("summary output must contain exactly five ordered sections: " + section);
            }
            position = index + StringUtils.length(section);
        }
        return text;
    }

    private <T> T runTimed(long timeoutMs, Callable<T> task) {
        Duration timeout = Duration.ofMillis(timeoutMs);
        Future<T> future;
        TenantUser identity = RequestContextUtils.currentOrNull();
        try {
            future = this.executor.submit(AiTrace.wrapCallable(() -> {
                try (RunIdentityScope.Scope ignored = RunIdentityScope.open(identity)) {
                    return task.call();
                }
            }));
        } catch (RejectedExecutionException ex) {
            throw new CodedIllegalStateException(ErrorCodes.AI_SUMMARY_UNAVAILABLE,
                    "summary executor pool is saturated or closed (pool=" + POOL_THREADS + " queue=" + QUEUE_CAPACITY + ")", ex);
        }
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
     * 由 Spring 在容器关闭时调用（{@code @Bean} 的推断销毁方法）。先停止接收新任务并等待
     * {@value #SHUTDOWN_WAIT_SECONDS} 秒；超时或关闭线程被中断时取消未竟摘要，不把取消伪装成成功。
     *
     * <p>这里不使用 Guava 的 {@code MoreExecutors.shutdownAndAwaitTermination}：该工具在等待预算过半时就
     * {@code shutdownNow}，而本项目要求等满 {@value #SHUTDOWN_WAIT_SECONDS} 秒再取消，等待语义不同。
     */
    public synchronized void close() {
        if (this.executor.isShutdown()) {
            return;
        }
        this.executor.shutdown();
        try {
            if (!this.executor.awaitTermination(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS)) {
                cancelUnfinished("timeout");
            }
        } catch (InterruptedException ex) {
            try {
                cancelUnfinished("interrupted");
            } finally {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void cancelUnfinished(String reason) {
        int active = this.executor.getActiveCount();
        List<Runnable> queued = this.executor.shutdownNow();
        for (Runnable task : queued) {
            if (task instanceof Future<?> future) {
                future.cancel(true);
            }
        }
        log.warn("summary executor cancelled unfinished tasks (reason={} queued={} active={} terminated={})", reason,
                CollectionUtils.size(queued), active, this.executor.isTerminated());
    }

    /**
     * 本客户端实际使用的执行池（诊断/用例断言"不是虚拟线程 + 有界"）。
     */
    ExecutorService executor() {
        return this.executor;
    }

}
