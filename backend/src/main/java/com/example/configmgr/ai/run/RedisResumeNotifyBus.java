package com.example.configmgr.ai.run;

import com.example.configmgr.ai.tenant.TenantUser;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * {@link ResumeNotifyBus} 的 Redis Pub/Sub 实现。
 *
 * <p>复用现有 {@link StringRedisTemplate} 的连接工厂和有界派发执行器，按需启动独立监听容器；
 * 不新增无界线程池，不做拓扑判断，也不复用 {@code ai:wake} 频道。
 */
@Slf4j
@Component
public class RedisResumeNotifyBus implements ResumeNotifyBus {

    public static String channel(TenantUser identity, String runId) {
        return ResumeNotifyBus.channel(identity, runId);
    }

    private final StringRedisTemplate redis;

    private final Executor dispatchExecutor;

    private volatile RedisMessageListenerContainer container;

    private volatile boolean closed;

    @Autowired
    public RedisResumeNotifyBus(StringRedisTemplate redis, @Qualifier("aiResumeTrigger") Executor dispatchExecutor) {
        this.redis = redis;
        this.dispatchExecutor = dispatchExecutor;
    }

    @Override
    public void publish(TenantUser identity, String runId) {
        if (this.closed || identity == null || StringUtils.isBlank(runId)) {
            log.warn("resume notify publish skipped (closed or missing identity/runId)");
            return;
        }
        String channel = channel(identity, runId);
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
        String channel = channel(identity, runId);
        MessageListener listener = listenerFor(runId, onNotify);
        RedisMessageListenerContainer target = container();
        if (target == null) {
            return null;
        }
        try {
            target.addMessageListener(listener, new ChannelTopic(channel));
        } catch (Exception ex) {
            log.warn("resume notify subscribe failed channel={} runId={}", channel, runId, ex);
            return null;
        }
        AtomicBoolean released = new AtomicBoolean();
        return () -> closeListener(released, listener, channel, runId);
    }

    private MessageListener listenerFor(String runId, Consumer<String> onNotify) {
        return (Message message, byte[] pattern) -> {
            byte[] body = message == null ? null : message.getBody();
            String payload = body == null ? "" : new String(body, StandardCharsets.UTF_8);
            dispatchPayload(runId, onNotify, payload);
        };
    }

    private void dispatchPayload(String runId, Consumer<String> onNotify, String payload) {
        if (StringUtils.isNotEmpty(payload) && !payload.equals(runId)) {
            log.warn("resume notify ignored unexpected payload runId={}", runId);
            return;
        }
        try {
            onNotify.accept(payload);
        } catch (Exception ex) {
            log.warn("resume notify callback failed runId={}", runId, ex);
        }
    }

    private void closeListener(AtomicBoolean released, MessageListener listener, String channel, String runId) {
        if (!released.compareAndSet(false, true)) {
            return;
        }
        RedisMessageListenerContainer current = this.container;
        if (current == null) {
            return;
        }
        try {
            current.removeMessageListener(listener);
        } catch (Exception ex) {
            log.warn("resume notify unsubscribe failed channel={} runId={}", channel, runId, ex);
        }
    }

    private RedisMessageListenerContainer container() {
        if (this.closed) {
            return null;
        }
        RedisMessageListenerContainer current = this.container;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (this.closed) {
                return null;
            }
            if (this.container == null) {
                this.container = startContainer();
            }
            return this.container;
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
            listenerContainer.setTaskExecutor(this.dispatchExecutor);
            listenerContainer.setSubscriptionExecutor(this.dispatchExecutor);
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

    /**
     * 停机：先阻止新发布/订阅，再销毁按需启动的监听容器。
     */
    @PreDestroy
    public void stop() {
        RedisMessageListenerContainer current;
        synchronized (this) {
            this.closed = true;
            current = this.container;
            this.container = null;
        }
        if (current == null) {
            return;
        }
        try {
            current.destroy();
        } catch (Exception ex) {
            log.warn("resume notify listener container close failed", ex);
        }
    }

}
