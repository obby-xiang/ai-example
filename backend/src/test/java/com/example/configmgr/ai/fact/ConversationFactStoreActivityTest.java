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
import org.mockito.invocation.InvocationOnMock;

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
        when(this.zsetOps.zCard(ConversationFactStore.turnsKey(CID))).thenReturn(0L);
        doAnswer(invocation -> okResult(invocation, EXPIRES_MS, 0L)).when(this.redis)
                .execute(any(RedisScript.class), anyList(), any(Object[].class));
        this.store = new ConversationFactStore(this.redis, new AiProperties(),
                Clock.fixed(Instant.parse("2030-01-01T00:00:00Z"), ZoneOffset.UTC));
    }

    private static List<Long> okResult(InvocationOnMock invocation, long expiresAt, long advanced) {
        List<?> keys = invocation.getArgument(1);
        return okResult(0L, expiresAt, advanced, keys.size());
    }

    private static List<Long> okResult(long code, long expiresAt, long advanced, int keyCount) {
        List<Long> result = new ArrayList<>(3 + keyCount);
        result.add(code);
        result.add(expiresAt);
        result.add(advanced);
        for (int i = 0; i < keyCount; i++) {
            result.add(0L);
        }
        return result;
    }

    private static Object[] scriptArgs(org.mockito.invocation.InvocationOnMock invocation) {
        Object[] all = invocation.getArguments();
        Object[] tail = java.util.Arrays.copyOfRange(all, 2, all.length);
        if (tail.length == 1 && tail[0] instanceof Object[] nested) {
            return nested;
        }
        return tail;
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
        doAnswer(invocation -> okResult(invocation, actual, 1L)).when(this.redis)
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
        for (long code : new long[] { -1L, -2L, -4L, -5L, -6L, -8L }) {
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
            return okResult(invocation, EXPIRES_MS, 1L);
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
        stubActivityAndRelease(lock, invocation -> okResult(invocation, EXPIRES_MS, 1L));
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
    void renewedWith65TurnsUsesTwoBatchedScriptsWithSixtyFourTurnKeysFirst() {
        List<BatchCall> calls = captureBatchedRenewal(65);

        assertThat(calls).hasSize(2);
        assertThat(calls.get(0).keys()).hasSize(3 + 64 + 6 + 2);
        assertThat(calls.get(1).keys()).hasSize(3 + 1 + 2);
        assertThat(calls.get(0).keys()).contains(
                ConversationFactStore.turnKey(CID, "turn-0"),
                ConversationFactStore.turnKey(CID, "turn-63"));
        assertThat(calls.get(0).keys()).doesNotContain(ConversationFactStore.turnKey(CID, "turn-64"));
        assertThat(calls.get(1).keys()).containsExactly(
                ConversationFactStore.metaKey(CID),
                ConversationFactStore.turnsKey(CID),
                ConversationFactStore.guardKey(CID),
                ConversationFactStore.turnKey(CID, "turn-64"),
                ConversationFactStore.runCountKey(CID),
                ConversationFactStore.runsKey(CID));
        assertThat(calls.get(0).keys()).containsAll(optionalKeys());
        assertThat(calls.get(1).keys()).doesNotContainAnyElementsOf(optionalKeys());
        assertThat(calls.get(0).args()[5]).isEqualTo("64");
        assertThat(calls.get(1).args()[5]).isEqualTo("1");
        assertThat(calls.get(0).args()[6]).isEqualTo("65");
        assertThat(calls.get(1).args()[6]).isEqualTo("65");
        verify(this.zsetOps, times(1)).zCard(ConversationFactStore.turnsKey(CID));
    }

    @Test
    void renewedWith129TurnsUsesThreeBatchedScripts() {
        List<BatchCall> calls = captureBatchedRenewal(129);

        assertThat(calls).hasSize(3);
        assertThat(calls.get(0).keys()).hasSize(3 + 64 + 6 + 2);
        assertThat(calls.get(1).keys()).hasSize(3 + 64 + 2);
        assertThat(calls.get(2).keys()).hasSize(3 + 1 + 2);
        assertThat(calls.get(0).args()[6]).isEqualTo("129");
        assertThat(calls.get(1).args()[6]).isEqualTo("129");
        assertThat(calls.get(2).args()[6]).isEqualTo("129");
        assertThat(calls.get(1).keys()).contains(
                ConversationFactStore.turnKey(CID, "turn-64"),
                ConversationFactStore.turnKey(CID, "turn-127"));
        assertThat(calls.get(2).keys()).contains(ConversationFactStore.turnKey(CID, "turn-128"));
        verify(this.zsetOps, times(1)).zCard(ConversationFactStore.turnsKey(CID));
    }

    @Test
    void touchRenewsOverThousandTurnsInBatchesWithoutRejecting() {
        List<BatchCall> calls = captureBatchedRenewal(1001);

        assertThat(calls).hasSize(16);
        assertThat(calls.get(0).keys()).hasSize(3 + 64 + 6 + 2);
        assertThat(calls.get(15).keys()).hasSize(3 + 41 + 2);
        assertThat(calls.get(15).keys()).contains(ConversationFactStore.turnKey(CID, "turn-1000"));
        assertThat(calls).allSatisfy(call -> assertThat(call.args()[6]).isEqualTo("1001"));
        verify(this.zsetOps, times(1)).zCard(ConversationFactStore.turnsKey(CID));
    }

    @Test
    void zeroTurnsFirstBatchIncludesAllSixOptionalKeysAndExpectedTotalZero() {
        List<BatchCall> calls = captureBatchedRenewal(0);

        assertThat(calls).hasSize(1);
        assertThat(calls.get(0).keys()).hasSize(3 + 6 + 2);
        assertThat(calls.get(0).keys().get(1)).isEqualTo(ConversationFactStore.turnsKey(CID));
        assertThat(calls.get(0).keys()).containsAll(optionalKeys());
        assertThat(calls.get(0).args()[5]).isEqualTo("0");
        assertThat(calls.get(0).args()[6]).isEqualTo("0");
    }

    @Test
    void invalidPerKeyResultStopsLaterBatchesAndFailsClosed() {
        stubTurns(129);
        long actual = REDIS_NOW.plusSeconds(108000).toEpochMilli();
        AtomicInteger calls = new AtomicInteger();
        doAnswer(invocation -> {
            int index = calls.incrementAndGet();
            List<String> keys = invocation.getArgument(1);
            if (index == 1) {
                return okResult(0L, actual, 1L, keys.size());
            }
            List<Long> bad = new ArrayList<>(okResult(0L, actual, 0L, keys.size()));
            bad.set(4, 2L);
            return bad;
        }).when(this.redis).execute(any(RedisScript.class), anyList(), any(Object[].class));

        assertThatThrownBy(() -> this.store.touchActivity(CID, REDIS_NOW, REDIS_NOW))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("per-key");
        assertThat(calls.get()).as("第二批失败后不得推进后续页").isEqualTo(2);
        verify(this.zsetOps, times(2)).range(eq(ConversationFactStore.turnsKey(CID)), anyLong(), anyLong());
    }

    @Test
    void wrongPerKeyResultCountFailsClosedWithoutAdvancing() {
        stubTurns(65);
        long actual = REDIS_NOW.plusSeconds(108000).toEpochMilli();
        AtomicInteger calls = new AtomicInteger();
        doAnswer(invocation -> {
            int index = calls.incrementAndGet();
            List<String> keys = invocation.getArgument(1);
            if (index == 1) {
                return okResult(0L, actual, 1L, keys.size());
            }
            return List.of(0L, actual, 0L, 0L);
        }).when(this.redis).execute(any(RedisScript.class), anyList(), any(Object[].class));

        assertThatThrownBy(() -> this.store.touchActivity(CID, REDIS_NOW, REDIS_NOW))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("per-key");
        assertThat(calls.get()).isEqualTo(2);
        verify(this.zsetOps, times(2)).range(eq(ConversationFactStore.turnsKey(CID)), anyLong(), anyLong());
    }

    @Test
    void laterBatchFailureCodeFailsClosedWithoutAdvancing() {
        stubTurns(129);
        long actual = REDIS_NOW.plusSeconds(108000).toEpochMilli();
        AtomicInteger calls = new AtomicInteger();
        doAnswer(invocation -> {
            int index = calls.incrementAndGet();
            List<String> keys = invocation.getArgument(1);
            if (index == 1) {
                return okResult(0L, actual, 1L, keys.size());
            }
            return List.of(-6L, actual, 0L);
        }).when(this.redis).execute(any(RedisScript.class), anyList(), any(Object[].class));

        assertThatThrownBy(() -> this.store.touchActivity(CID, REDIS_NOW, REDIS_NOW))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(calls.get()).isEqualTo(2);
        verify(this.zsetOps, times(2)).range(eq(ConversationFactStore.turnsKey(CID)), anyLong(), anyLong());
    }

    @Test
    void concurrentTurnSetChangeCodeMinusEightFailsClosed() {
        stubTurns(129);
        long actual = REDIS_NOW.plusSeconds(108000).toEpochMilli();
        AtomicInteger calls = new AtomicInteger();
        doAnswer(invocation -> {
            int index = calls.incrementAndGet();
            List<String> keys = invocation.getArgument(1);
            if (index == 1) {
                return okResult(0L, actual, 1L, keys.size());
            }
            return List.of(-8L, 0L, 0L);
        }).when(this.redis).execute(any(RedisScript.class), anyList(), any(Object[].class));

        assertThatThrownBy(() -> this.store.touchActivity(CID, REDIS_NOW, REDIS_NOW))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("turn set changed");
        assertThat(calls.get()).isEqualTo(2);
        verify(this.zsetOps, times(2)).range(eq(ConversationFactStore.turnsKey(CID)), anyLong(), anyLong());
    }

    @Test
    void emptyTurnPageBeforeExpectedTotalFailsClosed() {
        when(this.zsetOps.zCard(ConversationFactStore.turnsKey(CID))).thenReturn(10L);
        when(this.zsetOps.range(eq(ConversationFactStore.turnsKey(CID)), anyLong(), anyLong()))
                .thenReturn(Set.of());

        assertThatThrownBy(() -> this.store.touchActivity(CID, REDIS_NOW, REDIS_NOW))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("turn set changed");
        verify(this.redis, never()).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    @Test
    void activityScriptUsesExpectedTotalGuardWithoutThousandTurnLimit() throws Exception {
        java.lang.reflect.Field field = ConversationFactStore.class.getDeclaredField("ACTIVITY_TOUCH_SCRIPT");
        field.setAccessible(true);
        RedisScript<?> script = (RedisScript<?>) field.get(null);
        String text = script.getScriptAsString();

        assertThat(text).contains("ARGV[7]").contains("{-8");
        assertThat(text).doesNotContain("1000").doesNotContain("{-7");
    }

    @Test
    void activityScriptRetainsOptionalKeySemanticsAndFailureCodes() throws Exception {
        java.lang.reflect.Field field = ConversationFactStore.class.getDeclaredField("ACTIVITY_TOUCH_SCRIPT");
        field.setAccessible(true);
        RedisScript<?> script = (RedisScript<?>) field.get(null);
        String text = script.getScriptAsString();

        assertThat(text)
                .contains("local missingAllowed = (i == 2 and turnCount == 0) or i > 3 + turnCount")
                .contains("local optionalContent = i > 3 + turnCount")
                .contains("if optionalContent then target = contentTtl end")
                .contains("if not missingAllowed then return {-4, effective, advanced} end")
                .contains("if not missingAllowed then return {-5, effective, advanced} end")
                .contains("if results[i] == 1 then")
                .contains("if set ~= 1 then return {-6, effective, advanced} end")
                .contains("if advanced == 1 then")
                .doesNotContain("local optional = (i == 2 and turnCount == 0) or i > 3 + turnCount");
    }

    private List<BatchCall> captureBatchedRenewal(int turns) {
        stubTurns(turns);
        long actual = REDIS_NOW.plusSeconds(108000).toEpochMilli();
        List<BatchCall> calls = new ArrayList<>();
        AtomicInteger index = new AtomicInteger();
        doAnswer(invocation -> {
            List<String> keys = invocation.getArgument(1);
            calls.add(new BatchCall(new ArrayList<>(keys), scriptArgs(invocation)));
            long advanced = index.getAndIncrement() == 0 && turns > 0 ? 1L : 0L;
            return okResult(0L, actual, advanced, keys.size());
        }).when(this.redis).execute(any(RedisScript.class), anyList(), any(Object[].class));

        ConversationFactStore.TouchResult result = this.store.touchActivity(CID, REDIS_NOW, REDIS_NOW);
        if (turns > 0) {
            assertThat(result.outcome()).isEqualTo(ConversationFactStore.TouchOutcome.RENEWED);
            assertThat(result.advanced()).isTrue();
        }
        return calls;
    }

    private void stubTurns(int turns) {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < turns; i++) {
            ids.add("turn-" + i);
        }
        when(this.zsetOps.zCard(ConversationFactStore.turnsKey(CID))).thenReturn((long) turns);
        when(this.zsetOps.range(eq(ConversationFactStore.turnsKey(CID)), anyLong(), anyLong()))
                .thenAnswer(invocation -> {
                    int from = Math.toIntExact(((Number) invocation.getArgument(1)).longValue());
                    int to = Math.min(Math.toIntExact(((Number) invocation.getArgument(2)).longValue()),
                            ids.size() - 1);
                    if (from > to || from >= ids.size()) {
                        return Set.of();
                    }
                    return new LinkedHashSet<>(ids.subList(from, to + 1));
                });
    }

    private static List<String> optionalKeys() {
        return List.of(
                ConversationFactStore.summaryKey(CID),
                ConversationFactStore.feedbackKey(CID),
                ConversationFactStore.pendingKey(CID),
                ConversationFactStore.artifactRefsKey(CID),
                com.example.configmgr.ai.run.RedisConversationEventStore.snapshotKey(CID),
                com.example.configmgr.ai.run.RedisConversationEventStore.eventTrimKey(CID));
    }

    private record BatchCall(List<String> keys, Object[] args) {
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
    void activityScriptValidatesAllPreconditionsBeforeAnyWrite() throws Exception {
        java.lang.reflect.Field field = ConversationFactStore.class.getDeclaredField("ACTIVITY_TOUCH_SCRIPT");
        field.setAccessible(true);
        RedisScript<?> script = (RedisScript<?>) field.get(null);
        String text = script.getScriptAsString();

        int zcard = text.indexOf("ZCARD");
        int lastPttl = text.lastIndexOf("PTTL");
        int firstHset = text.indexOf("HSET");
        int lastPexpire = text.lastIndexOf("PEXPIRE");
        assertThat(zcard).isGreaterThanOrEqualTo(0);
        assertThat(lastPttl).isGreaterThan(zcard);
        assertThat(firstHset).isGreaterThan(lastPttl);
        assertThat(lastPexpire).isGreaterThan(firstHset);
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
        doAnswer(invocation -> okResult(invocation, EXPIRES_MS, 1L)).when(this.redis)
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
