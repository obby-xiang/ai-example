package com.example.configmgr.ai.session;

import com.example.configmgr.common.AiStateUnavailableException;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.ScanArgs;
import io.lettuce.core.ScanCursor;
import io.lettuce.core.ValueScanCursor;
import io.lettuce.core.cluster.api.async.RedisClusterAsyncCommands;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisClusterConnection;
import org.springframework.data.redis.connection.RedisClusterNode;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedisClusterScanSupportSetScanTest {

    private static final String KEY = "chat:mem:1:101:{s-set-scan}:idx";

    private static final ScanOptions OPTIONS = ScanOptions.scanOptions().count(100).build();

    private static final RedisClusterScanSupport.ScanBudget DEFAULT_BUDGET =
            RedisClusterScanSupport.ScanBudget.of(1024, 4096, Duration.ofSeconds(2));

    @Test
    void standaloneScansOnlyTargetSetKeyWithPagedDeduplicationAndConnectionRelease() {
        Harness h = new Harness(false);
        h.scripted.add(page("1", "a", "b", " "));
        h.scripted.add(page("0", "b", "c", ""));

        List<String> members = RedisClusterScanSupport.scanSet(h.template, KEY, OPTIONS, DEFAULT_BUDGET);

        assertThat(members).containsExactly("a", "b", "c");
        assertThat(h.sscanKeys).containsExactly(KEY, KEY);
        assertThat(h.sscanCursors).containsExactly("0", "1");
        assertThat(h.sscanCalls.get()).isEqualTo(2);
        assertThat(h.connectionCloses.get()).as("StringRedisTemplate.execute 管理并释放连接").isEqualTo(1);
        verify(h.standalone, never()).keyCommands();
        verify(h.standalone, never()).setCommands();
        verify(h.standalone, never()).scan(any(ScanOptions.class));
        verify(h.factory, times(1)).getConnection();
    }

    @Test
    void clusterKeyRoutedScanUsesSingleKeySscanWithoutMasterEnumerationOrNodeScan() {
        Harness h = new Harness(true);
        h.scripted.add(page("1", "a"));
        h.scripted.add(page("0", "b"));

        List<String> members = RedisClusterScanSupport.scanSet(h.template, KEY, OPTIONS, DEFAULT_BUDGET);

        assertThat(members).containsExactly("a", "b");
        assertThat(h.sscanKeys).containsExactly(KEY, KEY);
        assertThat(h.sscanCursors).containsExactly("0", "1");
        assertThat(h.sscanCalls.get()).isEqualTo(2);
        assertThat(h.connectionCloses.get()).isEqualTo(1);
        verify(h.clusterConnection, never()).clusterGetNodes();
        verify(h.clusterConnection, never()).scan(any(RedisClusterNode.class), any(ScanOptions.class));
        verify(h.clusterConnection, never()).scan(any(ScanOptions.class));
        verify(h.clusterConnection, never()).keyCommands();
        verify(h.clusterConnection, never()).setCommands();
    }

    @Test
    void emptySetReturnsEmptyAfterOneRequest() {
        for (boolean cluster : new boolean[] {false, true}) {
            Harness h = new Harness(cluster);
            h.scripted.add(page("0"));

            List<String> members = RedisClusterScanSupport.scanSet(h.template, KEY, OPTIONS, DEFAULT_BUDGET);

            assertThat(members).isEmpty();
            assertThat(h.sscanCalls.get()).isEqualTo(1);
            assertThat(h.sscanCursors).containsExactly("0");
            assertThat(h.connectionCloses.get()).isEqualTo(1);
        }
    }

    @Test
    void consecutiveEmptyPagesStillConsumeOneRequestEachAndFinishOnlyOnZeroCursor() {
        Harness h = new Harness(false);
        h.scripted.add(page("1"));
        h.scripted.add(page("2"));
        h.scripted.add(page("0"));

        List<String> members = RedisClusterScanSupport.scanSet(h.template, KEY, OPTIONS,
                RedisClusterScanSupport.ScanBudget.of(10, 3, Duration.ofSeconds(2)));

        assertThat(members).isEmpty();
        assertThat(h.sscanCalls.get()).isEqualTo(3);
        assertThat(h.sscanCursors).containsExactly("0", "1", "2");
    }

    @Test
    void firstPageConsumesBudgetAndMaxKeysAccepts1024Rejects1025WithoutPartialResult() {
        List<String> accepted = new ArrayList<>();
        IntStream.range(0, 1024).forEach(i -> accepted.add("m-" + i));
        Harness ok = new Harness(false);
        ok.scripted.add(page("0", accepted.toArray(String[]::new)));
        List<String> result = RedisClusterScanSupport.scanSet(ok.template, KEY, OPTIONS,
                RedisClusterScanSupport.ScanBudget.of(1024, 1, Duration.ofSeconds(2)));
        assertThat(result).hasSize(1024);
        assertThat(ok.sscanCalls.get()).isEqualTo(1);

        List<String> overflow = new ArrayList<>(accepted);
        overflow.add("m-1024");
        Harness tooMany = new Harness(false);
        tooMany.scripted.add(page("0", overflow.toArray(String[]::new)));
        assertThatThrownBy(() -> RedisClusterScanSupport.scanSet(tooMany.template, KEY, OPTIONS,
                RedisClusterScanSupport.ScanBudget.of(1024, 1, Duration.ofSeconds(2))))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("limit");
        assertThat(tooMany.connectionCloses.get()).isEqualTo(1);
    }

    @Test
    void cursorAdvanceBudgetStopsBeforeTheNextRealRequest() {
        Harness h = new Harness(false);
        h.scripted.add(page("1", "a"));
        h.scripted.add(page("2", "b"));

        assertThatThrownBy(() -> RedisClusterScanSupport.scanSet(h.template, KEY, OPTIONS,
                RedisClusterScanSupport.ScanBudget.of(10, 2, Duration.ofSeconds(2))))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("cursor");
        assertThat(h.sscanCalls.get()).as("第 3 次真实请求不得发出").isEqualTo(2);
        assertThat(h.sscanCursors).containsExactly("0", "1");
        assertThat(h.connectionCloses.get()).isEqualTo(1);
    }

    @Test
    void budgetOf4096SendsAtMost4096RequestsAndNeverThe4097th() {
        Harness h = new Harness(false);
        for (int i = 0; i < 4097; i++) {
            h.scripted.add(page(String.valueOf(i + 1)));
        }

        assertThatThrownBy(() -> RedisClusterScanSupport.scanSet(h.template, KEY, OPTIONS,
                RedisClusterScanSupport.ScanBudget.of(10, 4096, Duration.ofSeconds(10))))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("cursor");
        assertThat(h.sscanCalls.get()).as("达到 4096 后不得发第 4097 次").isEqualTo(4096);
        assertThat(h.sscanCursors.getLast()).isEqualTo("4095");
        assertThat(h.connectionCloses.get()).isEqualTo(1);
    }

    @Test
    void nullWrongPageNullValuesAndIllegalCursorFailClosed() {
        assertInvalid(completed(null));
        assertInvalid(completed("wrong-page-type"));
        Harness nullValues = new Harness(false);
        @SuppressWarnings("unchecked")
        ValueScanCursor<byte[]> page = mock(ValueScanCursor.class);
        when(page.getValues()).thenReturn(null);
        when(page.getCursor()).thenReturn("0");
        assertInvalid(nullValues, page);
        for (String cursor : new String[] {null, "", " ", "abc", "-1", "+1", "00", "1x"}) {
            assertInvalid(page(cursor, "a"));
        }
        Harness wrongMember = new Harness(false);
        @SuppressWarnings("unchecked")
        ValueScanCursor<byte[]> wrong = mock(ValueScanCursor.class);
        when(wrong.getValues()).thenReturn((List) List.of("not-bytes"));
        when(wrong.getCursor()).thenReturn("0");
        assertInvalid(wrongMember, wrong);
    }

    @Test
    void readAndConnectionFailuresBecomeAiStateUnavailableWithCauseAndReleaseConnection() {
        Harness sync = new Harness(false);
        sync.scripted.add(new IllegalStateException("sscan sync failure"));
        assertThatThrownBy(() -> RedisClusterScanSupport.scanSet(sync.template, KEY, OPTIONS, DEFAULT_BUDGET))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasCauseInstanceOf(IllegalStateException.class);
        assertThat(sync.connectionCloses.get()).isEqualTo(1);

        Harness async = new Harness(true);
        async.scripted.add(asyncFailure(new IllegalStateException("sscan async failure")));
        assertThatThrownBy(() -> RedisClusterScanSupport.scanSet(async.template, KEY, OPTIONS, DEFAULT_BUDGET))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasRootCauseInstanceOf(IllegalStateException.class);
        assertThat(async.connectionCloses.get()).isEqualTo(1);

        Harness connection = new Harness(false);
        connection.failConnection = true;
        assertThatThrownBy(() -> RedisClusterScanSupport.scanSet(connection.template, KEY, OPTIONS, DEFAULT_BUDGET))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasRootCauseInstanceOf(IllegalStateException.class);
        assertThat(connection.sscanCalls.get()).isZero();
    }

    @Test
    void invalidInputsAndNonLettuceNativeConnectionFailClosed() {
        assertThatThrownBy(() -> RedisClusterScanSupport.scanSet(null, KEY, OPTIONS, DEFAULT_BUDGET))
                .isInstanceOf(AiStateUnavailableException.class);
        Harness h = new Harness(false);
        assertThatThrownBy(() -> RedisClusterScanSupport.scanSet(h.template, null, OPTIONS, DEFAULT_BUDGET))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThatThrownBy(() -> RedisClusterScanSupport.scanSet(h.template, "  ", OPTIONS, DEFAULT_BUDGET))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThatThrownBy(() -> RedisClusterScanSupport.scanSet(h.template, KEY, null, DEFAULT_BUDGET))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThatThrownBy(() -> RedisClusterScanSupport.scanSet(h.template, KEY, OPTIONS, null))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(h.sscanCalls.get()).isZero();

        Harness wrongNative = new Harness(false);
        when(wrongNative.standalone.getNativeConnection()).thenReturn(new Object());
        assertThatThrownBy(() -> RedisClusterScanSupport.scanSet(wrongNative.template, KEY, OPTIONS, DEFAULT_BUDGET))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("Lettuce async commands");
        assertThat(wrongNative.sscanCalls.get()).isZero();
        assertThat(wrongNative.connectionCloses.get()).isEqualTo(1);
    }

    @Test
    void crossPageAccumulationRejectsThe1025thUniqueMemberWithoutPartialResult() {
        Harness h = new Harness(false);
        String[] first = IntStream.range(0, 600).mapToObj(i -> "m-" + i).toArray(String[]::new);
        String[] second = IntStream.range(600, 1025).mapToObj(i -> "m-" + i).toArray(String[]::new);
        h.scripted.add(page("1", first));
        h.scripted.add(page("0", second));

        assertThatThrownBy(() -> RedisClusterScanSupport.scanSet(h.template, KEY, OPTIONS,
                RedisClusterScanSupport.ScanBudget.of(1024, 10, Duration.ofSeconds(2))))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("limit");
        assertThat(h.sscanCalls.get()).isEqualTo(2);
        assertThat(h.connectionCloses.get()).isEqualTo(1);
    }

    @Test
    void strictAsciiUnsignedCursorRejectsUnicodeLeadingZeroNegativeOverflowAndOverlong() {
        String[] illegalCursors = {null, "", " ", "-1", "+1", "00", "01", "0001", "abc", "1x",
                "\u0661", "\u0661\u0662", "\uFF11\uFF12", "1\u0661", "\u2460",
                "18446744073709551616", "9999999999999999999999999999999999999999", "1".repeat(21)};
        for (String cursor : illegalCursors) {
            Harness h = new Harness(false);
            h.scripted.add(page(cursor, "a"));
            assertThatThrownBy(() -> RedisClusterScanSupport.scanSet(h.template, KEY, OPTIONS, DEFAULT_BUDGET))
                    .as("非法游标 %s", cursor)
                    .isInstanceOf(AiStateUnavailableException.class)
                    .hasCauseInstanceOf(NumberFormatException.class);
            assertThat(h.sscanCalls.get()).isEqualTo(1);
            assertThat(h.connectionCloses.get()).isEqualTo(1);
        }
    }

    @Test
    void unsigned64BitDecimalCursorsWithinRangeAreAccepted() {
        Harness h = new Harness(false);
        h.scripted.add(page("9223372036854775808", "a"));
        h.scripted.add(page("18446744073709551615", "b"));
        h.scripted.add(page("0", "c"));

        List<String> members = RedisClusterScanSupport.scanSet(h.template, KEY, OPTIONS, DEFAULT_BUDGET);

        assertThat(members).containsExactly("a", "b", "c");
        assertThat(h.sscanCursors).containsExactly("0", "9223372036854775808", "18446744073709551615");
        assertThat(h.sscanCalls.get()).isEqualTo(3);
        assertThat(h.connectionCloses.get()).isEqualTo(1);
    }

    @Test
    void secondPageWaitIsLimitedByRemainingBudgetAfterFirstPageConsumesPartOfBudget() {
        Harness h = new Harness(false);
        ValueScanCursor<byte[]> firstPage = page("1", "a");
        RedisFuture<ValueScanCursor<byte[]>> slowFirst = mock(RedisFuture.class);
        when(slowFirst.toCompletableFuture()).thenAnswer(invocation -> {
            Thread.sleep(350L);
            return CompletableFuture.completedFuture(firstPage);
        });
        CompletableFuture<ValueScanCursor<byte[]>> never = new CompletableFuture<>();
        RedisFuture<ValueScanCursor<byte[]>> pending = mock(RedisFuture.class);
        when(pending.toCompletableFuture()).thenReturn(never);
        h.scripted.add(slowFirst);
        h.scripted.add(pending);

        long started = System.nanoTime();
        assertThatThrownBy(() -> RedisClusterScanSupport.scanSet(h.template, KEY, OPTIONS,
                RedisClusterScanSupport.ScanBudget.of(10, 10, Duration.ofMillis(800))))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("timed out");
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;

        assertThat(elapsedMs).as("第二页只能等待第一页消耗后的剩余预算，不是全额 800ms")
                .isBetween(600L, 1_000L);
        assertThat(h.sscanCalls.get()).isEqualTo(2);
        assertThat(h.sscanCursors).containsExactly("0", "1");
        assertThat(never.isCancelled()).isTrue();
        verify(pending).cancel(true);
        assertThat(h.connectionCloses.get()).isEqualTo(1);
    }

    @Test
    void singlePageWaitUsesRemainingWorkBudgetAndCancelsInsteadOfBlocking() {
        Harness h = new Harness(false);
        CompletableFuture<ValueScanCursor<byte[]>> never = new CompletableFuture<>();
        RedisFuture<ValueScanCursor<byte[]>> pending = mock(RedisFuture.class);
        when(pending.toCompletableFuture()).thenReturn(never);
        h.scripted.add(pending);

        long started = System.nanoTime();
        assertThatThrownBy(() -> RedisClusterScanSupport.scanSet(h.template, KEY, OPTIONS,
                RedisClusterScanSupport.ScanBudget.of(10, 10, Duration.ofMillis(80))))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("timed out");
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;

        assertThat(elapsedMs).isBetween(40L, 2_000L);
        assertThat(never.isCancelled()).isTrue();
        verify(pending).cancel(true);
        assertThat(h.connectionCloses.get()).isEqualTo(1);
    }

    private void assertInvalid(Object response) {
        Harness h = new Harness(false);
        h.scripted.add(response);
        assertInvalid(h, null);
    }

    private void assertInvalid(Harness h, ValueScanCursor<byte[]> directPage) {
        if (directPage != null) {
            h.scripted.add(directPage);
        }
        assertThatThrownBy(() -> RedisClusterScanSupport.scanSet(h.template, KEY, OPTIONS, DEFAULT_BUDGET))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(h.connectionCloses.get()).isEqualTo(1);
    }

    private static ValueScanCursor<byte[]> page(String cursor, String... members) {
        @SuppressWarnings("unchecked")
        ValueScanCursor<byte[]> page = mock(ValueScanCursor.class);
        when(page.getValues()).thenReturn(Arrays.stream(members)
                .map(member -> member.getBytes(StandardCharsets.UTF_8)).toList());
        when(page.getCursor()).thenReturn(cursor);
        return page;
    }

    private static Object completed(Object result) {
        RedisFuture<ValueScanCursor<byte[]>> future = mock(RedisFuture.class);
        @SuppressWarnings("unchecked")
        CompletableFuture<ValueScanCursor<byte[]>> completable =
                (CompletableFuture<ValueScanCursor<byte[]>>) (CompletableFuture<?>) CompletableFuture.completedFuture(result);
        when(future.toCompletableFuture()).thenReturn(completable);
        return future;
    }

    private static Object asyncFailure(Throwable failure) {
        RedisFuture<ValueScanCursor<byte[]>> future = mock(RedisFuture.class);
        CompletableFuture<ValueScanCursor<byte[]>> completable = new CompletableFuture<>();
        completable.completeExceptionally(failure);
        when(future.toCompletableFuture()).thenReturn(completable);
        return future;
    }

    private static final class Harness {

        private final RedisConnectionFactory factory = mock(RedisConnectionFactory.class);

        private final RedisConnection standalone = mock(RedisConnection.class);

        private final RedisClusterConnection clusterConnection = mock(RedisClusterConnection.class);

        private final RedisClusterAsyncCommands<byte[], byte[]> commands = mock(RedisClusterAsyncCommands.class);

        private final StringRedisTemplate template;

        private final List<Object> scripted = new ArrayList<>();

        private final List<String> sscanKeys = new ArrayList<>();

        private final List<String> sscanCursors = new ArrayList<>();

        private final AtomicInteger sscanCalls = new AtomicInteger();

        private final AtomicInteger connectionCloses = new AtomicInteger();

        private volatile boolean failConnection;

        private volatile RedisFuture<?> lastFuture;

        private Harness(boolean clusterMode) {
            RedisConnection connection = clusterMode ? this.clusterConnection : this.standalone;
            when(this.factory.getConnection()).thenAnswer(invocation -> {
                if (this.failConnection) {
                    throw new IllegalStateException("connection factory down");
                }
                return connection;
            });
            if (clusterMode) {
                when(this.clusterConnection.getNativeConnection()).thenReturn(this.commands);
                when(this.clusterConnection.clusterGetNodes()).thenThrow(
                        new AssertionError("clusterGetNodes must not be called"));
                when(this.clusterConnection.scan(any(RedisClusterNode.class), any(ScanOptions.class)))
                        .thenThrow(new AssertionError("non-slot-master scan must not be called"));
                when(this.clusterConnection.scan(any(ScanOptions.class)))
                        .thenThrow(new AssertionError("key-space scan must not be called"));
            } else {
                when(this.standalone.getNativeConnection()).thenReturn(this.commands);
            }
            when(connection.keyCommands()).thenThrow(new AssertionError("keyCommands must not be called"));
            when(connection.setCommands()).thenThrow(new AssertionError("SMEMBERS path must not be called"));
            doAnswer(invocation -> {
                this.connectionCloses.incrementAndGet();
                return null;
            }).when(connection).close();
            when(this.commands.sscan(any(byte[].class), any(ScanCursor.class), any(ScanArgs.class)))
                    .thenAnswer(invocation -> {
                        this.sscanCalls.incrementAndGet();
                        this.sscanKeys.add(new String(invocation.getArgument(0), StandardCharsets.UTF_8));
                        this.sscanCursors.add(((ScanCursor) invocation.getArgument(1)).getCursor());
                        if (this.scripted.isEmpty()) {
                            throw new AssertionError("unexpected sscan request #" + this.sscanCalls.get());
                        }
                        Object next = this.scripted.remove(0);
                        if (next instanceof RuntimeException ex) {
                            throw ex;
                        }
                        if (next instanceof RedisFuture<?> future) {
                            this.lastFuture = future;
                            return future;
                        }
                        if (next instanceof ValueScanCursor<?> page) {
                            RedisFuture<ValueScanCursor<byte[]>> future = mock(RedisFuture.class);
                            @SuppressWarnings("unchecked")
                            ValueScanCursor<byte[]> typed = (ValueScanCursor<byte[]>) page;
                            when(future.toCompletableFuture())
                                    .thenReturn(CompletableFuture.completedFuture(typed));
                            this.lastFuture = future;
                            return future;
                        }
                        throw new AssertionError("unsupported scripted response: " + next);
                    });
            this.template = new StringRedisTemplate(this.factory);
        }

    }

}
