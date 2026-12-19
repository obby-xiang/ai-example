package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * C2：Flux 上游回调必须使用驱动线程捕获的完整 RequestContext 快照（身份+语言），
 * 并在正常、异常、取消三种出口后恢复上游线程原有完整上下文，后续任务无残留。
 */
class ResilientChatServiceFluxContextSnapshotTest {

    private static final String RUN_ID = "run-c2-flux-context";

    private static final String SESSION_ID = "s-c2-flux-context";

    private static final TenantUser SUBMIT_IDENTITY = new TenantUser(9001L, 7L);

    private static final TenantUser UPSTREAM_IDENTITY = new TenantUser(2L, 202L);

    private final InMemoryRunStore store = new InMemoryRunStore();

    private final MessageJsonCodec codec = new MessageJsonCodec();

    private final AiProperties properties = new AiProperties();

    private final ChatModel chatModel = mock(ChatModel.class);

    private final AiProviderRegistry providerRegistry = mock(AiProviderRegistry.class);

    private final ProviderRuntime runtime = new ProviderRuntime(1L, "test-provider", "test-model",
            "http://localhost", "/chat/completions", "test|runtime", null, null, this.chatModel,
            mock(ChatClient.class));

    private final ChatMemory chatMemory = mock(ChatMemory.class);

    private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

    private final ContextBuilder contextBuilder = mock(ContextBuilder.class);

    private final AiSessionService sessionService = mock(AiSessionService.class);

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

    private ScheduledExecutorService watchdogExecutor;

    private ResilientChatService service;

    @BeforeEach
    void setUp() {
        when(this.providerRegistry.current()).thenReturn(this.runtime);
        when(this.providerRegistry.tryCurrent()).thenReturn(Optional.of(this.runtime));
        AiConfigService.ChatTarget target = new AiConfigService.ChatTarget(
                new AiConfigService.ResolvedProvider(1L, "test-provider", "http://localhost",
                        "/chat/completions", "test-model", "k", "fp", false),
                "test-model");
        when(this.providerRegistry.target(any(), anyString())).thenReturn(Optional.of(target));
        when(this.providerRegistry.forFrozenRequest(any(), anyString(), any(), any(), anyBoolean(), any()))
                .thenReturn(this.runtime);
        when(this.cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.cancellations.onCancel(anyString(), any(Runnable.class))).thenReturn(() -> {
        });
        when(this.toolRegistry.forContext(any(AiContext.class))).thenReturn(List.of());
        this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "c2-watchdog");
            thread.setDaemon(true);
            return thread;
        });
        this.service = new ResilientChatService(this.providerRegistry, this.chatMemory, this.codec, this.store,
                mock(RunRegistry.class), this.toolRegistry, this.contextBuilder, this.sessionService, this.properties,
                this.cancellations, this.beacon, this.watchdogExecutor);
        ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);
        when(transcript.isAppended(any(), anyLong(), anyLong(), anyList(), anyLong())).thenReturn(true);
        ReflectionTestUtils.setField(this.service, "transcript", transcript);
        try (RequestContextUtils.SafeCloseable ignored =
                     RequestContextUtils.useContext(SUBMIT_IDENTITY, RequestContext.EN)) {
            RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
            snapshot.setTenantId(SUBMIT_IDENTITY.tenantId());
            snapshot.setUserId(SUBMIT_IDENTITY.userId());
            snapshot.setLanguage(RequestContext.EN);
            snapshot.setModelId("test-model");
            snapshot.setCreatedAtMs(1_000L);
            snapshot.setContext(AiContext.empty().toMap());
            this.store.save(snapshot);
        }
    }

    @AfterEach
    void tearDown() {
        this.watchdogExecutor.shutdownNow();
    }

    @Test
    void normalCompletionUsesSubmissionContextInFluxCallbackAndRestoresUpstreamThread() throws Exception {
        AtomicReference<RequestContext> completedContext = new AtomicReference<>();
        ObservableEmitter emitter = new ObservableEmitter();
        try (PreloadedExecutor upstream = new PreloadedExecutor(UPSTREAM_IDENTITY, RequestContext.ZH)) {
            Scheduler scheduler = Schedulers.fromExecutor(upstream);
            when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("你好"), terminal())
                    .doOnComplete(() -> completedContext.set(RequestContextUtils.snapshot()))
                    .subscribeOn(scheduler));

            driveAndAssertRestored(emitter, upstream);

            assertThat(emitter.callbackContext.get())
                    .isEqualTo(new RequestContext(SUBMIT_IDENTITY, RequestContext.EN));
            assertThat(emitter.callbackThread.get()).isNotEqualTo(Thread.currentThread().getName());
            assertThat(completedContext.get())
                    .isEqualTo(new RequestContext(UPSTREAM_IDENTITY, RequestContext.ZH));
            assertThat(upstream.probe())
                    .as("正常完成后上游线程后续任务保持预置旧上下文")
                    .isEqualTo(new RequestContext(UPSTREAM_IDENTITY, RequestContext.ZH));
        }
    }

    @Test
    void upstreamFailureUsesSubmissionContextInFluxCallbackAndRestoresUpstreamThread() throws Exception {
        AtomicReference<RequestContext> errorContext = new AtomicReference<>();
        ObservableEmitter emitter = new ObservableEmitter();
        try (PreloadedExecutor upstream = new PreloadedExecutor(UPSTREAM_IDENTITY, RequestContext.ZH)) {
            Scheduler scheduler = Schedulers.fromExecutor(upstream);
            when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.concat(
                            Flux.just(chunk("部分")), Flux.error(new IllegalStateException("upstream boom")))
                    .doOnError(error -> errorContext.set(RequestContextUtils.snapshot()))
                    .subscribeOn(scheduler));

            driveAndAssertRestored(emitter, upstream);

            assertThat(emitter.callbackContext.get())
                    .isEqualTo(new RequestContext(SUBMIT_IDENTITY, RequestContext.EN));
            assertThat(errorContext.get())
                    .isEqualTo(new RequestContext(UPSTREAM_IDENTITY, RequestContext.ZH));
            assertThat(upstream.probe())
                    .as("异常出口后上游线程后续任务保持预置旧上下文")
                    .isEqualTo(new RequestContext(UPSTREAM_IDENTITY, RequestContext.ZH));
        }
    }

    @Test
    void cancellationUsesSubmissionContextInFluxCallbackAndRestoresUpstreamThread() throws Exception {
        AtomicReference<RequestContext> cancelContext = new AtomicReference<>();
        ObservableEmitter emitter = new ObservableEmitter();
        try (PreloadedExecutor upstream = new PreloadedExecutor(UPSTREAM_IDENTITY, RequestContext.ZH)) {
            Scheduler scheduler = Schedulers.fromExecutor(upstream);
            when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.concat(
                            Flux.just(chunk("部分")),
                            Flux.error(new StreamViolationException(StreamViolationException.CANCELLED,
                                    "turn cancelled")))
                    .doOnError(error -> cancelContext.set(RequestContextUtils.snapshot()))
                    .subscribeOn(scheduler));

            driveAndAssertRestored(emitter, upstream);

            assertThat(emitter.callbackContext.get())
                    .isEqualTo(new RequestContext(SUBMIT_IDENTITY, RequestContext.EN));
            assertThat(cancelContext.get())
                    .isEqualTo(new RequestContext(UPSTREAM_IDENTITY, RequestContext.ZH));
            assertThat(upstream.probe())
                    .as("取消出口后上游线程后续任务保持预置旧上下文")
                    .isEqualTo(new RequestContext(UPSTREAM_IDENTITY, RequestContext.ZH));
        }
    }

    private void driveAndAssertRestored(ObservableEmitter emitter, PreloadedExecutor upstream) throws Exception {
        try (RequestContextUtils.SafeCloseable driver =
                     RequestContextUtils.useContext(SUBMIT_IDENTITY, RequestContext.EN)) {
            this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(),
                    List.of(new UserMessage("继续")), emitter.consumer);
            assertThat(RequestContextUtils.snapshot()).as("驱动结束恢复提交线程完整上下文")
                    .isEqualTo(new RequestContext(SUBMIT_IDENTITY, RequestContext.EN));
        }
        assertThat(upstream.probe()).as("驱动结束上游线程上下文未被污染")
                .isEqualTo(new RequestContext(UPSTREAM_IDENTITY, RequestContext.ZH));
    }

    private static ChatResponse chunk(String text) {
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content(text).build())));
    }

    private static ChatResponse terminal() {
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("").build(),
                ChatGenerationMetadata.builder().finishReason("stop").build())));
    }

    private static final class ObservableEmitter {

        private final SseChatEmitter consumer = mock(SseChatEmitter.class);

        private final AtomicReference<RequestContext> callbackContext = new AtomicReference<>();

        private final AtomicReference<String> callbackThread = new AtomicReference<>();

        private ObservableEmitter() throws Exception {
            when(this.consumer.runId()).thenReturn(RUN_ID);
            when(this.consumer.transcriptFullText()).thenReturn("");
            doAnswer(invocation -> {
                callbackContext.set(RequestContextUtils.snapshot());
                callbackThread.set(Thread.currentThread().getName());
                return null;
            }).when(this.consumer).delta(anyString());
        }
    }

    private static final class PreloadedExecutor implements Executor, AutoCloseable {

        private static final Object STOP = new Object();

        private final BlockingQueue<Object> tasks = new LinkedBlockingQueue<>();

        private final Thread thread;

        private final AtomicReference<Throwable> failure = new AtomicReference<>();

        private final CompletableFuture<Void> ready = new CompletableFuture<>();

        private PreloadedExecutor(TenantUser identity, String language) throws Exception {
            this.thread = new Thread(() -> {
                try (RequestContextUtils.SafeCloseable ignored =
                             RequestContextUtils.useContext(identity, language)) {
                    this.ready.complete(null);
                    while (true) {
                        Object task = this.tasks.take();
                        if (task == STOP) {
                            return;
                        }
                        ((Runnable) task).run();
                    }
                } catch (Throwable ex) {
                    this.failure.set(ex);
                    this.ready.completeExceptionally(ex);
                }
            }, "c2-upstream-preloaded");
            this.thread.setDaemon(true);
            this.thread.start();
            this.ready.get(5, TimeUnit.SECONDS);
        }

        @Override
        public void execute(Runnable command) {
            this.tasks.add(command);
        }

        private RequestContext probe() throws Exception {
            CompletableFuture<RequestContext> result = new CompletableFuture<>();
            execute(() -> result.complete(RequestContextUtils.snapshot()));
            return result.get(5, TimeUnit.SECONDS);
        }

        @Override
        public void close() throws Exception {
            this.tasks.add(STOP);
            this.thread.join(5_000L);
            assertThat(this.thread.isAlive()).as("上游预置线程应已退出").isFalse();
            if (this.failure.get() != null) {
                throw new AssertionError("upstream executor failed", this.failure.get());
            }
        }
    }
}
