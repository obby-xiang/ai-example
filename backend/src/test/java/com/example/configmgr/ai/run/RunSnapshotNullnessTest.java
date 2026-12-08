package com.example.configmgr.ai.run;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * P01-G1 C14：{@link RunSnapshot} 五组可空字段的 null/empty 判定改用
 * {@code CollectionUtils.isEmpty}/{@code MapUtils.isEmpty} 后，presence、不可变空实现、
 * 防御复制与顺序全部保持。
 */
class RunSnapshotNullnessTest {

    @Test
    void nullAndEmptyFieldsKeepPresenceFlagsAndDefensiveCopies() {
        RunSnapshot snapshot = new RunSnapshot();

        snapshot.setMessageJson(null);
        assertThat(snapshot.isMessageJsonPresent()).as("null → present=false").isFalse();
        assertThat(snapshot.getMessageJson()).isEmpty();
        snapshot.setMessageJson(List.of());
        assertThat(snapshot.isMessageJsonPresent()).as("empty → present=true").isTrue();
        assertThat(snapshot.getMessageJson()).isEmpty();
        List<String> messageJson = new ArrayList<>(List.of("a", "b"));
        snapshot.setMessageJson(messageJson);
        messageJson.clear();
        assertThat(snapshot.getMessageJson()).as("源列表后改不影响快照").containsExactly("a", "b");
        assertThatThrownBy(() -> snapshot.getMessageJson().add("c"))
                .isInstanceOf(UnsupportedOperationException.class);

        snapshot.setInFlightToolCalls(null);
        assertThat(snapshot.isInFlightToolCallsPresent()).isFalse();
        assertThat(snapshot.getInFlightToolCalls()).isEmpty();
        snapshot.setInFlightToolCalls(List.of());
        assertThat(snapshot.isInFlightToolCallsPresent()).isTrue();
        PendingToolCall call = new PendingToolCall();
        call.setToolCallId("call-1");
        List<PendingToolCall> inFlight = new ArrayList<>(List.of(call));
        snapshot.setInFlightToolCalls(inFlight);
        inFlight.clear();
        assertThat(snapshot.getInFlightToolCalls()).hasSize(1);
        assertThatThrownBy(() -> snapshot.getInFlightToolCalls().add(new PendingToolCall()))
                .isInstanceOf(UnsupportedOperationException.class);

        snapshot.setContext(null);
        assertThat(snapshot.isContextPresent()).isFalse();
        assertThat(snapshot.getContext()).isEmpty();
        snapshot.setContext(Map.of());
        assertThat(snapshot.isContextPresent()).isTrue();
        assertThat(snapshot.getContext()).isEmpty();
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("k1", "v1");
        context.put("k2", "v2");
        snapshot.setContext(context);
        context.clear();
        assertThat(snapshot.getContext()).containsExactly(Map.entry("k1", "v1"), Map.entry("k2", "v2"));
        assertThatThrownBy(() -> snapshot.getContext().put("k3", "v3"))
                .isInstanceOf(UnsupportedOperationException.class);

        snapshot.setResumedBy(null);
        assertThat(snapshot.isResumedByPresent()).isFalse();
        assertThat(snapshot.getResumedBy()).isEmpty();
        snapshot.setResumedBy(List.of());
        assertThat(snapshot.isResumedByPresent()).isTrue();
        List<String> resumedBy = new ArrayList<>(List.of("r1", "r2"));
        snapshot.setResumedBy(resumedBy);
        resumedBy.clear();
        assertThat(snapshot.getResumedBy()).containsExactly("r1", "r2");
        assertThatThrownBy(() -> snapshot.getResumedBy().add("r3"))
                .isInstanceOf(UnsupportedOperationException.class);

        snapshot.setAssistantMetadata(null);
        assertThat(snapshot.isAssistantMetadataPresent()).isFalse();
        assertThat(snapshot.getAssistantMetadata()).isEmpty();
        snapshot.setAssistantMetadata(Map.of());
        assertThat(snapshot.isAssistantMetadataPresent()).isTrue();
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("m1", 1);
        metadata.put("m2", 2);
        snapshot.setAssistantMetadata(metadata);
        metadata.clear();
        assertThat(snapshot.getAssistantMetadata()).containsExactly(Map.entry("m1", 1), Map.entry("m2", 2));
        assertThatThrownBy(() -> snapshot.getAssistantMetadata().put("m3", 3))
                .isInstanceOf(UnsupportedOperationException.class);
    }

}
