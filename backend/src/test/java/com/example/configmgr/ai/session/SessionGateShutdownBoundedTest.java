package com.example.configmgr.ai.session;

import ch.qos.logback.classic.Level;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.TestLogCapture;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SessionGateShutdownBoundedTest {

    @Test
    void shutdownIsBoundedInterruptsInflightWatchdogAndWarnsWhenUnterminated() throws Exception {
        SessionGate gate = new SessionGate(mock(StringRedisTemplate.class), new AiProperties());
        ScheduledExecutorService watchdog = watchdog(gate);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        watchdog.execute(() -> {
            started.countDown();
            boolean released = false;
            while (!released) {
                try {
                    released = release.await(10L, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ex) {
                    interrupted.set(true);
                }
            }
        });
        try {
            assertThat(started.await(5L, TimeUnit.SECONDS)).isTrue();
            try (TestLogCapture logs = TestLogCapture.attachTo(SessionGate.class)) {
                long begin = System.nanoTime();

                gate.shutdown();

                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
                assertThat(elapsedMs).as("看门狗调度器 2 秒总预算（Guava 半预算强停）")
                        .isBetween(1_500L, 4_500L);
                assertThat(interrupted).as("超时后强制中断在飞任务").isTrue();
                assertThat(watchdog.isShutdown()).isTrue();
                assertThat(logs.messages(Level.WARN)).anySatisfy(message -> assertThat(message)
                        .contains("ai-session-lock-watchdog").contains("watchdog").contains("2000"));
            }
        } finally {
            release.countDown();
            watchdog.shutdownNow();
        }
    }

    @Test
    void errorFromFirstHolderDoesNotBlockOtherHolderAndRethrows() throws Exception {
        SessionGate gate = new SessionGate(mock(StringRedisTemplate.class), new AiProperties());
        AssertionError failure = new AssertionError("holder error failure");
        Object failing = holder("s-failing", "run-failing");
        ScheduledFuture<?> failingFuture = mock(ScheduledFuture.class);
        doThrow(failure).when(failingFuture).cancel(false);
        setField(failing, "watchdog", failingFuture);
        Object healthy = holder("s-healthy", "run-healthy");
        ScheduledFuture<?> healthyFuture = mock(ScheduledFuture.class);
        when(healthyFuture.cancel(false)).thenReturn(true);
        setField(healthy, "watchdog", healthyFuture);
        installOrderedHolders(gate, failing, healthy);

        assertThatThrownBy(gate::shutdown).isSameAs(failure);

        verify(healthyFuture).cancel(false);
        assertThat(watchdog(gate).isTerminated()).as("Error 仍须关闭看门狗").isTrue();
    }

    @Test
    void laterErrorIsSuppressedOnFirstRuntimeFailureAndAllHoldersRun() throws Exception {
        SessionGate gate = new SessionGate(mock(StringRedisTemplate.class), new AiProperties());
        IllegalStateException first = new IllegalStateException("first holder runtime failure");
        AssertionError second = new AssertionError("second holder error failure");
        Object failingRuntime = holder("s-runtime", "run-runtime");
        ScheduledFuture<?> runtimeFuture = mock(ScheduledFuture.class);
        doThrow(first).when(runtimeFuture).cancel(false);
        setField(failingRuntime, "watchdog", runtimeFuture);
        Object failingError = holder("s-error", "run-error");
        ScheduledFuture<?> errorFuture = mock(ScheduledFuture.class);
        doThrow(second).when(errorFuture).cancel(false);
        setField(failingError, "watchdog", errorFuture);
        installOrderedHolders(gate, failingRuntime, failingError);

        assertThatThrownBy(gate::shutdown)
                .isSameAs(first)
                .satisfies(thrown -> {
                    assertThat(thrown.getSuppressed()).containsExactly(second);
                });

        assertThat(watchdog(gate).isTerminated()).as("全部 holder 尝试后仍须关闭看门狗").isTrue();
    }

    private static void installOrderedHolders(SessionGate gate, Object... holders) throws Exception {
        Map<String, Object> ordered = new LinkedHashMap<>();
        for (Object holder : holders) {
            String sessionId = (String) getField(holder, "sessionId");
            ordered.put(holderKey(sessionId), holder);
        }
        ReflectionTestUtils.setField(gate, "inProcess", ordered);
    }

    private static Object holder(String sessionId, String runId) throws Exception {
        Class<?> holderType = Class.forName("com.example.configmgr.ai.session.SessionGate$Holder");
        Constructor<?> constructor = holderType.getDeclaredConstructor(String.class, String.class,
                TenantUser.class, String.class, String.class);
        constructor.setAccessible(true);
        TenantUser identity = new TenantUser(1L, 101L);
        return constructor.newInstance(sessionId, holderKey(sessionId), identity, runId, runId);
    }

    private static String holderKey(String sessionId) {
        return TenantKeyScope.scoped(SessionGate.LOCK_PREFIX, 1L, 101L, sessionId);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static Object getField(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static ScheduledExecutorService watchdog(SessionGate gate) throws Exception {
        Field field = SessionGate.class.getDeclaredField("watchdog");
        field.setAccessible(true);
        return (ScheduledExecutorService) field.get(gate);
    }
}
