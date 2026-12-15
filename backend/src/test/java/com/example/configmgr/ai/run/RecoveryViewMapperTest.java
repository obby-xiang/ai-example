package com.example.configmgr.ai.run;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.TurnFact;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B3a：恢复/历史共用的 UI 映射。断言只验证映射结果与 WARN 事实，不验证实现风格或调用次数。
 */
class RecoveryViewMapperTest {

    private static final String PLAIN_TEXT = "导出完成：共 3 行";

    private final RecoveryViewMapper mapper = new RecoveryViewMapper();

    /**
     * 普通文本结果不进入信封解析，也不 WARN；回退文本保持原文。
     */
    @Test
    void plainTextToolResultDoesNotWarn() {
        List<String> resolvedTexts = new ArrayList<>();
        try (WarnCapture warn = new WarnCapture(RecoveryViewMapper.class)) {
            List<Map<String, Object>> items = this.mapper.mapTurns(
                    List.of(toolTurn(new PartFact("result-plain", 1, "tool_result", PLAIN_TEXT))),
                    (id, name, text) -> {
                        resolvedTexts.add(text);
                        return Map.of();
                    });

            assertThat(items).hasSize(2);
            assertThat(toolResponses(items, 1)).hasSize(1);
            assertThat(resolvedTexts).containsExactly(PLAIN_TEXT);
            assertThat(warn.events()).isEmpty();
        }
    }

    /**
     * 普通合法 JSON 缺少 outcome 文本 + retryable 布尔 + message 文本三键签名时按普通结果处理：
     * 不 WARN，也不把 JSON 当信封而丢掉正文。
     */
    @Test
    void ordinaryJsonToolResultDoesNotWarn() {
        String json = "{\"ok\":true,\"code\":\"EXPORT_READY\",\"truncated\":false}";
        List<String> resolvedTexts = new ArrayList<>();
        try (WarnCapture warn = new WarnCapture(RecoveryViewMapper.class)) {
            List<Map<String, Object>> items = this.mapper.mapTurns(
                    List.of(toolTurn(new PartFact("result-json", 1, "tool_result", json))),
                    (id, name, text) -> {
                        resolvedTexts.add(text);
                        return Map.of();
                    });

            assertThat(items).hasSize(2);
            assertThat(toolResponses(items, 1)).hasSize(1);
            assertThat(resolvedTexts).containsExactly(json);
            assertThat(warn.events()).isEmpty();
        }
    }

    /**
     * 符合三键签名但反序列化失败的候选信封必须 WARN+Throwable，并回退到剥壳后的原文，
     * 不把模型侧外壳重新交给用户。
     */
    @Test
    void malformedEnvelopeCandidateWarnsAndPreservesText() {
        String inner = "{\"outcome\":\"ok\",\"retryable\":true,\"message\":\"boom\",\"unexpected\":1}";
        String payload = "<tool_result>\n" + inner + "\n</tool_result>";
        List<String> resolvedTexts = new ArrayList<>();
        try (WarnCapture warn = new WarnCapture(RecoveryViewMapper.class)) {
            List<Map<String, Object>> items = this.mapper.mapTurns(
                    List.of(toolTurn(new PartFact("result-malformed", 1, "tool_result", payload))),
                    (id, name, text) -> {
                        resolvedTexts.add(text);
                        return Map.of();
                    });

            assertThat(items).hasSize(2);
            assertThat(toolResponses(items, 1)).hasSize(1);
            assertThat(warn.events()).isNotEmpty();
            assertThat(warn.events()).anySatisfy(event ->
                    assertThat(event.getThrowableProxy()).isNotNull());
            assertThat(resolvedTexts).containsExactly(inner);
        }
    }

    /**
     * 语法非法但缺少与信封无关的普通 JSON（三键签名不完整）按普通结果处理：
     * 不 WARN，原文直接交给 resolver。
     */
    @Test
    void malformedJsonWithoutEnvelopeSignatureDoesNotWarn() {
        String json = "{\"ok\":true,";
        List<String> resolvedTexts = new ArrayList<>();
        try (WarnCapture warn = new WarnCapture(RecoveryViewMapper.class)) {
            List<Map<String, Object>> items = this.mapper.mapTurns(
                    List.of(toolTurn(new PartFact("result-malformed-plain", 1, "tool_result", json))),
                    (id, name, text) -> {
                        resolvedTexts.add(text);
                        return Map.of();
                    });

            assertThat(items).hasSize(2);
            assertThat(toolResponses(items, 1)).hasSize(1);
            assertThat(resolvedTexts).containsExactly(json);
            assertThat(warn.events()).isEmpty();
        }
    }

    /**
     * 语法非法但三键签名齐全的候选信封仍按损坏信封处理：WARN 带 Throwable，
     * 回退文本保留完整原文。
     */
    @Test
    void malformedJsonWithEnvelopeSignatureWarnsAndPreservesText() {
        String json = "{\"outcome\":\"ok\",\"retryable\":true,\"message\":\"broken\",";
        List<String> resolvedTexts = new ArrayList<>();
        try (WarnCapture warn = new WarnCapture(RecoveryViewMapper.class)) {
            List<Map<String, Object>> items = this.mapper.mapTurns(
                    List.of(toolTurn(new PartFact("result-malformed-envelope", 1, "tool_result", json))),
                    (id, name, text) -> {
                        resolvedTexts.add(text);
                        return Map.of();
                    });

            assertThat(items).hasSize(2);
            assertThat(toolResponses(items, 1)).hasSize(1);
            assertThat(warn.events()).isNotEmpty();
            assertThat(warn.events()).anySatisfy(event ->
                    assertThat(event.getThrowableProxy()).isNotNull());
            assertThat(resolvedTexts).containsExactly(json);
        }
    }

    /**
     * 三键同现但字段类型不符合信封签名（retryable 不是布尔）时按普通结果处理：
     * 不 WARN，也不把 JSON 当信封而丢掉正文。
     */
    @Test
    void jsonWithWrongEnvelopeFieldTypesDoesNotWarn() {
        String json = "{\"outcome\":\"ok\",\"retryable\":\"true\",\"message\":\"m\"}";
        List<String> resolvedTexts = new ArrayList<>();
        try (WarnCapture warn = new WarnCapture(RecoveryViewMapper.class)) {
            List<Map<String, Object>> items = this.mapper.mapTurns(
                    List.of(toolTurn(new PartFact("result-wrong-types", 1, "tool_result", json))),
                    (id, name, text) -> {
                        resolvedTexts.add(text);
                        return Map.of();
                    });

            assertThat(items).hasSize(2);
            assertThat(toolResponses(items, 1)).hasSize(1);
            assertThat(resolvedTexts).containsExactly(json);
            assertThat(warn.events()).isEmpty();
        }
    }

    /**
     * B1 的 tool_call payload 是 {@code name\0arguments}：有分隔符拆分、无分隔符回退
     * {@code tool}+全文、空 arguments 保持空串。
     */
    @Test
    void historyToolCallSplitsNullSeparatorWithSharedUtils() {
        Map<String, Object> metadata = Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-call");
        List<MessageFact> assistants = List.of(
                message("m-call-1", "assistant", metadata,
                        new PartFact("call-list", 1, "tool_call", "list_tasks\u0000{\"page\":1}")),
                message("m-call-2", "assistant", metadata,
                        new PartFact("call-plain", 1, "tool_call", "plain_payload")),
                message("m-call-3", "assistant", metadata,
                        new PartFact("call-empty", 1, "tool_call", "submit\u0000")));

        List<Map<String, Object>> items = this.mapper.mapTurns(List.of(turn(assistants.toArray(MessageFact[]::new))));

        assertThat(items).hasSize(3);
        List<Map<String, Object>> calls = items.stream()
                .flatMap(item -> ((List<Map<String, Object>>) item.get("toolCalls")).stream())
                .toList();
        assertThat(calls).hasSize(3);
        assertThat(calls).extracting(call -> call.get("name"))
                .containsExactly("list_tasks", "tool", "submit");
        assertThat(calls).extracting(call -> call.get("arguments"))
                .containsExactly("{\"page\":1}", "plain_payload", "");
    }

    @Test
    void nullTurnsReturnsEmpty() {
        assertThat(this.mapper.mapTurns(null)).isEmpty();
        assertThat(this.mapper.mapTurns(List.of())).isEmpty();
    }

    private static TurnFact turn(MessageFact... messages) {
        return new TurnFact("turn-mapper", 1L, 1L, null,
                Instant.parse("2026-12-13T00:00:00Z"), "DONE", List.of(messages));
    }

    private static TurnFact toolTurn(PartFact resultPart) {
        Map<String, Object> metadata = Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "model-tool");
        PartFact callPart = new PartFact(resultPart.partId(), 1, "tool_call", "tool\u0000{}");
        return turn(message("m-call", "assistant", metadata, callPart),
                message("m-tool", "tool", metadata, resultPart));
    }

    private static MessageFact message(String id, String role, PartFact... parts) {
        return message(id, role, Map.of(), parts);
    }

    private static MessageFact message(String id, String role, Map<String, Object> metadata, PartFact... parts) {
        return new MessageFact(id, 1L, role, "FINAL", List.of(parts), metadata);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> toolResponses(List<Map<String, Object>> items, int index) {
        return (List<Map<String, Object>>) items.get(index).get("toolResponses");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> toolCalls(List<Map<String, Object>> items) {
        return (List<Map<String, Object>>) items.getFirst().get("toolCalls");
    }

    /**
     * 只捕获 mapper 的 WARN 事件。
     */
    private static final class WarnCapture implements AutoCloseable {

        private final Logger logger;

        private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

        private WarnCapture(Class<?> type) {
            this.logger = (Logger) LoggerFactory.getLogger(type);
            this.appender.start();
            this.logger.addAppender(this.appender);
        }

        private List<ILoggingEvent> events() {
            return this.appender.list.stream()
                    .filter(event -> event.getLevel() == Level.WARN)
                    .toList();
        }

        @Override
        public void close() {
            this.logger.detachAppender(this.appender);
        }
    }
}
