package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RunStorePurgeEnumerationBoundaryTest {

    private static final String SESSION = "s-boundary";

    private final FakeLeaseRedis fake = new FakeLeaseRedis();

    private final RunStore store = new RunStore(this.fake.redis, new AiProperties());

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void activeRunIdsStrictReturnsExactlyHundred() {
        seedRuns(100);

        assertThat(this.store.activeRunIdsStrict(SESSION, 100)).hasSize(100);
    }

    @Test
    void activeRunIdsStrictRejectsHundredAndOne() {
        seedRuns(101);

        assertThatThrownBy(() -> this.store.activeRunIdsStrict(SESSION, 100))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void sessionRunIdsReturnsExactlyHundred() {
        seedRuns(100);

        assertThat(this.store.sessionRunIds(SESSION, 100)).hasSize(100);
    }

    @Test
    void sessionRunIdsRejectsHundredAndOne() {
        seedRuns(101);

        assertThatThrownBy(() -> this.store.sessionRunIds(SESSION, 100))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    private void seedRuns(int count) {
        Map<String, Double> members = new LinkedHashMap<>();
        for (int index = 0; index < count; index++) {
            members.put(TestRunIds.of(SESSION, "run-" + index), (double) index);
        }
        String runsKey = ConversationFactStore.runsKey(SESSION);
        this.fake.zsetsByKey.put(runsKey, members);
        this.fake.strings.put(ConversationFactStore.runCountKey(SESSION), String.valueOf(count));
    }
}
