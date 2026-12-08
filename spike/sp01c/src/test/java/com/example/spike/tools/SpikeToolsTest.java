package com.example.spike.tools;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SpikeToolsTest {

    @Test
    void nullOperatorThrowsUnsupported() {
        SpikeTools tools = new SpikeTools();

        assertThatThrownBy(() -> tools.calculate(1.0, null, 2.0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不支持的运算符");
    }
}
