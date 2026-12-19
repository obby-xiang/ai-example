package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 国际化第 4 步：执行信封携带必需的语言快照（ZH/EN），Map 投影同一字段且拒绝缺省。
 */
class ToolExecutionEnvelopeLanguageTest {

    @Test
    void fromSnapshotCapturesCurrentLanguageNormalizedToZhEn() {
        RunSnapshot snapshot = snapshot();
        ToolExecutionEnvelope en;
        try (RequestContextUtils.SafeCloseable ignored =
                RequestContextUtils.useContext(null, "en-US")) {
            en = ToolExecutionEnvelope.fromSnapshot(snapshot, 0L);
        }
        ToolExecutionEnvelope zh;
        try (RequestContextUtils.SafeCloseable ignored =
                RequestContextUtils.useContext(null, "zh-CN")) {
            zh = ToolExecutionEnvelope.fromSnapshot(snapshot, 0L);
        }
        ToolExecutionEnvelope unsupported;
        try (RequestContextUtils.SafeCloseable ignored =
                RequestContextUtils.useContext(null, "de-DE")) {
            unsupported = ToolExecutionEnvelope.fromSnapshot(snapshot, 0L);
        }

        assertThat(en).isNotNull();
        assertThat(en.language()).isEqualTo(RequestContext.EN);
        assertThat(zh).isNotNull();
        assertThat(zh.language()).isEqualTo(RequestContext.ZH);
        assertThat(unsupported).isNotNull();
        assertThat(unsupported.language()).isEqualTo(RequestContext.ZH);
        assertThat(snapshot.getRunId()).isEqualTo("run-envelope-language");
        assertThat(zh).isNotEqualTo(en);
    }

    @Test
    void objectAndMapProjectionShareRequiredLanguageField() {
        RunSnapshot snapshot = snapshot();
        ToolExecutionEnvelope source;
        try (RequestContextUtils.SafeCloseable ignored =
                RequestContextUtils.useContext(null, RequestContext.EN)) {
            source = ToolExecutionEnvelope.fromSnapshot(snapshot, 3L);
        }
        assertThat(source.language()).isEqualTo(RequestContext.EN);
        assertThat(com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.valueToTree(source)
                .path("language").asText()).isEqualTo(RequestContext.EN);
        assertThat(ToolExecutionEnvelope.fromToolContext(
                Map.of(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, source))).isSameAs(source);

        ToolExecutionEnvelope fromMap = ToolExecutionEnvelope.fromToolContext(
                Map.of(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, carried("en-GB")));
        assertThat(fromMap).isNotNull();
        assertThat(fromMap.language()).isEqualTo(RequestContext.EN);
        assertThat(fromMap.tenantId()).isEqualTo(9001L);
        assertThat(fromMap.toSnapshot().getTenantId()).isEqualTo(9001L);

        ToolExecutionEnvelope normalizedZh = ToolExecutionEnvelope.fromToolContext(
                Map.of(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, carried("de-DE")));
        assertThat(normalizedZh).isNotNull();
        assertThat(normalizedZh.language()).isEqualTo(RequestContext.ZH);
    }

    @Test
    void mapWithMissingNonStringBlankOrNullLanguageIsRejected() {
        Map<String, Object> missing = baseCarried();
        assertThat(ToolExecutionEnvelope.fromToolContext(
                Map.of(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, missing))).isNull();

        Map<String, Object> nonString = baseCarried();
        nonString.put("language", 123);
        assertThat(ToolExecutionEnvelope.fromToolContext(
                Map.of(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, nonString))).isNull();

        Map<String, Object> blank = baseCarried();
        blank.put("language", "   ");
        assertThat(ToolExecutionEnvelope.fromToolContext(
                Map.of(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, blank))).isNull();

        Map<String, Object> empty = baseCarried();
        empty.put("language", "");
        assertThat(ToolExecutionEnvelope.fromToolContext(
                Map.of(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, empty))).isNull();

        Map<String, Object> nullValue = baseCarried();
        nullValue.put("language", null);
        assertThat(ToolExecutionEnvelope.fromToolContext(
                Map.of(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, nullValue))).isNull();
    }

    @Test
    void toSnapshotDoesNotPersistLanguageOnRunSnapshot() {
        RunSnapshot snapshot = snapshot();
        ToolExecutionEnvelope envelope;
        try (RequestContextUtils.SafeCloseable ignored =
                RequestContextUtils.useContext(null, RequestContext.EN)) {
            envelope = ToolExecutionEnvelope.fromSnapshot(snapshot, 7L);
        }
        RunSnapshot restored = envelope.toSnapshot();

        assertThat(restored.getRunId()).isEqualTo(snapshot.getRunId());
        assertThat(restored.getSessionId()).isEqualTo(snapshot.getSessionId());
        assertThat(restored.getTenantId()).isEqualTo(9001L);
        assertThat(restored.getUserId()).isEqualTo(-1L);
        assertThat(Arrays.stream(RunSnapshot.class.getDeclaredFields())
                .map(Field::getName)
                .filter(name -> name.toLowerCase().contains("language") || name.toLowerCase().contains("locale")))
                .isEmpty();
        assertThat(Arrays.stream(RunSnapshot.class.getMethods())
                .map(Method::getName)
                .filter(name -> name.toLowerCase().contains("language") || name.toLowerCase().contains("locale")))
                .isEmpty();
    }

    private static RunSnapshot snapshot() {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId("run-envelope-language");
        snapshot.setSessionId("s-envelope-language");
        snapshot.setTenantId(9001L);
        snapshot.setUserId(-1L);
        snapshot.setCreatedBy("instance-a");
        snapshot.setCreatedAtMs(1234L);
        snapshot.freezeRequestExtraBody(Map.of());
        return snapshot;
    }

    private static Map<String, Object> carried(String language) {
        Map<String, Object> carried = baseCarried();
        carried.put("language", language);
        return carried;
    }

    private static Map<String, Object> baseCarried() {
        Map<String, Object> carried = new LinkedHashMap<>();
        carried.put("runId", "run-envelope-language");
        carried.put("sessionId", "s-envelope-language");
        carried.put("tenantId", 9001L);
        carried.put("userId", -1L);
        carried.put("createdBy", "instance-a");
        carried.put("createdAtMs", 1234L);
        carried.put("requestExtraBodyPresent", true);
        return carried;
    }
}
