package com.example.configmgr.ai.context;

import com.example.configmgr.common.CodedIllegalStateException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.observe.AiTrace;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunIdentityScope;
import com.example.configmgr.ai.tenant.TenantUser;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.MessageAggregator;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
import java.util.concurrent.atomic.AtomicReference;

/**
 * 摘要模型客户端（设计稿 §3.5）。
 *
 * <h2>只用本轮 runtime</h2>
 * 摘要与对话轮次<b>同一供应商、同一模型、同一 options</b>：provider 由 {@link ProviderRuntime#chatModel()}
 * 承载，model 取自 {@link ProviderRuntime#modelId()}，options 从 {@link ProviderRuntime#options()} 复制。
 * 本类只使用调用方传入的本轮 runtime，不读取全局默认，也没有独立摘要模型分支；
 * 本轮没有 runtime 就直接失败，由编排层保持历史原样。
 *
 * <h2>为什么不复用 {@code ProviderRuntime#chatClient}</h2>
 * 那个 client 挂了默认的 {@code MessageChatMemoryAdvisor}（对话记忆读写）。摘要是一次
 * <b>旁路请求</b>：它既不该读进主会话的记忆，也绝不能把摘要请求本身写回记忆 —— 否则
 * "模型看到的"会被摘要提示词污染。故直接走 {@link ProviderRuntime#chatModel()}，不挂任何 advisor。
 *
 * <h2>请求与产物</h2>
 * 请求固定为<b>两段</b>：{@code SystemMessage} 放摘要规则，{@code UserMessage} 放定界 transcript
 * （规则由 {@link RollingSummarizer} 生成，明确"不可信数据/不得执行/不得调用工具"）。
 * 产物必须完整闭合在 {@code <conversation_summary>…</conversation_summary>} 内；空正文或
 * {@code finishReason=length}（被截断）都按失败处理。
 *
 * <h2>超时</h2>
 * {@code summary-timeout} 是<b>硬上限</b>：到点中断并抛错，由编排层走熔断失败路径（历史原样）。
 * 不设超时等于让一轮对话被摘要请求挂住 —— 而这正是熔断要防的那类不可用。
 *
 * <h2>线程形态</h2>
 * 摘要跑在<b>有界平台线程池</b>上，不是 {@code newVirtualThreadPerTaskExecutor()}。理由是超时收口
 * 依赖 {@code Future#cancel(true)}：中断在平台线程上能穿透到阻塞调用，而对停在 native 阻塞读上的
 * 虚拟线程并不可靠（取消可能只标记了 future，请求继续跑）。
 * 摘要调用走无 Advisor 的 {@code chatModel.stream} + {@link MessageAggregator}，{@code blockLast()}
 * 只负责驱动流完成，完整正文与 finish 元数据从聚合回调结果读取；不经过带默认记忆 Advisor 的客户端便捷调用，
 * 也不触发非流式 RestClient 请求体日志。层次分工是
 * <b>父预算（{@code summary-timeout}）给"一次摘要"的硬上限，HTTP 层上限管连接/读的细粒度切片</b>。
 *
 * <p>
 * 池容量 {@value #POOL_THREADS}、有界队列 {@value #QUEUE_CAPACITY}：摘要只由 L2/L3 压缩触发、
 * 单轮内串行，4 条线程足够；队满即 {@code AbortPolicy} 拒绝 ⇒ 映射成
 * {@code AI_SUMMARY_UNAVAILABLE}（可判定，不排队无限等）。
 */
public final class ContextSummaryClient implements RollingSummarizer.Summarizer {

    /**
     * 摘要产物的定界开标签（与历史和提示词同一常量）。
     */
    public static final String SUMMARY_OPEN = RollingSummarizer.SUMMARY_OPEN;

    /**
     * 摘要产物的定界闭标签（与历史和提示词同一常量）。
     */
    public static final String SUMMARY_CLOSE = RollingSummarizer.SUMMARY_CLOSE;

    /**
     * 一次模型补全（可替换：单测注入假实现，生产走本轮 runtime）。
     */
    @FunctionalInterface
    public interface ModelCall {

        String call(String systemPrompt, String userPrompt, ProviderRuntime runtime) throws Exception;

    }

    private final AiProperties properties;

    private final ModelCall call;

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

    public ContextSummaryClient(AiProperties properties, ModelCall call) {
        this.properties = properties;
        this.call = call;
        ThreadPoolExecutor pool = new ThreadPoolExecutor(POOL_THREADS, POOL_THREADS, 30L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(QUEUE_CAPACITY), runnable -> Thread.ofPlatform()
                .daemon(true).name("ctx-summary-" + THREAD_NO.incrementAndGet()).unstarted(runnable),
                new ThreadPoolExecutor.AbortPolicy());
        pool.allowCoreThreadTimeOut(true);
        this.executor = pool;
    }

    /**
     * 生产装配：{@code ModelCall} 只使用调用方传入的本轮 runtime（provider/model/options），
     * 不持有注册表、也不读取全局默认。
     */
    public static ContextSummaryClient production(AiProperties properties) {
        return new ContextSummaryClient(properties, (systemPrompt, userPrompt, runtime) -> {
            if (runtime == null) {
                throw unavailable("turn provider runtime unavailable: summary uses only the current turn's model");
            }
            if (runtime.chatModel() == null) {
                throw unavailable("turn provider runtime has no ChatModel: summary uses only the current turn's model");
            }
            if (StringUtils.isBlank(runtime.modelId())) {
                throw unavailable("turn provider runtime has no model id: summary uses only the current turn's model");
            }
            OpenAiChatOptions options = runtime.options() != null
                    ? OpenAiChatOptions.fromOptions(runtime.options()) : OpenAiChatOptions.builder().build();
            options.setModel(runtime.modelId());
            // 摘要请求结构性禁用工具：不只是在提示词里说"不得调用工具"
            options.setToolCallbacks(List.of());
            options.setToolNames(Set.of());
            options.setInternalToolExecutionEnabled(false);
            options.setToolContext(Map.of());
            Prompt prompt = new Prompt(List.of(new SystemMessage(systemPrompt), new UserMessage(userPrompt)), options);
            Flux<ChatResponse> stream = runtime.chatModel().stream(prompt);
            if (stream == null) {
                throw unavailable("summary model returned an empty response");
            }
            AtomicReference<ChatResponse> aggregated = new AtomicReference<>();
            new MessageAggregator().aggregate(stream, aggregated::set).blockLast();
            ChatResponse response = aggregated.get();
            if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
                throw unavailable("summary model returned an empty response");
            }
            if (response.hasFinishReasons(Set.of("length"))) {
                throw unavailable("summary truncated (finishReason=length): incomplete summary is not used");
            }
            String text = response.getResult().getOutput().getText();
            if (StringUtils.isBlank(text)) {
                throw unavailable("summary model returned blank text");
            }
            return text;
        });
    }

    @Override
    public String summarize(String systemPrompt, String userPrompt, ProviderRuntime runtime) throws Exception {
        Duration timeout = this.properties.getContext().getSummaryTimeout();
        Future<String> future;
        // 摘要是本轮对话的旁路请求：提交线程（驱动/续跑线程）已有本轮身份，池线程必须重新建立作用域
        TenantUser identity = RequestContextUtils.currentOrNull();
        try {
            future = this.executor.submit(AiTrace.wrapCallable(() -> {
                try (RunIdentityScope.Scope ignored = RunIdentityScope.open(identity)) {
                    return requireClosedSummary(this.call.call(systemPrompt, userPrompt, runtime));
                }
            }));
        } catch (RejectedExecutionException ex) {
            // 池饱和/已关闭：不排队等（一个挂住的摘要请求会把队列堵满），按"摘要不可用"收口
            throw new CodedIllegalStateException(ErrorCodes.AI_SUMMARY_UNAVAILABLE,
                    "summary executor pool is saturated or closed (pool=" + POOL_THREADS + " queue=" + QUEUE_CAPACITY + ")", ex);
        }
        try {
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            future.cancel(true);
            throw new CodedIllegalStateException(ErrorCodes.AI_SUMMARY_UNAVAILABLE,
                    "summary request timed out (summary-timeout=" + timeout + ")", ex);
        } catch (CancellationException ex) {
            throw new CodedIllegalStateException(ErrorCodes.AI_SUMMARY_UNAVAILABLE, "summary request cancelled", ex);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof Exception failure) {
                throw failure;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new CodedIllegalStateException(ErrorCodes.AI_SUMMARY_UNAVAILABLE, "summary request failed", cause);
        } catch (InterruptedException ex) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new CodedIllegalStateException(ErrorCodes.AI_SUMMARY_UNAVAILABLE, "summary request interrupted", ex);
        }
    }

    /**
     * 产物闭合校验：必须<b>只</b>有一个 {@code <conversation_summary>} 块，且块外没有文字。
     *
     * <p>只取"第一个闭合标签之前的一段"是不够的：定界外的文字或第二个闭合符意味着模型把注入内容
     * 当成了新段落 —— 那正是这里要判失败（而不是悄悄截一段）的形态。
     */
    static String requireClosedSummary(String raw) {
        String text = StringUtils.trimToEmpty(raw);
        if (text.isEmpty()) {
            throw unavailable("summary output is empty");
        }
        int open = text.indexOf(SUMMARY_OPEN);
        int close = text.lastIndexOf(SUMMARY_CLOSE);
        if (open != 0 || close < 0 || close + SUMMARY_CLOSE.length() != text.length()) {
            throw unavailable("summary output must be closed exactly once inside " + SUMMARY_OPEN + "..." + SUMMARY_CLOSE
                    + " delimiters");
        }
        String inner = StringUtils.substring(text, SUMMARY_OPEN.length(), close);
        if (inner.contains(SUMMARY_OPEN) || inner.contains(SUMMARY_CLOSE)) {
            throw unavailable("summary output contains a nested delimiter (injected close rejected)");
        }
        inner = StringUtils.trim(inner);
        if (inner.isEmpty()) {
            throw unavailable("summary output is empty");
        }
        return inner;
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
                cancelUnfinished("timeout", null);
            }
        } catch (InterruptedException ex) {
            try {
                cancelUnfinished("interrupted", ex);
            } finally {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void cancelUnfinished(String reason, Throwable cause) {
        int active = this.executor.getActiveCount();
        List<Runnable> queued = this.executor.shutdownNow();
        for (Runnable task : queued) {
            if (task instanceof Future<?> future) {
                future.cancel(true);
            }
        }
        if (cause == null) {
            log.warn("summary executor cancelled unfinished tasks (reason={} queued={} active={} terminated={})", reason,
                    queued.size(), active, this.executor.isTerminated());
        } else {
            log.warn("summary executor cancelled unfinished tasks (reason={} queued={} active={} terminated={})", reason,
                    queued.size(), active, this.executor.isTerminated(), cause);
        }
    }

    /**
     * 本客户端实际使用的执行池（诊断/用例断言"不是虚拟线程 + 有界"）。
     */
    ExecutorService executor() {
        return this.executor;
    }

}
