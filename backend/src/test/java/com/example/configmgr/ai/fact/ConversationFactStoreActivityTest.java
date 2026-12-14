package com.example.configmgr.ai.fact;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.session.RedisSessionClock;
import com.example.configmgr.ai.session.SessionActivityService;
import com.example.configmgr.ai.session.SessionDueIndex;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 活动续期直接测试：Redis TIME 快照、结构化 TouchResult、逐键脚本失败与失败后可立即重试。
 */
class ConversationFactStoreActivityTest {

    private static final String CID = "conv-activity";

    private static final Instant REDIS_NOW = Instant.parse("2026-12-14T00:00:00Z");

    private static final long EXPIRES_MS = REDIS_NOW.plusSeconds(7200).toEpochMilli();

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    @SuppressWarnings("unchecked")
    private final HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);

    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> valueOps = mock(ValueOperations.class);

    @SuppressWarnings("unchecked")
    private final ZSetOperations<String, String> zsetOps = mock(ZSetOperations.class);

    private ConversationFactStore store;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        when(this.redis.opsForHash()).thenReturn(this.hashOps);
        when(this.redis.opsForValue()).thenReturn(this.valueOps);
        when(this.redis.opsForZSet()).thenReturn(this.zsetOps);
        Map<Object, Object> meta = Map.of(
                "tenantId", "1",
                "userId", "101",
                "schemaVersion", "1",
                "expiresAt", String.valueOf(EXPIRES_MS),
                "epoch", "1");
        when(this.hashOps.entries(ConversationFactStore.metaKey(CID))).thenReturn(meta);
        when(this.valueOps.get(ConversationFactStore.guardKey(CID))).thenReturn(null);
        when(this.valueOps.setIfAbsent(eq(ConversationFactStore.throttleKey(CID)), anyString(), any()))
                .thenReturn(true);
        when(this.zsetOps.range(ConversationFactStore.turnsKey(CID), 0L, 63L)).thenReturn(Set.of());
        doReturn(List.of(0L, EXPIRES_MS, 0L)).when(this.redis)
                .execute(any(RedisScript.class), anyList(), any(Object[].class));
        this.store = new ConversationFactStore(this.redis, new AiProperties(),
                Clock.fixed(Instant.parse("2030-01-01T00:00:00Z"), ZoneOffset.UTC));
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void activityUsesRedisNowInsteadOfInstanceClock() {
        assertThat(this.store.ownerAccess(CID, REDIS_NOW))
                .isEqualTo(ConversationFactStore.OwnerAccess.OWNED);
        assertThat(this.store.ownerAccess(CID))
                .as("实例时钟已过期，但活动链必须使用 Redis TIME 快照")
                .isEqualTo(ConversationFactStore.OwnerAccess.EXPIRED);
    }

    @Test
    void touchReturnsAuthoritativeMetaExpiresAt() {
        ConversationFactStore.TouchResult result = this.store.touchActivity(CID, REDIS_NOW, REDIS_NOW);

        assertThat(result.outcome()).isEqualTo(ConversationFactStore.TouchOutcome.THROTTLED);
        assertThat(result.expiresAt()).isEqualTo(Instant.ofEpochMilli(EXPIRES_MS));
        verify(this.valueOps).setIfAbsent(eq(ConversationFactStore.throttleKey(CID)), anyString(), any());
    }

    @Test
    void renewedTouchReportsAdvancedAndActualDeadline() {
        long actual = REDIS_NOW.plusSeconds(108000).toEpochMilli();
        doReturn(List.of(0L, actual, 1L)).when(this.redis)
                .execute(any(RedisScript.class), anyList(), any(Object[].class));

        ConversationFactStore.TouchResult result = this.store.touchActivity(CID, REDIS_NOW, REDIS_NOW);

        assertThat(result.outcome()).isEqualTo(ConversationFactStore.TouchOutcome.RENEWED);
        assertThat(result.advanced()).isTrue();
        assertThat(result.expiresAt()).isEqualTo(Instant.ofEpochMilli(actual));
    }

    @Test
    void nullScriptResultFailsClosed() {
        doReturn(null).when(this.redis).execute(any(RedisScript.class), anyList(), any(Object[].class));
        assertThatThrownBy(() -> this.store.touchActivity(CID, REDIS_NOW, REDIS_NOW))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void missingOrNakedOrPartialTtlCodesFailClosed() {
        for (long code : new long[] { -1L, -2L, -4L, -5L, -6L }) {
            doReturn(List.of(code, EXPIRES_MS, 0L)).when(this.redis)
                    .execute(any(RedisScript.class), anyList(), any(Object[].class));
            assertThatThrownBy(() -> this.store.touchActivity(CID, REDIS_NOW, REDIS_NOW))
                    .as("script code %s", code)
                    .isInstanceOf(AiStateUnavailableException.class);
        }
    }

    @Test
    void touchFailureReleasesThrottleAndImmediateRetryThroughService() {
        AtomicReference<String> lock = new AtomicReference<>();
        statefulThrottle(lock);
        AtomicInteger touchCalls = new AtomicInteger();
        stubActivityAndRelease(lock, invocation -> {
            RedisScript<?> script = invocation.getArgument(0);
            if (script.getScriptAsString().contains("FACT_ACTIVITY_TOUCH")
                    && touchCalls.incrementAndGet() == 1) {
                throw new IllegalStateException("script boom");
            }
            return List.of(0L, EXPIRES_MS, 1L);
        });
        SessionDueIndex due = mock(SessionDueIndex.class);
        when(due.rescheduleForward(eq(CID), any(Instant.class))).thenReturn(true);
        SessionActivityService service = service(due);

        assertThatThrownBy(() -> service.recordUserActivity(CID, REDIS_NOW))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(lock.get()).as("失败后 throttle 必须已按 token 删除").isNull();

        assertThat(service.recordUserActivity(CID, REDIS_NOW))
                .isEqualTo(SessionActivityService.ActivityOutcome.RENEWED);
        assertThat(lock.get()).as("成功路径保留 60s 节流").isNotNull();
        verify(due).rescheduleForward(CID, Instant.ofEpochMilli(EXPIRES_MS));
    }

    @Test
    void dueFailureReleasesThrottleAndImmediateRetryThroughService() {
        AtomicReference<String> lock = new AtomicReference<>();
        statefulThrottle(lock);
        stubActivityAndRelease(lock, invocation -> List.of(0L, EXPIRES_MS, 1L));
        SessionDueIndex due = mock(SessionDueIndex.class);
        AtomicInteger dueCalls = new AtomicInteger();
        doAnswer(invocation -> {
            if (dueCalls.incrementAndGet() == 1) {
                throw new AiStateUnavailableException("due failed");
            }
            return true;
        }).when(due).rescheduleForward(eq(CID), any(Instant.class));
        SessionActivityService service = service(due);

        assertThatThrownBy(() -> service.recordUserActivity(CID, REDIS_NOW))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(lock.get()).as("due 失败后 throttle 必须已释放").isNull();

        assertThat(service.recordUserActivity(CID, REDIS_NOW))
                .isEqualTo(SessionActivityService.ActivityOutcome.RENEWED);
        assertThat(lock.get()).isNotNull();
        verify(due, times(2)).rescheduleForward(CID, Instant.ofEpochMilli(EXPIRES_MS));
    }

    @Test
    void unreleasedThrottleIsNotSilentlyIgnoredAndBlocksRetry() {
        AtomicReference<String> lock = new AtomicReference<>();
        statefulThrottle(lock);
        AtomicInteger touchCalls = new AtomicInteger();
        doAnswer(invocation -> {
            RedisScript<?> script = invocation.getArgument(0);
            if (script.getScriptAsString().contains("FACT_THROTTLE_RELEASE")) {
                return 0L;
            }
            touchCalls.incrementAndGet();
            throw new IllegalStateException("script boom");
        }).when(this.redis).execute(any(RedisScript.class), anyList(), any(Object[].class));
        SessionDueIndex due = mock(SessionDueIndex.class);
        SessionActivityService service = service(due);

        assertThatThrownBy(() -> service.recordUserActivity(CID, REDIS_NOW))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(lock.get()).isNotNull();
        assertThat(service.recordUserActivity(CID, REDIS_NOW))
                .isEqualTo(SessionActivityService.ActivityOutcome.THROTTLED);
        assertThat(touchCalls.get()).as("锁未释放时不得再次执行脚本").isEqualTo(1);
        verify(due, never()).rescheduleForward(anyString(), any(Instant.class));
    }

    private void statefulThrottle(AtomicReference<String> lock) {
        when(this.valueOps.setIfAbsent(eq(ConversationFactStore.throttleKey(CID)), anyString(),
                any(Duration.class)))
                .thenAnswer(invocation -> lock.compareAndSet(null, invocation.getArgument(1)));
    }

    private void stubActivityAndRelease(AtomicReference<String> lock,
            org.mockito.stubbing.Answer<Object> activityAnswer) {
        doAnswer(invocation -> {
            RedisScript<?> script = invocation.getArgument(0);
            if (script.getScriptAsString().contains("FACT_THROTTLE_RELEASE")) {
                Object raw = invocation.getArgument(2);
                String token = raw instanceof Object[] args ? String.valueOf(args[0]) : String.valueOf(raw);
                return lock.compareAndSet(token, null) ? 1L : 0L;
            }
            return activityAnswer.answer(invocation);
        }).when(this.redis).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    private SessionActivityService service(SessionDueIndex due) {
        RedisSessionClock clock = mock(RedisSessionClock.class);
        when(clock.now()).thenReturn(REDIS_NOW);
        return new SessionActivityService(this.store, due, clock);
    }

    @Test
    void throttledWithoutScriptExecutionKeepsExistingExpiry() {
        when(this.valueOps.setIfAbsent(eq(ConversationFactStore.throttleKey(CID)), anyString(), any()))
                .thenReturn(false);

        ConversationFactStore.TouchResult result = this.store.touchActivity(CID, REDIS_NOW, REDIS_NOW);

        assertThat(result.outcome()).isEqualTo(ConversationFactStore.TouchOutcome.THROTTLED);
        assertThat(result.expiresAt()).isEqualTo(Instant.ofEpochMilli(EXPIRES_MS));
    }

    @Test
    void renewedFirstBatchIsNotDowngradedByLaterBatchesWith65Turns() {
        assertRenewedAcrossBatches(65);
    }

    @Test
    void renewedFirstBatchIsNotDowngradedByLaterBatchesWith129Turns() {
        assertRenewedAcrossBatches(129);
    }

    private void assertRenewedAcrossBatches(int turns) {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < turns; i++) {
            ids.add("turn-" + i);
        }
        when(this.zsetOps.range(eq(ConversationFactStore.turnsKey(CID)), anyLong(), anyLong()))
                .thenAnswer(invocation -> {
                    int from = Math.toIntExact(invocation.getArgument(1));
                    int to = Math.min(Math.toIntExact(invocation.getArgument(2)), ids.size() - 1);
                    if (from > to) {
                        return Set.of();
                    }
                    return new LinkedHashSet<>(ids.subList(from, to + 1));
                });
        long actual = REDIS_NOW.plusSeconds(108000).toEpochMilli();
        doReturn(List.of(0L, actual, 1L))
                .doReturn(List.of(0L, actual, 0L))
                .doReturn(List.of(0L, actual, 0L))
                .doReturn(List.of(0L, actual, 0L))
                .when(this.redis).execute(any(RedisScript.class), anyList(), any(Object[].class));

        ConversationFactStore.TouchResult result = this.store.touchActivity(CID, REDIS_NOW, REDIS_NOW);

        assertThat(result.outcome()).isEqualTo(ConversationFactStore.TouchOutcome.RENEWED);
        assertThat(result.advanced()).isTrue();
        assertThat(result.expiresAt()).isEqualTo(Instant.ofEpochMilli(actual));
    }

    @Test
    void activityScriptNeverShrinksExistingLongerTtl() throws Exception {
        java.lang.reflect.Field field = ConversationFactStore.class.getDeclaredField("ACTIVITY_TOUCH_SCRIPT");
        field.setAccessible(true);
        RedisScript<?> script = (RedisScript<?>) field.get(null);
        String text = script.getScriptAsString();

        int pttl = text.indexOf("local pttl");
        int guard = text.indexOf("if target > pttl then");
        int expire = text.indexOf("PEXPIRE", guard);
        assertThat(pttl).isGreaterThanOrEqualTo(0);
        assertThat(guard).isGreaterThan(pttl);
        assertThat(expire).isGreaterThan(guard);
    }

    @Test
    void invalidAdvancedValuesFailClosed() {
        for (long advanced : new long[] { 2L, -1L }) {
            doReturn(List.of(0L, EXPIRES_MS, advanced)).when(this.redis)
                    .execute(any(RedisScript.class), anyList(), any(Object[].class));
            assertThatThrownBy(() -> this.store.touchActivity(CID, REDIS_NOW, REDIS_NOW))
                    .as("advanced=%s", advanced)
                    .isInstanceOf(AiStateUnavailableException.class);
        }
    }

    @Test
    void releaseActivityThrottleNullFailsClosedAndWarns() {
        doReturn(null).when(this.redis).execute(any(RedisScript.class), anyList(), any(Object[].class));
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory
                .getLogger(ConversationFactStore.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            assertThatThrownBy(() -> this.store.releaseActivityThrottle(CID, "token"))
                    .isInstanceOf(AiStateUnavailableException.class);
            assertThat(appender.list).anySatisfy(event -> {
                assertThat(event.getLevel()).isEqualTo(ch.qos.logback.classic.Level.WARN);
                assertThat(event.getFormattedMessage()).contains("release returned null");
            });
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    void successfulActivityKeepsSixtySecondThrottleAndRejectsSecondAttempt() {
        AtomicReference<String> lock = new AtomicReference<>();
        when(this.valueOps.setIfAbsent(eq(ConversationFactStore.throttleKey(CID)), anyString(),
                any(Duration.class)))
                .thenAnswer(invocation -> lock.compareAndSet(null, invocation.getArgument(1)));
        doReturn(List.of(0L, EXPIRES_MS, 1L)).when(this.redis)
                .execute(any(RedisScript.class), anyList(), any(Object[].class));

        ConversationFactStore.TouchResult first = this.store.touchActivity(CID, REDIS_NOW, REDIS_NOW);
        ConversationFactStore.TouchResult second = this.store.touchActivity(CID, REDIS_NOW, REDIS_NOW);

        assertThat(first.outcome()).isEqualTo(ConversationFactStore.TouchOutcome.RENEWED);
        assertThat(second.outcome()).isEqualTo(ConversationFactStore.TouchOutcome.THROTTLED);
        ArgumentCaptor<Duration> ttl = ArgumentCaptor.forClass(Duration.class);
        verify(this.valueOps, times(2))
                .setIfAbsent(eq(ConversationFactStore.throttleKey(CID)), anyString(), ttl.capture());
        assertThat(ttl.getAllValues()).containsOnly(Duration.ofSeconds(60));
        verify(this.redis, times(1))
                .execute(any(RedisScript.class), anyList(), any(Object[].class));
    }
}
