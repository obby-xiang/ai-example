package com.example.configmgr.ai.slot;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TaskSlotsTest {

    @Test
    void nullDefCodesNormalizeToImmutableEmpty() {
        TaskSlots nullCodes = new TaskSlots("EXPORT", null);
        assertThat(nullCodes.defCodes()).isEmpty();
        assertThatThrownBy(() -> nullCodes.defCodes().add("X"))
                .isInstanceOf(UnsupportedOperationException.class);

        List<String> source = new ArrayList<>(List.of("A", "B"));
        TaskSlots copied = new TaskSlots("EXPORT", source);
        source.add("C");
        assertThat(copied.defCodes()).containsExactly("A", "B");
        assertThatThrownBy(() -> copied.defCodes().add("C"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void selectionInitializedSurvivesMapRoundTrip() {
        TaskSlots initialized = new TaskSlots("EXPORT", List.of(), false, true);

        Map<String, Object> map = initialized.toMap();
        TaskSlots restored = TaskSlots.fromValue(map);

        assertThat(map).containsEntry("selectionInitialized", true);
        assertThat(restored.selectionInitialized()).isTrue();
        assertThat(restored.defCodes()).isEmpty();
    }

    @Test
    void uninitializedSlotsDoNotSerializeTheFlag() {
        TaskSlots uninitialized = new TaskSlots("EXPORT", List.of("CURRENCY"));

        assertThat(uninitialized.toMap()).doesNotContainKey("selectionInitialized");
        assertThat(TaskSlots.fromValue(uninitialized.toMap()).selectionInitialized()).isFalse();
    }

    @Test
    void explicitlyEmptyInitializedSlotsAreNotEmpty() {
        TaskSlots explicitEmpty = new TaskSlots(null, List.of(), false, true);

        assertThat(explicitEmpty.isEmpty())
                .as("an explicitly cleared selection is a persisted fact and must not be removed by enrich")
                .isFalse();
        assertThat(new TaskSlots(null, List.of()).isEmpty()).isTrue();
    }

    @Test
    void malformedFlagDefaultsToFalse() {
        TaskSlots restored = TaskSlots.fromValue(
                Map.of("taskType", "EXPORT", "defCodes", List.of("A"), "selectionInitialized", "true"));

        assertThat(restored.selectionInitialized()).isFalse();
        assertThat(restored.defCodes()).containsExactly("A");
    }
}
