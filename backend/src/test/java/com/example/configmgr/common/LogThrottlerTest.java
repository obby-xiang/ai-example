package com.example.configmgr.common;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

class LogThrottlerTest {

    @Test
    void suppressedCountArrayHandlesNullVarargsAndKeepsThrowableLast() {
        Object[] nullArgs = ReflectionTestUtils.invokeMethod(LogThrottler.class, "withSuppressedCount",
                null, 1L);
        assertThat(nullArgs).containsExactly(1L);

        RuntimeException failure = new RuntimeException("boom");
        Object[] withThrowable = ReflectionTestUtils.invokeMethod(LogThrottler.class, "withSuppressedCount",
                new Object[] {"x", failure}, 2L);
        assertThat(withThrowable).containsExactly("x", 2L, failure);
    }
}
