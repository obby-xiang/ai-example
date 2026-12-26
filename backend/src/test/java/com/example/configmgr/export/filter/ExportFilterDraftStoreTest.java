package com.example.configmgr.export.filter;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
            ExportFilterDraftStore.Draft first = store.write("session-1", "run-1", firstItems);
            ExportFilterDraftStore.Draft revised = store.write("session-1", "run-1", revisedItems);

            assertThat(first.revision()).isEqualTo(1L);
            assertThat(first.items()).containsExactlyElementsOf(firstItems);
            assertThat(revised.revision()).isEqualTo(2L);
            assertThat(revised.items()).containsExactlyElementsOf(revisedItems);
            assertThat(otherInstance.read("session-1", "run-1")).isEqualTo(revised);
            assertThat(store.read("session-1", "run-2")).isNull();
            assertThat(store.read("session-2", "run-1")).isNull();
            assertThat(fake.ttls.values()).containsExactly(Duration.ofMinutes(125));
            assertThat(fake.permanentKeys()).isEmpty();
        }
    }

    @Test
    void emptyItemsRemainAnArrayAcrossRevisions() throws Exception {
        ExportFilterRedisFake fake = new ExportFilterRedisFake();
        ExportFilterDraftStore store = new ExportFilterDraftStore(fake.redis, new AiProperties());

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            ExportFilterDraftStore.Draft first = store.write("session-1", "run-1", List.of());
            ExportFilterDraftStore.Draft revised = store.write("session-1", "run-1", List.of());

            assertThat(first.revision()).isEqualTo(1L);
            assertThat(revised.revision()).isEqualTo(2L);
            assertThat(revised.items()).isEmpty();
            assertThat(store.read("session-1", "run-1")).isEqualTo(revised);
            String raw = fake.strings.values().iterator().next();
            assertThat(AiJsonUtils.OBJECT_MAPPER.readTree(raw).path("items").isArray()).isTrue();
        }
    }

    @Test
    void confirmCopiesDraftToConfirmedWithSameTenantUserTagAndNoFence() throws Exception {
        ExportFilterRedisFake fake = new ExportFilterRedisFake();
        AiProperties properties = new AiProperties();
        properties.setSessionTtl(Duration.ofMinutes(5));
        ExportFilterDraftStore store = new ExportFilterDraftStore(fake.redis, properties);
        List<ExportJobInput.Item> items = List.of(item("CURRENCY", "CNY"));

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            store.write("session-1", "run-1", items);
            ExportFilterDraftStore.Draft confirmed = store.confirm("session-1", "run-1", "tool-1");

            assertThat(confirmed).isEqualTo(new ExportFilterDraftStore.Draft(items, 1L));
            assertThat(store.readConfirmed("run-1", "tool-1")).isEqualTo(confirmed);
            assertThat(store.readLatestConfirmed(7L)).isNull();
            assertThat(fake.ttls)
                    .containsEntry(ExportFilterDraftStore.draftKey("session-1", "run-1"), Duration.ofMinutes(125))
                    .containsEntry(ExportFilterDraftStore.confirmedKey("run-1", "tool-1"), Duration.ofMinutes(125))
                    .doesNotContainKey(ExportFilterDraftStore.latestKey(7L));
            List<String> keys = fake.confirmScriptKeys.getFirst();
            assertThat(keys).containsExactly(
                    ExportFilterDraftStore.draftKey("session-1", "run-1"),
                    ExportFilterDraftStore.confirmedKey("run-1", "tool-1"));
            assertThat(keys).allSatisfy(key -> assertThat(hashTag(key)).isEqualTo("{1:101}"));
            JsonNode confirmedNode = AiJsonUtils.OBJECT_MAPPER.readTree(fake.strings.get(keys.get(1)));
            assertThat(confirmedNode.has("confirmationFence")).isFalse();
            assertThat(fake.permanentKeys()).isEmpty();
        }
    }

    @Test
    void confirmReturnsNullWhenDraftIsMissingOrUnreadable() {
        ExportFilterRedisFake fake = new ExportFilterRedisFake();
        ExportFilterDraftStore store = new ExportFilterDraftStore(fake.redis, new AiProperties());

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            assertThat(store.confirm("session-1", "run-1", "tool-1")).isNull();

            fake.seedString(ExportFilterDraftStore.draftKey("session-1", "run-1"), "not-json", Duration.ofMinutes(10));
            assertThat(store.confirm("session-1", "run-1", "tool-1")).isNull();
            assertThat(fake.strings).doesNotContainKey(ExportFilterDraftStore.confirmedKey("run-1", "tool-1"));
        }
    }

    @Test
    void readLatestConfirmedReturnsItemsOnlyFromValidLatestProjection() {
        ExportFilterRedisFake fake = new ExportFilterRedisFake();
        ExportFilterDraftStore store = new ExportFilterDraftStore(fake.redis, new AiProperties());
        List<ExportJobInput.Item> items = List.of(item("CURRENCY", "CNY"), item("DOC_TYPE", "PURCHASE"));

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            assertThat(store.readLatestConfirmed(7L)).isNull();
            fake.seedString(ExportFilterDraftStore.latestKey(7L),
                    latestJson(items, 2L, "run-1", "tool-1", 3L), Duration.ofMinutes(30));

            assertThat(store.readLatestConfirmed(7L)).isEqualTo(items);
        }
    }

    @Test
    void readLatestConfirmedRejectsCorruptOrIncompleteLatest() {
        ExportFilterRedisFake fake = new ExportFilterRedisFake();
        ExportFilterDraftStore store = new ExportFilterDraftStore(fake.redis, new AiProperties());

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            String latestKey = ExportFilterDraftStore.latestKey(7L);
            fake.seedString(latestKey, "{\"items\":[]}", Duration.ofMinutes(30));
            assertThatThrownBy(() -> store.readLatestConfirmed(7L))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Cannot parse latest confirmed export filter draft");

            fake.seedString(latestKey, latestJson(List.of(), 1L, "run-1", "tool-1", 0L), Duration.ofMinutes(30));
            assertThatThrownBy(() -> store.readLatestConfirmed(7L))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Cannot parse latest confirmed export filter draft");
        }
    }

    @Test
    void emptyLatestItemsStayAnArrayAndReadAsEmptyList() throws Exception {
        ExportFilterRedisFake fake = new ExportFilterRedisFake();
        ExportFilterDraftStore store = new ExportFilterDraftStore(fake.redis, new AiProperties());

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            String raw = latestJson(List.of(), 1L, "run-1", "tool-1", 1L);
            fake.seedString(ExportFilterDraftStore.latestKey(7L), raw, Duration.ofMinutes(30));

            assertThat(store.readLatestConfirmed(7L)).isEmpty();
            JsonNode node = AiJsonUtils.OBJECT_MAPPER.readTree(raw);
            assertThat(node.path("items").isArray()).isTrue();
            assertThat(node.path("sequence").asLong()).isEqualTo(1L);
            assertThat(node.path("ownerRunId").asText()).isEqualTo("run-1");
            assertThat(node.path("ownerToolCallId").asText()).isEqualTo("tool-1");
            assertThat(node.path("revision").asText()).isEqualTo("1");
        }
    }

    @Test
    void exportFilterKeysUseTenantUserTagAndAreIsolatedByIdentity() {
        ExportFilterRedisFake fake = new ExportFilterRedisFake();
        ExportFilterDraftStore store = new ExportFilterDraftStore(fake.redis, new AiProperties());

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            store.write("session-1", "run-1", List.of(item("CURRENCY", "CNY")));
            store.confirm("session-1", "run-1", "tool-1");
            fake.seedString(ExportFilterDraftStore.latestKey(7L),
                    latestJson(List.of(item("CURRENCY", "CNY")), 1L, "run-1", "tool-1", 1L), Duration.ofMinutes(30));
            assertThat(ExportFilterDraftStore.draftKey("session-1", "run-1")).contains("{1:101}");
            assertThat(ExportFilterDraftStore.confirmedKey("run-1", "tool-1")).contains("{1:101}");
            assertThat(ExportFilterDraftStore.latestKey(7L)).contains("{1:101}");
            assertThat(store.readLatestConfirmed(7L)).isNotNull();

            try (RequestContextUtils.SafeCloseable other = RequestContextUtils.useContext(2L, 202L)) {
                assertThat(ExportFilterDraftStore.draftKey("session-1", "run-1")).contains("{2:202}");
                assertThat(ExportFilterDraftStore.confirmedKey("run-1", "tool-1")).contains("{2:202}");
                assertThat(ExportFilterDraftStore.latestKey(7L)).contains("{2:202}");
                assertThat(store.readLatestConfirmed(7L)).isNull();
                assertThat(store.readConfirmed("run-1", "tool-1")).isNull();
            }
        }
    }

    @Test
    void deleteConfirmedCasNeverDeletesANewerLatestOrAnotherTask() {
        ExportFilterRedisFake fake = new ExportFilterRedisFake();
        ExportFilterDraftStore store = new ExportFilterDraftStore(fake.redis, new AiProperties());
        List<ExportJobInput.Item> samePayload = List.of(item("CURRENCY", "CNY"));

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            store.write("session-1", "run-1", samePayload);
            store.confirm("session-1", "run-1", "tool-1");
            store.write("session-1", "run-2", samePayload);
            store.confirm("session-1", "run-2", "tool-2");
            store.write("session-1", "run-3", samePayload);
            store.confirm("session-1", "run-3", "tool-3");
            fake.seedString(ExportFilterDraftStore.latestKey(7L),
                    latestJson(samePayload, 1L, "run-2", "tool-2", 2L), Duration.ofMinutes(30));
            fake.seedString(ExportFilterDraftStore.latestKey(8L),
                    latestJson(samePayload, 1L, "run-3", "tool-3", 1L), Duration.ofMinutes(30));

            store.deleteConfirmed("run-1", "tool-1", 7L);

            assertThat(store.readConfirmed("run-1", "tool-1")).isNull();
            assertThat(store.readLatestConfirmed(7L)).isEqualTo(samePayload);
            assertThat(store.readConfirmed("run-2", "tool-2")).isNotNull();

            store.deleteConfirmed("run-1", "tool-1", 8L);

            assertThat(store.readLatestConfirmed(8L)).isEqualTo(samePayload);
            assertThat(store.readConfirmed("run-3", "tool-3")).isNotNull();

            store.deleteConfirmed("run-2", "tool-2", 7L);

            assertThat(store.readLatestConfirmed(7L)).isNull();
            assertThat(store.readLatestConfirmed(8L)).isEqualTo(samePayload);
            assertThat(store.readConfirmed("run-2", "tool-2")).isNull();
            assertThat(store.readConfirmed("run-3", "tool-3")).isNotNull();
            assertThat(fake.permanentKeys()).isEmpty();
        }
    }

    @Test
    void deletesDraftAndConfirmationByTheirOwners() {
        ExportFilterRedisFake fake = new ExportFilterRedisFake();
        ExportFilterDraftStore store = new ExportFilterDraftStore(fake.redis, new AiProperties());

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            store.write("session-1", "run-1", List.of(item("CURRENCY", "CNY")));
            store.confirm("session-1", "run-1", "tool-1");
            fake.seedString(ExportFilterDraftStore.latestKey(7L),
                    latestJson(List.of(item("CURRENCY", "CNY")), 1L, "run-1", "tool-1", 1L), Duration.ofMinutes(30));

            store.delete("session-1", "run-1");
            assertThat(store.read("session-1", "run-1")).isNull();
            assertThat(store.readConfirmed("run-1", "tool-1")).isNotNull();
            assertThat(store.readLatestConfirmed(7L)).isNotNull();

            store.deleteConfirmed("run-1", "tool-1", 7L);
            store.deleteConfirmed("run-1", "tool-1", 7L);
            assertThat(store.readConfirmed("run-1", "tool-1")).isNull();
            assertThat(store.readLatestConfirmed(7L)).isNull();
            assertThat(fake.strings).isEmpty();
            assertThat(fake.permanentKeys()).isEmpty();
        }
    }

    @Test
    void confirmedAndLatestShareFiniteContentTtlAndExpire() {
        ExportFilterRedisFake fake = new ExportFilterRedisFake();
        AiProperties properties = new AiProperties();
        properties.setSessionTtl(Duration.ofMinutes(5));
        ExportFilterDraftStore store = new ExportFilterDraftStore(fake.redis, properties);
        List<ExportJobInput.Item> items = List.of(item("CURRENCY", "CNY"));

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            store.write("session-1", "run-1", items);
            store.confirm("session-1", "run-1", "tool-1");
            fake.seedString(ExportFilterDraftStore.latestKey(7L),
                    latestJson(items, 1L, "run-1", "tool-1", 1L), Duration.ofMinutes(125));

            assertThat(fake.ttls.values()).containsOnly(Duration.ofMinutes(125));
            assertThat(fake.permanentKeys()).isEmpty();

            fake.advance(Duration.ofMinutes(126));

            assertThat(store.read("session-1", "run-1")).isNull();
            assertThat(store.readConfirmed("run-1", "tool-1")).isNull();
            assertThat(store.readLatestConfirmed(7L)).isNull();
            assertThat(fake.liveEntries()).isEmpty();
        }
    }

    @Test
    void failsClosedWhenStorageCannotBeReadOrPayloadIsCorrupt() {
        ExportFilterRedisFake fake = new ExportFilterRedisFake();
        ExportFilterDraftStore store = new ExportFilterDraftStore(fake.redis, new AiProperties());

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            store.write("session-1", "run-1", List.of(item("CURRENCY", "CNY")));
            store.confirm("session-1", "run-1", "tool-1");
            fake.seedString(ExportFilterDraftStore.latestKey(7L),
                    latestJson(List.of(item("CURRENCY", "CNY")), 1L, "run-1", "tool-1", 1L), Duration.ofMinutes(30));
            fake.goDown();

            assertThatThrownBy(() -> store.read("session-1", "run-1"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Failed to read export filter draft");
            assertThatThrownBy(() -> store.readConfirmed("run-1", "tool-1"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Failed to read confirmed export filter draft");
            assertThatThrownBy(() -> store.readLatestConfirmed(7L))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Failed to read latest confirmed export filter draft");
            assertThatThrownBy(() -> store.confirm("session-1", "run-1", "tool-1"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Failed to confirm export filter draft");

            fake.heal();
            fake.corruptAll("null");
            assertThatThrownBy(() -> store.read("session-1", "run-1"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Cannot parse export filter draft");
            assertThatThrownBy(() -> store.readConfirmed("run-1", "tool-1"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Cannot parse confirmed export filter draft");
            assertThatThrownBy(() -> store.readLatestConfirmed(7L))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Cannot parse latest confirmed export filter draft");
        }
    }

    private static String latestJson(List<ExportJobInput.Item> items, long revision, String ownerRunId,
                                     String ownerToolCallId, long sequence) {
        ObjectNode node = AiJsonUtils.OBJECT_MAPPER.createObjectNode();
        node.set("items", AiJsonUtils.OBJECT_MAPPER.valueToTree(items));
        node.put("revision", String.valueOf(revision));
        node.put("sequence", sequence);
        node.put("ownerRunId", ownerRunId);
        node.put("ownerToolCallId", ownerToolCallId);
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(node);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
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

    private static final ObjectMapper MAPPER = AiJsonUtils.OBJECT_MAPPER;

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
        when(this.redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenAnswer(invocation -> execute(invocation.getArgument(0), invocation.getArgument(1),
                        invocation.getArguments()));
        when(this.redis.delete(anyString())).thenAnswer(invocation -> {
            checkAlive();
            return removeKey(invocation.getArgument(0));
        });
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
    }

    List<String> permanentKeys() {
        return this.strings.keySet().stream().filter(key -> !this.deadlines.containsKey(key)).toList();
    }

    void advance(Duration duration) {
        this.clockMs.addAndGet(duration.toMillis());
        for (Map.Entry<String, Long> entry : List.copyOf(this.deadlines.entrySet())) {
            if (entry.getValue() <= this.clockMs.get()) {
                removeKey(entry.getKey());
            }
        }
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

    void seedString(String key, String raw, Duration ttl) {
        put(key, raw, ttl);
    }

    Map<String, String> liveEntries() {
        return Map.copyOf(this.strings);
    }

    private synchronized Object execute(RedisScript<?> script, List<String> keys, Object[] invocationArgs)
            throws Exception {
        checkAlive();
        String body = script.getScriptAsString();
        Object[] args = java.util.Arrays.copyOfRange(invocationArgs, 2, invocationArgs.length);
        if (body.contains("EXPORT_DRAFT_CONFIRM")) {
            this.confirmScriptCalls.incrementAndGet();
            this.confirmScriptKeys.add(List.copyOf(keys));
            return confirm(keys, args);
        }
        if (body.contains("EXPORT_DRAFT_DELETE_CONFIRMED")) {
            return deleteConfirmed(keys, args);
        }
        String key = keys.getFirst();
        if (body.contains("EXPORT_JOB_FREEZE")) {
            if (live(key) != null) {
                return 0L;
            }
            put(key, String.valueOf(args[0]), Duration.ofMillis(Long.parseLong(String.valueOf(args[1]))));
            return 1L;
        }
        if (body.contains("EXPORT_DRAFT_WRITE")) {
            String current = live(key);
            long revision = current == null ? 1L
                    : MAPPER.readValue(current, ExportFilterDraftStore.Draft.class).revision() + 1L;
            List<ExportJobInput.Item> items = MAPPER.readValue(String.valueOf(args[0]), new TypeReference<>() {
            });
            ObjectNode written = MAPPER.createObjectNode();
            written.set("items", MAPPER.valueToTree(items));
            written.put("revision", String.valueOf(revision));
            put(key, MAPPER.writeValueAsString(written), Duration.ofMillis(Long.parseLong(String.valueOf(args[1]))));
            return revision;
        }
        throw new IllegalArgumentException("Unsupported script: " + body);
    }

    private Object confirm(List<String> keys, Object[] args) throws Exception {
        String source = live(keys.get(0));
        if (source == null) {
            return null;
        }
        JsonNode draft;
        try {
            draft = MAPPER.readTree(source);
        } catch (Exception ex) {
            return null;
        }
        if (draft == null || !draft.isObject() || !draft.hasNonNull("items") || !draft.hasNonNull("revision")) {
            return null;
        }
        Duration ttl = Duration.ofMillis(Long.parseLong(String.valueOf(args[0])));
        put(keys.get(1), source, ttl);
        this.ttls.put(keys.get(0), ttl);
        this.deadlines.put(keys.get(0), this.clockMs.get() + ttl.toMillis());
        return source;
    }

    private Object deleteConfirmed(List<String> keys, Object[] args) throws Exception {
        String confirmedKey = keys.get(0);
        String latestKey = keys.get(1);
        String ownerRunId = String.valueOf(args[0]);
        String ownerToolCallId = String.valueOf(args[1]);
        long removed = 0L;
        String latestRaw = live(latestKey);
        if (latestRaw != null) {
            JsonNode latest = MAPPER.readTree(latestRaw);
            if (ownerRunId.equals(latest.path("ownerRunId").asText(null))
                    && ownerToolCallId.equals(latest.path("ownerToolCallId").asText(null))) {
                removeKey(latestKey);
                removed = 1L;
            }
        }
        removeKey(confirmedKey);
        return removed;
    }

    private boolean removeKey(String key) {
        this.deadlines.remove(key);
        this.ttls.remove(key);
        return this.strings.remove(key) != null;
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
