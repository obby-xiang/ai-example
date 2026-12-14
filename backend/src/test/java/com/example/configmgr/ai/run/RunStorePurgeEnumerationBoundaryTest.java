package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.DefaultTypedTuple;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RunStorePurgeEnumerationBoundaryTest {

    private static final String SESSION = "s-boundary";

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    @SuppressWarnings("unchecked")
    private final ZSetOperations<String, String> zsets = mock(ZSetOperations.class);

    @SuppressWarnings("unchecked")
    private final SetOperations<String, String> sets = mock(SetOperations.class);

    private final RunStore store = new RunStore(this.redis, new AiProperties());

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        when(this.redis.opsForZSet()).thenReturn(this.zsets);
        when(this.redis.opsForSet()).thenReturn(this.sets);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void activeRunIdsStrictReturnsExactlyHundred() {
        when(this.zsets.scan(anyString(), any(ScanOptions.class)))
                .thenReturn(cursor(tuples(100)));

        assertThat(this.store.activeRunIdsStrict(SESSION, 100)).hasSize(100);
    }

    @Test
    void activeRunIdsStrictRejectsHundredAndOne() {
        when(this.zsets.scan(anyString(), any(ScanOptions.class)))
                .thenReturn(cursor(tuples(101)));

        assertThatThrownBy(() -> this.store.activeRunIdsStrict(SESSION, 100))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void sessionRunIdsReturnsExactlyHundred() {
        when(this.sets.scan(anyString(), any(ScanOptions.class)))
                .thenReturn(cursor(values(100)));

        assertThat(this.store.sessionRunIds(SESSION, 100)).hasSize(100);
    }

    @Test
    void sessionRunIdsRejectsHundredAndOne() {
        when(this.sets.scan(anyString(), any(ScanOptions.class)))
                .thenReturn(cursor(values(101)));

        assertThatThrownBy(() -> this.store.sessionRunIds(SESSION, 100))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    private static List<ZSetOperations.TypedTuple<String>> tuples(int count) {
        List<ZSetOperations.TypedTuple<String>> tuples = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            tuples.add(new DefaultTypedTuple<>("run-" + index, (double) index));
        }
        return tuples;
    }

    private static List<String> values(int count) {
        List<String> values = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            values.add("run-" + index);
        }
        return values;
    }

    private static <T> Cursor<T> cursor(List<T> values) {
        return new ListCursor<>(values);
    }

    private static final class ListCursor<T> implements Cursor<T> {

        private final Iterator<T> iterator;

        private boolean closed;

        private ListCursor(List<T> values) {
            this.iterator = values.iterator();
        }

        @Override
        public boolean hasNext() {
            return !this.closed && this.iterator.hasNext();
        }

        @Override
        public T next() {
            return this.iterator.next();
        }

        @Override
        public void close() {
            this.closed = true;
        }

        @Override
        public boolean isClosed() {
            return this.closed;
        }

        @Override
        public long getCursorId() {
            return 0L;
        }

        @Override
        public Cursor.CursorId getId() {
            return Cursor.CursorId.of(0);
        }

        @Override
        public long getPosition() {
            return 0L;
        }
    }
}
