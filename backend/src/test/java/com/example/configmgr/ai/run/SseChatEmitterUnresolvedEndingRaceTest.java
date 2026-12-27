package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.sse.SseWriteBudget;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * unresolvedEnding 的已投递标记必须绑定真实写出成功（SENT）：入队后断连/写失败/超时/池拒绝/
 * 提交异常不得留下“已投递”事实，后续 resume/新订阅仍应收到一次 unconfirmed 并 complete；
 * 真实 SENT 后才抑制后续重复，多订阅至少一个 SENT 后不得向后续订阅重复，无订阅不造事实。
 */
class SseChatEmitterUnresolvedEndingRaceTest {

    private static final String RUN_ID = "run-unresolved-race";

    private static final long TENANT = 1L;

    private static final long USER = 101L;

    private final List<ExecutorService> executors = new CopyOnWriteArrayList<>();

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void bindIdentity() {
        this.identity = RequestContextUtils.useContext(TENANT, USER);
    }

    @AfterEach
    void tearDown() {
        this.executors.forEach(ExecutorService::shutdownNow);
        if (this.identity != null) {
            this.identity.close();
        }
    }

    @Test
    void closeBeforeSendClearsPendingAndAllowsRetryToNewSubscriber() throws Exception {
        ManualExecutor delivery = new ManualExecutor();
        InMemoryFrameStore frames = new InMemoryFrameStore();
        SseChatEmitter out = emitter(new InMemoryRunStore(), frames, delivery, SseWriteBudget.direct());
        RecordingEmitter first = new RecordingEmitter(false);

        out.attach(first);
        assertThat(out.unresolvedEnding(ErrorCodes.AI_REDIS_UNAVAILABLE, "unconfirmed",
                Map.of("unconfirmed", true))).isEqualTo(1);
        assertThat(first.payloads()).as("结局帧尚在队列，未 SENT").isEmpty();

        first.fireTimeout();
        assertThat(out.subscriberCount()).isZero();
        assertThat(frames.readFrom(RUN_ID, 0L, 0)).isEmpty();

        RecordingEmitter second = new RecordingEmitter(false);
        out.attach(second);
        assertThat(out.unresolvedEnding(ErrorCodes.AI_REDIS_UNAVAILABLE, "unconfirmed",
                Map.of("unconfirmed", true)))
                .as("入队后尚未 SENT 就断连，不得留下已投递事实").isEqualTo(1);
        delivery.runAll();
        assertSingleUnconfirmedAndComplete(second);
        assertThat(out.subscriberCount()).isZero();

        RecordingEmitter third = new RecordingEmitter(false);
        out.attach(third);
        assertThat(out.unresolvedEnding(ErrorCodes.AI_REDIS_UNAVAILABLE, "unconfirmed",
                Map.of("unconfirmed", true)))
                .as("真实 SENT 后不得向后续订阅重复投递").isZero();
        assertThat(third.payloads()).isEmpty();
    }

    @Test
    void writeFailureBeforeSentAllowsRetry() throws Exception {
        InMemoryFrameStore frames = new InMemoryFrameStore();
        SseChatEmitter out = emitter(new InMemoryRunStore(), frames, Runnable::run, SseWriteBudget.direct());
        RecordingEmitter failing = new RecordingEmitter(true);
        out.attach(failing);

        out.unresolvedEnding(ErrorCodes.AI_REDIS_UNAVAILABLE, "unconfirmed", Map.of("unconfirmed", true));
        assertThat(out.subscriberCount()).isZero();
        assertThat(failing.payloads()).isEmpty();
        assertThat(failing.completes()).isEqualTo(1);
        assertThat(frames.readFrom(RUN_ID, 0L, 0)).isEmpty();

        RecordingEmitter healthy = new RecordingEmitter(false);
        out.attach(healthy);
        assertThat(out.unresolvedEnding(ErrorCodes.AI_REDIS_UNAVAILABLE, "unconfirmed",
                Map.of("unconfirmed", true)))
                .as("写失败未留下已投递事实，后续订阅可重试").isEqualTo(1);
        assertSingleUnconfirmedAndComplete(healthy);
    }

    @Test
    void deliveryPoolRejectionAllowsRetry() throws Exception {
        RejectOnceExecutor delivery = new RejectOnceExecutor();
        InMemoryFrameStore frames = new InMemoryFrameStore();
        SseChatEmitter out = emitter(new InMemoryRunStore(), frames, delivery, SseWriteBudget.direct());
        RecordingEmitter rejected = new RecordingEmitter(false);
        out.attach(rejected);

        out.unresolvedEnding(ErrorCodes.AI_REDIS_UNAVAILABLE, "unconfirmed", Map.of("unconfirmed", true));
        assertThat(out.subscriberCount()).isZero();
        assertThat(rejected.payloads()).isEmpty();
        assertThat(rejected.completes()).isEqualTo(1);
        assertThat(frames.readFrom(RUN_ID, 0L, 0)).isEmpty();

        RecordingEmitter healthy = new RecordingEmitter(false);
        out.attach(healthy);
        assertThat(out.unresolvedEnding(ErrorCodes.AI_REDIS_UNAVAILABLE, "unconfirmed",
                Map.of("unconfirmed", true)))
                .as("投递池拒绝未留下已投递事实，后续订阅可重试").isEqualTo(1);
        assertSingleUnconfirmedAndComplete(healthy);
    }

    @Test
    void writePoolSaturationAllowsRetry() throws Exception {
        ThreadPoolExecutor singleWriter = register(new ThreadPoolExecutor(0, 1, 60L, TimeUnit.SECONDS,
                new SynchronousQueue<>(), daemon("unresolved-saturated-writer"), new ThreadPoolExecutor.AbortPolicy()));
        ScheduledExecutorService scheduler = registerScheduler(Executors.newSingleThreadScheduledExecutor(
                daemon("unresolved-saturated-timeout")));
        Thread writerThread = warmUpWriter(singleWriter);
        CountDownLatch blockerStarted = new CountDownLatch(1);
        CountDownLatch releaseBlocker = new CountDownLatch(1);
        singleWriter.execute(() -> {
            blockerStarted.countDown();
            try {
                releaseBlocker.await(10L, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        assertThat(blockerStarted.await(5L, TimeUnit.SECONDS)).as("唯一写线程已被占住").isTrue();
        try {
            InMemoryFrameStore frames = new InMemoryFrameStore();
            SseChatEmitter out = emitter(new InMemoryRunStore(), frames, Runnable::run,
                    SseWriteBudget.on(singleWriter, scheduler, 30_000L));
            RecordingEmitter saturated = new RecordingEmitter(false);
            out.attach(saturated);

            out.unresolvedEnding(ErrorCodes.AI_REDIS_UNAVAILABLE, "unconfirmed", Map.of("unconfirmed", true));
            assertThat(out.subscriberCount()).as("写池饱和摘除订阅者").isZero();
            assertThat(saturated.payloads()).isEmpty();
            assertThat(saturated.completes()).isEqualTo(1);

            releaseBlocker.countDown();
            assertThat(awaitWriterWaitingForTask(singleWriter, writerThread, 5L))
                    .as("写线程释放阻塞任务后重新等待下一次任务").isTrue();

            RecordingEmitter healthy = new RecordingEmitter(false);
            out.attach(healthy);
            assertThat(out.unresolvedEnding(ErrorCodes.AI_REDIS_UNAVAILABLE, "unconfirmed",
                    Map.of("unconfirmed", true)))
                    .as("写池饱和未留下已投递事实，后续订阅可重试").isEqualTo(1);
            assertThat(healthy.awaitCount(1, 5L)).isTrue();
            assertThat(healthy.awaitCompletes(1, 5L)).isTrue();
            assertSingleUnconfirmedAndComplete(healthy);
        } finally {
            releaseBlocker.countDown();
        }
    }

    @Test
    void writeTimeoutAllowsRetry() throws Exception {
        ThreadPoolExecutor writer = register(new ThreadPoolExecutor(1, 1, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), daemon("unresolved-timeout-writer")));
        ScheduledExecutorService scheduler = registerScheduler(Executors.newSingleThreadScheduledExecutor(
                daemon("unresolved-write-timeout")));
        InMemoryFrameStore frames = new InMemoryFrameStore();
        SseChatEmitter out = emitter(new InMemoryRunStore(), frames, Runnable::run,
                SseWriteBudget.on(writer, scheduler, 300L));
        BlockingEmitter slow = new BlockingEmitter();
        out.attach(slow);

        out.unresolvedEnding(ErrorCodes.AI_REDIS_UNAVAILABLE, "unconfirmed", Map.of("unconfirmed", true));
        assertThat(slow.awaitStarted(5L)).as("首帧写出已进入写线程并阻塞").isTrue();
        assertThat(awaitSubscriberCount(out, 0, 5L)).as("写超时摘除订阅者").isTrue();
        assertThat(slow.payloads()).isEmpty();

        slow.release();
        assertThat(awaitWriterIdle(writer, 5L)).isTrue();
        assertThat(awaitCompletes(slow, 1, 5L)).isTrue();

        RecordingEmitter healthy = new RecordingEmitter(false);
        out.attach(healthy);
        assertThat(out.unresolvedEnding(ErrorCodes.AI_REDIS_UNAVAILABLE, "unconfirmed",
                Map.of("unconfirmed", true)))
                .as("写超时未留下已投递事实，后续订阅可重试").isEqualTo(1);
        assertThat(healthy.awaitCount(1, 5L)).isTrue();
        assertThat(healthy.awaitCompletes(1, 5L)).isTrue();
        assertSingleUnconfirmedAndComplete(healthy);
    }

    @Test
    void asyncWriteSubmitExceptionAllowsRetry() throws Exception {
        FailOnceSubmitExecutor writer = register(new FailOnceSubmitExecutor());
        ScheduledExecutorService scheduler = registerScheduler(Executors.newSingleThreadScheduledExecutor(
                daemon("unresolved-submit-timeout")));
        InMemoryFrameStore frames = new InMemoryFrameStore();
        SseChatEmitter out = emitter(new InMemoryRunStore(), frames, Runnable::run,
                SseWriteBudget.on(writer, scheduler, 5_000L));
        RecordingEmitter failing = new RecordingEmitter(false);
        out.attach(failing);

        out.unresolvedEnding(ErrorCodes.AI_REDIS_UNAVAILABLE, "unconfirmed", Map.of("unconfirmed", true));
        assertThat(out.subscriberCount()).isZero();
        assertThat(failing.payloads()).isEmpty();
        assertThat(failing.completes()).isEqualTo(1);

        RecordingEmitter healthy = new RecordingEmitter(false);
        out.attach(healthy);
        assertThat(out.unresolvedEnding(ErrorCodes.AI_REDIS_UNAVAILABLE, "unconfirmed",
                Map.of("unconfirmed", true)))
                .as("异步写提交异常未留下已投递事实，后续订阅可重试").isEqualTo(1);
        assertThat(healthy.awaitCount(1, 5L)).isTrue();
        assertThat(healthy.awaitCompletes(1, 5L)).isTrue();
        assertSingleUnconfirmedAndComplete(healthy);
    }

    @Test
    void sentMarksDeliveredAndSuppressesLaterSubscriber() {
        InMemoryFrameStore frames = new InMemoryFrameStore();
        SseChatEmitter out = emitter(new InMemoryRunStore(), frames, Runnable::run, SseWriteBudget.direct());
        RecordingEmitter first = new RecordingEmitter(false);
        out.attach(first);

        assertThat(out.unresolvedEnding(ErrorCodes.AI_REDIS_UNAVAILABLE, "unconfirmed",
                Map.of("unconfirmed", true))).isEqualTo(1);
        assertSingleUnconfirmedAndComplete(first);

        RecordingEmitter second = new RecordingEmitter(false);
        out.attach(second);
        assertThat(out.unresolvedEnding(ErrorCodes.AI_REDIS_UNAVAILABLE, "unconfirmed",
                Map.of("unconfirmed", true))).isZero();
        assertThat(second.payloads()).isEmpty();
        assertThat(frames.readFrom(RUN_ID, 0L, 0)).isEmpty();
    }

    @Test
    void multiSubscriberAtLeastOneSentSuppressesLaterDelivery() {
        InMemoryFrameStore frames = new InMemoryFrameStore();
        SseChatEmitter out = emitter(new InMemoryRunStore(), frames, Runnable::run, SseWriteBudget.direct());
        RecordingEmitter failing = new RecordingEmitter(true);
        RecordingEmitter healthy = new RecordingEmitter(false);
        out.attach(failing);
        out.attach(healthy);

        assertThat(out.unresolvedEnding(ErrorCodes.AI_REDIS_UNAVAILABLE, "unconfirmed",
                Map.of("unconfirmed", true))).isEqualTo(2);
        assertThat(failing.payloads()).isEmpty();
        assertSingleUnconfirmedAndComplete(healthy);
        assertThat(out.subscriberCount()).isZero();

        RecordingEmitter later = new RecordingEmitter(false);
        out.attach(later);
        assertThat(out.unresolvedEnding(ErrorCodes.AI_REDIS_UNAVAILABLE, "unconfirmed",
                Map.of("unconfirmed", true)))
                .as("至少一个初始目标真实 SENT 后不得向后续订阅重复").isZero();
        assertThat(later.payloads()).isEmpty();
    }

    @Test
    void allInitialTargetsFailAllowsRetry() {
        InMemoryFrameStore frames = new InMemoryFrameStore();
        SseChatEmitter out = emitter(new InMemoryRunStore(), frames, Runnable::run, SseWriteBudget.direct());
        RecordingEmitter failingA = new RecordingEmitter(true);
        RecordingEmitter failingB = new RecordingEmitter(true);
        out.attach(failingA);
        out.attach(failingB);

        assertThat(out.unresolvedEnding(ErrorCodes.AI_REDIS_UNAVAILABLE, "unconfirmed",
                Map.of("unconfirmed", true))).isEqualTo(2);
        assertThat(out.subscriberCount()).isZero();
        assertThat(failingA.payloads()).isEmpty();
        assertThat(failingB.payloads()).isEmpty();

        RecordingEmitter healthy = new RecordingEmitter(false);
        out.attach(healthy);
        assertThat(out.unresolvedEnding(ErrorCodes.AI_REDIS_UNAVAILABLE, "unconfirmed",
                Map.of("unconfirmed", true)))
                .as("全部初始目标均未成功，后续订阅可重试").isEqualTo(1);
        assertSingleUnconfirmedAndComplete(healthy);
    }

    @Test
    void pendingInitialDeliveryBlocksSecondCallUntilItResolves() {
        ManualExecutor delivery = new ManualExecutor();
        InMemoryFrameStore frames = new InMemoryFrameStore();
        SseChatEmitter out = emitter(new InMemoryRunStore(), frames, delivery, SseWriteBudget.direct());
        RecordingEmitter first = new RecordingEmitter(false);
        out.attach(first);

        assertThat(out.unresolvedEnding(ErrorCodes.AI_REDIS_UNAVAILABLE, "unconfirmed",
                Map.of("unconfirmed", true))).isEqualTo(1);
        RecordingEmitter second = new RecordingEmitter(false);
        out.attach(second);
        assertThat(out.unresolvedEnding(ErrorCodes.AI_REDIS_UNAVAILABLE, "unconfirmed",
                Map.of("unconfirmed", true)))
                .as("初始目标尚未完成投递时不得开启新一轮重试").isZero();
        assertThat(second.payloads()).isEmpty();

        delivery.runAll();
        assertSingleUnconfirmedAndComplete(first);

        RecordingEmitter third = new RecordingEmitter(false);
        out.attach(third);
        assertThat(out.unresolvedEnding(ErrorCodes.AI_REDIS_UNAVAILABLE, "unconfirmed",
                Map.of("unconfirmed", true)))
                .as("首轮真实 SENT 后不得向后续订阅重复").isZero();
        assertThat(third.payloads()).isEmpty();
    }

    @Test
    void noSubscriberStillCreatesNoFactAndLaterReceivesOnce() {
        InMemoryFrameStore frames = new InMemoryFrameStore();
        SseChatEmitter out = emitter(new InMemoryRunStore(), frames, Runnable::run, SseWriteBudget.direct());

        assertThat(out.unresolvedEnding(ErrorCodes.AI_REDIS_UNAVAILABLE, "unconfirmed",
                Map.of("unconfirmed", true))).isZero();
        assertThat(frames.readFrom(RUN_ID, 0L, 0)).isEmpty();

        RecordingEmitter first = new RecordingEmitter(false);
        out.attach(first);
        assertThat(out.unresolvedEnding(ErrorCodes.AI_REDIS_UNAVAILABLE, "unconfirmed",
                Map.of("unconfirmed", true))).isEqualTo(1);
        assertSingleUnconfirmedAndComplete(first);
        assertThat(frames.readFrom(RUN_ID, 0L, 0)).isEmpty();

        RecordingEmitter second = new RecordingEmitter(false);
        out.attach(second);
        assertThat(out.unresolvedEnding(ErrorCodes.AI_REDIS_UNAVAILABLE, "unconfirmed",
                Map.of("unconfirmed", true))).isZero();
        assertThat(second.payloads()).isEmpty();
    }

    @SuppressWarnings("unchecked")
    private static void assertSingleUnconfirmedAndComplete(RecordingEmitter emitter) {
        List<Map<String, Object>> frames = emitter.payloads().stream().map(payload -> {
            try {
                Map<String, Object> parsed = AiJsonUtils.OBJECT_MAPPER.readValue(payload, Map.class);
                return FrameWire.normalize(parsed);
            } catch (Exception ex) {
                throw new IllegalStateException("帧原文不是 JSON 对象：" + payload, ex);
            }
        }).toList();
        assertThat(frames).singleElement().satisfies(frame -> assertThat(frame)
                .containsEntry("type", "error")
                .containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE)
                .containsEntry("unconfirmed", true));
        assertThat(emitter.completes()).isEqualTo(1);
    }

    private SseChatEmitter emitter(InMemoryRunStore store, InMemoryFrameStore frames, Executor delivery,
                                   SseWriteBudget budget) {
        return new SseChatEmitter(RUN_ID, store, frames, delivery, 256,
                AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES, budget, null, null, null);
    }

    private <T extends ExecutorService> T register(T executor) {
        this.executors.add(executor);
        return executor;
    }

    private ScheduledExecutorService registerScheduler(ScheduledExecutorService scheduler) {
        this.executors.add(scheduler);
        return scheduler;
    }

    private static ThreadFactory daemon(String prefix) {
        AtomicInteger threadNo = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + "-" + threadNo.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    private static Thread warmUpWriter(ThreadPoolExecutor writer) throws InterruptedException {
        CountDownLatch warmed = new CountDownLatch(1);
        AtomicReference<Thread> worker = new AtomicReference<>();
        writer.execute(() -> {
            worker.set(Thread.currentThread());
            warmed.countDown();
        });
        assertThat(warmed.await(5L, TimeUnit.SECONDS)).as("写出线程预热完成").isTrue();
        Thread thread = worker.get();
        assertThat(thread).as("预热任务记录写出线程").isNotNull();
        assertThat(awaitWriterWaitingForTask(writer, thread, 5L))
                .as("写出线程预热后真正阻塞在任务队列等待").isTrue();
        return thread;
    }

    private static boolean awaitWriterWaitingForTask(ThreadPoolExecutor pool, Thread worker, long seconds) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline) {
            Thread.State state = worker.getState();
            if ((state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING)
                    && pool.getActiveCount() == 0 && waitsInQueue(worker)) {
                return true;
            }
            Thread.onSpinWait();
        }
        return false;
    }

    private static boolean waitsInQueue(Thread worker) {
        for (StackTraceElement frame : worker.getStackTrace()) {
            if ("java.util.concurrent.SynchronousQueue".equals(frame.getClassName())
                    && ("take".equals(frame.getMethodName()) || "poll".equals(frame.getMethodName()))) {
                return true;
            }
        }
        return false;
    }

    private static boolean awaitWriterIdle(ThreadPoolExecutor pool, long seconds) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (pool.getActiveCount() > 0 && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(5L);
        }
        return pool.getActiveCount() == 0;
    }

    private static boolean awaitSubscriberCount(SseChatEmitter out, int expected, long seconds)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (out.subscriberCount() != expected && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(5L);
        }
        return out.subscriberCount() == expected;
    }

    private static boolean awaitCompletes(BlockingEmitter emitter, int target, long seconds)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (emitter.completes() < target && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(5L);
        }
        return emitter.completes() >= target;
    }

    private static final class ManualExecutor implements Executor {

        private final List<Runnable> tasks = new CopyOnWriteArrayList<>();

        @Override
        public void execute(Runnable command) {
            this.tasks.add(command);
        }

        void runAll() {
            int index = 0;
            while (index < this.tasks.size()) {
                this.tasks.get(index++).run();
            }
        }
    }

    private static final class RejectOnceExecutor implements Executor {

        private final AtomicBoolean rejectNext = new AtomicBoolean(true);

        @Override
        public void execute(Runnable command) {
            if (this.rejectNext.compareAndSet(true, false)) {
                throw new RejectedExecutionException("模拟投递池拒绝");
            }
            command.run();
        }
    }

    private static final class FailOnceSubmitExecutor extends ThreadPoolExecutor {

        private final AtomicBoolean failNext = new AtomicBoolean(true);

        private FailOnceSubmitExecutor() {
            super(0, 1, 60L, TimeUnit.SECONDS, new SynchronousQueue<>(),
                    daemon("unresolved-submit-writer"), new AbortPolicy());
            warmUpSafely();
        }

        private void warmUpSafely() {
            CountDownLatch warmed = new CountDownLatch(1);
            execute(warmed::countDown);
            try {
                warmed.await(5L, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public Future<?> submit(Runnable task) {
            if (this.failNext.compareAndSet(true, false)) {
                throw new IllegalStateException("模拟异步写提交异常");
            }
            return super.submit(task);
        }
    }

    private static final class RecordingEmitter extends SseEmitter {

        private final boolean failSend;

        private final List<String> payloads = new CopyOnWriteArrayList<>();

        private final List<Runnable> completionCallbacks = new CopyOnWriteArrayList<>();

        private final List<Runnable> timeoutCallbacks = new CopyOnWriteArrayList<>();

        private final List<Consumer<Throwable>> errorCallbacks = new CopyOnWriteArrayList<>();

        private final AtomicInteger completes = new AtomicInteger();

        private RecordingEmitter(boolean failSend) {
            this.failSend = failSend;
        }

        @Override
        public void onCompletion(Runnable callback) {
            this.completionCallbacks.add(callback);
        }

        @Override
        public void onTimeout(Runnable callback) {
            this.timeoutCallbacks.add(callback);
        }

        @Override
        public void onError(Consumer<Throwable> callback) {
            this.errorCallbacks.add(callback);
        }

        @Override
        public synchronized void send(Object object) throws IOException {
            if (this.failSend) {
                throw new IOException("模拟客户端断开写入失败");
            }
            this.payloads.add(String.valueOf(object));
        }

        @Override
        public void complete() {
            this.completes.incrementAndGet();
        }

        void fireTimeout() {
            this.timeoutCallbacks.forEach(Runnable::run);
        }

        @SuppressWarnings("unused")
        void fireCompletion() {
            this.completionCallbacks.forEach(Runnable::run);
        }

        @SuppressWarnings("unused")
        void fireError(Throwable ex) {
            this.errorCallbacks.forEach(callback -> callback.accept(ex));
        }

        List<String> payloads() {
            return List.copyOf(this.payloads);
        }

        int completes() {
            return this.completes.get();
        }

        boolean awaitCount(int target, long seconds) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
            while (this.payloads.size() < target && System.nanoTime() < deadline) {
                TimeUnit.MILLISECONDS.sleep(5L);
            }
            return this.payloads.size() >= target;
        }

        boolean awaitCompletes(int target, long seconds) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
            while (this.completes.get() < target && System.nanoTime() < deadline) {
                TimeUnit.MILLISECONDS.sleep(5L);
            }
            return this.completes.get() >= target;
        }
    }

    private static final class BlockingEmitter extends SseEmitter {

        private final CountDownLatch started = new CountDownLatch(1);

        private final CountDownLatch release = new CountDownLatch(1);

        private final List<String> payloads = new CopyOnWriteArrayList<>();

        private final AtomicInteger completes = new AtomicInteger();

        @Override
        public synchronized void send(Object object) throws IOException {
            this.started.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L);
            boolean released = false;
            while (!released && System.nanoTime() < deadline) {
                try {
                    released = this.release.await(50L, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ex) {
                    // 真实阻塞写对中断不敏感，继续等待
                }
            }
            throw new IOException("模拟写超时后连接断开");
        }

        @Override
        public synchronized void complete() {
            this.completes.incrementAndGet();
        }

        boolean awaitStarted(long seconds) throws InterruptedException {
            return this.started.await(seconds, TimeUnit.SECONDS);
        }

        void release() {
            this.release.countDown();
        }

        List<String> payloads() {
            return List.copyOf(this.payloads);
        }

        int completes() {
            return this.completes.get();
        }
    }
}
