package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RunStorePendingDecodeTest {

    private static final String RUN_ID = "run-pending-decode";

    private final FakeLeaseRedis fake = new FakeLeaseRedis();

    private final AiProperties properties = new AiProperties();

    private final LeaseService lease = new LeaseService(this.fake.redis, this.properties, new FakeRenewScheduler(),
            "inst-a");

    private final RunStore store = new RunStore(this.fake.redis, this.properties, this.lease);

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
    }

    @AfterEach
    void tearDown() {
        if (this.identity != null) {
            this.identity.close();
        }
    }

    @Test
    void decodePendingsSkipsBrokenEntriesWhileKeepingValidOrderAndMarkers() throws Exception {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("call-1", AiJsonUtils.OBJECT_MAPPER.writeValueAsString(pending("call-1", "list_tasks")));
        entries.put("null-entry", "null");
        entries.put("missing-name",
                "{\"toolCallId\":\"call-no-name\",\"kind\":\"backend\",\"status\":\"PENDING\",\"type\":\"function\",\"arguments\":\"{}\"}");
        entries.put("missing-id",
                "{\"name\":\"list_tasks\",\"kind\":\"backend\",\"status\":\"PENDING\",\"type\":\"function\",\"arguments\":\"{}\"}");
        entries.put("blank-name",
                "{\"toolCallId\":\"call-blank-name\",\"name\":\"   \",\"kind\":\"backend\",\"status\":\"PENDING\",\"type\":\"function\",\"arguments\":\"{}\"}");
        entries.put("invalid-json", "{not-json");
        entries.put("call-2", AiJsonUtils.OBJECT_MAPPER.writeValueAsString(pending("call-2", "get_workspace_state")));
        this.fake.hashTables.put(this.store.pendingKey(RUN_ID), entries);

        Map<String, String> requests = new LinkedHashMap<>();
        requests.put("call-1", "1700000000000");
        this.fake.hashTables.put(this.store.reqKey(RUN_ID), requests);
        Map<String, String> decisions = new LinkedHashMap<>();
        decisions.put("call-2", PendingToolCall.REJECTED + "|1700000000500|inst-a");
        this.fake.hashTables.put(this.store.decidedKey(RUN_ID), decisions);

        List<PendingToolCall> pendings = this.store.pendings(RUN_ID);

        assertThat(pendings).extracting(PendingToolCall::getToolCallId).containsExactly("call-1", "call-2");
        PendingToolCall first = pendings.getFirst();
        assertThat(first.getReq()).isTrue();
        assertThat(first.getReqAtMs()).isEqualTo(1700000000000L);
        PendingToolCall second = pendings.getLast();
        assertThat(second.getStatus()).isEqualTo(PendingToolCall.REJECTED);
        assertThat(second.getResolvedAtMs()).isEqualTo(1700000000500L);
    }

    private static PendingToolCall pending(String id, String name) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(id);
        pending.setName(name);
        pending.setKind(PendingToolCall.KIND_BACKEND);
        pending.setType("function");
        pending.setArguments("{}");
        return pending;
    }
}
