package com.example.configmgr.export.filter;

import com.example.configmgr.config.AppProperties;
import com.example.configmgr.job.service.JobHeartbeatRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExportJobInputStoreTest {

    @Test
    void freezesCompleteInputAndRenewsWithJobHeartbeat() {
        ExportFilterRedisFake fake = new ExportFilterRedisFake();
        AppProperties properties = new AppProperties();
        properties.getJob().setMaxExecutionTime(Duration.ofMinutes(10));
        ExportJobInputStore store = new ExportJobInputStore(fake.redis, properties);
        ExportJobInputStore otherInstance = new ExportJobInputStore(fake.redis, properties);
        ExportFilterDraftStore.Draft confirmed = new ExportFilterDraftStore.Draft(List.of(
                item("CURRENCY", "CNY"),
                item("DOC_TYPE", "PURCHASE")), 7L);
        Duration expectedTtl = JobHeartbeatRegistry.runnerActiveTtlFor(Duration.ofMinutes(10));

        ExportJobInput frozen = store.freeze(1L, 101L, 501L, 42L, confirmed, false);

        assertThat(frozen.taskId()).isEqualTo(42L);
        assertThat(frozen.items()).containsExactly(item("CURRENCY", "CNY"), item("DOC_TYPE", "PURCHASE"));
        assertThat(frozen.revision()).isEqualTo(7L);
        assertThat(frozen.fingerprint()).startsWith("sha256:").hasSize(71);
        assertThat(otherInstance.read(1L, 101L, 501L)).isEqualTo(frozen);
        assertThat(otherInstance.readFrozen(1L, 101L, 501L))
                .isEqualTo(new ExportJobInputStore.Frozen(frozen, false));
        assertThat(store.read(2L, 101L, 501L)).isNull();
        assertThat(store.read(1L, 102L, 501L)).isNull();
        assertThat(store.read(1L, 101L, 502L)).isNull();
        assertThat(fake.ttls.values()).containsExactly(expectedTtl);
        assertThat(fake.permanentKeys()).isEmpty();

        fake.advance(expectedTtl.minusMinutes(5));
        store.renew(1L, 101L, 501L);
        fake.advance(expectedTtl.minusMinutes(5));

        assertThat(otherInstance.read(1L, 101L, 501L)).isEqualTo(frozen);
        assertThat(fake.ttls.values()).containsExactly(expectedTtl);

        fake.goDown();
        assertThatThrownBy(() -> store.read(1L, 101L, 501L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Failed to read export job input");
        fake.heal();
        fake.corruptAll("null");
        assertThatThrownBy(() -> store.read(1L, 101L, 501L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Cannot parse export job input");
    }

    @Test
    void freezeIsIdempotentAndRejectsDifferentSnapshot() {
        ExportFilterRedisFake fake = new ExportFilterRedisFake();
        ExportJobInputStore store = new ExportJobInputStore(fake.redis, new AppProperties());
        ExportFilterDraftStore.Draft confirmed = new ExportFilterDraftStore.Draft(
                List.of(item("CURRENCY", "CNY")), 3L);

        ExportJobInput first = store.freeze(1L, 101L, 501L, 42L, confirmed, false);
        ExportJobInput repeated = store.freeze(1L, 101L, 501L, 42L, confirmed, false);

        assertThat(repeated).isEqualTo(first);
        ExportFilterDraftStore.Draft changed = new ExportFilterDraftStore.Draft(
                List.of(item("CURRENCY", "USD")), 4L);
        assertThatThrownBy(() -> store.freeze(1L, 101L, 501L, 42L, changed, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Failed to freeze export job input");
        assertThat(store.read(1L, 101L, 501L)).isEqualTo(first);
        assertThatThrownBy(() -> first.items().add(item("DOC_TYPE", "SALES")))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> first.items().getFirst().conditions().put("code", Map.of()))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void sameTaskAndItemsRemainIdempotentAcrossRevisions() {
        ExportFilterRedisFake fake = new ExportFilterRedisFake();
        ExportJobInputStore store = new ExportJobInputStore(fake.redis, new AppProperties());
        ExportFilterDraftStore.Draft firstDraft = new ExportFilterDraftStore.Draft(
                List.of(item("CURRENCY", "CNY")), 3L);
        ExportFilterDraftStore.Draft sameItemsWithAnotherRevision = new ExportFilterDraftStore.Draft(
                List.of(item("CURRENCY", "CNY")), 99L);

        ExportJobInput first = store.freeze(1L, 101L, 501L, 42L, firstDraft, false);
        ExportJobInput repeated = store.freeze(1L, 101L, 501L, 42L, sameItemsWithAnotherRevision, false);

        assertThat(repeated).isEqualTo(first);
        assertThat(repeated.revision()).isEqualTo(3L);
        assertThat(store.read(1L, 101L, 501L)).isEqualTo(first);
    }

    @Test
    void deletesFrozenInputAtTerminalCleanup() {
        ExportFilterRedisFake fake = new ExportFilterRedisFake();
        ExportJobInputStore store = new ExportJobInputStore(fake.redis, new AppProperties());
        ExportFilterDraftStore.Draft confirmed = new ExportFilterDraftStore.Draft(
                List.of(item("CURRENCY", "CNY")), 1L);
        store.freeze(1L, 101L, 501L, 42L, confirmed, false);

        store.delete(1L, 101L, 501L);
        store.delete(1L, 101L, 501L);

        assertThat(store.read(1L, 101L, 501L)).isNull();
        assertThat(fake.strings).isEmpty();
        assertThat(fake.permanentKeys()).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void deepFreezesNestedConditionsWithoutChangingReadSemantics() {
        ExportFilterRedisFake fake = new ExportFilterRedisFake();
        ExportJobInputStore store = new ExportJobInputStore(fake.redis, new AppProperties());
        ExportJobInputStore otherInstance = new ExportJobInputStore(fake.redis, new AppProperties());
        List<Object> values = new ArrayList<>(Arrays.asList("CNY", "USD", null));
        String[] aliases = {"RMB", null};
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("fieldCode", "code");
        field.put("operator", "IN");
        field.put("values", values);
        field.put("aliases", aliases);
        field.put("optional", null);
        List<Map<String, Object>> fields = new ArrayList<>();
        fields.add(field);
        Map<String, Object> conditions = new LinkedHashMap<>();
        conditions.put("fields", fields);
        ExportFilterDraftStore.Draft confirmed = new ExportFilterDraftStore.Draft(
                List.of(new ExportJobInput.Item("CURRENCY", conditions)), 9L);
        ExportJobInput frozen = store.freeze(1L, 101L, 501L, 42L, confirmed, false);
        String originalFingerprint = frozen.fingerprint();

        values.add("EUR");
        aliases[0] = "CHANGED";
        field.put("operator", "EQ");
        fields.clear();
        conditions.put("fields", List.of());

        Map<String, Object> expectedField = new LinkedHashMap<>();
        expectedField.put("fieldCode", "code");
        expectedField.put("operator", "IN");
        expectedField.put("values", Arrays.asList("CNY", "USD", null));
        expectedField.put("aliases", Arrays.asList("RMB", null));
        expectedField.put("optional", null);
        Map<String, Object> expectedConditions = Map.of("fields", List.of(expectedField));
        ExportJobInput persisted = otherInstance.read(1L, 101L, 501L);
        assertThat(persisted.fingerprint()).isEqualTo(originalFingerprint);
        assertThat(persisted.items().getFirst().conditions()).isEqualTo(expectedConditions);
        assertThat(frozen.items().getFirst().conditions()).isEqualTo(expectedConditions);

        List<Object> frozenFields = (List<Object>) frozen.items().getFirst().conditions().get("fields");
        Map<String, Object> frozenField = (Map<String, Object>) frozenFields.getFirst();
        List<Object> frozenValues = (List<Object>) frozenField.get("values");
        List<Object> frozenAliases = (List<Object>) frozenField.get("aliases");
        assertThatThrownBy(() -> frozenFields.add(Map.of())).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> frozenField.put("operator", "EQ")).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> frozenValues.add("EUR")).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> frozenAliases.add("OTHER")).isInstanceOf(UnsupportedOperationException.class);

        ExportJobInput repeated = store.freeze(1L, 101L, 501L, 42L, confirmed, false);
        assertThat(repeated.fingerprint()).isEqualTo(originalFingerprint);
        assertThat(repeated).isEqualTo(persisted);
    }

    @Test
    void persistsConditionsDroppedForAllFourStates() {
        assertDroppedRoundTrip(List.of(), false);
        assertDroppedRoundTrip(List.of(), true);
        assertDroppedRoundTrip(List.of(item("CURRENCY", "CNY")), true);
        assertDroppedRoundTrip(List.of(item("CURRENCY", "CNY")), false);
    }

    @Test
    void readFailsClosedWhenConditionsDroppedIsMissingOrNotBoolean() {
        ExportFilterRedisFake fake = new ExportFilterRedisFake();
        ExportJobInputStore store = new ExportJobInputStore(fake.redis, new AppProperties());
        ExportFilterDraftStore.Draft confirmed = new ExportFilterDraftStore.Draft(
                List.of(item("CURRENCY", "CNY")), 3L);
        store.freeze(1L, 101L, 501L, 42L, confirmed, true);
        String key = fake.strings.keySet().iterator().next();
        String raw = fake.strings.get(key);

        fake.strings.put(key, raw.replace("\"conditionsDropped\":true", "\"conditionsDropped\":\"true\""));
        assertThatThrownBy(() -> store.readFrozen(1L, 101L, 501L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("conditionsDropped");
        fake.strings.put(key, raw.replace(",\"conditionsDropped\":true", ""));
        assertThatThrownBy(() -> store.readFrozen(1L, 101L, 501L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("conditionsDropped");
        fake.strings.put(key, raw.replace("\"conditionsDropped\":true", "\"conditionsDropped\":1"));
        assertThatThrownBy(() -> store.readFrozen(1L, 101L, 501L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("conditionsDropped");
    }

    @Test
    void rejectsNullConditionMapKeyInsteadOfCoercingItToString() {
        ExportFilterRedisFake fake = new ExportFilterRedisFake();
        ExportJobInputStore store = new ExportJobInputStore(fake.redis, new AppProperties());
        Map<String, Object> conditions = new LinkedHashMap<>();
        conditions.put(null, "x");
        ExportFilterDraftStore.Draft confirmed = new ExportFilterDraftStore.Draft(
                List.of(new ExportJobInput.Item("CURRENCY", conditions)), 1L);

        assertThatThrownBy(() -> store.freeze(1L, 101L, 501L, 42L, confirmed, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Failed to");
    }

    @Test
    void sameItemsWithDifferentDroppedFlagRejectRefreeze() {
        ExportFilterRedisFake fake = new ExportFilterRedisFake();
        ExportJobInputStore store = new ExportJobInputStore(fake.redis, new AppProperties());
        ExportFilterDraftStore.Draft confirmed = new ExportFilterDraftStore.Draft(
                List.of(item("CURRENCY", "CNY")), 3L);
        store.freeze(1L, 101L, 501L, 42L, confirmed, false);

        assertThatThrownBy(() -> store.freeze(1L, 101L, 501L, 42L, confirmed, true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Failed to freeze export job input");
    }

    private static void assertDroppedRoundTrip(List<ExportJobInput.Item> items, boolean dropped) {
        ExportFilterRedisFake fake = new ExportFilterRedisFake();
        ExportJobInputStore store = new ExportJobInputStore(fake.redis, new AppProperties());
        ExportJobInputStore otherInstance = new ExportJobInputStore(fake.redis, new AppProperties());
        ExportJobInput frozen = store.freeze(1L, 101L, 501L, 42L,
                new ExportFilterDraftStore.Draft(items, 5L), dropped);

        assertThat(frozen.items()).isEqualTo(items);
        assertThat(otherInstance.read(1L, 101L, 501L)).isEqualTo(frozen);
        assertThat(otherInstance.readFrozen(1L, 101L, 501L))
                .isEqualTo(new ExportJobInputStore.Frozen(frozen, dropped));
    }

    private static ExportJobInput.Item item(String defCode, String value) {
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("fieldCode", "code");
        field.put("operator", "EQ");
        field.put("value", value);
        return new ExportJobInput.Item(defCode, Map.of("fields", List.of(field)));
    }

}
