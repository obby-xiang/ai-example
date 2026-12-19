package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 运行快照的模型恢复字段：协议 Map 的数值/null 与协议字符串首尾空白必须原样恢复；
 * {@code messageJson} 外层只做包装，内部 codec canonical 字符串不变；UI 投影仍输出 Long 字符串。
 */
class RunSnapshotProtocolFieldsTest {

    private static final String RUN_ID = "run-protocol-fields";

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
    void modelRecoveryFieldsKeepProtocolValuesAndUiKeepsLongStrings() throws Exception {
        String messageJson = new MessageJsonCodec().serialize(new UserMessage("hello"));
        Map<String, Object> assistantMetadata = new LinkedHashMap<>();
        assistantMetadata.put("reasoningContent", "  思考  ");
        assistantMetadata.put("big", 9007199254740993L);
        assistantMetadata.put("nil", null);
        Map<String, Object> requestExtraBody = new LinkedHashMap<>();
        requestExtraBody.put("label", "  keep  ");
        requestExtraBody.put("big", 9007199254740993L);
        requestExtraBody.put("ratio", 1.20d);
        requestExtraBody.put("decimal", new java.math.BigDecimal("1.2300"));
        requestExtraBody.put("nil", null);
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-protocol");
        pending.setName("protocol_tool");
        pending.setKind(PendingToolCall.KIND_BACKEND);
        pending.setArguments("  {\"taskId\":\"1\"}  ");
        pending.setResultText("  result  ");

        RunSnapshot raw = new RunSnapshot();
        raw.setRunId(RUN_ID);
        raw.setSessionId("session-protocol");
        raw.setTenantId(1L);
        raw.setUserId(101L);
        raw.setStatus(RunSnapshot.RUNNING);
        raw.setProviderId(9007199254740993L);
        raw.setModelId("protocol-model");
        raw.setMessageJson(List.of(messageJson));
        raw.setAssistantContent("  keep\n");
        raw.setAssistantMetadata(assistantMetadata);
        raw.freezeRequestExtraBody(requestExtraBody);
        raw.setInFlightToolCalls(List.of(pending));
        raw.setTemperature(0.2d);
        raw.setTopP(0.9d);
        raw.setMaxTokens(8192);
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("dataVersion", 14);
        extra.put("selectedDefs", List.of("MERP_HTAX_SS_140"));
        raw.setContext(com.example.configmgr.ai.tool.AiContext
                .of("export", "EXPORT", "EXPORT", 42L, extra).toMap());
        RunSnapshot snapshot = withLanguage(raw, RequestContext.EN);

        this.store.save(snapshot);
        RunSnapshot restored = this.store.get(RUN_ID);

        assertThat(restored).isNotNull();
        assertThat(jsonOf(restored).path("language").asText())
                .isEqualTo(RequestContext.EN);
        assertThat(restored.getMessageJson()).containsExactly(messageJson);
        assertThat(restored.getAssistantContent()).isEqualTo("  keep\n");
        assertThat(restored.getAssistantMetadata())
                .containsEntry("reasoningContent", "  思考  ")
                .containsKey("nil");
        assertThat(restored.getAssistantMetadata().get("big")).isInstanceOf(Long.class)
                .isEqualTo(9007199254740993L);
        assertThat(restored.getAssistantMetadata().get("nil")).isNull();
        assertThat(restored.getRequestExtraBody())
                .containsEntry("label", "  keep  ")
                .containsKey("nil");
        assertThat(restored.getRequestExtraBody().get("big")).isInstanceOf(Long.class)
                .isEqualTo(9007199254740993L);
        assertThat(restored.getRequestExtraBody().get("ratio")).isInstanceOf(Number.class);
        assertThat(((Number) restored.getRequestExtraBody().get("ratio")).doubleValue()).isEqualTo(1.2d);
        assertThat(restored.getRequestExtraBody().get("decimal")).isInstanceOf(java.math.BigDecimal.class);
        assertThat(((java.math.BigDecimal) restored.getRequestExtraBody().get("decimal")).scale())
                .as("extraBody 小数保持原始位数").isEqualTo(4);
        assertThat(restored.getRequestExtraBody().get("nil")).isNull();
        assertThat(restored.getInFlightToolCalls()).hasSize(1);
        assertThat(restored.getInFlightToolCalls().getFirst().getArguments())
                .isEqualTo("  {\"taskId\":\"1\"}  ");
        assertThat(restored.getInFlightToolCalls().getFirst().getResultText()).isEqualTo("  result  ");
        assertThat(restored.getTemperature()).isEqualTo(0.2d);
        assertThat(restored.getTopP()).isEqualTo(0.9d);
        assertThat(restored.getMaxTokens()).isEqualTo(8192);
        Map<String, Object> context = restored.getContext();
        assertThat(String.valueOf(context.get("taskId"))).isEqualTo("42");
        assertThat(((Map<?, ?>) context.get("extra")).get("dataVersion")).isEqualTo(14);
        assertThat(((Map<?, ?>) context.get("extra")).get("selectedDefs"))
                .isEqualTo(List.of("MERP_HTAX_SS_140"));

        Map<String, Object> ui = restored.asMap();
        assertThat(ui.get("tenantId")).isEqualTo("1");
        assertThat(ui.get("userId")).isEqualTo("101");
        assertThat(ui.get("providerId")).isEqualTo("9007199254740993");
        assertThat(ui).doesNotContainKey("language");
    }

    @Test
    void fullWriteBackAndRawContextPatchKeepRecordLanguage() throws Exception {
        RunSnapshot raw = new RunSnapshot();
        raw.setRunId(RUN_ID);
        raw.setSessionId("session-patch");
        raw.setTenantId(1L);
        raw.setUserId(101L);
        raw.setStatus(RunSnapshot.SUSPENDED);
        raw.setProviderId(9007199254740993L);
        raw.setModelId("protocol-model");
        raw.setMessageJson(List.of(new MessageJsonCodec().serialize(new UserMessage("hello"))));
        raw.freezeRequestExtraBody(Map.of("label", "keep"));
        raw.setRound(4);
        RunSnapshot snapshot = withLanguage(raw, RequestContext.EN);

        this.store.save(snapshot);
        RunSnapshot loaded = this.store.get(RUN_ID);
        assertThat(loaded).isNotNull();
        assertThat(jsonOf(loaded).path("language").asText())
                .isEqualTo(RequestContext.EN);

        loaded.setFinalText("kept");
        loaded.setRound(5);
        this.store.save(loaded);
        RunSnapshot afterWriteBack = this.store.get(RUN_ID);
        JsonNode writeBackJson = jsonOf(afterWriteBack);
        assertThat(writeBackJson.path("language").asText()).isEqualTo(RequestContext.EN);
        assertThat(afterWriteBack.getFinalText()).isEqualTo("kept");
        assertThat(afterWriteBack.getRound()).isEqualTo(5);
        assertThat(afterWriteBack.getProviderId()).isEqualTo(9007199254740993L);
        assertThat(afterWriteBack.getRequestExtraBody()).containsEntry("label", "keep");

        boolean patched = this.store.isContextUpdatedIfSuspended(afterWriteBack,
                Map.of("page", "export", "step", "EXPORT"));
        assertThat(patched).isTrue();
        RunSnapshot afterPatch = this.store.get(RUN_ID);
        JsonNode patchJson = jsonOf(afterPatch);
        assertThat(patchJson.path("language").asText()).as("raw context patch 不改 language").isEqualTo(RequestContext.EN);
        assertThat(patchJson.path("runEpoch").asText()).isEqualTo("0");
        assertThat(afterPatch.getFinalText()).isEqualTo("kept");
        assertThat(afterPatch.getRound()).isEqualTo(5);
        assertThat(afterPatch.getProviderId()).isEqualTo(9007199254740993L);
        assertThat(afterPatch.getRequestExtraBody()).containsEntry("label", "keep");
        assertThat(afterPatch.getContext()).containsEntry("page", "export").containsEntry("step", "EXPORT");
    }

    private static JsonNode jsonOf(Object value) throws Exception {
        return AiJsonUtils.OBJECT_MAPPER.readTree(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(value));
    }

    private static RunSnapshot withLanguage(RunSnapshot snapshot, String language) {
        snapshot.setLanguage(language);
        return snapshot;
    }
}
