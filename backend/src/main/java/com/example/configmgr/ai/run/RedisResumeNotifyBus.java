package com.example.configmgr.ai.run;

import com.example.configmgr.ai.recovery.RecoveryShutdownClock;
import com.example.configmgr.ai.tenant.TenantUser;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.DependsOn;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * {@link ResumeNotifyBus} 的 Redis Pub/Sub 实现。
 *
 * <p>监听容器的 taskExecutor/subscriptionExecutor 使用恢复域有界执行器（不与 aiResumeTrigger 共用）；
 * 消息、订阅、退订任务分别定义拒绝结果：不伪报成功、不因一次拒绝停止后续恢复、句柄保持可重试。
 */
@Slf4j
@Component
@DependsOn("recoveryWorkShutdownLifecycle")
public class RedisResumeNotifyBus implements ResumeNotifyBus {

    private static final long SUBSCRIBE_WAIT_MS = 2_000L;

    private final StringRedisTemplate redis;

    private final Executor dispatchExecutor;

    private final AtomicLong rejectedMessageTasks = new AtomicLong();

    private final AtomicLong rejectedSubscriptionTasks = new AtomicLong();

    private final AtomicLong rejectedSubscribeTasks = new AtomicLong();

    private final AtomicLong rejectedUnsubscribeTasks = new AtomicLong();

    private final ReentrantLock lifecycleLock = new ReentrantLock();

    private final RecoveryShutdownClock shutdownClock;

    private volatile RedisMessageListenerContainer container;

    private volatile boolean closed;

    private volatile boolean destroyPending;

    @Autowired
    public RedisResumeNotifyBus(StringRedisTemplate redis,
                                @Qualifier("recoveryNotifyExecutor") Executor dispatchExecutor,
                                RecoveryShutdownClock shutdownClock) {
        this.redis = redis;
        this.dispatchExecutor = dispatchExecutor;
        this.shutdownClock = shutdownClock;
    }

    @Override
    public void publish(TenantUser identity, String runId) {
        if (this.closed || identity == null || StringUtils.isBlank(runId)) {
            log.warn("resume notify publish skipped (closed or missing identity/runId)");
            return;
        }
        String channel = ResumeNotifyBus.channel(identity, runId);
        try {
            this.redis.convertAndSend(channel, runId);
        } catch (Exception ex) {
            log.warn("resume notify publish failed channel={} runId={} (notification is best-effort; recovery due remains authoritative)",
                    channel, runId, ex);
        }
    }

    @Override
    public Subscription subscribe(TenantUser identity, String runId, Consumer<String> onNotify) {
        if (this.closed || identity == null || StringUtils.isBlank(runId) || onNotify == null) {
            log.warn("resume notify subscribe skipped (closed or missing identity/runId/callback)");
            return null;
        }
        String channel = ResumeNotifyBus.channel(identity, runId);
        MessageListener listener = listenerFor(runId, onNotify);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SUBSCRIBE_WAIT_MS);
        RedisMessageListenerContainer target = container(deadline);
        if (target == null) {
            return null;
        }
        ListenerHandle handle = new ListenerHandle(listener, channel, runId);
        if (!isListenerAttached(target, handle, deadline)) {
            return null;
        }
        return handle;
    }

    private boolean isListenerAttached(RedisMessageListenerContainer target, ListenerHandle handle, long deadline) {
        CompletableFuture<Boolean> attached = new CompletableFuture<>();
        try {
            this.dispatchExecutor.execute(() -> runAttach(target, handle, attached, deadline));
        } catch (RejectedExecutionException ex) {
            this.rejectedSubscribeTasks.incrementAndGet();
            log.warn("resume notify subscribe task rejected by bounded executor channel={} runId={} (not established)",
                    handle.channel, handle.runId, ex);
            return false;
        }
        return isAttachAwaited(attached, handle, deadline);
    }

    private void runAttach(RedisMessageListenerContainer target, ListenerHandle handle,
                           CompletableFuture<Boolean> attached, long deadline) {
        if (handle.abandoned.get()) {
            attached.complete(false);
            return;
        }
        boolean locked = false;
        try {
            locked = this.lifecycleLock.tryLock(remainingNanos(deadline), TimeUnit.NANOSECONDS);
            if (!locked) {
                log.warn("resume notify subscribe lock wait timed out channel={} runId={} (not established)",
                        handle.channel, handle.runId);
                attached.complete(false);
                return;
            }
            if (handle.abandoned.get() || this.closed || this.container != target) {
                attached.complete(false);
                return;
            }
            target.addMessageListener(handle.listener, new ChannelTopic(handle.channel));
            if (handle.abandoned.get() || this.closed || this.container != target) {
                safeRemove(target, handle);
                attached.complete(false);
                return;
            }
            attached.complete(true);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("resume notify subscribe lock wait interrupted channel={} runId={}", handle.channel, handle.runId, ex);
            attached.complete(false);
        } catch (Exception ex) {
            log.warn("resume notify subscribe failed channel={} runId={}", handle.channel, handle.runId, ex);
            attached.complete(false);
        } finally {
            if (locked) {
                destroyPendingLockedIfNeeded();
                this.lifecycleLock.unlock();
            }
        }
    }

    private boolean isAttachAwaited(CompletableFuture<Boolean> attached, ListenerHandle handle, long deadline) {
        try {
            boolean ok = BooleanUtils.isTrue(attached.get(remainingNanos(deadline), TimeUnit.NANOSECONDS));
            if (!ok) {
                handle.abandoned.set(true);
            }
            return ok;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            handle.abandoned.set(true);
            log.warn("resume notify subscribe wait interrupted channel={} runId={}", handle.channel, handle.runId, ex);
            return false;
        } catch (Exception ex) {
            handle.abandoned.set(true);
            log.warn("resume notify subscribe task not confirmed channel={} runId={}", handle.channel, handle.runId, ex);
            return false;
        }
    }

    private MessageListener listenerFor(String runId, Consumer<String> onNotify) {
        return (Message message, byte[] pattern) -> {
            byte[] body = message == null ? null : message.getBody();
            String payload = body == null ? "" : new String(body, StandardCharsets.UTF_8);
            dispatchPayload(runId, onNotify, payload);
        };
    }

    private void dispatchPayload(String runId, Consumer<String> onNotify, String payload) {
        if (StringUtils.isNotEmpty(payload) && ObjectUtils.notEqual(payload, runId)) {
            log.warn("resume notify ignored unexpected payload runId={}", runId);
            return;
        }
        try {
            onNotify.accept(payload);
        } catch (Exception ex) {
            log.warn("resume notify callback failed runId={}", runId, ex);
        }
    }

    private void closeListener(ListenerHandle handle) {
        if (handle.closed.get()) {
            return;
        }
        RedisMessageListenerContainer current = this.container;
        if (current == null) {
            return;
        }
        try {
            this.dispatchExecutor.execute(() -> runDetach(current, handle));
        } catch (RejectedExecutionException ex) {
            this.rejectedUnsubscribeTasks.incrementAndGet();
            log.warn("resume notify unsubscribe task rejected by bounded executor channel={} runId={} (handle kept open for retry)",
                    handle.channel, handle.runId, ex);
        }
    }

    private void runDetach(RedisMessageListenerContainer current, ListenerHandle handle) {
        if (handle.closed.get()) {
            return;
        }
        boolean locked = false;
        try {
            locked = this.lifecycleLock.tryLock(SUBSCRIBE_WAIT_MS, TimeUnit.MILLISECONDS);
            if (!locked) {
                log.warn("resume notify unsubscribe lock wait timed out channel={} runId={} (handle kept open for retry)",
                        handle.channel, handle.runId);
                return;
            }
            if (handle.closed.get()) {
                return;
            }
            if (this.closed || this.container != current) {
                return;
            }
            current.removeMessageListener(handle.listener);
            handle.closed.set(true);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("resume notify unsubscribe lock wait interrupted channel={} runId={} (handle kept open for retry)",
                    handle.channel, handle.runId, ex);
        } catch (Exception ex) {
            log.warn("resume notify unsubscribe failed channel={} runId={} (handle kept open for retry)",
                    handle.channel, handle.runId, ex);
        } finally {
            if (locked) {
                destroyPendingLockedIfNeeded();
                this.lifecycleLock.unlock();
            }
        }
    }

    /**
     * 在 runAttach 已持有的可重入生命周期锁内清理 abandoned 订阅，不另投任务、不自等待。
     */
    private void safeRemove(RedisMessageListenerContainer target, ListenerHandle handle) {
        try {
            target.removeMessageListener(handle.listener);
            handle.closed.set(true);
        } catch (Exception ex) {
            log.warn("resume notify abandoned subscribe cleanup failed channel={} runId={}", handle.channel,
                    handle.runId, ex);
        }
    }

    private RedisMessageListenerContainer container(long deadline) {
        if (this.closed) {
            return null;
        }
        RedisMessageListenerContainer current = this.container;
        if (current != null) {
            return current;
        }
        boolean locked = false;
        try {
            locked = this.lifecycleLock.tryLock(remainingNanos(deadline), TimeUnit.NANOSECONDS);
            if (!locked) {
                log.warn("resume notify subscribe container lock wait timed out (not established)");
                return null;
            }
            if (this.closed) {
                return null;
            }
            if (this.container == null) {
                this.container = startContainer();
            }
            return this.container;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("resume notify subscribe container lock wait interrupted", ex);
            return null;
        } finally {
            if (locked) {
                destroyPendingLockedIfNeeded();
                this.lifecycleLock.unlock();
            }
        }
    }

    private static long remainingNanos(long deadline) {
        return Math.max(0L, deadline - System.nanoTime());
    }

    /**
     * 锁持有者在 finally 解锁前完成 stop 挂起的容器 destroy。
     */
    private void destroyPendingLockedIfNeeded() {
        if (!this.destroyPending) {
            return;
        }
        RedisMessageListenerContainer current = this.container;
        if (current == null) {
            this.destroyPending = false;
            return;
        }
        try {
            current.destroy();
            this.container = null;
            this.destroyPending = false;
        } catch (Throwable ex) {
            log.warn("resume notify listener container close failed", ex);
        }
    }

    private RedisMessageListenerContainer startContainer() {
        RedisConnectionFactory factory = this.redis.getConnectionFactory();
        if (factory == null) {
            log.warn("resume notify subscribe skipped: no Redis connection factory");
            return null;
        }
        RedisMessageListenerContainer listenerContainer = new RedisMessageListenerContainer();
        try {
            listenerContainer.setConnectionFactory(factory);
            listenerContainer.setTaskExecutor(containerExecutor(this.rejectedMessageTasks, "message"));
            listenerContainer.setSubscriptionExecutor(containerExecutor(this.rejectedSubscriptionTasks, "subscription"));
            listenerContainer.afterPropertiesSet();
            listenerContainer.start();
            return listenerContainer;
        } catch (Exception ex) {
            try {
                listenerContainer.destroy();
            } catch (Exception closeEx) {
                ex.addSuppressed(closeEx);
            }
            log.warn("resume notify listener container start failed", ex);
            return null;
        }
    }

    private Executor containerExecutor(AtomicLong rejections, String role) {
        return command -> {
            try {
                this.dispatchExecutor.execute(command);
            } catch (RejectedExecutionException ex) {
                rejections.incrementAndGet();
                log.warn("resume notify container {} task rejected by bounded executor (observable; subscription failures propagate for later retry)",
                        role, ex);
                if ("subscription".equals(role)) {
                    throw ex;
                }
            }
        };
    }

    public long rejectedMessageTasks() {
        return this.rejectedMessageTasks.get();
    }

    public long rejectedSubscriptionTasks() {
        return this.rejectedSubscriptionTasks.get();
    }

    public long rejectedSubscribeTasks() {
        return this.rejectedSubscribeTasks.get();
    }

    public long rejectedUnsubscribeTasks() {
        return this.rejectedUnsubscribeTasks.get();
    }

    /**
     * 停机：先阻止新发布/订阅，复用 RecoveryShutdownClock 的同一 deadline 争生命周期锁并收尾；
     * 预算内未获锁只 WARN 返回，禁止锁外 destroy，由当前持有者在 finally 内完成。
     */
    @PreDestroy
    public void stop() {
        this.closed = true;
        this.destroyPending = true;
        long deadline = this.shutdownClock.startDeadline();
        boolean locked = false;
        try {
            long remaining = remainingNanos(deadline);
            if (remaining > 0L && this.lifecycleLock.tryLock(remaining, TimeUnit.NANOSECONDS)) {
                locked = true;
                destroyPendingLockedIfNeeded();
            } else {
                log.warn("resume notify listener container close not completed; waiting for current lifecycle holder to finish cleanup");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("resume notify listener container close interrupted waiting for lifecycle lock", ex);
        } finally {
            if (locked) {
                this.lifecycleLock.unlock();
            }
        }
    }

    private final class ListenerHandle implements Subscription {

        private final MessageListener listener;

        private final String channel;

        private final String runId;

        private final AtomicBoolean closed = new AtomicBoolean();

        private final AtomicBoolean abandoned = new AtomicBoolean();

        private ListenerHandle(MessageListener listener, String channel, String runId) {
            this.listener = listener;
            this.channel = channel;
            this.runId = runId;
        }

        @Override
        public void close() {
            closeListener(this);
        }

        @Override
        public boolean isClosed() {
            return this.closed.get();
        }

    }

}
