package com.example.configmgr.ai.slot;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SlotDefinitionTest {

    @Test
    void nullOptionListsNormalizeToImmutableCopies() {
        SlotDefinition.SlotField threeArg = new SlotDefinition.SlotField("code", "label", false, null);
        assertThat(threeArg.optionValues()).isEmpty();
        assertThat(threeArg.options()).isEmpty();
        assertThatThrownBy(() -> threeArg.optionValues().add("X"))
                .isInstanceOf(UnsupportedOperationException.class);

        SlotDefinition.SlotField canonical = new SlotDefinition.SlotField(
                "code", "label", false, null, null, true);
        assertThat(canonical.optionValues()).isEmpty();
        assertThat(canonical.options()).isEmpty();

        List<String> values = new ArrayList<>(List.of("A", "B"));
        List<SlotDefinition.SlotOption> options = new ArrayList<>(List.of(
                new SlotDefinition.SlotOption("A", "甲"), new SlotDefinition.SlotOption("B", "乙")));
        SlotDefinition.SlotField nonEmpty = new SlotDefinition.SlotField(
                "code", "label", false, values, options);
        values.add("C");
        options.add(new SlotDefinition.SlotOption("C", "丙"));
        assertThat(nonEmpty.optionValues()).containsExactly("A", "B");
        assertThat(nonEmpty.options()).extracting(SlotDefinition.SlotOption::value)
                .containsExactly("A", "B");
        assertThatThrownBy(() -> nonEmpty.options().add(new SlotDefinition.SlotOption("C", "丙")))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
