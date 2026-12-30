package com.example.configmgr.ai.run;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PendingToolCallTest {

    private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

    @Test
    void missingCodeIsNotDerivedFromStatusOrReason() {
        for (String status : new String[] {
                PendingToolCall.BLOCKED,
                PendingToolCall.TIMEOUT,
                PendingToolCall.REJECTED,
                PendingToolCall.REJECTED_ARGUMENTS,
                PendingToolCall.CANCELLED,
                PendingToolCall.FRONTEND_CANCELLED,
                PendingToolCall.SKIPPED,
                PendingToolCall.PRECHECK_FAILED}) {
            PendingToolCall call = new PendingToolCall();
            call.setStatus(status);
            call.setOutcome(ToolOutcome.REJECTED.wire());
            call.setReason("legacy reason without explicit code");
            call.setCode(null);

            assertThat(call.effectiveCode()).as("status/reason 不得推导错误码 status=" + status).isNull();
            call.setCode("   ");
            assertThat(call.effectiveCode()).as("空白 code 不得推导 status=" + status).isNull();
        }
    }

    @Test
    void explicitCodeIsReturnedAsPersisted() {
        PendingToolCall rejected = new PendingToolCall();
        rejected.setStatus(PendingToolCall.REJECTED);
        rejected.setOutcome(ToolOutcome.REJECTED.wire());
        rejected.setCode(ToolOutcome.CODE_REJECTED);

        assertThat(rejected.effectiveCode()).isEqualTo(ToolOutcome.CODE_REJECTED);

        PendingToolCall ok = new PendingToolCall();
        ok.setStatus(PendingToolCall.EXECUTED);
        ok.setOutcome(ToolOutcome.OK.wire());
        ok.setCode(null);

        assertThat(ok.effectiveCode()).as("成功终态允许无码").isNull();
    }

    @Test
    void legacyDraftDefCodeIsIgnoredAndHasNoAccessors() throws Exception {
        String legacy = "{\"draftRunId\":\"run-1\",\"draftTaskId\":\"42\",\"draftDefCode\":\"CURRENCY\"}";

        // 当前 mapper 配置 FAIL_ON_UNKNOWN_PROPERTIES=false：未知的旧字段被忽略，不会被采纳。
        PendingToolCall call = this.mapper.readValue(legacy, PendingToolCall.class);
        assertThat(call.asMap()).doesNotContainKey("draftDefCode");
        assertThat(Arrays.stream(PendingToolCall.class.getMethods()).map(Method::getName))
                .doesNotContain("getDraftDefCode", "setDraftDefCode");
    }

    @Test
    void preflightPresentHasSingleJsonAnnotationAndSerializesOnce() throws Exception {
        PendingToolCall call = new PendingToolCall();
        call.setPreflight(java.util.Map.of("target", "CURRENCY"));

        String json = this.mapper.writeValueAsString(call);
        assertThat(org.apache.commons.lang3.StringUtils.countMatches(json, "\"preflightPresent\"")).isEqualTo(1);
        assertThat(this.mapper.readTree(json).path("preflightPresent").asBoolean()).isTrue();

        boolean fieldAnnotated = PendingToolCall.class.getDeclaredField("preflightPresent")
                .isAnnotationPresent(com.fasterxml.jackson.annotation.JsonProperty.class);
        boolean getterAnnotated = PendingToolCall.class.getMethod("isPreflightPresent")
                .isAnnotationPresent(com.fasterxml.jackson.annotation.JsonProperty.class);
        assertThat(fieldAnnotated ^ getterAnnotated).as("只能保留一处 @JsonProperty").isTrue();
    }

    @Test
    void conditionPrefillAuditDefaultsEmptyAndOmitsEmptyOnSerialization() throws Exception {
        PendingToolCall call = new PendingToolCall();
        assertThat(call.getConditionPrefillAudit()).isEmpty();
        String emptyJson = this.mapper.writeValueAsString(call);
        assertThat(this.mapper.readTree(emptyJson).has("conditionPrefillAudit")).isFalse();

        call.setConditionPrefillAudit(java.util.Map.of("originalConditions", "{}"));
        String populatedJson = this.mapper.writeValueAsString(call);
        assertThat(this.mapper.readTree(populatedJson).has("conditionPrefillAudit")).isTrue();
    }

    @Test
    void preflightNullAndEmptyKeepPresenceAndDefensiveCopy() {
        PendingToolCall call = new PendingToolCall();

        call.setPreflight(null);
        assertThat(call.isPreflightPresent()).as("null → present=false").isFalse();
        assertThat(call.getPreflight()).isEmpty();

        call.setPreflight(java.util.Map.of());
        assertThat(call.isPreflightPresent()).as("empty → present=true").isTrue();
        assertThat(call.getPreflight()).isEmpty();

        java.util.Map<String, Object> source = new java.util.LinkedHashMap<>();
        source.put("target", java.util.Map.of("taskId", 7L));
        call.setPreflight(source);
        source.clear();
        assertThat(call.getPreflight()).as("源 Map 后改不影响条目").containsKey("target");
        assertThatThrownBy(() -> call.getPreflight().put("other", 1))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void protocolIdentityFieldsKeepExactTextOnDeserialization() throws Exception {
        String raw = "{\"toolCallId\":\" call_1 \",\"name\":\" start_export \","
                + "\"type\":\" function \",\"arguments\":\"{}\"}";

        PendingToolCall call = this.mapper.readValue(raw, PendingToolCall.class);

        assertThat(call.getToolCallId()).isEqualTo(" call_1 ");
        assertThat(call.getName()).isEqualTo(" start_export ");
        assertThat(call.getType()).isEqualTo(" function ");
    }

    @Test
    void displayArgumentsProjectsRootNumericTaskIdWithoutChangingCanonical() throws Exception {
        String canonical = "{\"taskId\":123,\"nested\":{\"taskId\":456},\"amount\":1.2300,\"kept\":null}";
        PendingToolCall call = new PendingToolCall();
        call.setArguments(canonical);

        String display = displayArguments(call);

        assertThat(display).isEqualTo(
                "{\"taskId\":\"123\",\"nested\":{\"taskId\":456},\"amount\":1.2300,\"kept\":null}");
        assertThat(call.getArguments()).isEqualTo(canonical);
        assertThat(call.asMap()).containsEntry("arguments", display);
        assertThat(this.mapper.writeValueAsString(call)).doesNotContain("displayArguments");
        Method method = PendingToolCall.class.getMethod("displayArguments");
        assertThat(method.isAnnotationPresent(com.fasterxml.jackson.annotation.JsonIgnore.class)).isTrue();
    }

    @Test
    void displayArgumentsFallsBackForNonObjectAndNonNumericTaskId() throws Exception {
        for (String raw : List.of("[]", "\"x\"", "{\"taskId\":\"123\"}",
                "{\"nested\":{\"taskId\":123}}")) {
            PendingToolCall call = new PendingToolCall();
            call.setArguments(raw);
            assertThat(displayArguments(call)).as(raw).isEqualTo(raw);
        }
    }

    @Test
    void displayArgumentsInvalidJsonKeepsOriginalAndWarnsWithoutRawJson() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(PendingToolCall.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        String raw = "{\"taskId\":123,\"secret\":\"do-not-log\"";
        try {
            PendingToolCall call = new PendingToolCall();
            call.setArguments(raw);

            assertThat(displayArguments(call)).isEqualTo(raw);
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
        assertThat(appender.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getFormattedMessage()).contains("argumentsLength=").doesNotContain("do-not-log");
            assertThat(event.getThrowableProxy()).isNotNull();
        });
    }

    @Test
    void displayArgumentsMultiRootJsonKeepsOriginalAndWarnsWithoutRawJson() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(PendingToolCall.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        String raw = "{\"taskId\":123} {\"taskId\":456}";
        try {
            PendingToolCall call = new PendingToolCall();
            call.setArguments(raw);

            assertThat(displayArguments(call)).isEqualTo(raw);
            assertThat(call.getArguments()).isEqualTo(raw);
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
        assertThat(appender.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getFormattedMessage()).contains("argumentsLength=")
                    .doesNotContain("taskId").doesNotContain("{");
            assertThat(event.getThrowableProxy()).isNotNull();
        });
    }

    @Test
    void displayArgumentsTrailingTextKeepsOriginalAndWarnsWithoutRawJson() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(PendingToolCall.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        String raw = "{\"taskId\":123} trailing-text";
        try {
            PendingToolCall call = new PendingToolCall();
            call.setArguments(raw);

            assertThat(displayArguments(call)).isEqualTo(raw);
            assertThat(call.getArguments()).isEqualTo(raw);
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
        assertThat(appender.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getFormattedMessage()).contains("argumentsLength=")
                    .doesNotContain("taskId").doesNotContain("trailing-text");
            assertThat(event.getThrowableProxy()).isNotNull();
        });
    }

    private static String displayArguments(PendingToolCall call) throws Exception {
        Method method = PendingToolCall.class.getMethod("displayArguments");
        method.setAccessible(true);
        return (String) method.invoke(call);
    }
}
