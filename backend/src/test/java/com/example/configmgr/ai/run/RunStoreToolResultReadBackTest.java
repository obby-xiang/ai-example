package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.common.ResourceNotFoundException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RunStoreToolResultReadBackTest {

    private static final String SESSION_ID = "s-read-back";

    private static final String RUN_ID = TestRunIds.of(SESSION_ID, "read-back");

    private final FakeLeaseRedis fake = new FakeLeaseRedis();

    private final RunStore store = new RunStore(this.fake.redis, new AiProperties());

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setSessionId(SESSION_ID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setStatus(RunSnapshot.RUNNING);
        snapshot.setContext(AiContext.empty().toMap());
        this.store.save(snapshot);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void truncatedPendingResultSupportsPagedReadBack() {
        this.store.putPending(RUN_ID, pending("0123456789ABCDEF", true));

        String page = this.store.readToolResult(RUN_ID, SESSION_ID, "call-1", 0, 5);

        assertThat(page).contains("\"toolCallId\":\"call-1\"", "\"nextOffset\":5",
                "\"content\":\"01234\"");
    }

    @Test
    void untruncatedPendingResultStillRejectsReadBack() {
        this.store.putPending(RUN_ID, pending("0123456789ABCDEF", false));

        assertThatThrownBy(() -> this.store.readToolResult(RUN_ID, SESSION_ID, "call-1", 0, 5))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessageContaining("no model-side truncation evidence");
    }

    private static PendingToolCall pending(String text, boolean truncated) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-1");
        pending.setName("list_tasks");
        pending.setStatus(PendingToolCall.EXECUTED);
        pending.setExecuted(true);
        pending.setResultText(text);
        pending.setResultTruncated(truncated);
        return pending;
    }
}
