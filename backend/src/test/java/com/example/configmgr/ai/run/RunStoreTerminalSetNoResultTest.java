package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 终态脚本无返回值时不得普通 SET/写状态键/返回 true：必须 fail-closed 抛
 * {@link AiStateUnavailableException}，且不产生任何快照或状态写。
 */
class RunStoreTerminalSetNoResultTest {

    private static final String RUN_ID = TestRunIds.of("conv-no-result", "terminal-set");

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    private final ValueOperations<String, String> values = mock(ValueOperations.class);

    private final AiProperties properties = new AiProperties();

    private RunStore store;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    @SuppressWarnings({"unchecked", "rawtypes"})
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        when(this.redis.opsForValue()).thenReturn(this.values);
        when(this.values.get(anyString())).thenReturn(null);
        when(this.redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenReturn(null);
        this.store = new RunStore(this.redis, this.properties);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void nullScriptResultWritesNothingAndFailsClosed() {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setSessionId("conv-no-result");
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setStatus(RunSnapshot.DONE);
        snapshot.setCancelled(false);

        assertThatThrownBy(() -> this.store.save(snapshot))
                .isInstanceOf(AiStateUnavailableException.class);

        verify(this.values, never()).set(anyString(), anyString(), any(Duration.class));
        verify(this.values, never()).set(anyString(), anyString());
    }
}
