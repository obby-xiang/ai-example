package com.example.configmgr.ai.run;

import com.example.configmgr.ai.recovery.RecoveryShutdownClock;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class RedisResumeNotifyRedisTest {

    private static final String HOST = System.getProperty("test.redis.host", "127.0.0.1");
    private static final int PORT = Integer.parseInt(System.getProperty("test.redis.port", "6391"));
    private static final TenantUser IDENTITY = new TenantUser(1L, 101L);
    private static final String OWNER = "instance-redis";

    private LettuceConnectionFactory connectionFactory;
    private StringRedisTemplate redis;
    private ExecutorService executor;
    private RedisResumeNotifyBus bus;

    @BeforeEach
    void setUp() {
        this.connectionFactory = new LettuceConnectionFactory(HOST, PORT);
        this.connectionFactory.afterPropertiesSet();
        boolean reachable;
        try (RedisConnection connection = this.connectionFactory.getConnection()) {
            String pong = connection.ping();
            reachable = "PONG".equals(pong);
        } catch (RuntimeException ex) {
            reachable = false;
        }
        assumeTrue(reachable, "Redis " + HOST + ":" + PORT + " is not available");
        this.redis = new StringRedisTemplate(this.connectionFactory);
        this.redis.afterPropertiesSet();
        this.executor = Executors.newFixedThreadPool(2);
        this.bus = new RedisResumeNotifyBus(this.redis, this.executor,
                new RecoveryShutdownClock(Duration.ofSeconds(5)));
    }

    @AfterEach
    void tearDown() {
        if (this.bus != null) {
            this.bus.stop();
        }
        if (this.executor != null) {
            this.executor.shutdownNow();
        }
        if (this.connectionFactory != null) {
            this.connectionFactory.destroy();
        }
    }

    @Test
    void publishReachesSubscribedListenerAndDispatchesTriggerWithWokeFalse() throws Exception {
        String runId = "notify-redis-" + UUID.randomUUID();
        CountDownLatch delivered = new CountDownLatch(1);
        List<String> calls = new CopyOnWriteArrayList<>();
        List<TenantUser> scopes = new CopyOnWriteArrayList<>();
        ResumeNotifyTruth truth = new ResumeNotifyTruth() {
            @Override
            public LeaseState verifyLease(TenantUser identity, String runIdArg, String owner, long epoch) {
                return LeaseState.HELD;
            }

            @Override
            public boolean isResumeReady(TenantUser identity, String runIdArg) {
                return true;
            }
        };
        ResumeNotifyTrigger trigger = (runIdArg, woke, fromNotify) -> {
            calls.add(runIdArg + ":" + woke + ":" + fromNotify);
            scopes.add(RequestContextUtils.currentOrNull());
            delivered.countDown();
        };
        ResumeNotifyListener listener = new ResumeNotifyListener(this.bus, truth, trigger);
        assertThat(listener.isRegistered(IDENTITY, runId, OWNER, 3L)).isTrue();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (delivered.getCount() > 0 && System.nanoTime() < deadline) {
            this.bus.publish(IDENTITY, runId);
            delivered.await(100, TimeUnit.MILLISECONDS);
        }

        assertThat(delivered.await(1, TimeUnit.SECONDS)).isTrue();
        assertThat(calls).isNotEmpty().allMatch(call -> call.equals(runId + ":false:true"));
        assertThat(scopes).containsOnly(IDENTITY);
        listener.shutdown();
    }

    @Test
    void explicitCloseRemovesListenerAndStopsFurtherDelivery() throws Exception {
        String runId = "notify-close-" + UUID.randomUUID();
        CountDownLatch delivered = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        ResumeNotifyBus.Subscription handle = this.bus.subscribe(IDENTITY, runId, payload -> {
            calls.incrementAndGet();
            delivered.countDown();
        });
        assertThat(handle).isNotNull();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (delivered.getCount() > 0 && System.nanoTime() < deadline) {
            this.bus.publish(IDENTITY, runId);
            delivered.await(100, TimeUnit.MILLISECONDS);
        }
        assertThat(delivered.await(1, TimeUnit.SECONDS)).isTrue();
        assertThat(calls.get()).isEqualTo(1);

        handle.close();
        long closeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!handle.isClosed() && System.nanoTime() < closeDeadline) {
            Thread.sleep(20L);
        }
        assertThat(handle.isClosed()).as("退订完成才关闭句柄").isTrue();
        this.bus.publish(IDENTITY, runId);
        Thread.sleep(300L);
        assertThat(calls.get()).as("remove 后不再投递").isEqualTo(1);
    }

}
