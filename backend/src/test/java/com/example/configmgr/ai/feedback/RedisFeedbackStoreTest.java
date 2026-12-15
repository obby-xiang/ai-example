package com.example.configmgr.ai.feedback;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * R2：每会话反馈 HASH 的单键写/取消/精确删除，以及按实际 HSCAN 请求计数的有界读取与严格 r 解析。
 */
class RedisFeedbackStoreTest {

    private static final String SESSION = "1001";

    private static final long TENANT = 1L;

    private static final long USER = 101L;

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    private final AiProperties properties = new AiProperties();

    private final RedisFeedbackStore store = new RedisFeedbackStore(this.redis, this.properties);

    @Test
    void upsertWritesOnlyRqxAndRefreshesTheDefaultContentTtl() {
        when(this.redis.execute(any(RedisScript.class), anyList(), any(), any(), any())).thenReturn(1L);

        boolean saved = this.store.upsert(SESSION, "m-1", 1, "答非所问", null, TENANT, USER);

        assertThat(saved).isTrue();
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(this.redis).execute(any(RedisScript.class), anyList(), args.capture());
        assertThat(args.getValue()[0]).isEqualTo("m-1");
        assertThat(String.valueOf(args.getValue()[1]))
            .contains("\"r\":1", "\"q\":\"答非所问\"")
            .doesNotContain("\"x\"", "createdAt", "updatedAt", "createdBy");
        assertThat(args.getValue()[2]).isEqualTo(String.valueOf(Duration.ofHours(26).toMillis()));
    }

    @Test
    void upsertUsesEightHoursForASixHourGate() {
        this.properties.setSessionTtl(Duration.ofHours(6));
        when(this.redis.execute(any(RedisScript.class), anyList(), any(), any(), any())).thenReturn(1L);

        this.store.upsert(SESSION, "m-1", -1, null, null, TENANT, USER);

        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(this.redis).execute(any(RedisScript.class), anyList(), args.capture());
        assertThat(args.getValue()[2]).isEqualTo(String.valueOf(Duration.ofHours(8).toMillis()));
    }

    @Test
    void cancelReturnsWhetherTheFieldExisted() {
        when(this.redis.execute(any(RedisScript.class), anyList(), any(), any())).thenReturn(1L);

        boolean cancelled = this.store.cancel(SESSION, "m-1", TENANT, USER);

        assertThat(cancelled).isTrue();
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(this.redis).execute(any(RedisScript.class), anyList(), args.capture());
        assertThat(args.getValue()[0]).isEqualTo("m-1");
        assertThat(args.getValue()[1]).isEqualTo(String.valueOf(Duration.ofHours(26).toMillis()));
    }

    @Test
    void keyIsIdentityScopedAndSessionSpecific() {
        assertThat(RedisFeedbackStore.keyFor(SESSION, TENANT, USER)).isEqualTo("ai:fb:1:101:1001");
        assertThat(RedisFeedbackStore.keyFor(SESSION, 2L, 201L)).isEqualTo("ai:fb:2:201:1001");
    }

    @Test
    void deleteUsesTheExactSessionKey() {
        when(this.redis.delete("ai:fb:1:101:1001")).thenReturn(true);

        assertThat(this.store.deleteSession(SESSION, TENANT, USER)).isTrue();
    }

    @Test
    void ratingsByMessageStrictlyParsesIntegerRatingAndCompletesWithinBudget() {
        AtomicInteger calls = stubPages(List.of(page("0",
                entry("m-1", "{\"r\":1,\"q\":\"ok\"}"),
                entry("m-2", "{\"r\":-1}"),
                entry("m-3", "{\"r\":0}"),
                entry("m-4", "{\"q\":\"no rating\"}"),
                entry("m-5", "{\"r\":\"1\"}"),
                entry("m-6", "{\"r\":true}"),
                entry("m-7", "{\"r\":1.0}"),
                entry("m-8", "{\"r\":2}"),
                entry("m-9", "{\"r\":null}"))));

        assertThat(this.store.ratingsByMessage(SESSION, TENANT, USER))
            .containsExactlyInAnyOrderEntriesOf(Map.of("m-1", 1, "m-2", -1));
        assertThat(calls.get()).isEqualTo(1);
        verify(this.redis, never()).expire(anyString(), any(Duration.class));
    }

    @Test
    void ratingsByMessageCountsConsecutiveEmptyPagesAndCompletesWithinBudget() {
        AtomicInteger calls = stubPages(List.of(
                page("10"),
                page("20"),
                page("0", entry("m-1", "{\"r\":1}"))));

        assertThat(this.store.ratingsByMessage(SESSION, TENANT, USER))
            .containsExactlyInAnyOrderEntriesOf(Map.of("m-1", 1));
        assertThat(calls.get()).as("连续空页也必须计入实际 HSCAN 请求").isEqualTo(3);
    }

    @Test
    void ratingsByMessageReadsMultiplePages() {
        AtomicInteger calls = stubPages(List.of(
                page("10", entry("m-1", "{\"r\":1}")),
                page("20", entry("m-2", "{\"r\":-1}")),
                page("0", entry("m-3", "{\"q\":\"ignored\"}"), entry("m-4", "{\"r\":1}"))));

        assertThat(this.store.ratingsByMessage(SESSION, TENANT, USER))
            .containsExactlyInAnyOrderEntriesOf(Map.of("m-1", 1, "m-2", -1, "m-4", 1));
        assertThat(calls.get()).isEqualTo(3);
    }

    @Test
    void ratingsByMessageThrowsUnavailableWhenScanOrRedisFails() {
        when(this.redis.execute(any(RedisCallback.class))).thenThrow(new IllegalStateException("redis down"));

        assertThatThrownBy(() -> this.store.ratingsByMessage(SESSION, TENANT, USER))
            .isInstanceOf(AiStateUnavailableException.class);

        when(this.redis.execute(any(RedisCallback.class))).thenReturn(null);
        assertThatThrownBy(() -> this.store.ratingsByMessage(SESSION, TENANT, USER))
            .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void ratingsByMessageRejectsBlankCursor() {
        stubPages(List.of(page(" ")));
        assertThatThrownBy(() -> this.store.ratingsByMessage(SESSION, TENANT, USER))
            .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void ratingsByMessageRejectsNonAdvancingCursor() {
        AtomicInteger calls = stubPages(List.of(page("10"), page("10")));
        assertThatThrownBy(() -> this.store.ratingsByMessage(SESSION, TENANT, USER))
            .isInstanceOf(AiStateUnavailableException.class);
        assertThat(calls.get()).as("同一非零游标重复返回必须终止").isEqualTo(2);
    }

    @Test
    void ratingsByMessagePropagatesMalformedJsonForTheCallerToDegrade() {
        stubPages(List.of(page("0", entry("m-1", "not-json"))));

        assertThatThrownBy(() -> this.store.ratingsByMessage(SESSION, TENANT, USER))
            .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void ratingsByMessageFailsWithoutPartialMapWhenFieldBudgetExceeded() {
        List<Map.Entry<String, String>> entries = new ArrayList<>();
        for (int i = 0; i < RedisFeedbackStore.FEEDBACK_SCAN_MAX_FIELDS + 1; i++) {
            entries.add(entry("m-" + i, "{\"r\":1}"));
        }
        AtomicInteger calls = stubPages(List.of(new RedisFeedbackStore.HscanPage("0", entries)));

        assertThatThrownBy(() -> this.store.ratingsByMessage(SESSION, TENANT, USER))
            .isInstanceOf(AiStateUnavailableException.class);
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void ratingsByMessageCountsEmptyPagesAndFailsAtPageBudget() {
        AtomicInteger calls = new AtomicInteger();
        when(this.redis.execute(any(RedisCallback.class))).thenAnswer(invocation ->
            new RedisFeedbackStore.HscanPage(String.valueOf(calls.incrementAndGet()), List.of()));

        assertThatThrownBy(() -> this.store.ratingsByMessage(SESSION, TENANT, USER))
            .isInstanceOf(AiStateUnavailableException.class);
        assertThat(calls.get()).as("空页也必须受实际 HSCAN 页预算约束")
            .isEqualTo(RedisFeedbackStore.FEEDBACK_SCAN_MAX_PAGES);
    }

    @Test
    void redisFailureIsNotReportedAsASuccessfulWrite() {
        when(this.redis.execute(any(RedisScript.class), anyList(), any(), any(), any()))
            .thenThrow(new IllegalStateException("redis down"));

        assertThatThrownBy(() -> this.store.upsert(SESSION, "m-1", 1, null, null, TENANT, USER))
            .isInstanceOf(AiStateUnavailableException.class);
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    private AtomicInteger stubPages(List<RedisFeedbackStore.HscanPage> pages) {
        AtomicInteger calls = new AtomicInteger();
        when(this.redis.execute((RedisCallback) any())).thenAnswer(invocation -> {
            int index = calls.getAndIncrement();
            if (index >= pages.size()) {
                throw new AssertionError("unexpected extra HSCAN request #" + (index + 1));
            }
            return pages.get(index);
        });
        return calls;
    }

    private static RedisFeedbackStore.HscanPage page(String cursor, Map.Entry<String, String>... entries) {
        return new RedisFeedbackStore.HscanPage(cursor, List.of(entries));
    }

    private static Map.Entry<String, String> entry(String field, String value) {
        return new AbstractMap.SimpleImmutableEntry<>(field, value);
    }

}
