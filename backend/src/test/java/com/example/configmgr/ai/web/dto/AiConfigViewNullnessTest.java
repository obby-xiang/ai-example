package com.example.configmgr.ai.web.dto;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.lang.NonNull;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiConfigViewNullnessTest {

    @Test
    void fetchModelsViewRejectsNullModelsAndKeepsJsonShape() throws Exception {
        assertThat(FetchModelsView.class.getDeclaredField("models")
                .isAnnotationPresent(NonNull.class)).isTrue();

        assertThatThrownBy(() -> new FetchModelsView(true, null, false, null, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new FetchModelsView(true, java.util.Arrays.asList("a", null), false, null, null))
                .isInstanceOf(NullPointerException.class);

        FetchModelsView view = new FetchModelsView(true, List.of("a", "b"), false, null, null);
        assertThat(view.models()).containsExactly("a", "b");
        assertThatThrownBy(() -> view.models().add("c")).isInstanceOf(UnsupportedOperationException.class);

        JsonNode json = AiJsonUtils.OBJECT_MAPPER.readTree(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(view));
        assertThat(json.get("ok").asBoolean()).isTrue();
        assertThat(json.get("models").isArray()).isTrue();
        assertThat(json.get("models")).hasSize(2);
        assertThat(json.get("cached").asBoolean()).isFalse();
    }

    @Test
    void providerViewRejectsNullModelsAndKeepsJsonShape() throws Exception {
        assertThat(ProviderView.class.getDeclaredField("models")
                .isAnnotationPresent(NonNull.class)).isTrue();

        assertThatThrownBy(() -> new ProviderView(1L, "p", "P", "OPENAI_COMPAT",
                "https://api.deepseek.com", "/chat/completions", "/models", true, null, "DB", "OK", "DB",
                true, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ProviderView(1L, "p", "P", "OPENAI_COMPAT",
                "https://api.deepseek.com", "/chat/completions", "/models", true, null, "DB", "OK", "DB",
                true, java.util.Arrays.asList(new ModelView(1L, "m", "m", true, false, null, null, true, false, 0), null)))
                .isInstanceOf(NullPointerException.class);

        ProviderView view = new ProviderView(1L, "p", "P", "OPENAI_COMPAT",
                "https://api.deepseek.com", "/chat/completions", "/models", true, "ab12", "DB", "OK", "DB",
                true, List.of(new ModelView(1L, "m", "m", true, false, null, null, true, false, 0)));
        JsonNode json = AiJsonUtils.OBJECT_MAPPER.readTree(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(view));
        assertThat(json.get("models").isArray()).isTrue();
        assertThat(json.get("models")).hasSize(1);
        assertThat(json.get("keyCipher")).isNull();
        assertThat(json.get("apiKey")).isNull();
        assertThat(view.toString()).doesNotContain("ab12").doesNotContain("cipher");
    }
}
