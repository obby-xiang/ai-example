package com.example.configmgr.ai.config;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * R1：会话口子 / 内容 TTL 的派生口径（默认 24h / 26h，合法较小口子仍固定 +2h，不新增配置面）。
 */
class AiPropertiesSessionTtlGuardTest {

    @Test
    void defaultGateIsTwentyFourHoursAndContentIsTwentySixHours() {
        AiProperties properties = new AiProperties();

        assertThat(properties.getEffectiveSessionTtl()).isEqualTo(Duration.ofHours(24));
        assertThat(properties.getEffectiveSessionContentTtl()).isEqualTo(Duration.ofHours(26));
        assertThat(AiProperties.SESSION_CONTENT_GRACE).isEqualTo(Duration.ofHours(2));
    }

    @Test
    void smallerConfiguredGateStillDerivesContentWithFixedTwoHourGrace() {
        AiProperties properties = new AiProperties();
        properties.setSessionTtl(Duration.ofHours(6));

        assertThat(properties.getEffectiveSessionTtl()).isEqualTo(Duration.ofHours(6));
        assertThat(properties.getEffectiveSessionContentTtl()).isEqualTo(Duration.ofHours(8));
    }

    @Test
    void oversizedConfiguredGateIsStillCappedBeforeAddingTheGrace() {
        AiProperties properties = new AiProperties();
        properties.setSessionTtl(Duration.ofHours(48));

        assertThat(properties.getEffectiveSessionTtl()).as("口子仍压到 24h 上限").isEqualTo(Duration.ofHours(24));
        assertThat(properties.getEffectiveSessionContentTtl()).isEqualTo(Duration.ofHours(26));
    }

    @Test
    void defaultsPass() {
        AiProperties properties = new AiProperties();

        org.assertj.core.api.Assertions.assertThatCode(properties::verifySessionTtl).doesNotThrowAnyException();
    }

    @Test
    void zeroIsRejected() {
        AiProperties properties = new AiProperties();
        properties.setSessionTtl(Duration.ZERO);

        org.assertj.core.api.Assertions.assertThatThrownBy(properties::verifySessionTtl)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("must be > 0");
    }

    @Test
    void negativeIsRejected() {
        AiProperties properties = new AiProperties();
        properties.setSessionTtl(Duration.ofHours(-1));

        org.assertj.core.api.Assertions.assertThatThrownBy(properties::verifySessionTtl)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("must be > 0");
    }

    @Test
    void zeroConfiguredGateIsRejected() {
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> AiProperties.effectiveSessionTtl(Duration.ZERO))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("must be > 0");
    }

    @Test
    void negativeConfiguredGateIsRejected() {
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> AiProperties.effectiveSessionContentTtl(Duration.ofHours(-1)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("must be > 0");
    }
}
