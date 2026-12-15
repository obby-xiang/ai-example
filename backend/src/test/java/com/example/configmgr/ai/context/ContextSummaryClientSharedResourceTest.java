package com.example.configmgr.ai.context;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.exec.AiExecutorConfig;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.CodedIllegalStateException;
import com.example.configmgr.common.ErrorCodes;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ContextSummaryClientSharedResourceTest {

    private static final String FIVE = "目标与约束：A\n已完成动作：B\n未完成与 pending：C\n关键事实与数字：D\n下一步建议：E";

    private static ContextSummaryClient newClient(AiProperties properties, Executor executor) throws Exception {
        Constructor<ContextSummaryClient> constructor =
                ContextSummaryClient.class.getConstructor(AiProperties.class, Executor.class);
        return constructor.newInstance(properties, executor);
    }

    private static ChatResponse response(String text) {
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content(text).build())),
                ChatResponseMetadata.builder().model("model-a").build());
    }

    private static SummaryRequest request() {
        return new SummaryRequest("STABLE-RULES", ToolSchemaSnapshot.empty(), "TASK", null, List.of("DELTA"),
                "五段指令");
    }

    private static ThreadPoolExecutor boundedSharedPool(int threads, int queue) {
        java.util.concurrent.BlockingQueue<Runnable> workQueue = queue == 0
                ? new java.util.concurrent.SynchronousQueue<>() : new LinkedBlockingQueue<>(queue);
        return new ThreadPoolExecutor(threads, threads, 30L, TimeUnit.SECONDS,
                workQueue, new ThreadPoolExecutor.AbortPolicy());
    }

    @Test
    void contextConfigAndClientUseInjectedSharedExecutorWithoutPrivatePool() throws Exception {
        Method bean = ContextConfig.class.getMethod("contextSummaryClient", AiProperties.class, Executor.class);
        assertThat(bean).isNotNull();
        for (Field field : ContextSummaryClient.class.getDeclaredFields()) {
            assertThat(ExecutorService.class.isAssignableFrom(field.getType()))
                    .as("summary client must not own a private executor field: %s", field)
                    .isFalse();
        }
        assertThat(ContextSummaryClient.class.getDeclaredConstructors())
                .as("summary client must accept the shared executor via constructor")
                .anyMatch(c -> c.getParameterCount() == 2 && c.getParameterTypes()[1] == Executor.class);
    }

    @Test
    void summaryRunsOnInjectedSharedExecutorAndSaturationFailsTruthfully() throws Exception {
        ThreadPoolExecutor shared = boundedSharedPool(1, 0);
        CountDownLatch occupied = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ContextSummaryClient client = null;
        try {
            client = newClient(new AiProperties(), shared);
            shared.execute(() -> {
                occupied.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            });
            assertThat(occupied.await(5, TimeUnit.SECONDS)).isTrue();
            ContextSummaryClient blockedClient = client;
            assertThatThrownBy(() -> blockedClient.summarize(request(), TestProviderRuntime.runtime("model-a",
                    mock(ChatModel.class))))
                    .isInstanceOf(CodedIllegalStateException.class)
                    .satisfies(ex -> assertThat(((CodedIllegalStateException) ex).getCode())
                            .isEqualTo(ErrorCodes.AI_SUMMARY_UNAVAILABLE))
                    .hasMessageContaining("saturated or closed")
                    .hasMessageNotContaining("pool=4");
        } finally {
            release.countDown();
            if (client != null) {
                client.close();
            }
            shared.shutdownNow();
        }
        assertThat(shared.isShutdown()).isTrue();
    }

    @Test
    void summaryUsesSharedRunExecutorIdentityPropagationAndCloseDoesNotShutSharedPool() throws Exception {
        AiProperties properties = new AiProperties();
        ThreadPoolTaskExecutor shared = new AiExecutorConfig().aiRunExecutor(properties);
        AtomicReference<String> threadName = new AtomicReference<>();
        AtomicReference<TenantUser> identity = new AtomicReference<>();
        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenAnswer(invocation -> {
            threadName.set(Thread.currentThread().getName());
            identity.set(RequestContextUtils.currentOrNull());
            return response(FIVE);
        });
        ContextSummaryClient client = newClient(properties, shared);
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            SummaryResult result = client.summarize(request(), TestProviderRuntime.runtime("model-a", model));
            assertThat(result.content()).isEqualTo(FIVE);
            assertThat(threadName.get()).as("摘要必须跑在与主对话共享的 aiRunExecutor 上")
                    .startsWith("ai-suspend-");
            assertThat(identity.get()).isEqualTo(new TenantUser(1L, 101L));
            client.close();
            assertThat(shared.getThreadPoolExecutor().isShutdown())
                    .as("关闭摘要客户端不得关闭共享执行器").isFalse();
            AtomicBoolean executed = new AtomicBoolean(false);
            shared.execute(() -> executed.set(true));
            long deadline = System.currentTimeMillis() + 2_000L;
            while (!executed.get() && System.currentTimeMillis() < deadline) {
                Thread.onSpinWait();
            }
            assertThat(executed).as("共享执行器在摘要客户端关闭后仍可继续承载主对话任务").isTrue();
            assertThatThrownBy(() -> client.summarize(request(), TestProviderRuntime.runtime("model-a", model)))
                    .isInstanceOf(CodedIllegalStateException.class)
                    .satisfies(ex -> assertThat(((CodedIllegalStateException) ex).getCode())
                            .isEqualTo(ErrorCodes.AI_SUMMARY_UNAVAILABLE));
        } finally {
            client.close();
            shared.shutdown();
        }
    }

    @Test
    void shutdownSharedExecutorRejectsNewSummariesTruthfully() throws Exception {
        ThreadPoolExecutor shared = boundedSharedPool(1, 0);
        shared.shutdown();
        ContextSummaryClient client = newClient(new AiProperties(), shared);
        try {
            assertThatThrownBy(() -> client.summarize(request(),
                    TestProviderRuntime.runtime("model-a", mock(ChatModel.class))))
                    .isInstanceOf(CodedIllegalStateException.class)
                    .satisfies(ex -> assertThat(((CodedIllegalStateException) ex).getCode())
                            .isEqualTo(ErrorCodes.AI_SUMMARY_UNAVAILABLE))
                    .hasMessageContaining("saturated or closed");
        } finally {
            client.close();
            shared.shutdownNow();
        }
    }

    @Test
    void closeCancelsInFlightSummaryAndReportsCancellation() throws Exception {
        AiProperties properties = new AiProperties();
        properties.getContext().setSummaryTimeout(java.time.Duration.ofSeconds(5));
        ThreadPoolExecutor shared = boundedSharedPool(2, 2);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean(false);
        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenAnswer(invocation -> {
            started.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                interrupted.set(true);
                throw ex;
            }
            return response(FIVE);
        });
        ContextSummaryClient client = newClient(properties, shared);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread caller = new Thread(() -> {
            try {
                client.summarize(request(), TestProviderRuntime.runtime("model-a", model));
            } catch (Throwable ex) {
                failure.set(ex);
            }
        }, "summary-call-cancel");
        try {
            caller.start();
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            client.close();
            caller.join(5_000L);
            assertThat(caller.isAlive()).isFalse();
            assertThat(failure.get()).isInstanceOf(CodedIllegalStateException.class)
                    .satisfies(ex -> assertThat(((CodedIllegalStateException) ex).getCode())
                            .isEqualTo(ErrorCodes.AI_SUMMARY_UNAVAILABLE))
                    .hasMessageContaining("cancelled");
            long deadline = System.currentTimeMillis() + 2_000L;
            while (!interrupted.get() && System.currentTimeMillis() < deadline) {
                Thread.onSpinWait();
            }
            assertThat(interrupted).isTrue();
            assertThat(shared.isShutdown()).isFalse();
        } finally {
            release.countDown();
            shared.shutdownNow();
        }
    }

    @Test
    void timeoutCancelsSharedTaskAndRestoresInterruptWithoutShuttingSharedPool() throws Exception {
        ThreadPoolExecutor shared = boundedSharedPool(2, 2);
        AiProperties properties = new AiProperties();
        properties.getContext().setSummaryTimeout(java.time.Duration.ofMillis(80));
        AtomicBoolean interrupted = new AtomicBoolean(false);
        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenAnswer(invocation -> {
            try {
                Thread.sleep(2_000L);
            } catch (InterruptedException ex) {
                interrupted.set(true);
                throw ex;
            }
            return response(FIVE);
        });
        ContextSummaryClient client = newClient(properties, shared);
        try {
            assertThatThrownBy(() -> client.summarize(request(), TestProviderRuntime.runtime("model-a", model)))
                    .isInstanceOf(CodedIllegalStateException.class)
                    .satisfies(ex -> assertThat(((CodedIllegalStateException) ex).getCode())
                            .isEqualTo(ErrorCodes.AI_SUMMARY_UNAVAILABLE))
                    .hasMessageContaining("timed out");
            long deadline = System.currentTimeMillis() + 2_000L;
            while (!interrupted.get() && System.currentTimeMillis() < deadline) {
                Thread.onSpinWait();
            }
            assertThat(interrupted).isTrue();
            assertThat(shared.isShutdown()).isFalse();
        } finally {
            client.close();
            shared.shutdownNow();
        }
    }
}
