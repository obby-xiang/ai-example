package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.ProtocolJson;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 挂起快照 context CAS 与工作区 context 字段的协议保真：只替换 context/contextPresent，
 * 冻结的请求扩展与不透明元数据逐值不变。
 */
class RunStoreContextProtocolTest {

    private static final String RUN_ID = "run-context-protocol";

    private final FakeLeaseRedis fake = new FakeLeaseRedis();

    private final RunStore store = new RunStore(this.fake.redis, new AiProperties());

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void bindIdentity() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
    }

    @AfterEach
    void releaseIdentity() {
        if (this.identity != null) {
            this.identity.close();
        }
    }

    @Test
    void contextCasOnlyReplacesContextAndPreservesFrozenProtocolFieldsValueByValue() throws Exception {
        Map<String, Object> requestExtraBody = new LinkedHashMap<>();
        requestExtraBody.put("decimal", new BigDecimal("1.2300"));
        requestExtraBody.put("exponent", new BigDecimal("1E+3"));
        requestExtraBody.put("bigInteger", new BigInteger("123456789012345678901234567890"));
        requestExtraBody.put("bigLong", 9007199254740993L);
        requestExtraBody.put("nullable", null);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("reasoningContent", "  保留  ");
        metadata.put("decimal", new BigDecimal("1.2300"));
        metadata.put("unknownVendorKey", "keep-me");
        metadata.put("unknownNested", nestedWithNull());
        metadata.put("nullable", null);

        RunSnapshot raw = baseSnapshot();
        raw.freezeRequestExtraBody(requestExtraBody);
        raw.setAssistantMetadata(metadata);
        raw.setContext(Map.of("page", "before"));
        this.store.save(raw);
        RunSnapshot loaded = this.store.get(RUN_ID);
        String beforeRaw = this.fake.string(this.store.runKey(RUN_ID));
        JsonNode before = exactTree(beforeRaw);
        assertThat(before.path("requestExtraBody").path("decimal").decimalValue().toPlainString())
                .isEqualTo("1.2300");

        Map<String, Object> nextContext = new LinkedHashMap<>();
        nextContext.put("page", "export");
        nextContext.put("step", "EXPORT");
        boolean updated = this.store.isContextUpdatedIfSuspended(loaded, nextContext);

        assertThat(updated).isTrue();
        String afterRaw = this.fake.string(this.store.runKey(RUN_ID));
        JsonNode after = exactTree(afterRaw);
        assertThat(after.path("contextPresent").asBoolean()).isTrue();
        assertThat(after.path("context").path("page").asText()).isEqualTo("export");
        assertThat(after.path("context").path("step").asText()).isEqualTo("EXPORT");
        assertThat(after.size()).isEqualTo(before.size());
        List<String> fields = new ArrayList<>();
        before.fieldNames().forEachRemaining(fields::add);
        for (String field : fields) {
            if ("context".equals(field) || "contextPresent".equals(field)) {
                continue;
            }
            assertThat(after.get(field)).as("context CAS 只允许 context/contextPresent 变化 field=%s", field)
                    .isEqualTo(before.get(field));
        }
        assertThat(after.path("requestExtraBody").path("decimal").decimalValue().toPlainString())
                .isEqualTo("1.2300");
        assertThat(after.path("requestExtraBody").path("exponent").decimalValue().toPlainString())
                .isEqualTo("1000");
        assertThat(after.path("requestExtraBody").path("bigInteger").isIntegralNumber()).isTrue();
        assertThat(after.path("requestExtraBody").path("bigInteger").bigIntegerValue())
                .isEqualTo(new BigInteger("123456789012345678901234567890"));
        assertThat(after.path("requestExtraBody").has("nullable")).isTrue();
        assertThat(after.path("requestExtraBody").path("nullable").isNull()).isTrue();
        assertThat(after.path("assistantMetadata").has("unknownVendorKey")).isTrue();
        assertThat(after.path("assistantMetadata").path("unknownVendorKey").asText()).isEqualTo("keep-me");
        assertThat(after.path("assistantMetadata").path("unknownNested").has("nil")).isTrue();
        assertThat(after.path("assistantMetadata").path("unknownNested").path("nil").isNull()).isTrue();
        assertThat(after.path("assistantMetadata").has("nullable")).isTrue();
        assertThat(after.path("assistantMetadata").path("nullable").isNull()).isTrue();
    }

    @Test
    void contextFieldRoundTripsProtocolValuesWithoutDisplayRewriting() throws Exception {
        Map<String, Object> unknownMetadata = new LinkedHashMap<>();
        unknownMetadata.put("flag", true);
        unknownMetadata.put("none", null);
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("dataVersion", 14);
        extra.put("big", 9007199254740993L);
        extra.put("decimal", new BigDecimal("1.2300"));
        extra.put("nullable", null);
        extra.put("unknownMetadata", unknownMetadata);
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("page", "export");
        context.put("extra", extra);

        RunSnapshot raw = baseSnapshot();
        raw.setContext(context);
        this.store.save(raw);

        String storedRaw = this.fake.string(this.store.runKey(RUN_ID));
        JsonNode tree = exactTree(storedRaw);
        JsonNode storedExtra = tree.path("context").path("extra");
        assertThat(storedExtra.path("big").isIntegralNumber())
                .as("context 内 Long 必须按协议写成数值而非展示字符串").isTrue();
        assertThat(storedExtra.path("big").longValue()).isEqualTo(9007199254740993L);
        assertThat(storedExtra.path("decimal").decimalValue().toPlainString())
                .as("context 内小数保留原始位数").isEqualTo("1.2300");
        assertThat(storedExtra.has("nullable")).isTrue();
        assertThat(storedExtra.path("nullable").isNull()).isTrue();
        assertThat(storedExtra.path("unknownMetadata").path("flag").asBoolean()).isTrue();
        assertThat(storedExtra.path("unknownMetadata").has("none")).isTrue();
        assertThat(storedExtra.path("unknownMetadata").path("none").isNull()).isTrue();

        RunSnapshot restored = this.store.get(RUN_ID);
        assertThat(restored).isNotNull();
        Map<?, ?> restoredExtra = (Map<?, ?>) restored.getContext().get("extra");
        assertThat(restoredExtra.get("big")).isInstanceOf(Long.class).isEqualTo(9007199254740993L);
        assertThat(restoredExtra.get("decimal")).isInstanceOf(Number.class);
        assertThat(((Number) restoredExtra.get("decimal")).doubleValue()).isEqualTo(1.23d);
        assertThat(restoredExtra.containsKey("nullable")).isTrue();
        assertThat(restoredExtra.get("nullable")).isNull();
        assertThat(restoredExtra.get("unknownMetadata")).isEqualTo(unknownMetadata);
    }

    @Test
    void modelRecoveryEvidenceReaderKeepsOwnershipAndTruncationSemantics() throws Exception {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("ok", true);
        envelope.put("outcome", ToolOutcome.OK.wire());
        envelope.put("truncated", true);
        envelope.put("originalChars", 6);
        envelope.put("returnedChars", 6);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("id", "call-context-protocol");
        response.put("name", "list_tasks");
        response.put("responseData", ProtocolJson.WRITER.writeValueAsString(envelope));
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("type", "TOOL");
        message.put("content", "");
        message.put("toolResponses", List.of(response));
        RunSnapshot snapshot = baseSnapshot();
        snapshot.setMessageJson(List.of(ProtocolJson.WRITER.writeValueAsString(message)));
        this.store.save(snapshot);
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-context-protocol");
        pending.setName("list_tasks");
        pending.setKind(PendingToolCall.KIND_BACKEND);
        pending.setStatus(PendingToolCall.EXECUTED);
        pending.setOutcome(ToolOutcome.OK.wire());
        pending.setExecuted(true);
        pending.setExecutedBy(this.store.instanceId());
        this.store.appendLedger(RUN_ID, pending, "abcdef");

        String page = this.store.readToolResult(RUN_ID, "session-context-protocol", "call-context-protocol", 0, 10);

        JsonNode parsed = ProtocolJson.READER.readTree(page);
        assertThat(parsed.path("toolCallId").asText()).isEqualTo("call-context-protocol");
        assertThat(parsed.path("content").asText()).isEqualTo("abcdef");
    }

    private static Map<String, Object> nestedWithNull() {
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("value", new BigDecimal("2.500"));
        nested.put("nil", null);
        return nested;
    }

    private static RunSnapshot baseSnapshot() {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setSessionId("session-context-protocol");
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        snapshot.setLanguage(RequestContext.ZH);
        snapshot.setProviderId(9007199254740993L);
        snapshot.setModelId("protocol-model");
        snapshot.setMessageJson(List.of(new MessageJsonCodec().serialize(new UserMessage("hello"))));
        snapshot.setRunEpoch(2L);
        snapshot.setUpdatedAtMs(1000L);
        return snapshot;
    }

    private static JsonNode exactTree(String raw) throws Exception {
        return ProtocolJson.EXTRA_BODY_READER.with(JsonNodeFactory.withExactBigDecimals(true)).readTree(raw);
    }
}
