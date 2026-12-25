package com.example.configmgr.ai.run;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 真实 Redis 上的 FrameWake publish/subscribe/remove 非跳过验证（默认 127.0.0.1:6391，
 * 可用 -Dtest.redis.host/-Dtest.redis.port 覆盖；Redis 不可达时由既有 assumeTrue 标记）。
 */
class RedisFrameWakeRedisTest {

    private static final String HOST = System.getProperty("test.redis.host", "127.0.0.1");
    private static final int PORT = Integer.parseInt(System.getProperty("test.redis.port", "6391"));
    private static final TenantUser IDENTITY = new TenantUser(1L, 101L);

    private LettuceConnectionFactory connectionFactory;
    private StringRedisTemplate redis;
    private RedisFrameWakeBus bus;

    @BeforeEach
    void setUp() {
        this.connectionFactory = new LettuceConnectionFactory(HOST, PORT);
        this.connectionFactory.afterPropertiesSet();
        boolean reachable;
        try (RedisConnection connection = this.connectionFactory.getConnection()) {
            reachable = "PONG".equals(connection.ping());
        } catch (RuntimeException ex) {
            reachable = false;
        }
        assumeTrue(reachable, "Redis " + HOST + ":" + PORT + " is not available");
        this.redis = new StringRedisTemplate(this.connectionFactory);
        this.redis.afterPropertiesSet();
        this.bus = new RedisFrameWakeBus(this.redis);
    }

    @AfterEach
    void tearDown() {
        if (this.bus != null) {
            this.bus.stop();
        }
        if (this.connectionFactory != null) {
            this.connectionFactory.destroy();
        }
    }

    @Test
    void publishSubscribeAndRemoveRoundTripOnRealRedis() throws Exception {
        String runId = "frame-wake-redis-" + UUID.randomUUID();
        CountDownLatch delivered = new CountDownLatch(1);
        List<Long> wakes = new CopyOnWriteArrayList<>();
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(IDENTITY.tenantId(),
                IDENTITY.userId())) {
            FrameWakeBus.Subscription handle = this.bus.subscribeHandle(runId, 1L, seq -> {
                wakes.add(seq);
                delivered.countDown();
            });
            assertThat(handle).as("真实 Redis 订阅必须建立").isNotNull();

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (delivered.getCount() > 0 && System.nanoTime() < deadline) {
                this.bus.publish(runId, 7L, true);
                delivered.await(100, TimeUnit.MILLISECONDS);
            }
            assertThat(delivered.await(1, TimeUnit.SECONDS)).as("publish 必须送达订阅回调").isTrue();
            assertThat(wakes).contains(7L);

            handle.close();
            this.bus.publish(runId, 9L, true);
            Thread.sleep(500L);
            assertThat(wakes).as("remove 后不再收到新唤醒").doesNotContain(9L);
        }
    }

}
