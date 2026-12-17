package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.ErrorCodes;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;

class ToolFailureCodeTest {

    @Test
    void failureCodeKeepsAiRedisUnavailableForDirectAndWrappedExceptions() throws Exception {
        Method failureCode = SpToolCallingManager.class.getDeclaredMethod("failureCode", Throwable.class);
        failureCode.setAccessible(true);
        AiStateUnavailableException direct = new AiStateUnavailableException("redis unavailable");

        assertThat(failureCode.invoke(null, direct)).isEqualTo(ErrorCodes.AI_REDIS_UNAVAILABLE);
        assertThat(failureCode.invoke(null, new RuntimeException("tool wrapper", direct)))
                .isEqualTo(ErrorCodes.AI_REDIS_UNAVAILABLE);
        assertThat(failureCode.invoke(null, new IllegalStateException("other failure")))
                .isEqualTo(ToolOutcome.CODE_TOOL_EXECUTION_FAILED);
    }
}
