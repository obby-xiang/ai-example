package com.example.configmgr.ai.config;

import com.example.configmgr.ai.config.db.AiProvider;
import com.example.configmgr.ai.config.db.AiProviderModel;
import org.junit.jupiter.api.Test;
import org.springframework.lang.NonNull;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiConfigSnapshotNullnessTest {

    @Test
    void configSnapshotRejectsNullComponentsAndUsesSpringNonNull() throws Exception {
        assertThat(AiConfigService.ConfigSnapshot.class.getDeclaredField("providers")
                .isAnnotationPresent(NonNull.class)).isTrue();
        assertThat(AiConfigService.ConfigSnapshot.class.getDeclaredField("models")
                .isAnnotationPresent(NonNull.class)).isTrue();
        assertThat(AiConfigService.ConfigSnapshot.class.getDeclaredField("settings")
                .isAnnotationPresent(NonNull.class)).isTrue();

        assertThatThrownBy(() -> new AiConfigService.ConfigSnapshot(1L, null, List.of(), Map.of()))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new AiConfigService.ConfigSnapshot(1L, List.of(), null, Map.of()))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new AiConfigService.ConfigSnapshot(1L, List.of(), List.of(), null))
                .isInstanceOf(NullPointerException.class);

        List<AiProvider> providers = new ArrayList<>();
        providers.add(new AiProvider());
        Map<String, String> settings = new LinkedHashMap<>();
        settings.put("k", "v");
        AiConfigService.ConfigSnapshot snapshot = new AiConfigService.ConfigSnapshot(1L, providers,
                List.of(new AiProviderModel()), settings);
        providers.clear();
        settings.put("k2", "v2");
        assertThat(snapshot.providers()).hasSize(1);
        assertThat(snapshot.settings()).containsOnlyKeys("k");
        assertThatThrownBy(() -> snapshot.providers().add(new AiProvider()))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
