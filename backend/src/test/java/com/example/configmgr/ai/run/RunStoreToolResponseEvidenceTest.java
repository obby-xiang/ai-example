package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.ResourceNotFoundException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code RunStore#readToolResult} 的 toolResponses 证据解析：经公开入口覆盖损坏证据失败关闭、
 * responseData 先于 id 时不被回放读取，以及命中 candidate 后后续对象仅 skipChildren 的 Jackson 前进顺序。
 */
class RunStoreToolResponseEvidenceTest {

    private static final long TENANT_ID = 7L;

    private static final long USER_ID = 11L;

    private static final String SESSION_ID = "session-tool-response-evidence";

    private static final String TOOL_CALL_ID = "call-tool-response-evidence";

    private static final String TOOL_NAME = "list_tasks";

    private static final String RESULT_TEXT = "abcdef";

    private final ObjectMapper mapper = AiJsonUtils.OBJECT_MAPPER;

    private final FakeLeaseRedis fake = new FakeLeaseRedis();

    private final RunStore store = new RunStore(this.fake.redis, new AiProperties());

    private final MessageJsonCodec codec = new MessageJsonCodec();

    private int runSequence;

    @Test
    void corruptedJsonAndShapeErrorsFailClosedThroughReadToolResult() throws Exception {
        String invalidJsonRun = seed("{not-json", RESULT_TEXT);
        assertThatThrownBy(() -> read(invalidJsonRun))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("Result is temporarily unreadable; retry later")
                .satisfies(ex -> assertRootCause(ex, JsonProcessingException.class, null));

        assertMalformed("{\"type\":123}", IllegalStateException.class, "message type must be a string");
        assertMalformed("{\"type\":\"TOOL\",\"toolResponses\":{}}", IllegalStateException.class,
                "toolResponses must be an array");
        assertMalformed("{\"type\":\"TOOL\",\"toolResponses\":[123]}", IllegalStateException.class,
                "tool response must be an object");
        assertMalformed("{\"type\":\"TOOL\",\"toolResponses\":[{\"id\":123}]}", IllegalStateException.class,
                "tool response id must be a string");
        assertMalformed("{\"type\":\"TOOL\",\"toolResponses\":[{\"id\":\"" + TOOL_CALL_ID
                        + "\",\"responseData\":123}]}", IllegalStateException.class,
                "tool response data must be a string");
    }

    @Test
    void responseDataBeforeIdIsNotReplayedAfterIdMatches() throws Exception {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("responseData", envelope(true));
        response.put("id", TOOL_CALL_ID);
        String messageJson = this.mapper.writeValueAsString(message("TOOL", List.of(response)));
        assertThat(messageJson.indexOf("\"responseData\"")).isLessThan(messageJson.indexOf("\"id\":"));
        String runId = seed(messageJson, RESULT_TEXT);

        assertThatThrownBy(() -> read(runId))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessageContaining("truncation evidence");
    }

    @Test
    void toolResponsesAfterCandidateAreOnlySkippedByJackson() throws Exception {
        Map<String, Object> first = new LinkedHashMap<>();
        first.put("id", TOOL_CALL_ID);
        first.put("responseData", envelope(true));
        Map<String, Object> invalidAfterCandidate = new LinkedHashMap<>();
        invalidAfterCandidate.put("id", 123);
        invalidAfterCandidate.put("nested", Map.of("responseData", 456));
        Map<String, Object> matchingAfterCandidate = new LinkedHashMap<>();
        matchingAfterCandidate.put("id", TOOL_CALL_ID);
        matchingAfterCandidate.put("responseData", envelope(false));
        String messageJson = this.mapper.writeValueAsString(
                message("TOOL", List.of(first, invalidAfterCandidate, matchingAfterCandidate)));
        String runId = seed(messageJson, RESULT_TEXT);

        JsonNode page = this.mapper.readTree(read(runId));

        assertThat(page.path("toolCallId").asText()).isEqualTo(TOOL_CALL_ID);
        assertThat(page.path("content").asText()).isEqualTo(RESULT_TEXT);
    }

    private void assertMalformed(String rawMessage, Class<? extends Throwable> rootType, String rootMessage)
            throws Exception {
        String runId = seed(rawMessage, RESULT_TEXT);
        assertThatThrownBy(() -> read(runId))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("Result is temporarily unreadable; retry later")
                .satisfies(ex -> assertRootCause(ex, rootType, rootMessage));
    }

    private static void assertRootCause(Throwable error, Class<? extends Throwable> rootType, String rootMessage) {
        Throwable root = error;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        assertThat(root).isInstanceOf(rootType);
        if (rootMessage != null) {
            assertThat(root.getMessage()).contains(rootMessage);
        }
    }

    private String seed(String rawMessageJson, String resultText) throws Exception {
        String runId = "run-tool-response-evidence-" + (++this.runSequence);
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_ID, USER_ID)) {
            this.store.create(runId, SESSION_ID, AiContext.empty(), List.of(), this.codec, 1L,
                    "test-model", new RunSnapshot.FrozenParams(null, null, 4096, false),
                    "client-evidence", "request-evidence", 1000L);
            RunSnapshot snapshot = this.store.get(runId);
            snapshot.setMessageJson(List.of(rawMessageJson));
            this.store.save(snapshot);

            PendingToolCall pending = new PendingToolCall();
            pending.setToolCallId(TOOL_CALL_ID);
            pending.setName(TOOL_NAME);
            pending.setKind(PendingToolCall.KIND_BACKEND);
            pending.setStatus(PendingToolCall.EXECUTED);
            pending.setOutcome(ToolOutcome.OK.wire());
            pending.setExecuted(true);
            pending.setExecutedBy(this.store.instanceId());
            this.store.appendLedger(runId, pending, resultText);
        }
        return runId;
    }

    private String read(String runId) {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_ID, USER_ID)) {
            return this.store.readToolResult(runId, SESSION_ID, TOOL_CALL_ID, 0, 10);
        }
    }

    private String envelope(boolean truncated) throws Exception {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("ok", true);
        envelope.put("outcome", ToolOutcome.OK.wire());
        envelope.put("truncated", truncated);
        envelope.put("originalChars", RESULT_TEXT.length());
        envelope.put("returnedChars", RESULT_TEXT.length());
        return this.mapper.writeValueAsString(envelope);
    }

    private Map<String, Object> message(String type, Object toolResponses) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("type", type);
        message.put("content", "");
        message.put("toolResponses", toolResponses);
        return message;
    }
}
