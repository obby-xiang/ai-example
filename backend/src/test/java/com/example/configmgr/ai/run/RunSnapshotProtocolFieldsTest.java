package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tenant.RequestContextUtils;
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

    private static final String RUN_ID = TestRunIds.of("conv-protocol-fields", "protocol-fields");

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
    void modelRecoveryFieldsKeepProtocolValuesAndUiKeepsLongStrings() {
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

        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setSessionId("session-protocol");
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setStatus(RunSnapshot.RUNNING);
        snapshot.setProviderId(9007199254740993L);
        snapshot.setModelId("protocol-model");
        snapshot.setMessageJson(List.of(messageJson));
        snapshot.setAssistantContent("  keep\n");
        snapshot.setAssistantMetadata(assistantMetadata);
        snapshot.freezeRequestExtraBody(requestExtraBody);
        snapshot.setInFlightToolCalls(List.of(pending));
        snapshot.setTemperature(0.2d);
        snapshot.setTopP(0.9d);
        snapshot.setMaxTokens(8192);
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("dataVersion", 14);
        extra.put("selectedDefs", List.of("MERP_HTAX_SS_140"));
        snapshot.setContext(com.example.configmgr.ai.tool.AiContext
                .of("export", "EXPORT", "EXPORT", 42L, extra).toMap());

        this.store.save(snapshot);
        RunSnapshot restored = this.store.get(RUN_ID);

        assertThat(restored).isNotNull();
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
    }
}
