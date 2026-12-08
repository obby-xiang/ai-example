package com.example.configmgr.ai.run;

import org.junit.jupiter.api.Test;
import org.springframework.lang.NonNull;

import java.lang.reflect.Parameter;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * P01-G1 C10：{@link DispatchRetryBackoff} 的 {@code base}/{@code cap} 静态契约与算式。
 *
 * <p>注解只是静态契约，不提供运行时校验；算式与 null 调用顺序保持原样。
 */
class DispatchRetryBackoffTest {

    @Test
    void nonNullContractAndBoundedExponentialFormulaStayUnchanged() throws Exception {
        Parameter[] parameters = DispatchRetryBackoff.class
                .getMethod("delay", int.class, Duration.class, Duration.class).getParameters();
        assertThat(parameters[1].getAnnotation(NonNull.class)).as("base 契约非空").isNotNull();
        assertThat(parameters[2].getAnnotation(NonNull.class)).as("cap 契约非空").isNotNull();

        assertThat(DispatchRetryBackoff.delay(0, Duration.ofMillis(100), Duration.ofSeconds(1)))
                .as("attempt ≤ 1 取基线").isEqualTo(Duration.ofMillis(100));
        assertThat(DispatchRetryBackoff.delay(1, Duration.ofMillis(100), Duration.ofSeconds(1)))
                .isEqualTo(Duration.ofMillis(100));
        assertThat(DispatchRetryBackoff.delay(3, Duration.ofMillis(100), Duration.ofSeconds(1)))
                .as("每档 ×2").isEqualTo(Duration.ofMillis(400));
        assertThat(DispatchRetryBackoff.delay(10, Duration.ofMillis(100), Duration.ofMillis(500)))
                .as("后续档位按 cap 封顶").isEqualTo(Duration.ofMillis(500));
        assertThatThrownBy(() -> DispatchRetryBackoff.delay(2, null, Duration.ofMillis(1)))
                .as("注解不提供运行时校验：null 仍按原调用顺序失败").isInstanceOf(NullPointerException.class);
    }

}
