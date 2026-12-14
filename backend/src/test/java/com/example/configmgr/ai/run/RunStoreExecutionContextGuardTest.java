package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class RunStoreExecutionContextGuardTest {

    private static final String CONVERSATION = "conv-store-c";

    private static final String RUN_ID = TestRunIds.of(CONVERSATION, "run-store-c");

    private final RunStore store = new RunStore(mock(StringRedisTemplate.class), new AiProperties());

    @Test
    void activeContextRejectsDifferentClaimButAllowsSameTokenReentry() {
        ClaimToken first = token("owner-first", 1L);
        this.store.registerExecutionContext(new RunExecutionContext(CONVERSATION, RUN_ID, "turn-1", first));

        assertThatThrownBy(() -> this.store.registerExecutionContext(
                new RunExecutionContext(CONVERSATION, RUN_ID, "turn-2", token("owner-second", 2L))))
                .as("活跃上下文不得被不同 claim 覆盖")
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(this.store.contextFor(RUN_ID).turnId()).isEqualTo("turn-1");
        assertThat(this.store.contextFor(RUN_ID).claimToken()).isSameAs(first);

        this.store.registerExecutionContext(
                new RunExecutionContext(CONVERSATION, RUN_ID, "turn-3", first));
        assertThat(this.store.contextFor(RUN_ID).turnId()).as("同 token 可重入更新").isEqualTo("turn-3");
    }

    @Test
    void fullCapacityRejectsNewRegistrationWithoutEvictingActiveContexts() {
        for (int index = 0; index < 512; index++) {
            this.store.registerExecutionContext(new RunExecutionContext(CONVERSATION,
                    "run-cap-" + index, "turn-cap-" + index, token("owner-cap-" + index, index + 1L)));
        }
        RunExecutionContext first = this.store.contextFor("run-cap-0");

        assertThatThrownBy(() -> this.store.registerExecutionContext(
                new RunExecutionContext(CONVERSATION, "run-cap-new", "turn-cap-new",
                        token("owner-cap-new", 1000L))))
                .as("容量满必须拒绝新注册，不得驱逐活跃项")
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(this.store.contextFor("run-cap-0")).isSameAs(first);
        assertThat(this.store.contextFor("run-cap-new")).isNull();
    }

    private static ClaimToken token(String owner, long fence) {
        return new ClaimToken(owner, fence, Instant.now().plusSeconds(3600));
    }
}
