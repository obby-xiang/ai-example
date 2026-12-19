package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 执行信封携带严格 ZH/EN 语言契约：fromSnapshot 只拷贝快照语言，toSnapshot 原样写回，
 * 构造器与 Map 读取只接受精确 ZH/EN，不按当前线程或别名归一。
 */
class ToolExecutionEnvelopeLanguageTest {

    @Test
    void fromSnapshotCopiesSnapshotLanguageInsteadOfCurrentThread() throws Exception {
        RunSnapshot english = snapshot(RequestContext.EN);
        ToolExecutionEnvelope underZh;
        try (RequestContextUtils.SafeCloseable ignored =
                RequestContextUtils.useContext(null, RequestContext.ZH)) {
            underZh = ToolExecutionEnvelope.fromSnapshot(english, 0L);
        }
        RunSnapshot chinese = snapshot(RequestContext.ZH);
        ToolExecutionEnvelope underEn;
        try (RequestContextUtils.SafeCloseable ignored =
                RequestContextUtils.useContext(null, RequestContext.EN)) {
            underEn = ToolExecutionEnvelope.fromSnapshot(chinese, 0L);
        }

        assertThat(underZh).isNotNull();
        assertThat(underZh.language()).as("快照 EN 在 ZH 线程上仍拷贝 EN").isEqualTo(RequestContext.EN);
        assertThat(underEn).isNotNull();
        assertThat(underEn.language()).as("快照 ZH 在 EN 线程上仍拷贝 ZH").isEqualTo(RequestContext.ZH);
        assertThat(jsonOf(underZh).path("language").asText()).isEqualTo(RequestContext.EN);
    }

    @Test
    void fromSnapshotRejectsSnapshotWithoutCanonicalLanguage() throws Exception {
        RunSnapshot missing = snapshotWithoutLanguage();
        try (RequestContextUtils.SafeCloseable ignored =
                RequestContextUtils.useContext(null, RequestContext.EN)) {
            assertThatThrownBy(() -> ToolExecutionEnvelope.fromSnapshot(missing, 0L))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        RunSnapshot regionTag = snapshot("zh-CN");
        assertThatThrownBy(() -> ToolExecutionEnvelope.fromSnapshot(regionTag, 0L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void objectAndMapProjectionShareRequiredLanguageField() throws Exception {
        RunSnapshot snapshot = snapshot(RequestContext.EN);
        ToolExecutionEnvelope source;
        try (RequestContextUtils.SafeCloseable ignored =
                RequestContextUtils.useContext(null, RequestContext.ZH)) {
            source = ToolExecutionEnvelope.fromSnapshot(snapshot, 3L);
        }
        assertThat(source.language()).isEqualTo(RequestContext.EN);
        JsonNode sourceJson = jsonOf(source);
        assertThat(sourceJson.path("language").asText()).isEqualTo(RequestContext.EN);
        assertThat(ToolExecutionEnvelope.fromToolContext(
                Map.of(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, source))).isSameAs(source);

        ToolExecutionEnvelope fromMapEn = ToolExecutionEnvelope.fromToolContext(
                Map.of(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, carried(RequestContext.EN)));
        assertThat(fromMapEn).isNotNull();
        assertThat(fromMapEn.language()).isEqualTo(RequestContext.EN);
        assertThat(fromMapEn.tenantId()).isEqualTo(9001L);
        assertThat(jsonOf(fromMapEn.toSnapshot()).path("language").asText()).isEqualTo(RequestContext.EN);

        ToolExecutionEnvelope fromMapZh = ToolExecutionEnvelope.fromToolContext(
                Map.of(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, carried(RequestContext.ZH)));
        assertThat(fromMapZh).isNotNull();
        assertThat(fromMapZh.language()).isEqualTo(RequestContext.ZH);
    }

    @Test
    void mapWithMissingNonStringBlankOrNonCanonicalLanguageIsRejected() {
        Map<String, Object> missing = baseCarried();
        assertThat(fromMap(missing)).isNull();

        List<Object> invalidValues = List.of("", "   ", "zh", "en", "Zh", "eN", "zh-CN", "en-US", " ZH", "EN ",
                "FR", 123, true, Map.of(), List.of());
        for (Object invalid : invalidValues) {
            Map<String, Object> carried = baseCarried();
            carried.put("language", invalid);
            assertThat(fromMap(carried)).as("非法语言 %s 必须判为坏信封", invalid).isNull();
        }

        Map<String, Object> nullValue = baseCarried();
        nullValue.put("language", null);
        assertThat(fromMap(nullValue)).isNull();
    }

    @Test
    void constructorAcceptsOnlyExactCanonicalZhOrEn() {
        assertThatCode(() -> envelope(RequestContext.ZH)).doesNotThrowAnyException();
        assertThatCode(() -> envelope(RequestContext.EN)).doesNotThrowAnyException();

        List<String> invalidLanguages = Arrays.asList(null, "", "   ", "zh", "en", "Zh", "eN", "zh-CN", "en-US",
                " ZH", "EN ", "FR", "ZH;q=0.5");
        for (String invalid : invalidLanguages) {
            assertThatThrownBy(() -> envelope(invalid))
                    .as("非法语言 %s 必须抛 IllegalArgumentException", invalid)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void toSnapshotPersistsRecordLanguage() throws Exception {
        ToolExecutionEnvelope envelope = envelope(RequestContext.EN);
        RunSnapshot restored;
        try (RequestContextUtils.SafeCloseable ignored =
                RequestContextUtils.useContext(null, RequestContext.ZH)) {
            restored = envelope.toSnapshot();
        }

        assertThat(restored.getRunId()).isEqualTo("run-envelope-language");
        assertThat(restored.getSessionId()).isEqualTo("s-envelope-language");
        assertThat(restored.getTenantId()).isEqualTo(9001L);
        assertThat(restored.getUserId()).isEqualTo(-1L);
        JsonNode restoredJson = jsonOf(restored);
        assertThat(restoredJson.path("language").asText())
                .as("恢复创建保留记录语言且不被当前线程 ZH 覆盖")
                .isEqualTo(RequestContext.EN);
        assertThat(restoredJson.path("status").asText()).isEqualTo(RunSnapshot.RUNNING);
    }

    private static ToolExecutionEnvelope fromMap(Map<String, Object> carried) {
        return ToolExecutionEnvelope.fromToolContext(
                Map.of(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, carried));
    }

    private static ToolExecutionEnvelope envelope(String language) {
        return new ToolExecutionEnvelope("run-envelope-language", "s-envelope-language", 9001L, -1L, null, null,
                null, null, 0, 0, 0L, 0, 1234L, "instance-a", 0L, Map.of(), true, language);
    }

    private static RunSnapshot snapshot(String language) throws Exception {
        return withLanguage(baseSnapshot(), language);
    }

    private static RunSnapshot snapshotWithoutLanguage() {
        return baseSnapshot();
    }

    private static RunSnapshot baseSnapshot() {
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

    private static JsonNode jsonOf(Object value) throws Exception {
        return AiJsonUtils.OBJECT_MAPPER.readTree(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(value));
    }

    private static RunSnapshot withLanguage(RunSnapshot snapshot, String language) throws Exception {
        ObjectNode node = (ObjectNode) AiJsonUtils.OBJECT_MAPPER.readTree(
                AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot));
        node.put("language", language);
        return AiJsonUtils.OBJECT_MAPPER.readValue(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(node),
                RunSnapshot.class);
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
