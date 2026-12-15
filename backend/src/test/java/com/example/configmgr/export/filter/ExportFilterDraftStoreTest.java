package com.example.configmgr.export.filter;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ExportFilterDraftStoreTest {

    private static final String RUN_1 = TestRunIds.of("session-1", "export-draft-1");

    private static final String RUN_2 = TestRunIds.of("session-1", "export-draft-2");

    @Test
    void keepsRunOwnedDraftAndRevision() {
        ExportFilterRedisFake fake = new ExportFilterRedisFake();
        AiProperties properties = new AiProperties();
        properties.setSessionTtl(Duration.ofMinutes(5));
        ExportFilterDraftStore store = new ExportFilterDraftStore(fake.redis, properties);
        ExportFilterDraftStore otherInstance = new ExportFilterDraftStore(fake.redis, properties);
        List<ExportJobInput.Item> firstItems = List.of(
                item("CURRENCY", "CNY"),
                item("DOC_TYPE", "PURCHASE"));
        List<ExportJobInput.Item> revisedItems = List.of(
                item("CURRENCY", "USD"),
                item("TAX_RATE", "VAT"));

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            ExportFilterDraftStore.Draft first = store.write("session-1", RUN_1, firstItems);
            ExportFilterDraftStore.Draft revised = store.write("session-1", RUN_1, revisedItems);

            assertThat(first.revision()).isEqualTo(1L);
            assertThat(first.items()).containsExactlyElementsOf(firstItems);
            assertThat(revised.revision()).isEqualTo(2L);
            assertThat(revised.items()).containsExactlyElementsOf(revisedItems);
            assertThat(otherInstance.read("session-1", RUN_1)).isEqualTo(revised);
            assertThat(store.read("session-1", RUN_2)).isNull();
            assertThat(store.read("session-2", RUN_1)).isNull();
            assertThat(fake.ttls.values()).containsExactly(Duration.ofMinutes(125));
            assertThat(fake.permanentKeys()).isEmpty();
        }
    }

    @Test
    void emptyItemsRemainAnArrayAcrossRevisions() throws Exception {
        ExportFilterRedisFake fake = new ExportFilterRedisFake();
        ExportFilterDraftStore store = new ExportFilterDraftStore(fake.redis, new AiProperties());

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            ExportFilterDraftStore.Draft first = store.write("session-1", RUN_1, List.of());
            ExportFilterDraftStore.Draft revised = store.write("session-1", RUN_1, List.of());

            assertThat(first.revision()).isEqualTo(1L);
            assertThat(revised.revision()).isEqualTo(2L);
            assertThat(revised.items()).isEmpty();
            assertThat(store.read("session-1", RUN_1)).isEqualTo(revised);
            String raw = fake.strings.values().iterator().next();
            assertThat(com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.readTree(raw).path("items").isArray()).isTrue();
        }
    }

    @Test
    void keepsConfirmationOwnedByRunAndToolCall() {
        ExportFilterRedisFake fake = new ExportFilterRedisFake();
        AiProperties properties = new AiProperties();
        properties.setSessionTtl(Duration.ofMinutes(5));
        ExportFilterDraftStore store = new ExportFilterDraftStore(fake.redis, properties);
        ExportFilterDraftStore otherInstance = new ExportFilterDraftStore(fake.redis, properties);
        List<ExportJobInput.Item> confirmedItems = List.of(item("CURRENCY", "CNY"), item("DOC_TYPE", "PURCHASE"));

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            store.write("session-1", RUN_1, confirmedItems);
            ExportFilterDraftStore.Draft confirmed = store.confirm("session-1", RUN_1, "tool-1");
            store.write("session-1", RUN_1, List.of(item("CURRENCY", "USD")));

            assertThat(confirmed.revision()).isEqualTo(1L);
            assertThat(confirmed.items()).containsExactlyElementsOf(confirmedItems);
            assertThat(otherInstance.readConfirmed(RUN_1, "tool-1")).isEqualTo(confirmed);
            assertThat(store.readConfirmed(RUN_2, "tool-1")).isNull();
            assertThat(store.readConfirmed(RUN_1, "tool-2")).isNull();
            assertThat(store.readConfirmed(RUN_1, "tool-1").items()).containsExactlyElementsOf(confirmedItems);
            assertThat(fake.ttls.values()).containsOnly(Duration.ofMinutes(125));
            assertThat(fake.permanentKeys()).isEmpty();
        }
    }

    @Test
    void confirmUsesOneAtomicDoubleKeyScriptWithSharedRunTagAndSameTtl() {
        ExportFilterRedisFake fake = new ExportFilterRedisFake();
        AiProperties properties = new AiProperties();
        properties.setSessionTtl(Duration.ofMinutes(5));
        ExportFilterDraftStore store = new ExportFilterDraftStore(fake.redis, properties);
        List<ExportJobInput.Item> items = List.of(item("CURRENCY", "CNY"));

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            store.write("session-1", RUN_1, items);
            ExportFilterDraftStore.Draft confirmed = store.confirm("session-1", RUN_1, "tool-1");

            assertThat(confirmed).isNotNull();
            assertThat(fake.confirmScriptCalls).hasValue(1);
            List<String> keys = fake.confirmScriptKeys.getFirst();
            assertThat(keys).containsExactly(
                    ExportFilterDraftStore.draftKey("session-1", RUN_1),
                    ExportFilterDraftStore.confirmedKey(RUN_1, "tool-1"));
            assertThat(hashTag(keys.get(0))).isEqualTo(hashTag(keys.get(1)));
            assertThat(fake.ttls)
                    .containsEntry(keys.get(0), Duration.ofMinutes(125))
                    .containsEntry(keys.get(1), Duration.ofMinutes(125));
            assertThat(store.read("session-1", RUN_1)).isEqualTo(confirmed);
            assertThat(store.readConfirmed(RUN_1, "tool-1")).isEqualTo(confirmed);
        }
    }

    @Test
    void deletesDraftAndConfirmationByTheirOwners() {
        ExportFilterRedisFake fake = new ExportFilterRedisFake();
        ExportFilterDraftStore store = new ExportFilterDraftStore(fake.redis, new AiProperties());

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            store.write("session-1", RUN_1, List.of(item("CURRENCY", "CNY")));
            store.confirm("session-1", RUN_1, "tool-1");

            store.delete("session-1", RUN_1);
            assertThat(store.read("session-1", RUN_1)).isNull();
            assertThat(store.readConfirmed(RUN_1, "tool-1")).isNotNull();

            store.deleteConfirmed(RUN_1, "tool-1");
            store.deleteConfirmed(RUN_1, "tool-1");
            assertThat(store.readConfirmed(RUN_1, "tool-1")).isNull();
            assertThat(fake.strings).isEmpty();
            assertThat(fake.permanentKeys()).isEmpty();
        }
    }

    @Test
    void failsClosedWhenDraftCannotBeRead() {
        ExportFilterRedisFake fake = new ExportFilterRedisFake();
        ExportFilterDraftStore store = new ExportFilterDraftStore(fake.redis, new AiProperties());

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            store.write("session-1", RUN_1, List.of(item("CURRENCY", "CNY")));
            store.confirm("session-1", RUN_1, "tool-1");
            fake.goDown();

            assertThatThrownBy(() -> store.read("session-1", RUN_1))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Failed to read export filter draft");
            assertThatThrownBy(() -> store.readConfirmed(RUN_1, "tool-1"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Failed to read confirmed export filter draft");

            fake.heal();
            fake.corruptAll("null");
            assertThatThrownBy(() -> store.read("session-1", RUN_1))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Cannot parse export filter draft");
            assertThatThrownBy(() -> store.readConfirmed(RUN_1, "tool-1"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Cannot parse confirmed export filter draft");
        }
    }

    private static String hashTag(String key) {
        int start = key.indexOf('{');
        int end = key.indexOf('}');
        assertThat(start).isGreaterThanOrEqualTo(0);
        assertThat(end).isGreaterThan(start);
        return key.substring(start, end + 1);
    }

    private static ExportJobInput.Item item(String defCode, String value) {
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("fieldCode", "code");
        field.put("operator", "EQ");
        field.put("value", value);
        return new ExportJobInput.Item(defCode, Map.of("fields", List.of(field)));
    }

}

@SuppressWarnings("unchecked")
final class ExportFilterRedisFake {

    private static final ObjectMapper MAPPER = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

    final Map<String, String> strings = new ConcurrentHashMap<>();

    final Map<String, Duration> ttls = new ConcurrentHashMap<>();

    final AtomicLong confirmScriptCalls = new AtomicLong();

    final List<List<String>> confirmScriptKeys = new CopyOnWriteArrayList<>();

    private final Map<String, Long> deadlines = new ConcurrentHashMap<>();

    private final AtomicLong clockMs = new AtomicLong(1_000_000L);

    final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    private final ValueOperations<String, String> values = mock(ValueOperations.class);

    private volatile boolean down;

    ExportFilterRedisFake() {
        when(this.redis.opsForValue()).thenReturn(this.values);
        when(this.values.get(anyString())).thenAnswer(invocation -> {
            checkAlive();
            return live(invocation.getArgument(0));
        });
        doAnswer(invocation -> {
            checkAlive();
            put(invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2));
            return null;
        }).when(this.values).set(anyString(), anyString(), any(Duration.class));
        when(this.redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenAnswer(invocation -> execute(invocation.getArgument(0), invocation.getArgument(1),
                        invocation.getArguments()));
        when(this.redis.expire(anyString(), any(Duration.class))).thenAnswer(invocation -> {
            checkAlive();
            String key = invocation.getArgument(0);
            if (live(key) == null) {
                return false;
            }
            Duration ttl = invocation.getArgument(1);
            this.ttls.put(key, ttl);
            this.deadlines.put(key, this.clockMs.get() + ttl.toMillis());
            return true;
        });
        when(this.redis.delete(anyString())).thenAnswer(invocation -> {
            checkAlive();
            String key = invocation.getArgument(0);
            this.deadlines.remove(key);
            this.ttls.remove(key);
            return this.strings.remove(key) != null;
        });
    }

    List<String> permanentKeys() {
        return this.strings.keySet().stream().filter(key -> !this.deadlines.containsKey(key)).toList();
    }

    void advance(Duration duration) {
        this.clockMs.addAndGet(duration.toMillis());
    }

    void goDown() {
        this.down = true;
    }

    void heal() {
        this.down = false;
    }

    void corruptAll(String raw) {
        this.strings.replaceAll((key, value) -> raw);
    }

    private synchronized Object execute(RedisScript<?> script, List<String> keys, Object[] invocationArgs)
            throws Exception {
        checkAlive();
        String body = script.getScriptAsString();
        Object[] args = java.util.Arrays.copyOfRange(invocationArgs, 2, invocationArgs.length);
        if (body.contains("EXPORT_DRAFT_CONFIRM")) {
            this.confirmScriptCalls.incrementAndGet();
            this.confirmScriptKeys.add(List.copyOf(keys));
            String source = live(keys.get(0));
            if (source == null) {
                return null;
            }
            Duration ttl = Duration.ofMillis(Long.parseLong(String.valueOf(args[0])));
            put(keys.get(1), source, ttl);
            this.ttls.put(keys.get(0), ttl);
            this.deadlines.put(keys.get(0), this.clockMs.get() + ttl.toMillis());
            return source;
        }
        String key = keys.getFirst();
        if (body.contains("EXPORT_DRAFT_WRITE")) {
            String current = live(key);
            long revision = current == null ? 1L
                    : MAPPER.readValue(current, ExportFilterDraftStore.Draft.class).revision() + 1L;
            List<ExportJobInput.Item> items = MAPPER.readValue(String.valueOf(args[0]), new TypeReference<>() {
            });
            ExportFilterDraftStore.Draft written = new ExportFilterDraftStore.Draft(items, revision);
            String raw = items.isEmpty() && !body.contains("#items == 0")
                    ? "{\"items\":{},\"revision\":\"" + revision + "\"}"
                    : MAPPER.writeValueAsString(written);
            put(key, raw, Duration.ofMillis(Long.parseLong(String.valueOf(args[1]))));
            return revision;
        }
        if (body.contains("EXPORT_JOB_FREEZE")) {
            if (live(key) != null) {
                return 0L;
            }
            put(key, String.valueOf(args[0]), Duration.ofMillis(Long.parseLong(String.valueOf(args[1]))));
            return 1L;
        }
        throw new IllegalArgumentException("Unsupported script: " + body);
    }

    private void put(String key, String value, Duration ttl) {
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("A finite positive TTL is required");
        }
        this.strings.put(key, value);
        this.ttls.put(key, ttl);
        this.deadlines.put(key, this.clockMs.get() + ttl.toMillis());
    }

    private String live(String key) {
        Long deadline = this.deadlines.get(key);
        if (deadline != null && deadline <= this.clockMs.get()) {
            this.strings.remove(key);
            this.deadlines.remove(key);
            this.ttls.remove(key);
            return null;
        }
        return this.strings.get(key);
    }

    private void checkAlive() {
        if (this.down) {
            throw new IllegalStateException("Redis unavailable");
        }
    }

}
