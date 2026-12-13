package com.example.configmgr.ai.run;

import com.example.configmgr.ai.fact.PendingStatus;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B3a：恢复视图的集合/Map null 归一行为。
 */
class RecoveryViewTest {

    @Test
    void constructorNormalizesNullCollections() {
        RecoveryView view = new RecoveryView(RecoveryOutcome.READY, null, "conv-view", "run-view",
                1L, null, null, null);

        assertThat(view.messages()).isEqualTo(List.of());
        assertThat(view.scene()).isEqualTo(Map.of());
        assertThat(view.pendingCards()).isEqualTo(List.of());
        assertThatThrownBy(() -> view.messages().add(Map.of()))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> view.scene().put("key", "value"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> view.pendingCards()
                .add(new RecoveryCardView("card-view", "TOOL", PendingStatus.PENDING, "run-view", 1)))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
